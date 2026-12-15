//! Receive coalescing against a real kernel: a vnet-header tun, a local TCP listener, a
//! fake peer written by hand, and merged packets in every shape the coalescer can emit.
//!
//! Needs root and a network namespace of its own, so it is ignored by default:
//!
//! ```text
//! unshare -n cargo test --offline -p opairdrop-awdl --test gro_host -- --ignored
//! ```
//!
//! It runs on the build host's kernel, not the phone's; the phone's first run is the real
//! proof. What it pins down: the kernel takes `GSO_TCPV6` packets without `NEEDS_CSUM`
//! and verifies their checksum itself (a merged packet spoiled after joining is dropped
//! and counted); a damaged segment costs only itself; merged runs are delivered in order,
//! out of order, overlapping and duplicated; and the TX side gets MTU-sized, fully
//! checksummed packets behind an all-zero header.
#![cfg(any(target_os = "linux", target_os = "android"))]

use std::io::Read;
use std::net::{Ipv6Addr, SocketAddrV6, TcpListener};
use std::process::Command;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use opairdrop_awdl::gro::{self, Gro, Out};
use opairdrop_awdl::linux::{poll_readable, TunDevice};
use opairdrop_awdl::Tunnel;

const NAME: &str = "grotest0";
const PORT: u16 = 8770;
const MSS: usize = 1386;
const ISN: u32 = 1_000;

fn local() -> Ipv6Addr {
    "fe80::1".parse().unwrap()
}

fn peer() -> Ipv6Addr {
    "fe80::2".parse().unwrap()
}

fn checksum(p: &mut [u8]) {
    p[56] = 0;
    p[57] = 0;
    let mut sum: u64 = 0;
    let mut add = |d: &[u8]| {
        for w in d.chunks(2) {
            sum += u64::from(u16::from_be_bytes([w[0], *w.get(1).unwrap_or(&0)]));
        }
    };
    add(&p[8..40]);
    add(&((p.len() - 40) as u32).to_be_bytes());
    add(&[0, 0, 0, 6]);
    add(&p[40..]);
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let c = !(sum as u16);
    p[56..58].copy_from_slice(&c.to_be_bytes());
}

/// A segment from the fake peer to the listener.
fn segment(seq: u32, ack: u32, flags: u8, opts: &[u8], payload: &[u8]) -> Vec<u8> {
    let doff = 20 + opts.len();
    let mut p = vec![0u8; 40 + doff];
    p[0] = 0x60;
    p[4..6].copy_from_slice(&((doff + payload.len()) as u16).to_be_bytes());
    p[6] = 6;
    p[7] = 64;
    p[8..24].copy_from_slice(&peer().octets());
    p[24..40].copy_from_slice(&local().octets());
    p[40..42].copy_from_slice(&50_000u16.to_be_bytes());
    p[42..44].copy_from_slice(&PORT.to_be_bytes());
    p[44..48].copy_from_slice(&seq.to_be_bytes());
    p[48..52].copy_from_slice(&ack.to_be_bytes());
    p[52] = ((doff / 4) as u8) << 4;
    p[53] = flags;
    p[54..56].copy_from_slice(&0xffffu16.to_be_bytes());
    p[60..].copy_from_slice(opts);
    p.extend_from_slice(payload);
    checksum(&mut p);
    p
}

fn timestamps(tsval: u32, tsecr: u32) -> [u8; 12] {
    let mut o = [1, 1, 8, 10, 0, 0, 0, 0, 0, 0, 0, 0];
    o[4..8].copy_from_slice(&tsval.to_be_bytes());
    o[8..12].copy_from_slice(&tsecr.to_be_bytes());
    o
}

/// The TSval of a TCP/IPv6 packet, if it carries one.
fn tsval_of(p: &[u8]) -> Option<u32> {
    let end = 40 + usize::from(p[52] >> 4) * 4;
    let opts = p.get(60..end)?;
    let mut i = 0;
    while i < opts.len() {
        match opts[i] {
            0 => return None,
            1 => i += 1,
            8 if i + 6 <= opts.len() => {
                return Some(u32::from_be_bytes([
                    opts[i + 2],
                    opts[i + 3],
                    opts[i + 4],
                    opts[i + 5],
                ]))
            }
            _ => i += usize::from(*opts.get(i + 1)?).max(2),
        }
    }
    None
}

/// The stream byte at offset `i`.
fn byte(i: usize) -> u8 {
    (i.wrapping_mul(2_654_435_761) >> 13) as u8
}

struct Peer {
    tun: TunDevice,
    ack: u32,
    tsecr: u32,
    /// The highest ACK number the kernel has sent.
    acked: u32,
}

impl Peer {
    fn read(&mut self, wait_ms: i32) -> Option<Vec<u8>> {
        let ready = poll_readable(&[self.tun.fd()], wait_ms).ok()?;
        if !ready[0] {
            return None;
        }
        let mut buf = vec![0u8; 65_536];
        let n = self.tun.recv(&mut buf).ok()??;
        buf.truncate(n);
        Some(buf)
    }

    /// Read everything the kernel sends for a while; remember its ACKs.
    fn settle(&mut self) -> Vec<Vec<u8>> {
        let mut got = Vec::new();
        while let Some(p) = self.read(150) {
            if p.len() >= 60 && p[6] == 6 {
                let ack = u32::from_be_bytes([p[48], p[49], p[50], p[51]]);
                if (ack.wrapping_sub(self.acked) as i32) > 0 {
                    self.acked = ack;
                }
                // Echo the kernel's newest timestamp, or it measures an RTT of seconds
                // and paces its replies to a crawl.
                if let Some(ts) = tsval_of(&p) {
                    self.tsecr = ts;
                }
            }
            got.push(p);
        }
        got
    }

    /// Segments `[from, to)` of the stream (in MSS units), coalesced up to `cap`, with
    /// segment `spoil` (if any) corrupted after its checksum.
    fn send_run(&mut self, from: usize, to: usize, cap: u16, spoil: Option<usize>) -> (u64, u64) {
        let opts = timestamps(500, self.tsecr);
        let mut gro = Gro::new(cap);
        let (mut plain, mut merged) = (0u64, 0u64);
        for k in from..to {
            let payload: Vec<u8> = (k * MSS..(k + 1) * MSS).map(byte).collect();
            let mut p = segment(ISN + 1 + (k * MSS) as u32, self.ack, 0x10, &opts, &payload);
            if spoil == Some(k) {
                p[100] ^= 0x01;
            }
            let tun = &mut self.tun;
            gro.push(&p, &mut |o| match o {
                Out::Plain(p) => {
                    tun.send(p).expect("plain write");
                    plain += 1;
                }
                Out::Gso(m) => {
                    tun.send_gso(m.frame())
                        .expect("the kernel takes a merged packet");
                    merged += 1;
                }
            });
        }
        let tun = &mut self.tun;
        gro.flush(&mut |o| match o {
            Out::Plain(p) => {
                tun.send(p).expect("plain write");
                plain += 1;
            }
            Out::Gso(m) => {
                tun.send_gso(m.frame())
                    .expect("the kernel takes a merged packet");
                merged += 1;
            }
        });
        (plain, merged)
    }

    fn acked_segments(&self) -> usize {
        (self.acked.wrapping_sub(ISN + 1) as usize) / MSS
    }

    /// Segments `[from, to)` merged from clean segments, then one payload bit flipped in
    /// the merged packet: what a slip in the joining code would hand the kernel.
    fn send_spoiled_merged(&mut self, from: usize, to: usize) {
        let opts = timestamps(500, self.tsecr);
        let mut gro = Gro::new(16);
        let mut frames = Vec::new();
        let mut sink = |o: Out<'_>| {
            if let Out::Gso(m) = o {
                frames.push(m.frame().to_vec());
            }
        };
        for k in from..to {
            let payload: Vec<u8> = (k * MSS..(k + 1) * MSS).map(byte).collect();
            let p = segment(ISN + 1 + (k * MSS) as u32, self.ack, 0x10, &opts, &payload);
            gro.push(&p, &mut sink);
        }
        gro.flush(&mut sink);
        assert_eq!(frames.len(), 1);
        let mut frame = frames.remove(0);
        let at = frame.len() - 700;
        frame[at] ^= 0x20;
        self.tun
            .send_gso(&frame)
            .expect("the kernel takes the write");
    }
}

/// `InCsumErrors` from this namespace's `/proc/net/snmp`.
fn csum_errors() -> u64 {
    let text = std::fs::read_to_string("/proc/net/snmp").expect("snmp");
    let mut rows = text.lines().filter(|l| l.starts_with("Tcp:"));
    let (names, values) = (rows.next().unwrap(), rows.next().unwrap());
    names
        .split_whitespace()
        .zip(values.split_whitespace())
        .find(|(n, _)| *n == "InCsumErrors")
        .and_then(|(_, v)| v.parse().ok())
        .expect("InCsumErrors")
}

fn ip(args: &[&str]) {
    let ok = Command::new("ip")
        .args(args)
        .status()
        .expect("ip")
        .success();
    assert!(ok, "ip {}", args.join(" "));
}

#[test]
#[ignore = "needs root in its own network namespace: unshare -n cargo test -- --ignored"]
fn merged_runs_reach_a_local_socket_through_a_vnet_tun() {
    let tun = TunDevice::open_vnet(NAME).expect("IFF_VNET_HDR tun (root, unshare -n)");
    assert!(tun.vnet() && tun.gso());
    ip(&["link", "set", NAME, "up", "mtu", "1458"]);
    ip(&["-6", "addr", "add", "fe80::1/64", "dev", NAME, "nodad"]);
    let name = std::ffi::CString::new(NAME).unwrap();
    // SAFETY: a live NUL-terminated string.
    let ifindex = unsafe { libc::if_nametoindex(name.as_ptr()) };
    let listener = TcpListener::bind(SocketAddrV6::new(local(), PORT, 0, ifindex)).expect("listen");
    let received = Arc::new(Mutex::new(Vec::new()));
    let sink = Arc::clone(&received);
    let (go, wait) = std::sync::mpsc::channel::<()>();
    let server = std::thread::spawn(move || {
        let (mut conn, _) = listener.accept().expect("accept");
        let mut buf = vec![0u8; 1 << 20];
        let mut reply = conn.try_clone().expect("clone");
        let reply_thread = std::thread::spawn(move || {
            wait.recv().expect("go");
            use std::io::Write;
            reply.write_all(&[0x5a; 30_000]).expect("reply");
        });
        loop {
            match conn.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => sink.lock().unwrap().extend_from_slice(&buf[..n]),
            }
            if sink.lock().unwrap().len() >= 120 * MSS {
                break;
            }
        }
        reply_thread.join().unwrap();
        conn
    });

    let mut peer = Peer {
        tun,
        ack: 0,
        tsecr: 0,
        acked: ISN + 1,
    };
    // Handshake: MSS 1398, window scale 7, timestamps.
    let mut syn_opts = vec![2, 4, 0x05, 0x76, 1, 3, 3, 7];
    syn_opts.extend_from_slice(&timestamps(400, 0));
    peer.tun
        .send(&segment(ISN, 0, 0x02, &syn_opts, &[]))
        .expect("syn");
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        let p = peer.read(200).expect("SYN-ACK");
        if p.len() >= 60 && p[6] == 6 && p[53] == 0x12 {
            peer.ack = u32::from_be_bytes([p[44], p[45], p[46], p[47]]).wrapping_add(1);
            peer.tsecr = tsval_of(&p).expect("timestamps");
            break;
        }
        assert!(Instant::now() < deadline, "no SYN-ACK");
    }
    peer.tun
        .send(&segment(
            ISN + 1,
            peer.ack,
            0x10,
            &timestamps(401, peer.tsecr),
            &[],
        ))
        .expect("ack");
    peer.settle();

    // In order: 20 segments at cap 16 -> 16 + 4.
    assert_eq!(peer.send_run(0, 20, 16, None), (0, 2));
    peer.settle();
    assert_eq!(peer.acked_segments(), 20);

    // Out of order: 30..34 lands before 20..30 fills the hole.
    peer.send_run(30, 34, 16, None);
    peer.settle();
    assert_eq!(peer.acked_segments(), 20, "a hole holds the ACK");
    peer.send_run(20, 30, 16, None);
    peer.settle();
    assert_eq!(peer.acked_segments(), 34);

    // Overlapping what is already in (32..40), then a pure duplicate (34..38).
    peer.send_run(32, 40, 16, None);
    peer.settle();
    assert_eq!(peer.acked_segments(), 40);
    peer.send_run(34, 38, 16, None);
    peer.settle();
    assert_eq!(peer.acked_segments(), 40);

    // A corrupt segment goes alone: 40..43 merge and land, 43 is dropped by the kernel
    // (one checksum error), 44..48 merge and wait behind the hole.
    let errors = csum_errors();
    assert_eq!(peer.send_run(40, 48, 16, Some(43)), (1, 2));
    peer.settle();
    assert_eq!(peer.acked_segments(), 43, "only the bad segment was lost");
    assert_eq!(csum_errors(), errors + 1);
    peer.send_run(43, 44, 16, None);
    peer.settle();
    assert_eq!(peer.acked_segments(), 48);

    // A merged packet spoiled after joining: the kernel's own check refuses it whole.
    let errors = csum_errors();
    peer.send_spoiled_merged(48, 52);
    peer.settle();
    assert_eq!(
        peer.acked_segments(),
        48,
        "the kernel verified the merged packet"
    );
    assert_eq!(csum_errors(), errors + 1);

    // The largest run the coalescer builds at MSS 1386: 47 segments, 65 214 bytes.
    assert_eq!(peer.send_run(48, 95, 64, None), (0, 1));
    peer.settle();
    assert_eq!(peer.acked_segments(), 95);

    // The rest plain-written through the same tun (coalescing off).
    assert_eq!(peer.send_run(95, 120, 0, None), (25, 0));
    peer.settle();
    assert_eq!(peer.acked_segments(), 120);

    // TX side: what the kernel sends back is MTU-sized and fully checksummed.
    go.send(()).expect("reply");
    let deadline = Instant::now() + Duration::from_secs(4);
    let mut sent_back = 0usize;
    while sent_back < 30_000 && Instant::now() < deadline {
        for p in peer.settle() {
            if p.len() < 60 || p[6] != 6 {
                continue;
            }
            assert!(p.len() <= 1458, "MTU-sized: {}", p.len());
            assert!(gro::tcp6_checksum_ok(&p), "complete checksum");
            let doff = usize::from(p[52] >> 4) * 4;
            let data = p.len() - 40 - doff;
            if data > 0 {
                sent_back += data;
                let seq = u32::from_be_bytes([p[44], p[45], p[46], p[47]]);
                let end = seq.wrapping_add(data as u32);
                // Acknowledge so the server can keep sending.
                let ack = segment(
                    ISN + 1 + (120 * MSS) as u32,
                    end,
                    0x10,
                    &timestamps(600, peer.tsecr),
                    &[],
                );
                peer.tun.send(&ack).expect("ack");
            }
        }
    }
    assert!(
        sent_back >= 30_000,
        "the server's reply came back: {sent_back}"
    );

    let _conn = server.join().expect("server");
    let got = received.lock().unwrap().clone();
    let want: Vec<u8> = (0..120 * MSS).map(byte).collect();
    assert_eq!(got.len(), want.len());
    assert!(got == want, "the stream arrived intact and in order");
}
