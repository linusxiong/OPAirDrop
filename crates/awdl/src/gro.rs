//! Receive coalescing: consecutive TCP segments of one flow leave as one GSO packet.
//!
//! # Why
//!
//! A MacBook sending to this node at 75-80 MB/s delivers ~55 000 TCP segments a second,
//! four to an A-MSDU. Each was one `write()` on the tunnel, and each `write()` is one skb
//! the kernel takes through allocation, RPS, `ip6_rcv` and `tcp_v6_rcv`, with a reader
//! wakeup and an ACK decision at the end. On a host kernel that fixed cost was 2.7 µs per
//! segment written alone and 0.26 µs per segment written sixteen at a time (same bytes,
//! same tun path). This module does what the kernel's own GRO would do if the tunnel had
//! one: it joins in-order segments of a flow, read in one drain of the radio, into one
//! packet that carries a `virtio_net_hdr` saying "these are `segs` segments of `gso_size`
//! bytes" (`GSO_TCPV6`). The kernel takes the tunnel's header only when it was opened with
//! `IFF_VNET_HDR` (see [`crate::linux::TunDevice::open_vnet`]).
//!
//! # The rules
//!
//! They are `tcp_gro_receive` and `ipv6_gro_flush` from the kernel, slightly stricter.
//! A segment joins the open run of its flow only when it is the next byte of it and every
//! header field the receiver acts on is the same: IPv6 version/traffic class/flow label and
//! hop limit; TCP ACK number, data offset with the reserved bits, flags except PSH, window,
//! urgent pointer and the whole option block (so a new timestamp starts a new run). Its
//! payload may not exceed the run's first segment, and a shorter one, or one with PSH, ends
//! the run. SYN, FIN, RST, URG and CWR segments, pure ACKs, extension headers and anything
//! truncated or padded are never joined; a TCP packet of a flow with an open run first
//! flushes that run, so a flow's bytes reach the kernel in the order they arrived. Because
//! the joined headers are equal except for what is recomputed, the original segments can be
//! rebuilt byte for byte ([`Merged::segments`]).
//!
//! # Who checks the checksum
//!
//! The kernel, as before. The merged packet carries a complete TCP checksum and a header
//! without `NEEDS_CSUM`, so the stack verifies it in software exactly as it verified each
//! segment (`CHECKSUM_NONE`). The merged checksum is not computed from the payload: it is
//! derived from each segment's *own* checksum field and header, which leaves every
//! segment's verdict in it. One corrupt segment makes the whole run fail the kernel's check
//! and be dropped (and counted in `TcpInCsumErrors`); it can never make a corrupt run pass.
//!
//! The alternative — verify each segment here and hand the kernel `NEEDS_CSUM`, which it
//! treats as already verified — was rejected for this reason: any slip in that verifier or
//! in the joining code would be accepted silently, and the first sign would be TLS
//! aborting a transfer. With the kernel as the verifier a slip fails closed and loudly.
//! The price is that a bad segment costs its whole run (at most `max_segs`), on a link
//! whose 802.11 FCS already rejects corrupt frames.

/// Bytes of `struct virtio_net_hdr` in front of every packet on an `IFF_VNET_HDR` tun.
pub const VNET_HDR_LEN: usize = 10;

/// The header of a packet that is just a packet: no GSO, no checksum offload.
pub const PLAIN_HEADER: [u8; VNET_HDR_LEN] = [0; VNET_HDR_LEN];

const VIRTIO_NET_HDR_F_NEEDS_CSUM: u8 = 1;
const VIRTIO_NET_HDR_GSO_TCPV6: u8 = 4;

/// Open runs at once, one per flow; a fifth flow flushes the oldest.
const MAX_RUNS: usize = 4;
/// The largest packet kernel GRO itself ever builds is below 64 KiB in total
/// (`net/core/gro.c`); the same bound here keeps every skb a size the stack has seen.
const MAX_IP_LEN: usize = 65_535;
/// The most segments a run may hold, whatever the caller asks for.
pub const MAX_SEGS: u16 = 64;

const TCP_FIN: u8 = 0x01;
const TCP_SYN: u8 = 0x02;
const TCP_RST: u8 = 0x04;
const TCP_PSH: u8 = 0x08;
const TCP_ACK: u8 = 0x10;
const TCP_URG: u8 = 0x20;
const TCP_CWR: u8 = 0x80;

/// What the GSO header says about a merged packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GsoMeta {
    /// Payload bytes per segment (the last may be shorter).
    pub gso_size: u16,
    /// IPv6 plus TCP header bytes.
    pub hdr_len: u16,
    /// Segments joined.
    pub segs: u16,
}

impl GsoMeta {
    /// The `virtio_net_hdr` for this packet, in the byte order the tun reads by default
    /// (native: `tun_is_little_endian` is true on a little-endian host without
    /// `TUNSETVNETLE`).
    pub fn header(&self) -> [u8; VNET_HDR_LEN] {
        let mut h = PLAIN_HEADER;
        h[1] = VIRTIO_NET_HDR_GSO_TCPV6;
        h[2..4].copy_from_slice(&self.hdr_len.to_ne_bytes());
        h[4..6].copy_from_slice(&self.gso_size.to_ne_bytes());
        h
    }
}

/// What [`Gro`] hands on, in the order it must reach the kernel.
pub enum Out<'a> {
    /// A packet exactly as it arrived.
    Plain(&'a [u8]),
    /// Two or more segments joined into one packet.
    Gso(&'a Merged),
}

/// One's-complement sum of big-endian 16-bit words, unfolded.
fn sum16(data: &[u8]) -> u64 {
    let mut acc = 0u64;
    let mut words = data.chunks_exact(2);
    for w in &mut words {
        acc += u64::from(u16::from_be_bytes([w[0], w[1]]));
    }
    if let [last] = words.remainder() {
        acc += u64::from(*last) << 8;
    }
    acc
}

fn fold(mut acc: u64) -> u16 {
    while acc >> 16 != 0 {
        acc = (acc & 0xffff) + (acc >> 16);
    }
    acc as u16
}

/// The TCP/IPv6 pseudo-header sum without the addresses, for a TCP length of `len`.
fn pseudo_tail(len: usize) -> u64 {
    let len = len as u64;
    (len >> 16) + (len & 0xffff) + 6
}

/// Whether the TCP checksum of an IPv6 packet whose next header is TCP verifies.
pub fn tcp6_checksum_ok(packet: &[u8]) -> bool {
    if packet.len() < 60 {
        return false;
    }
    fold(sum16(&packet[8..40]) + pseudo_tail(packet.len() - 40) + sum16(&packet[40..])) == 0xffff
}

/// Complete what the kernel left for the device to finish, on a packet read from an
/// `IFF_VNET_HDR` tun.
///
/// Without `TUNSETOFFLOAD` the kernel checksums and segments everything before the tun, so
/// the header is all zero or carries `DATA_VALID`, and the packet is returned untouched.
/// Should it ever carry `NEEDS_CSUM`, the checksum field holds only the pseudo-header sum,
/// and the link's own rewrites (the zero-window ACK's incremental update) assume a complete
/// one — so it is completed here, the way `skb_checksum_help` would have. Other flags and
/// GSO fields are ignored.
pub fn finish_read(header: &[u8; VNET_HDR_LEN], packet: &mut [u8]) {
    if header[0] & VIRTIO_NET_HDR_F_NEEDS_CSUM == 0 {
        return;
    }
    let start = usize::from(u16::from_ne_bytes([header[6], header[7]]));
    let offset = usize::from(u16::from_ne_bytes([header[8], header[9]]));
    let at = start + offset;
    if start > packet.len() || at + 2 > packet.len() {
        return;
    }
    let sum = !fold(sum16(&packet[start..]));
    packet[at..at + 2].copy_from_slice(&sum.to_be_bytes());
}

type FlowKey = ([u8; 16], [u8; 16], u16, u16);

fn flow_key(packet: &[u8]) -> FlowKey {
    let mut src = [0u8; 16];
    let mut dst = [0u8; 16];
    src.copy_from_slice(&packet[8..24]);
    dst.copy_from_slice(&packet[24..40]);
    (
        src,
        dst,
        u16::from_be_bytes([packet[40], packet[41]]),
        u16::from_be_bytes([packet[42], packet[43]]),
    )
}

/// How [`Gro::push`] sees a packet.
enum Kind {
    /// A TCP data segment that may join a run.
    Joinable { doff: usize, pay: usize },
    /// TCP that may not join, but whose flow's open run must go first.
    TcpOther,
    /// Anything else.
    Other,
}

fn classify(p: &[u8]) -> Kind {
    if p.len() < 44 || p[0] >> 4 != 6 || p[6] != 6 {
        return Kind::Other;
    }
    if p.len() < 60 || 40 + usize::from(u16::from_be_bytes([p[4], p[5]])) != p.len() {
        return Kind::TcpOther;
    }
    let doff = usize::from(p[52] >> 4) * 4;
    if doff < 20 || 40 + doff >= p.len() {
        return Kind::TcpOther;
    }
    let flags = p[53];
    if flags & TCP_ACK == 0 || flags & (TCP_SYN | TCP_FIN | TCP_RST | TCP_URG | TCP_CWR) != 0 {
        return Kind::TcpOther;
    }
    Kind::Joinable {
        doff,
        pay: p.len() - 40 - doff,
    }
}

/// A run of joined segments: the head's headers, then every segment's payload in order.
pub struct Merged {
    /// `[virtio_net_hdr][IPv6][TCP header][payload…]`; the first two headers are only
    /// final once the run is emitted.
    buf: Vec<u8>,
    key: FlowKey,
    doff: usize,
    mss: usize,
    segs: u16,
    head_seq: u32,
    /// The head's flags byte as it arrived (no PSH: a PSH head is never a run).
    head_flags: u8,
    next_seq: u32,
    /// The last segment carried PSH.
    psh: bool,
    closed: bool,
    /// Each segment's checksum field, for [`Merged::segments`].
    csums: Vec<u16>,
    /// Sum of the payload contributions derived from those checksums, aligned to where
    /// each payload sits in the merged segment.
    paysum: u64,
    addr_sum: u64,
    born: u64,
}

impl Merged {
    fn ip(&self) -> &[u8] {
        &self.buf[VNET_HDR_LEN..]
    }

    fn payload_bytes(&self) -> usize {
        self.buf.len() - VNET_HDR_LEN - 40 - self.doff
    }

    /// The GSO header fields.
    pub fn meta(&self) -> GsoMeta {
        GsoMeta {
            gso_size: self.mss as u16,
            hdr_len: (40 + self.doff) as u16,
            segs: self.segs,
        }
    }

    /// The header and packet as one buffer, for a single `write()`.
    pub fn frame(&self) -> &[u8] {
        &self.buf
    }

    /// The merged IPv6 packet without the header.
    pub fn packet(&self) -> &[u8] {
        self.ip()
    }

    /// Segments joined.
    pub fn segs(&self) -> u16 {
        self.segs
    }

    /// Hand `f` each original segment, rebuilt byte for byte: the head's headers with the
    /// segment's own length, sequence number, PSH bit and checksum field, then its payload.
    /// Used when the kernel refuses the merged packet, so the segments still arrive.
    pub fn segments(&self, scratch: &mut Vec<u8>, mut f: impl FnMut(&[u8])) {
        let hdr = 40 + self.doff;
        let total = self.payload_bytes();
        let mut off = 0usize;
        for i in 0..usize::from(self.segs) {
            let last = i + 1 == usize::from(self.segs);
            let pay = if last { total - off } else { self.mss };
            scratch.clear();
            scratch.extend_from_slice(&self.ip()[..hdr]);
            scratch[4..6].copy_from_slice(&((self.doff + pay) as u16).to_be_bytes());
            let seq = self.head_seq.wrapping_add(off as u32);
            scratch[44..48].copy_from_slice(&seq.to_be_bytes());
            scratch[53] = self.head_flags | if last && self.psh { TCP_PSH } else { 0 };
            scratch[56..58].copy_from_slice(&self.csums[i].to_be_bytes());
            scratch.extend_from_slice(&self.ip()[hdr + off..hdr + off + pay]);
            f(scratch);
            off += pay;
        }
    }

    fn start(&mut self, p: &[u8], doff: usize, pay: usize, born: u64) {
        self.buf.clear();
        self.buf.extend_from_slice(&PLAIN_HEADER);
        self.buf.extend_from_slice(p);
        self.key = flow_key(p);
        self.doff = doff;
        self.mss = pay;
        self.segs = 1;
        self.head_seq = u32::from_be_bytes([p[44], p[45], p[46], p[47]]);
        self.head_flags = p[53];
        self.next_seq = self.head_seq.wrapping_add(pay as u32);
        self.psh = p[53] & TCP_PSH != 0;
        self.closed = self.psh;
        self.csums.clear();
        self.csums.push(u16::from_be_bytes([p[56], p[57]]));
        self.addr_sum = sum16(&p[8..40]);
        self.paysum = 0;
        self.add_paysum(p, 0);
        self.born = born;
    }

    /// Fold segment `p`'s payload contribution into the run, taken from its checksum
    /// field and header rather than from its payload: if `p` arrived corrupt, so does the
    /// merged checksum. `off` is where its payload starts within the run's payload.
    fn add_paysum(&mut self, p: &[u8], off: usize) {
        let tcp = &p[40..];
        let own = !fold(self.addr_sum + pseudo_tail(tcp.len()) + sum16(&tcp[..self.doff]));
        // A payload that starts at an odd offset pairs its bytes the other way round.
        let own = if (self.doff + off) % 2 == 1 {
            own.swap_bytes()
        } else {
            own
        };
        self.paysum += u64::from(own);
    }

    fn can_join(&self, p: &[u8], doff: usize, pay: usize, max_segs: u16) -> bool {
        let head = self.ip();
        !self.closed
            && self.segs < max_segs
            && doff == self.doff
            && pay <= self.mss
            && 40 + doff + self.payload_bytes() + pay <= MAX_IP_LEN
            && u32::from_be_bytes([p[44], p[45], p[46], p[47]]) == self.next_seq
            && p[0..4] == head[0..4]
            && p[7] == head[7]
            // ACK number, data offset with reserved bits, flags but PSH, window,
            // urgent pointer and options: everything but sequence number and checksum.
            && p[48..53] == head[48..53]
            && p[53] & !TCP_PSH == self.head_flags
            && p[54..56] == head[54..56]
            && p[58..40 + doff] == head[58..40 + doff]
    }

    fn join(&mut self, p: &[u8], doff: usize, pay: usize) {
        let off = self.payload_bytes();
        self.add_paysum(p, off);
        self.buf.extend_from_slice(&p[40 + doff..]);
        self.csums.push(u16::from_be_bytes([p[56], p[57]]));
        self.segs += 1;
        self.next_seq = self.next_seq.wrapping_add(pay as u32);
        if p[53] & TCP_PSH != 0 {
            self.psh = true;
            self.closed = true;
        }
        if pay < self.mss {
            self.closed = true;
        }
    }

    /// Whether the run must go now rather than wait for more. A run with room for less
    /// than a full segment stays open: a shorter tail may still fit.
    fn full(&self, max_segs: u16) -> bool {
        self.closed || self.segs >= max_segs || 40 + self.doff + self.payload_bytes() >= MAX_IP_LEN
    }

    /// Write the merged headers: length, PSH, and the checksum derived from the parts.
    fn finish(&mut self) {
        let meta = self.meta();
        let tcp_len = self.buf.len() - VNET_HDR_LEN - 40;
        let ip = &mut self.buf[VNET_HDR_LEN..];
        ip[4..6].copy_from_slice(&(tcp_len as u16).to_be_bytes());
        if self.psh {
            ip[53] |= TCP_PSH;
        }
        ip[56..58].copy_from_slice(&[0, 0]);
        let header = sum16(&ip[40..40 + self.doff]);
        let check = !fold(self.addr_sum + pseudo_tail(tcp_len) + header + self.paysum);
        ip[56..58].copy_from_slice(&check.to_be_bytes());
        self.buf[..VNET_HDR_LEN].copy_from_slice(&meta.header());
    }
}

/// The coalescer. Off (`max_segs` 0 or 1) it hands every packet on as it came.
pub struct Gro {
    max_segs: u16,
    runs: Vec<Merged>,
    spare: Vec<Merged>,
    tick: u64,
}

impl Default for Gro {
    fn default() -> Self {
        Gro::new(0)
    }
}

impl Gro {
    /// A coalescer joining at most `max_segs` segments (clamped to [`MAX_SEGS`]); 0 or 1
    /// is off.
    pub fn new(max_segs: u16) -> Self {
        Gro {
            max_segs: max_segs.min(MAX_SEGS),
            runs: Vec::with_capacity(MAX_RUNS),
            spare: Vec::new(),
            tick: 0,
        }
    }

    /// The segment cap; 0 or 1 means off.
    pub fn max_segs(&self) -> u16 {
        self.max_segs
    }

    /// Change the cap, emitting whatever is open first.
    pub fn set_max_segs(&mut self, max_segs: u16, out: &mut dyn FnMut(Out<'_>)) {
        self.flush(out);
        self.max_segs = max_segs.min(MAX_SEGS);
    }

    /// Whether nothing is held.
    pub fn is_idle(&self) -> bool {
        self.runs.is_empty()
    }

    /// Take one packet. Whatever must reach the kernel before it, and it itself when it
    /// cannot wait, goes to `out` now; the rest waits for [`Gro::flush`].
    pub fn push(&mut self, packet: &[u8], out: &mut dyn FnMut(Out<'_>)) {
        if self.max_segs <= 1 {
            out(Out::Plain(packet));
            return;
        }
        let (doff, pay) = match classify(packet) {
            Kind::Joinable { doff, pay } => (doff, pay),
            Kind::TcpOther => {
                self.emit_flow(&flow_key(packet), out);
                out(Out::Plain(packet));
                return;
            }
            Kind::Other => {
                out(Out::Plain(packet));
                return;
            }
        };
        let key = flow_key(packet);
        if let Some(i) = self.runs.iter().position(|r| r.key == key) {
            if self.runs[i].can_join(packet, doff, pay, self.max_segs) {
                self.runs[i].join(packet, doff, pay);
                if self.runs[i].full(self.max_segs) {
                    self.emit(i, out);
                }
                return;
            }
            self.emit(i, out);
        }
        if packet[53] & TCP_PSH != 0 {
            // A PSH segment ends any run it would start.
            out(Out::Plain(packet));
            return;
        }
        if self.runs.len() >= MAX_RUNS {
            if let Some(oldest) = (0..self.runs.len()).min_by_key(|&i| self.runs[i].born) {
                self.emit(oldest, out);
            }
        }
        self.tick += 1;
        let mut run = self.spare.pop().unwrap_or_else(|| Merged {
            buf: Vec::with_capacity(VNET_HDR_LEN + MAX_IP_LEN),
            key: ([0; 16], [0; 16], 0, 0),
            doff: 0,
            mss: 0,
            segs: 0,
            head_seq: 0,
            head_flags: 0,
            next_seq: 0,
            psh: false,
            closed: false,
            csums: Vec::with_capacity(usize::from(MAX_SEGS)),
            paysum: 0,
            addr_sum: 0,
            born: 0,
        });
        run.start(packet, doff, pay, self.tick);
        self.runs.push(run);
    }

    /// Emit every open run, oldest first.
    pub fn flush(&mut self, out: &mut dyn FnMut(Out<'_>)) {
        while let Some(oldest) = (0..self.runs.len()).min_by_key(|&i| self.runs[i].born) {
            self.emit(oldest, out);
        }
    }

    fn emit_flow(&mut self, key: &FlowKey, out: &mut dyn FnMut(Out<'_>)) {
        if let Some(i) = self.runs.iter().position(|r| &r.key == key) {
            self.emit(i, out);
        }
    }

    fn emit(&mut self, i: usize, out: &mut dyn FnMut(Out<'_>)) {
        let mut run = self.runs.remove(i);
        if run.segs == 1 {
            out(Out::Plain(run.ip()));
        } else {
            run.finish();
            out(Out::Gso(&run));
        }
        self.spare.push(run);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MSS: usize = 1386;

    /// A TCP/IPv6 segment with a timestamp option, payload derived from `seq`, and a
    /// correct checksum unless the caller spoils it.
    fn seg(sport: u16, seq: u32, len: usize, flags: u8) -> Vec<u8> {
        let mut p = vec![0u8; 72 + len];
        p[0] = 0x60;
        p[1] = 0x0a;
        p[2] = 0xbc;
        p[3] = 0xde;
        p[4..6].copy_from_slice(&((32 + len) as u16).to_be_bytes());
        p[6] = 6;
        p[7] = 64;
        p[8] = 0xfe;
        p[9] = 0x80;
        p[23] = 2;
        p[24] = 0xfe;
        p[25] = 0x80;
        p[39] = 1;
        p[40..42].copy_from_slice(&sport.to_be_bytes());
        p[42..44].copy_from_slice(&8770u16.to_be_bytes());
        p[44..48].copy_from_slice(&seq.to_be_bytes());
        p[48..52].copy_from_slice(&0x0a0b_0c0du32.to_be_bytes());
        p[52] = 8 << 4;
        p[53] = TCP_ACK | flags;
        p[54..56].copy_from_slice(&0x0800u16.to_be_bytes());
        p[60..64].copy_from_slice(&[1, 1, 8, 10]);
        p[64..68].copy_from_slice(&77u32.to_be_bytes());
        p[68..72].copy_from_slice(&99u32.to_be_bytes());
        for (i, b) in p[72..].iter_mut().enumerate() {
            *b = (seq as usize).wrapping_mul(31).wrapping_add(i * 7) as u8;
        }
        rechecksum(&mut p);
        p
    }

    fn rechecksum(p: &mut [u8]) {
        p[56] = 0;
        p[57] = 0;
        let c = !fold(sum16(&p[8..40]) + pseudo_tail(p.len() - 40) + sum16(&p[40..]));
        p[56..58].copy_from_slice(&c.to_be_bytes());
    }

    /// Everything `out` was handed, in order: plain packets as they are, merged ones as
    /// (packet, meta, the segments rebuilt).
    #[derive(Debug)]
    enum Got {
        Plain(Vec<u8>),
        Gso(Vec<u8>, GsoMeta, Vec<Vec<u8>>),
    }

    fn run(gro: &mut Gro, input: &[Vec<u8>]) -> Vec<Got> {
        let mut got = Vec::new();
        let mut scratch = Vec::new();
        let mut sink = |o: Out<'_>| match o {
            Out::Plain(p) => got.push(Got::Plain(p.to_vec())),
            Out::Gso(m) => {
                assert_eq!(&m.frame()[..VNET_HDR_LEN], &m.meta().header());
                let mut parts = Vec::new();
                m.segments(&mut scratch, |s| parts.push(s.to_vec()));
                got.push(Got::Gso(m.packet().to_vec(), m.meta(), parts));
            }
        };
        for p in input {
            gro.push(p, &mut sink);
        }
        gro.flush(&mut sink);
        got
    }

    /// The oracle: rebuilt in emission order, the output is the input.
    fn unrolled(got: &[Got]) -> Vec<Vec<u8>> {
        let mut out = Vec::new();
        for g in got {
            match g {
                Got::Plain(p) => out.push(p.clone()),
                Got::Gso(_, _, parts) => out.extend(parts.iter().cloned()),
            }
        }
        out
    }

    fn shape(got: &[Got]) -> Vec<u16> {
        got.iter()
            .map(|g| match g {
                Got::Plain(_) => 1,
                Got::Gso(_, m, _) => m.segs,
            })
            .collect()
    }

    fn contiguous(sport: u16, n: usize) -> Vec<Vec<u8>> {
        (0..n)
            .map(|k| seg(sport, 1000 + (k * MSS) as u32, MSS, 0))
            .collect()
    }

    #[test]
    fn an_in_order_run_becomes_one_packet_the_kernel_will_accept() {
        let input = contiguous(1, 4);
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![4]);
        let Got::Gso(packet, meta, _) = &got[0] else {
            panic!("merged")
        };
        assert_eq!(
            *meta,
            GsoMeta {
                gso_size: MSS as u16,
                hdr_len: 72,
                segs: 4
            }
        );
        assert_eq!(packet.len(), 72 + 4 * MSS);
        assert_eq!(
            usize::from(u16::from_be_bytes([packet[4], packet[5]])),
            32 + 4 * MSS
        );
        assert_eq!(&packet[44..48], &input[0][44..48]);
        assert!(tcp6_checksum_ok(packet), "the kernel verifies this");
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn the_cap_and_the_size_bound_split_long_runs() {
        let input = contiguous(1, 40);
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![16, 16, 8]);
        assert_eq!(unrolled(&got), input);

        let input = contiguous(1, 50);
        let got = run(&mut Gro::new(64), &input);
        assert_eq!(shape(&got), vec![47, 3], "47 x 1386 + 72 is the last fit");
        let Got::Gso(p, _, _) = &got[0] else {
            panic!("merged")
        };
        assert!(p.len() <= MAX_IP_LEN && tcp6_checksum_ok(p));
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn a_run_that_ends_exactly_at_65535_bytes_is_allowed_and_one_byte_more_is_not() {
        // 72 + 1 + 46 x 1409 + tail: pick sizes so that 40 + doff + bytes hits 65 535.
        let mss = 1409usize;
        let full = 46 * mss; // 64 814
        let tail = MAX_IP_LEN - 72 - full; // 649
        let mut input: Vec<Vec<u8>> = (0..46).map(|k| seg(1, (k * mss) as u32, mss, 0)).collect();
        input.push(seg(1, full as u32, tail, 0));
        let got = run(&mut Gro::new(64), &input);
        assert_eq!(shape(&got), vec![47]);
        let Got::Gso(p, _, _) = &got[0] else {
            panic!("merged")
        };
        assert_eq!(p.len(), MAX_IP_LEN);
        assert!(tcp6_checksum_ok(p));
        assert_eq!(unrolled(&got), input);

        let mut over: Vec<Vec<u8>> = input[..46].to_vec();
        over.push(seg(1, full as u32, tail + 1, 0));
        let got = run(&mut Gro::new(64), &over);
        assert_eq!(shape(&got), vec![46, 1]);
        assert_eq!(unrolled(&got), over);
    }

    #[test]
    fn off_hands_everything_on_untouched() {
        let mut input = contiguous(1, 5);
        input.insert(2, vec![0x60, 0, 0, 0, 0, 0, 17, 255]);
        for cap in [0, 1] {
            let got = run(&mut Gro::new(cap), &input);
            assert!(got.iter().all(|g| matches!(g, Got::Plain(_))));
            assert_eq!(unrolled(&got), input);
        }
    }

    #[test]
    fn holes_retransmissions_and_duplicates_split_and_keep_order() {
        let a = |k: usize| seg(1, (k * MSS) as u32, MSS, 0);
        // 0 1 2 | 5 6 (hole) | 3 (late) | 4 | 4 (duplicate) | 7
        let input = vec![a(0), a(1), a(2), a(5), a(6), a(3), a(4), a(4), a(7)];
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![3, 2, 2, 1, 1]);
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn any_header_difference_but_sequence_checksum_and_psh_splits() {
        type Spoil = fn(&mut Vec<u8>);
        let spoils: [(&str, Spoil); 12] = [
            ("traffic class", |p| p[0] ^= 0x01),
            ("ecn", |p| p[1] ^= 0x30),
            ("flow label", |p| p[3] ^= 1),
            ("hop limit", |p| p[7] = 63),
            ("ack number", |p| p[51] ^= 1),
            ("reserved bits", |p| p[52] |= 0x02),
            ("ns bit", |p| p[52] |= 0x01),
            ("ece", |p| p[53] |= 0x40),
            ("window", |p| p[55] ^= 1),
            ("urgent pointer", |p| p[59] = 5),
            ("tsval", |p| p[67] ^= 1),
            ("tsecr", |p| p[71] ^= 1),
        ];
        for (what, spoil) in spoils {
            // The last two differ from the first two, and agree with each other.
            let mut input = contiguous(1, 4);
            for p in &mut input[2..] {
                spoil(p);
                rechecksum(p);
            }
            let got = run(&mut Gro::new(16), &input);
            assert_eq!(shape(&got), vec![2, 2], "{what}");
            assert_eq!(unrolled(&got), input, "{what}");
        }
    }

    #[test]
    fn psh_and_short_segments_end_a_run() {
        let mut input = contiguous(1, 3);
        input.push(seg(1, (1000 + 3 * MSS) as u32, MSS, TCP_PSH));
        input.extend(
            (4..6)
                .map(|k| seg(1, (1000 + k * MSS) as u32, MSS, 0))
                .collect::<Vec<_>>(),
        );
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![4, 2]);
        let Got::Gso(p, _, _) = &got[0] else {
            panic!("merged")
        };
        assert_eq!(p[53] & TCP_PSH, TCP_PSH, "PSH carried to the merged packet");
        assert!(tcp6_checksum_ok(p));
        assert_eq!(unrolled(&got), input);

        // A short one closes the run; a full-size one after a short head cannot join it.
        let input = vec![
            seg(1, 0, MSS, 0),
            seg(1, MSS as u32, 700, 0),
            seg(1, (MSS + 700) as u32, 700, 0),
            seg(1, (MSS + 1400) as u32, MSS, 0),
            seg(1, (2 * MSS + 1400) as u32, 1, 0),
        ];
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![2, 1, 2]);
        assert_eq!(unrolled(&got), input);

        // A PSH head goes alone.
        let input = vec![seg(1, 0, MSS, TCP_PSH), seg(1, MSS as u32, MSS, 0)];
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![1, 1]);
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn control_segments_and_pure_acks_flush_their_flow_first() {
        for flags in [TCP_FIN, TCP_SYN, TCP_RST, TCP_URG, TCP_CWR] {
            let mut input = contiguous(1, 3);
            input.push(seg(1, (1000 + 3 * MSS) as u32, MSS, flags));
            input.push(seg(1, (1000 + 4 * MSS) as u32, MSS, 0));
            let got = run(&mut Gro::new(16), &input);
            assert_eq!(shape(&got), vec![3, 1, 1], "flags {flags:#x}");
            assert_eq!(unrolled(&got), input);
        }
        let mut input = contiguous(1, 2);
        input.push(seg(1, (1000 + 2 * MSS) as u32, 0, 0));
        input.push(seg(1, (1000 + 2 * MSS) as u32, MSS, 0));
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![2, 1, 1]);
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn flows_interleave_and_other_traffic_passes_at_once() {
        let a = contiguous(1, 3);
        let b = contiguous(2, 3);
        let udp = {
            let mut p = vec![0u8; 48];
            p[0] = 0x60;
            p[4..6].copy_from_slice(&8u16.to_be_bytes());
            p[6] = 17;
            p
        };
        let input = vec![
            a[0].clone(),
            b[0].clone(),
            a[1].clone(),
            udp.clone(),
            b[1].clone(),
            a[2].clone(),
            b[2].clone(),
        ];
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![1, 3, 3]);
        assert!(matches!(&got[0], Got::Plain(p) if *p == udp));
        let flows: Vec<Vec<Vec<u8>>> = got[1..]
            .iter()
            .map(|g| match g {
                Got::Gso(_, _, parts) => parts.clone(),
                Got::Plain(p) => vec![p.clone()],
            })
            .collect();
        assert_eq!(flows, vec![a, b]);

        // Five flows: the oldest run is emitted to make room.
        let input: Vec<Vec<u8>> = (1..=5).flat_map(|f| contiguous(f, 2)).collect();
        let mut gro = Gro::new(16);
        let mut emitted = 0;
        let mut first: Option<u16> = None;
        for p in &input[..10] {
            gro.push(p, &mut |o| {
                emitted += 1;
                if let Out::Gso(m) = o {
                    first.get_or_insert(u16::from_be_bytes([m.packet()[40], m.packet()[41]]));
                }
            });
        }
        assert_eq!(emitted, 1);
        assert_eq!(first, Some(1));
    }

    #[test]
    fn extension_headers_truncation_and_padding_never_join() {
        let mut input = contiguous(1, 4);
        // Truncated: the header claims more than arrived.
        let short = input[1].len() - 10;
        input[1].truncate(short);
        // Padded: bytes past what the header claims.
        input[2].extend_from_slice(&[0, 0]);
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![1, 1, 1, 1]);
        assert_eq!(unrolled(&got), input);

        let mut ext = contiguous(1, 3);
        for p in &mut ext {
            p[6] = 0; // hop-by-hop options first
        }
        let got = run(&mut Gro::new(16), &ext);
        assert_eq!(shape(&got), vec![1, 1, 1]);
        assert_eq!(unrolled(&got), ext);
    }

    #[test]
    fn a_corrupt_segment_makes_its_run_fail_the_kernels_check() {
        for bad in 0..4 {
            let mut input = contiguous(1, 4);
            input[bad][200] ^= 0x01;
            let got = run(&mut Gro::new(16), &input);
            assert_eq!(shape(&got), vec![4]);
            let Got::Gso(p, _, _) = &got[0] else {
                panic!("merged")
            };
            assert!(!tcp6_checksum_ok(p), "segment {bad} spoiled the run");
            // And the rebuilt segments are the inputs, the bad one still bad.
            assert_eq!(unrolled(&got), input);
        }
        // A corrupt checksum field alone does the same.
        let mut input = contiguous(1, 3);
        input[1][57] ^= 0x40;
        let got = run(&mut Gro::new(16), &input);
        let Got::Gso(p, _, _) = &got[0] else {
            panic!("merged")
        };
        assert!(!tcp6_checksum_ok(p));
        assert_eq!(unrolled(&got), input);
    }

    #[test]
    fn odd_segment_sizes_keep_the_checksum_right() {
        for mss in [1usize, 3, 7, 1385, 1387] {
            let mut input: Vec<Vec<u8>> =
                (0..5).map(|k| seg(1, (k * mss) as u32, mss, 0)).collect();
            input.push(seg(1, (5 * mss) as u32, mss.max(2) - 1, 0));
            let got = run(&mut Gro::new(16), &input);
            for g in &got {
                if let Got::Gso(p, _, _) = g {
                    assert!(tcp6_checksum_ok(p), "mss {mss}");
                }
            }
            assert_eq!(unrolled(&got), input, "mss {mss}");
        }
    }

    #[test]
    fn sequence_numbers_wrap() {
        let input: Vec<Vec<u8>> = (0..4)
            .map(|k| seg(1, (u32::MAX - 2000).wrapping_add((k * MSS) as u32), MSS, 0))
            .collect();
        let got = run(&mut Gro::new(16), &input);
        assert_eq!(shape(&got), vec![4]);
        assert_eq!(unrolled(&got), input);
    }

    /// Random streams: two flows, holes, repeats, timestamp changes, PSH, short and empty
    /// segments, other traffic, random caps. Per flow the output rebuilt is the input, and
    /// every merged packet passes the kernel's check.
    #[test]
    fn random_streams_come_back_out_per_flow_and_checksum_clean() {
        let mut state = 0x2545_f491_4f6c_dd1du64;
        let mut rnd = move |n: u64| {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state % n
        };
        let mut merged = 0;
        for _ in 0..300 {
            let cap = [2u16, 3, 8, 16, 47, 64][rnd(6) as usize];
            let mut next = [0u32; 2];
            let mut ts = [77u32; 2];
            let mut input = Vec::new();
            for _ in 0..rnd(120) {
                let f = rnd(2) as usize;
                let roll = rnd(100);
                if roll < 3 {
                    input.push(vec![0x60, 0, 0, 0, 0, 0, 17, 255]);
                    continue;
                }
                let len = match roll {
                    3..=7 => 1 + rnd(1385) as usize,
                    8..=10 => 0,
                    _ => MSS,
                };
                let seq = match rnd(20) {
                    0 => next[f].wrapping_add(MSS as u32), // a hole
                    1 => next[f].wrapping_sub(MSS as u32), // a repeat
                    _ => next[f],
                };
                let flags = if rnd(15) == 0 { TCP_PSH } else { 0 };
                if rnd(25) == 0 {
                    ts[f] += 1;
                }
                let mut p = seg(1 + f as u16, seq, len, flags);
                p[64..68].copy_from_slice(&ts[f].to_be_bytes());
                rechecksum(&mut p);
                input.push(p);
                next[f] = seq.wrapping_add(len as u32);
            }
            let got = run(&mut Gro::new(cap), &input);
            for g in &got {
                if let Got::Gso(p, m, parts) = g {
                    merged += 1;
                    assert!(tcp6_checksum_ok(p));
                    assert!(m.segs >= 2 && m.segs <= cap && p.len() <= MAX_IP_LEN);
                    assert_eq!(usize::from(m.segs), parts.len());
                }
            }
            let out = unrolled(&got);
            assert_eq!(out.len(), input.len());
            let flow = |p: &Vec<u8>| if p.len() >= 44 { p[41] } else { 0 };
            for f in 0..=2u8 {
                let a: Vec<&Vec<u8>> = input.iter().filter(|p| flow(p) == f).collect();
                let b: Vec<&Vec<u8>> = out.iter().filter(|p| flow(p) == f).collect();
                assert_eq!(a, b, "flow {f}, cap {cap}");
            }
        }
        assert!(merged > 300, "the streams exercised merging: {merged}");
    }

    #[test]
    fn the_header_is_gso_tcpv6_without_checksum_offload() {
        let h = GsoMeta {
            gso_size: 1386,
            hdr_len: 72,
            segs: 3,
        }
        .header();
        assert_eq!(h[0], 0, "no NEEDS_CSUM: the kernel verifies");
        assert_eq!(h[1], VIRTIO_NET_HDR_GSO_TCPV6);
        assert_eq!(u16::from_ne_bytes([h[2], h[3]]), 72);
        assert_eq!(u16::from_ne_bytes([h[4], h[5]]), 1386);
        assert_eq!(&h[6..], &[0, 0, 0, 0]);
    }

    #[test]
    fn a_read_is_untouched_unless_the_kernel_left_the_checksum_to_finish() {
        let original = seg(1, 5, 100, 0);
        let mut data_valid = PLAIN_HEADER;
        data_valid[0] = 2;
        data_valid[1] = 4;
        for h in [PLAIN_HEADER, data_valid] {
            let mut p = original.clone();
            finish_read(&h, &mut p);
            assert_eq!(p, original);
        }
        // NEEDS_CSUM: the field holds the pseudo-header sum; completed, it is the original.
        let mut partial = original.clone();
        let tcp_len = partial.len() - 40;
        let psum = fold(sum16(&partial[8..40]) + pseudo_tail(tcp_len));
        partial[56..58].copy_from_slice(&psum.to_be_bytes());
        let mut h = PLAIN_HEADER;
        h[0] = VIRTIO_NET_HDR_F_NEEDS_CSUM;
        h[6..8].copy_from_slice(&40u16.to_ne_bytes());
        h[8..10].copy_from_slice(&16u16.to_ne_bytes());
        finish_read(&h, &mut partial);
        assert_eq!(partial, original);
        // Offsets past the packet are left alone rather than trusted.
        h[6..8].copy_from_slice(&4000u16.to_ne_bytes());
        let mut p = original.clone();
        finish_read(&h, &mut p);
        assert_eq!(p, original);
    }

    #[test]
    fn the_checksum_helpers_match_a_bytewise_reference() {
        for len in [0usize, 1, 2, 3, 255, 1386, 1387] {
            let data: Vec<u8> = (0..len).map(|i| (i * 131 + 7) as u8).collect();
            let mut reference: u32 = 0;
            for (i, b) in data.iter().enumerate() {
                reference += u32::from(*b) << if i % 2 == 0 { 8 } else { 0 };
                while reference >> 16 != 0 {
                    reference = (reference & 0xffff) + (reference >> 16);
                }
            }
            assert_eq!(u32::from(fold(sum16(&data))), reference, "len {len}");
        }
        assert_eq!(fold(0x1_ffff), 1);
        assert_eq!(fold(0xffff), 0xffff);
    }
}
