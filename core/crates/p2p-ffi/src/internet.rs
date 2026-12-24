// SPDX-License-Identifier: MPL-2.0
//
//! PROTOTYPE: connections over the internet (see the `p2p-net` crate). All
//! calls block; Kotlin makes them on I/O threads.

use std::sync::Arc;
use std::time::Duration;

use p2p_core::keys;
use p2p_net::{Node, Route, Stream};

use crate::{CoreError, Identity};

/// Keeps the internet key apart from everything else derived from the identity.
const KEY_LABEL: &[u8] = b"pairline-internet prototype 1";

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum InternetError {
    #[error("{detail}")]
    Failed { detail: String },
}

impl From<p2p_net::Error> for InternetError {
    fn from(e: p2p_net::Error) -> Self {
        Self::Failed { detail: e.to_string() }
    }
}

impl From<CoreError> for InternetError {
    fn from(e: CoreError) -> Self {
        Self::Failed { detail: e.to_string() }
    }
}

type R<T> = Result<T, InternetError>;

/// Whether `text` has the form of another phone's internet address.
#[uniffi::export]
fn is_internet_address(text: String) -> bool {
    p2p_net::is_address(&text)
}

/// This phone's presence on the internet, through n0's public relays.
#[derive(uniffi::Object)]
pub struct InternetNode(Node);

#[uniffi::export]
impl InternetNode {
    /// Start. The address stays the same for the same identity, but can't be
    /// linked to its public key. `name_servers` are the IP addresses of the
    /// network's DNS servers.
    #[uniffi::constructor]
    fn start(identity: Identity, name_servers: Vec<String>) -> R<Arc<Self>> {
        // Load it even though only the private key is used: that wipes the copy.
        let private = zeroize::Zeroizing::new(identity.private_key.clone());
        identity.into_keypair()?;
        let key = keys::derive(&private, KEY_LABEL);
        Ok(Arc::new(Self(Node::start(&key, parse_ips(&name_servers))?)))
    }

    /// What another phone needs to reach this one.
    fn address(&self) -> String {
        self.0.address()
    }

    /// The relay server through which this phone can be reached now, if any.
    fn relay(&self) -> Option<String> {
        self.0.relay()
    }

    /// Connect to the phone at `address`.
    fn connect(&self, address: String, timeout_ms: u32) -> R<Arc<InternetStream>> {
        let stream = self.0.connect(&address, Duration::from_millis(timeout_ms.into()))?;
        Ok(Arc::new(InternetStream(stream)))
    }

    /// Wait for the next connection to this phone, from anyone. Fails once
    /// [`Self::shut_down`] is called.
    fn accept(&self) -> R<Arc<InternetStream>> {
        Ok(Arc::new(InternetStream(self.0.accept()?)))
    }

    /// Call when the phone changes network.
    fn network_changed(&self, name_servers: Vec<String>) {
        self.0.network_changed(parse_ips(&name_servers));
    }

    /// End every connection and leave the relay.
    fn shut_down(&self) {
        self.0.shut_down();
    }
}

/// Bytes each way, like a TCP connection.
#[derive(uniffi::Object)]
pub struct InternetStream(Stream);

#[uniffi::export]
impl InternetStream {
    /// Wait for bytes; at most `max`, or null at the end.
    fn read(&self, max: u32) -> R<Option<Vec<u8>>> {
        Ok(self.0.read(max as usize)?)
    }

    fn write(&self, bytes: Vec<u8>) -> R<()> {
        Ok(self.0.write(&bytes)?)
    }

    /// Stop writing; the other side reads what was written, then the end.
    fn finish(&self) -> R<()> {
        Ok(self.0.finish()?)
    }

    /// Close at once; calls still waiting fail. (`close` is the bindings' own.)
    fn shut_down(&self) {
        self.0.close();
    }

    /// How packets travel now, for the log.
    fn route(&self) -> String {
        match self.0.route() {
            Route::Direct(addr) => format!("direct to {addr}"),
            Route::Relayed(relay) => format!("relayed by {relay}"),
            Route::Unknown => "no route".into(),
        }
    }
}

/// The ones that can be used: an IPv6 address with a zone can't.
fn parse_ips(texts: &[String]) -> Vec<std::net::IpAddr> {
    texts.iter().filter_map(|text| text.parse().ok()).collect()
}
