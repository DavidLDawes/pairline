// SPDX-License-Identifier: MPL-2.0
use std::thread;

use iroh::test_utils::run_relay_server;
use iroh::tls::CaTlsConfig;

use super::*;

const LIMIT: Duration = Duration::from_secs(20);

/// A relay server on this computer, and nodes that use it.
struct Net {
    relays: iroh::RelayMap,
    _server: Box<dyn std::any::Any>,
    _runtime: Runtime,
}

impl Net {
    fn new() -> Self {
        let runtime = Runtime::new().unwrap();
        let (relays, _, server) = runtime.block_on(run_relay_server()).unwrap();
        Self {
            relays,
            _server: Box::new(server),
            _runtime: runtime,
        }
    }

    fn node(&self, key: u8, direct: bool) -> Node {
        let mut builder = Endpoint::builder(presets::Minimal).ca_tls_config(CaTlsConfig::insecure_skip_verify());
        if !direct {
            builder = builder.clear_ip_transports();
        }
        let node = Node::start_with(builder, RelayMode::Custom(self.relays.clone()), &[key; 32], vec![]).unwrap();
        wait_for(|| node.relay());
        node
    }
}

fn wait_for<T>(mut get: impl FnMut() -> Option<T>) -> T {
    for _ in 0..200 {
        if let Some(value) = get() {
            return value;
        }
        thread::sleep(Duration::from_millis(100));
    }
    panic!("took too long");
}

fn read_exactly(stream: &Stream, len: usize) -> Vec<u8> {
    let mut all = Vec::new();
    while all.len() < len {
        all.extend(stream.read(len - all.len()).unwrap().expect("ended early"));
    }
    all
}

/// Connect `a` to `b`; the first bytes are what makes the stream appear there.
fn join(a: &Node, b: &Node) -> (Stream, Stream) {
    let out = a.connect(&b.address(), LIMIT).unwrap();
    out.write(b"hello").unwrap();
    let back = b.accept().unwrap();
    assert_eq!(read_exactly(&back, 5), b"hello");
    (out, back)
}

#[test]
fn relayed_when_nothing_else_works() {
    let net = Net::new();
    let (a, b) = (net.node(1, false), net.node(2, false));
    let (out, back) = join(&a, &b);
    assert!(matches!(out.route(), Route::Relayed(_)), "{:?}", out.route());

    let big: Vec<u8> = (0..1_000_000u32).map(|i| i as u8).collect();
    thread::scope(|s| {
        s.spawn(|| {
            back.write(&big).unwrap();
            back.finish().unwrap();
        });
        assert_eq!(read_exactly(&out, big.len()), big);
        assert_eq!(out.read(10).unwrap(), None);
    });
}

#[test]
fn becomes_direct_when_it_can() {
    let net = Net::new();
    let (a, b) = (net.node(3, true), net.node(4, true));
    let (out, back) = join(&a, &b);
    wait_for(|| matches!(out.route(), Route::Direct(_)).then_some(()));
    back.write(b"still the same stream").unwrap();
    assert_eq!(read_exactly(&out, 21), b"still the same stream");
}

#[test]
fn closing_ends_calls_that_wait() {
    let net = Net::new();
    let (a, b) = (net.node(5, true), net.node(6, true));
    let (out, back) = join(&a, &b);
    thread::scope(|s| {
        let here = s.spawn(|| out.read(10));
        let there = s.spawn(|| back.read(10));
        thread::sleep(Duration::from_millis(200));
        out.close();
        assert!(here.join().unwrap().is_err());
        assert!(there.join().unwrap().is_err());

        let accepting = s.spawn(|| b.accept());
        thread::sleep(Duration::from_millis(200));
        b.shut_down();
        assert!(accepting.join().unwrap().is_err());
    });
}

#[test]
fn absent_phone_times_out() {
    let net = Net::new();
    let a = net.node(7, false);
    let nobody = SecretKey::from_bytes(&[8; 32]).public().to_string();
    assert!(a.connect(&nobody, Duration::from_secs(2)).is_err());
}

#[test]
fn addresses() {
    let good = SecretKey::from_bytes(&[9; 32]).public().to_string();
    assert!(is_address(&good));
    assert!(!is_address(&good[1..]));
    assert!(!is_address("192.168.1.5:47470"));
    assert!(!is_address(&"é".repeat(32)));
}

/// Needs the internet: `cargo test -p p2p-net -- --ignored --nocapture`.
#[test]
#[ignore = "uses n0's public relays"]
fn public_relays() {
    let keys: [[u8; 32]; 2] = std::array::from_fn(|_| SecretKey::generate().to_bytes());
    let started = std::time::Instant::now();
    let a = Node::start(&keys[0], vec![]).unwrap();
    let b = Node::start(&keys[1], vec![]).unwrap();
    println!("a at {}, b at {}", wait_for(|| a.relay()), wait_for(|| b.relay()));
    println!("online after {:?}", started.elapsed());
    let started = std::time::Instant::now();
    let (out, _back) = join(&a, &b);
    println!("connected after {:?}, {:?}", started.elapsed(), out.route());
    thread::sleep(Duration::from_secs(3));
    println!("then {:?}", out.route());
}
