//! What reached this node late, twice, or never — counted on the way in.
//!
//! # Why two layers
//!
//! A TCP receiver sees a hole and later the missing bytes, and from that alone cannot say
//! whether the bytes were lost and sent again or merely overtaken. The difference decides
//! where to look. Measured 2026-12-15 on a MacBook → OnePlus 15T receive (27 MB/s, 3.95 s,
//! 76 771 segments): 1 217 segments arrived below the highest sequence seen, and a pcap
//! reading had called that "1.6 % retransmissions". Re-read against the radio capture it was
//! 950 originals overtaken by 1–47 frames — 802.11 retries handed up out of order, 0.2–2.6 ms
//! late — plus 267 true duplicates in two spurious-retransmit bursts. Nothing was lost.
//!
//! So the counters here split the cases the way that analysis had to:
//!
//! * [`L2Seq`] follows the 802.11 sequence number of unicast QoS data per sender and TID:
//!   gaps, the late arrivals that fill them, numbers that never came, and repeats.
//! * [`TcpSeq`] follows each inbound TCP flow: holes; and for a segment below the highest
//!   sequence seen, whether it fills a hole with a timestamp no newer than the segment that
//!   opened the hole — the first one that arrived past it — (a reordered original), with a
//!   newer one (a retransmission), or covers only bytes already seen (a duplicate). The
//!   opener is the reference, not the newest segment: a sender in fast recovery sends new
//!   data up to the moment it retransmits, and with XNU's 1 ms timestamp clock the
//!   retransmission usually carries the same TSval as the segment just before it, while the
//!   hole's opener is at least a round trip older.
//!
//! Both are observation only: nothing here changes what is forwarded.

use std::collections::VecDeque;

use crate::mac::Mac;

/// 802.11 sequence numbers are twelve bits.
const SN_MASK: u16 = 0x0fff;
/// Half the sequence space: a number further ahead than this is behind.
const SN_HALF: u16 = 2048;
/// Missing numbers remembered per sender and TID. A wider gap is a counter restart (a new
/// BlockAck session, a re-association), not loss, and is not itemised.
const L2_MISSING_CAP: usize = 256;
/// A missing number this far behind the newest has been given up: four times the largest
/// BlockAck window (256) the firmware negotiates.
const L2_LOST_AFTER: u16 = 1024;
/// Senders × TIDs tracked; the least recently heard is forgotten first.
const L2_FLOWS: usize = 8;
/// Inbound TCP flows tracked; bulk receive is one or two.
const TCP_FLOWS: usize = 4;
/// Open holes remembered per TCP flow; the oldest is forgotten first. Enforced after every
/// change, splits included: the input is whatever any device in radio range sends, and the
/// list is walked on awdld's only thread.
const TCP_HOLES: usize = 32;

/// Totals from [`L2Seq`].
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct L2Counts {
    /// Frames that arrived with numbers missing before them (one per jump, not per number).
    pub gaps: u64,
    /// Frames that filled a gap: delivered after frames sent later than them.
    pub late: u64,
    /// Missing numbers that never arrived.
    pub lost: u64,
    /// Frames whose number had already been delivered.
    pub dups: u64,
    /// Frames with the 802.11 retry bit set, wherever they landed.
    pub retries: u64,
}

/// The parts of a received 802.11 data frame that [`L2Seq`] needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct L2Header {
    /// Address 2.
    pub src: Mac,
    /// Address 1.
    pub dst: Mac,
    /// The MSDU sequence number.
    pub sn: u16,
    /// The fragment number.
    pub frag: u8,
    /// The TID from the QoS control field.
    pub tid: u8,
    /// The retry bit of the frame control field.
    pub retry: bool,
}

/// Read the sequence-relevant header of a QoS data frame behind its radiotap header, or
/// `None` for anything else.
pub fn l2_header(frame: &[u8]) -> Option<L2Header> {
    if frame.len() < 4 {
        return None;
    }
    let o = usize::from(u16::from_le_bytes([frame[2], frame[3]]));
    if o < 4 || frame.len() < o + 26 {
        return None;
    }
    let fc = u16::from_le_bytes([frame[o], frame[o + 1]]);
    // QoS data frames that carry data: the QoS bit (8) without the no-data bit (4). A QoS
    // Null may carry any sequence number and no MSDU, and has no place in the count.
    let subtype = (fc >> 4) & 0xf;
    if (fc >> 2) & 0x3 != 2 || subtype & 0x8 == 0 || subtype & 0x4 != 0 {
        return None;
    }
    let sc = u16::from_le_bytes([frame[o + 22], frame[o + 23]]);
    let qos = u16::from_le_bytes([frame[o + 24], frame[o + 25]]);
    Some(L2Header {
        dst: Mac::from_slice(&frame[o + 4..])?,
        src: Mac::from_slice(&frame[o + 10..])?,
        sn: sc >> 4,
        frag: (sc & 0x000f) as u8,
        tid: (qos & 0x000f) as u8,
        retry: fc & 0x0800 != 0,
    })
}

struct L2Flow {
    src: Mac,
    tid: u8,
    /// The number after the newest seen.
    next: u16,
    /// Numbers jumped over and not yet seen, oldest first.
    missing: VecDeque<u16>,
    used: u64,
}

/// 802.11 sequence accounting per sender and TID.
#[derive(Default)]
pub struct L2Seq {
    flows: Vec<L2Flow>,
    tick: u64,
    counts: L2Counts,
}

impl L2Seq {
    /// Account one received frame.
    pub fn note(&mut self, src: Mac, tid: u8, sn: u16, retry: bool) {
        self.tick += 1;
        if retry {
            self.counts.retries += 1;
        }
        let sn = sn & SN_MASK;
        let Some(idx) = self.flows.iter().position(|f| f.src == src && f.tid == tid) else {
            if self.flows.len() >= L2_FLOWS {
                if let Some(oldest) = (0..self.flows.len()).min_by_key(|&i| self.flows[i].used) {
                    self.flows.swap_remove(oldest);
                }
            }
            self.flows.push(L2Flow {
                src,
                tid,
                next: (sn + 1) & SN_MASK,
                missing: VecDeque::new(),
                used: self.tick,
            });
            return;
        };
        let counts = &mut self.counts;
        let flow = &mut self.flows[idx];
        flow.used = self.tick;
        let ahead = sn.wrapping_sub(flow.next) & SN_MASK;
        if ahead == 0 {
            flow.next = (sn + 1) & SN_MASK;
        } else if ahead < SN_HALF {
            counts.gaps += 1;
            if usize::from(ahead) <= L2_MISSING_CAP {
                for k in 0..ahead {
                    flow.missing.push_back(flow.next.wrapping_add(k) & SN_MASK);
                }
                while flow.missing.len() > L2_MISSING_CAP {
                    flow.missing.pop_front();
                    counts.lost += 1;
                }
            } else {
                flow.missing.clear();
            }
            flow.next = (sn + 1) & SN_MASK;
        } else if let Some(pos) = flow.missing.iter().position(|&m| m == sn) {
            flow.missing.remove(pos);
            counts.late += 1;
        } else {
            counts.dups += 1;
        }
        while let Some(&m) = flow.missing.front() {
            if flow.next.wrapping_sub(m) & SN_MASK > L2_LOST_AFTER {
                flow.missing.pop_front();
                counts.lost += 1;
            } else {
                break;
            }
        }
    }

    /// The totals so far.
    pub fn counts(&self) -> L2Counts {
        self.counts
    }
}

/// Totals from [`TcpSeq`].
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct TcpCounts {
    /// Segments that arrived past the highest sequence seen, leaving a hole behind them.
    pub holes: u64,
    /// Segments that filled a hole carrying a timestamp no newer than the segment that
    /// opened the hole: originals overtaken on the way. Also every hole-filler of a flow
    /// without timestamps, where the two cannot be told apart.
    pub reordered: u64,
    /// Segments that filled a hole carrying a timestamp newer than the segment that opened
    /// it: sent again by the peer.
    pub retransmitted: u64,
    /// Segments that carried only bytes already received.
    pub duplicates: u64,
}

/// The fields of an inbound TCP/IPv6 data segment that [`TcpSeq`] follows.
struct TcpView {
    key: ([u8; 16], [u8; 16], u16, u16),
    seq: u32,
    len: u32,
    tsval: Option<u32>,
}

fn tcp_view(packet: &[u8]) -> Option<TcpView> {
    if packet.len() < 60 || packet[0] >> 4 != 6 || packet[6] != 6 {
        return None;
    }
    let ip_len = 40 + usize::from(u16::from_be_bytes([packet[4], packet[5]]));
    let end = ip_len.min(packet.len());
    let tcp = &packet[40..end];
    if tcp.len() < 20 {
        return None;
    }
    let doff = usize::from(tcp[12] >> 4) * 4;
    if doff < 20 || doff > tcp.len() {
        return None;
    }
    let mut tsval = None;
    let opts = &tcp[20..doff];
    let mut i = 0;
    while i < opts.len() {
        match opts[i] {
            0 => break,
            1 => i += 1,
            kind => {
                let Some(&olen) = opts.get(i + 1) else {
                    break;
                };
                let olen = usize::from(olen);
                if olen < 2 || i + olen > opts.len() {
                    break;
                }
                if kind == 8 && olen == 10 {
                    tsval = Some(u32::from_be_bytes([
                        opts[i + 2],
                        opts[i + 3],
                        opts[i + 4],
                        opts[i + 5],
                    ]));
                }
                i += olen;
            }
        }
    }
    let mut src = [0u8; 16];
    let mut dst = [0u8; 16];
    src.copy_from_slice(&packet[8..24]);
    dst.copy_from_slice(&packet[24..40]);
    Some(TcpView {
        key: (
            src,
            dst,
            u16::from_be_bytes([tcp[0], tcp[1]]),
            u16::from_be_bytes([tcp[2], tcp[3]]),
        ),
        seq: u32::from_be_bytes([tcp[4], tcp[5], tcp[6], tcp[7]]),
        len: (tcp.len() - doff) as u32,
        tsval,
    })
}

/// `a` comes before `b` in sequence space.
fn before(a: u32, b: u32) -> bool {
    (a.wrapping_sub(b) as i32) < 0
}

/// A range `[start, end)` below the highest sequence not yet received, and the timestamp
/// of the segment that opened it (the first to arrive past it).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Hole {
    start: u32,
    end: u32,
    ts: Option<u32>,
}

struct TcpFlow {
    key: ([u8; 16], [u8; 16], u16, u16),
    /// The end of the highest segment seen.
    hi: u32,
    /// Holes below `hi`, oldest first, at most [`TCP_HOLES`].
    holes: VecDeque<Hole>,
    used: u64,
}

/// TCP sequence accounting per inbound flow.
#[derive(Default)]
pub struct TcpSeq {
    flows: Vec<TcpFlow>,
    tick: u64,
    counts: TcpCounts,
}

impl TcpSeq {
    /// Account one IPv6 packet delivered towards the kernel. Anything that is not a TCP
    /// segment carrying data is ignored.
    pub fn note(&mut self, packet: &[u8]) {
        let Some(v) = tcp_view(packet) else {
            return;
        };
        if v.len == 0 {
            return;
        }
        self.tick += 1;
        let start = v.seq;
        let end = v.seq.wrapping_add(v.len);
        let Some(idx) = self.flows.iter().position(|f| f.key == v.key) else {
            if self.flows.len() >= TCP_FLOWS {
                if let Some(oldest) = (0..self.flows.len()).min_by_key(|&i| self.flows[i].used) {
                    self.flows.swap_remove(oldest);
                }
            }
            self.flows.push(TcpFlow {
                key: v.key,
                hi: end,
                holes: VecDeque::new(),
                used: self.tick,
            });
            return;
        };
        let counts = &mut self.counts;
        let flow = &mut self.flows[idx];
        flow.used = self.tick;
        if !before(start, flow.hi) {
            if start != flow.hi {
                counts.holes += 1;
                flow.holes.push_back(Hole {
                    start: flow.hi,
                    end: start,
                    ts: v.tsval,
                });
                while flow.holes.len() > TCP_HOLES {
                    flow.holes.pop_front();
                }
            }
            flow.hi = end;
            return;
        }
        // Below the highest sequence: which holes does it fill? The first one it touches
        // names the opener its timestamp is judged against.
        let mut opener: Option<Option<u32>> = None;
        let mut i = 0;
        while i < flow.holes.len() {
            let hole = flow.holes[i];
            if before(start, hole.end) && before(hole.start, end) {
                opener.get_or_insert(hole.ts);
                let left = before(hole.start, start).then_some(Hole { end: start, ..hole });
                let right = before(end, hole.end).then_some(Hole { start: end, ..hole });
                match (left, right) {
                    (Some(l), Some(r)) => {
                        flow.holes[i] = l;
                        flow.holes.insert(i + 1, r);
                        i += 2;
                    }
                    (Some(part), None) | (None, Some(part)) => {
                        flow.holes[i] = part;
                        i += 1;
                    }
                    (None, None) => {
                        flow.holes.remove(i);
                    }
                }
            } else {
                i += 1;
            }
        }
        while flow.holes.len() > TCP_HOLES {
            flow.holes.pop_front();
        }
        match opener {
            Some(opener_ts) => {
                let newer = match (v.tsval, opener_ts) {
                    (Some(ts), Some(opened)) => (ts.wrapping_sub(opened) as i32) > 0,
                    _ => false,
                };
                if newer {
                    counts.retransmitted += 1;
                } else {
                    counts.reordered += 1;
                }
            }
            None => counts.duplicates += 1,
        }
        if before(flow.hi, end) {
            flow.hi = end;
        }
    }

    /// The totals so far.
    pub fn counts(&self) -> TcpCounts {
        self.counts
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mac(n: u8) -> Mac {
        Mac::new([2, 0, 0, 0, 0, n])
    }

    #[test]
    fn in_order_frames_count_nothing() {
        let mut s = L2Seq::default();
        for sn in 4090..4100u16 {
            s.note(mac(1), 0, sn, false);
        }
        assert_eq!(s.counts(), L2Counts::default());
    }

    #[test]
    fn a_retry_overtaken_by_later_frames_is_late_not_lost() {
        let mut s = L2Seq::default();
        for sn in [10u16, 11, 14, 15, 12, 13, 16] {
            s.note(mac(1), 0, sn, sn == 12 || sn == 13);
        }
        let c = s.counts();
        assert_eq!(c.gaps, 1);
        assert_eq!(c.late, 2);
        assert_eq!(c.lost, 0);
        assert_eq!(c.dups, 0);
        assert_eq!(c.retries, 2);
    }

    #[test]
    fn a_number_that_never_comes_is_lost_once_far_behind() {
        let mut s = L2Seq::default();
        s.note(mac(1), 0, 0, false);
        s.note(mac(1), 0, 2, false);
        for sn in 3..1100u16 {
            s.note(mac(1), 0, sn, false);
        }
        let c = s.counts();
        assert_eq!((c.gaps, c.late, c.lost), (1, 0, 1));
        // Arriving after being given up, it is a repeat as far as the counters go.
        s.note(mac(1), 0, 1, true);
        assert_eq!(s.counts().dups, 1);
    }

    #[test]
    fn a_repeat_is_a_duplicate_and_senders_and_tids_are_apart() {
        let mut s = L2Seq::default();
        s.note(mac(1), 0, 5, false);
        s.note(mac(1), 0, 5, true);
        s.note(mac(2), 0, 100, false);
        s.note(mac(1), 5, 900, false);
        s.note(mac(1), 0, 6, false);
        let c = s.counts();
        assert_eq!((c.gaps, c.dups), (0, 1));
    }

    #[test]
    fn a_counter_restart_is_not_itemised_as_loss() {
        let mut s = L2Seq::default();
        s.note(mac(1), 0, 100, false);
        s.note(mac(1), 0, 1500, false);
        for sn in 1501..3000u16 {
            s.note(mac(1), 0, sn, false);
        }
        assert_eq!(s.counts().lost, 0);
        assert_eq!(s.counts().gaps, 1);
    }

    #[test]
    fn the_header_is_read_from_a_qos_data_frame() {
        let frame = crate::frame::data_frame(mac(1), mac(2), 0x0abc, 0, &[0x60; 40], 36);
        let h = l2_header(&frame).expect("qos data");
        assert_eq!(
            (h.src, h.dst, h.sn, h.frag, h.tid, h.retry),
            (mac(1), mac(2), 0xabc, 0, 0, false)
        );
        assert!(l2_header(&frame[..20]).is_none());
        // A QoS Null (subtype 12) is not counted.
        let mut null = frame.clone();
        let o = crate::frame::RADIOTAP_LEN;
        null[o] = 0xc8;
        assert!(l2_header(&null).is_none());
    }

    /// A TCP/IPv6 data segment with a timestamp option.
    fn seg(sport: u16, seq: u32, len: usize, tsval: u32) -> Vec<u8> {
        let mut p = vec![0u8; 40 + 32 + len];
        p[0] = 0x60;
        p[4..6].copy_from_slice(&((32 + len) as u16).to_be_bytes());
        p[6] = 6;
        p[7] = 64;
        p[8] = 0xfe;
        p[24] = 0xfe;
        p[40..42].copy_from_slice(&sport.to_be_bytes());
        p[42..44].copy_from_slice(&8770u16.to_be_bytes());
        p[44..48].copy_from_slice(&seq.to_be_bytes());
        p[52] = 8 << 4;
        p[53] = 0x10;
        p[60..64].copy_from_slice(&[1, 1, 8, 10]);
        p[64..68].copy_from_slice(&tsval.to_be_bytes());
        p
    }

    #[test]
    fn tcp_counts_split_reorder_retransmission_and_duplicate() {
        let mut t = TcpSeq::default();
        let m = 100u32;
        // 0..4 in order, then 6, 7 (hole at 4..6), then the originals 4 and 5 (same TS).
        for (k, ts) in [
            (0u32, 1u32),
            (1, 1),
            (2, 1),
            (3, 1),
            (6, 1),
            (7, 1),
            (4, 1),
            (5, 1),
        ] {
            t.note(&seg(1, k * m, m as usize, ts));
        }
        assert_eq!(
            t.counts(),
            TcpCounts {
                holes: 1,
                reordered: 2,
                retransmitted: 0,
                duplicates: 0
            }
        );
        // A hole at 8..9 filled by a retransmission with a newer timestamp.
        t.note(&seg(1, 9 * m, m as usize, 2));
        t.note(&seg(1, 8 * m, m as usize, 3));
        // 3 again: every byte already here.
        t.note(&seg(1, 3 * m, m as usize, 4));
        assert_eq!(
            t.counts(),
            TcpCounts {
                holes: 2,
                reordered: 2,
                retransmitted: 1,
                duplicates: 1
            }
        );
    }

    #[test]
    fn tcp_partial_fills_split_a_hole_and_flows_are_apart() {
        let mut t = TcpSeq::default();
        t.note(&seg(1, 0, 100, 1));
        t.note(&seg(1, 1000, 100, 1));
        // Fill the middle of 100..1000, then each side.
        t.note(&seg(1, 500, 100, 1));
        t.note(&seg(2, 0, 100, 1));
        t.note(&seg(1, 100, 400, 1));
        t.note(&seg(1, 600, 400, 1));
        // Everything is in now: a repeat of the middle is a duplicate.
        t.note(&seg(1, 500, 100, 1));
        let c = t.counts();
        assert_eq!((c.holes, c.reordered, c.duplicates), (1, 3, 1));
    }

    /// Fast recovery: new data keeps coming with the current tick's timestamp, and the
    /// retransmission of the hole goes out in the same tick. Judged against the hole's
    /// opener (a round trip older), it is a retransmission.
    #[test]
    fn a_retransmission_in_the_same_tick_as_the_newest_segment_is_a_retransmission() {
        let mut t = TcpSeq::default();
        let m = 100u32;
        for k in 0..4 {
            t.note(&seg(1, k * m, m as usize, 10));
        }
        // 4 lost; 5 opens the hole with TS 10; recovery data 6, 7 in tick 12.
        t.note(&seg(1, 5 * m, m as usize, 10));
        t.note(&seg(1, 6 * m, m as usize, 12));
        t.note(&seg(1, 7 * m, m as usize, 12));
        // The retransmission of 4, same tick as 7.
        t.note(&seg(1, 4 * m, m as usize, 12));
        let c = t.counts();
        assert_eq!((c.holes, c.reordered, c.retransmitted), (1, 0, 1));
        // An original overtaken by later frames keeps its own old timestamp.
        t.note(&seg(1, 9 * m, m as usize, 13));
        t.note(&seg(1, 8 * m, m as usize, 12));
        let c = t.counts();
        assert_eq!((c.holes, c.reordered, c.retransmitted), (2, 1, 1));
    }

    #[test]
    fn splitting_a_hole_cannot_grow_the_list_past_its_cap() {
        let mut t = TcpSeq::default();
        t.note(&seg(1, 0, 1, 1));
        // One huge hole, then one-byte segments at every other offset inside it.
        t.note(&seg(1, 1_000_001, 1, 1));
        for k in 0..5_000u32 {
            t.note(&seg(1, 2 + 2 * k, 1, 1));
            assert!(t.flows[0].holes.len() <= TCP_HOLES);
        }
        assert_eq!(t.counts().reordered, 5_000);
    }

    #[test]
    fn tcp_wraps_and_ignores_pure_acks() {
        let mut t = TcpSeq::default();
        t.note(&seg(1, u32::MAX - 99, 100, 1));
        t.note(&seg(1, 0, 100, 1));
        t.note(&seg(1, 100, 0, 1));
        assert_eq!(t.counts(), TcpCounts::default());
    }
}
