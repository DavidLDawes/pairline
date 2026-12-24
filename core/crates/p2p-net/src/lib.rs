// SPDX-License-Identifier: MPL-2.0
//
//! PROTOTYPE of phase 2: byte streams between two phones across the internet,
//! using iroh (docs/design.md, "Internet connectivity").
//!
//! iroh finds the other phone through a relay server, tries to connect the two
//! directly by hole punching, and otherwise carries the traffic through the
//! relay. What runs inside a [`Stream`] is the same framed Noise session as on
//! the LAN, so nothing here is trusted with who the peer is or what is said.
//!
//! Every call blocks, and may be made from any thread that isn't part of an
//! async runtime. The runtime is an implementation detail, so the bindings
//! need no async support.

use std::fmt;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use iroh::dns::{BoxIter, DnsError, DnsResolver, NameserverConfig, Resolver, TxtRecordData};
use iroh::endpoint::{Builder, Connection, Incoming, RecvStream, SendStream, VarInt, presets};
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, TransportAddr, Watcher};
use tokio::runtime::{Handle, Runtime};
use tokio::sync::{Mutex, Semaphore, mpsc};
use tokio::time::timeout;

/// Names the protocol inside the QUIC connection; both ends must offer it.
const ALPN: &[u8] = b"pairline-internet-prototype-1";

/// How long someone who connects may take to open their stream.
const ACCEPT_TIMEOUT: Duration = Duration::from_secs(10);

/// Connections being set up or waiting for [`Node::accept`] at once.
const MAX_WAITING: usize = 8;

const DNS_TIMEOUT: Duration = Duration::from_secs(5);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(3);

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("not an internet address")]
    BadAddress,
    #[error("could not start internet connections: {0}")]
    Bind(String),
    #[error("could not reach the other phone over the internet: {0}")]
    Connect(String),
    #[error("timed out reaching the other phone over the internet")]
    Timeout,
    #[error("connection lost: {0}")]
    Lost(String),
    #[error("internet connections are off")]
    Closed,
}

pub type Result<T> = std::result::Result<T, Error>;

/// How a stream's packets travel at the moment.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Route {
    /// Straight to the other phone, at this address.
    Direct(SocketAddr),
    /// Through this relay server.
    Relayed(String),
    /// Between routes, or closed.
    Unknown,
}

/// This phone's presence on the internet: its connection to a relay server,
/// and the UDP sockets for direct connections.
pub struct Node {
    // Declared first so that it is dropped before the runtime.
    endpoint: Endpoint,
    incoming: Mutex<mpsc::Receiver<Stream>>,
    relays: Vec<RelayUrl>,
    name_servers: Arc<RwLock<Vec<IpAddr>>>,
    runtime: Background,
}

impl Node {
    /// Start, using n0's public relays. `secret_key` decides the
    /// [address](Self::address). `name_servers` are the network's DNS servers,
    /// because Android doesn't tell native code; the system's are used on
    /// other platforms if there are none.
    ///
    /// Nothing is published: whoever connects must know the address.
    pub fn start(secret_key: &[u8; 32], name_servers: Vec<IpAddr>) -> Result<Self> {
        Self::start_with(
            Endpoint::builder(presets::Minimal),
            RelayMode::Default,
            secret_key,
            name_servers,
        )
    }

    fn start_with(
        builder: Builder,
        relay_mode: RelayMode,
        secret_key: &[u8; 32],
        name_servers: Vec<IpAddr>,
    ) -> Result<Self> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("pairline-net")
            .enable_all()
            .build()
            .map_err(|e| Error::Bind(e.to_string()))?;
        let runtime = Background(Some(runtime));
        let relays = relay_mode.relay_map().urls::<Vec<_>>();
        let name_servers = Arc::new(RwLock::new(name_servers));
        let builder = builder
            .secret_key(SecretKey::from_bytes(secret_key))
            .alpns(vec![ALPN.to_vec()])
            .relay_mode(relay_mode)
            .dns_resolver(DnsResolver::custom(PhoneDns::new(name_servers.clone())));
        let endpoint = runtime
            .handle()
            .block_on(builder.bind())
            .map_err(|e| Error::Bind(format!("{e:#}")))?;
        let (ready, incoming) = mpsc::channel(MAX_WAITING);
        runtime
            .handle()
            .spawn(accept_all(endpoint.clone(), ready, runtime.handle().clone()));
        Ok(Self {
            endpoint,
            incoming: Mutex::new(incoming),
            relays,
            name_servers,
            runtime,
        })
    }

    /// What another phone needs to reach this one: 64 hex digits.
    pub fn address(&self) -> String {
        self.endpoint.id().to_string()
    }

    /// The relay server through which this phone can be reached now, if any.
    pub fn relay(&self) -> Option<String> {
        self.endpoint
            .home_relay_status()
            .get()
            .iter()
            .find(|relay| relay.is_connected())
            .map(|relay| relay.url().to_string())
    }

    /// Connect to the phone at `address`. Its relay isn't known, so this asks
    /// for it at each of them.
    pub fn connect(&self, address: &str, limit: Duration) -> Result<Stream> {
        let id = parse_address(address)?;
        let relays = self.relays.iter().cloned().map(TransportAddr::Relay);
        let to = EndpointAddr::from_parts(id, relays);
        let connecting = async {
            let connection = self
                .endpoint
                .connect(to, ALPN)
                .await
                .map_err(|e| Error::Connect(format!("{e:#}")))?;
            // The other side sees the stream once something is written to it.
            let (send, recv) = connection.open_bi().await.map_err(lost)?;
            Ok(Stream::new(connection, send, recv, self.runtime.handle().clone()))
        };
        self.runtime
            .handle()
            .block_on(async { timeout(limit, connecting).await })
            .map_err(|_| Error::Timeout)?
    }

    /// The next connection someone opened to this phone, whoever they are.
    /// Fails once [`Self::shut_down`] is called.
    pub fn accept(&self) -> Result<Stream> {
        self.runtime
            .handle()
            .block_on(async { self.incoming.lock().await.recv().await })
            .ok_or(Error::Closed)
    }

    /// Call when the phone changes network. Connections move to the new one.
    pub fn network_changed(&self, name_servers: Vec<IpAddr>) {
        *self.name_servers.write().expect("never poisoned") = name_servers;
        self.runtime.handle().block_on(async {
            if let Ok(dns) = self.endpoint.dns_resolver() {
                dns.reset();
            }
            self.endpoint.network_change().await;
        });
    }

    /// End every connection and leave the relay. Calls still waiting fail.
    pub fn shut_down(&self) {
        self.runtime
            .handle()
            .block_on(async { timeout(CLOSE_TIMEOUT, self.endpoint.close()).await })
            .ok();
    }
}

/// Whether `text` could be another phone's [`Node::address`].
pub fn is_address(text: &str) -> bool {
    parse_address(text).is_ok()
}

fn parse_address(text: &str) -> Result<EndpointId> {
    // iroh also reads base32; keep to the form that is shown.
    if text.len() != 64 {
        return Err(Error::BadAddress);
    }
    text.parse().map_err(|_| Error::BadAddress)
}

fn lost(e: impl fmt::Display) -> Error {
    Error::Lost(format!("{e:#}"))
}

/// Set up connections side by side, so that a slow one holds up nobody, but
/// only so many at once.
async fn accept_all(endpoint: Endpoint, ready: mpsc::Sender<Stream>, handle: Handle) {
    let slots = Arc::new(Semaphore::new(MAX_WAITING));
    while let Some(incoming) = endpoint.accept().await {
        let Ok(slot) = slots.clone().try_acquire_owned() else {
            incoming.refuse();
            continue;
        };
        let (ready, handle) = (ready.clone(), handle.clone());
        tokio::spawn(async move {
            if let Ok(Ok(stream)) = timeout(ACCEPT_TIMEOUT, accept_one(incoming, handle)).await {
                ready.send(stream).await.ok();
            }
            drop(slot);
        });
    }
}

async fn accept_one(incoming: Incoming, handle: Handle) -> Result<Stream> {
    let connection = incoming.accept().map_err(lost)?.await.map_err(lost)?;
    let (send, recv) = connection.accept_bi().await.map_err(lost)?;
    Ok(Stream::new(connection, send, recv, handle))
}

/// A reliable, ordered stream of bytes each way, like a TCP connection.
/// One thread may read while another writes.
pub struct Stream {
    connection: Connection,
    send: Mutex<SendStream>,
    recv: Mutex<RecvStream>,
    handle: Handle,
}

impl Stream {
    fn new(connection: Connection, send: SendStream, recv: RecvStream, handle: Handle) -> Self {
        Self {
            connection,
            send: Mutex::new(send),
            recv: Mutex::new(recv),
            handle,
        }
    }

    /// Wait for bytes, and return at most `max` of them; `None` once the other
    /// side has [finished](Self::finish).
    pub fn read(&self, max: usize) -> Result<Option<Vec<u8>>> {
        self.handle.block_on(async {
            let chunk = self.recv.lock().await.read_chunk(max).await.map_err(lost)?;
            Ok(chunk.map(|bytes| bytes.to_vec()))
        })
    }

    /// Write all of `bytes`, waiting while the other side is behind.
    pub fn write(&self, bytes: &[u8]) -> Result<()> {
        self.handle
            .block_on(async { self.send.lock().await.write_all(bytes).await.map_err(lost) })
    }

    /// Stop writing. The other side reads everything written, then the end.
    pub fn finish(&self) -> Result<()> {
        self.handle
            .block_on(async { self.send.lock().await.finish().map_err(lost) })
    }

    /// Close at once, both ways. Unlike with TCP, bytes the other side hasn't
    /// received yet are lost. Calls still waiting fail.
    pub fn close(&self) {
        self.connection.close(VarInt::from_u32(0), b"");
    }

    pub fn route(&self) -> Route {
        let paths = self.connection.paths();
        let Some(path) = paths.iter().find(|path| path.is_selected()) else {
            return Route::Unknown;
        };
        match path.remote_addr() {
            TransportAddr::Ip(addr) => Route::Direct(*addr),
            TransportAddr::Relay(url) => Route::Relayed(url.to_string()),
            _ => Route::Unknown,
        }
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        self.close();
    }
}

/// A runtime that stops without waiting, so it can be dropped anywhere.
struct Background(Option<Runtime>);

impl Background {
    fn handle(&self) -> &Handle {
        self.0.as_ref().expect("present until dropped").handle()
    }
}

impl Drop for Background {
    fn drop(&mut self) {
        if let Some(runtime) = self.0.take() {
            runtime.shutdown_background();
        }
    }
}

/// Looks names up at the DNS servers the app passes in. iroh would otherwise
/// ask Android for them through JNI, and panic without an application context.
#[derive(Debug)]
struct PhoneDns {
    name_servers: Arc<RwLock<Vec<IpAddr>>>,
    inner: DnsResolver,
}

impl PhoneDns {
    fn new(name_servers: Arc<RwLock<Vec<IpAddr>>>) -> Self {
        let servers = name_servers.read().expect("never poisoned").clone();
        let mut builder = DnsResolver::builder();
        if servers.is_empty() && !cfg!(target_os = "android") {
            builder = builder.with_system_defaults();
        }
        let inner = builder
            .add_nameserver_configs(servers.into_iter().map(NameserverConfig::udp))
            .build();
        Self { name_servers, inner }
    }
}

type Lookup<T> = std::pin::Pin<Box<dyn Future<Output = std::result::Result<BoxIter<T>, DnsError>> + Send>>;

impl Resolver for PhoneDns {
    fn lookup_ipv4(&self, host: String) -> Lookup<Ipv4Addr> {
        let dns = self.inner.clone();
        Box::pin(async move {
            let found = dns.lookup_ipv4(host, DNS_TIMEOUT).await?;
            let found: Vec<_> = found
                .filter_map(|ip| match ip {
                    IpAddr::V4(ip) => Some(ip),
                    IpAddr::V6(_) => None,
                })
                .collect();
            Ok(Box::new(found.into_iter()) as BoxIter<_>)
        })
    }

    fn lookup_ipv6(&self, host: String) -> Lookup<Ipv6Addr> {
        let dns = self.inner.clone();
        Box::pin(async move {
            let found = dns.lookup_ipv6(host, DNS_TIMEOUT).await?;
            let found: Vec<_> = found
                .filter_map(|ip| match ip {
                    IpAddr::V6(ip) => Some(ip),
                    IpAddr::V4(_) => None,
                })
                .collect();
            Ok(Box::new(found.into_iter()) as BoxIter<_>)
        })
    }

    fn lookup_txt(&self, host: String) -> Lookup<TxtRecordData> {
        let dns = self.inner.clone();
        Box::pin(async move {
            let found: Vec<_> = dns.lookup_txt(host, DNS_TIMEOUT).await?.collect();
            Ok(Box::new(found.into_iter()) as BoxIter<_>)
        })
    }

    fn clear_cache(&self) {
        self.inner.clear_cache();
    }

    fn reset(&self) -> Box<dyn Resolver> {
        Box::new(Self::new(self.name_servers.clone()))
    }
}

#[cfg(test)]
mod tests;
