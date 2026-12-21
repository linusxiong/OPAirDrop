//! `awdld` — the process that owns the radio.
//!
//! # Why this is a separate program
//!
//! It needs `CAP_NET_RAW` (an `AF_PACKET` socket) and `CAP_NET_ADMIN` (creating a TUN
//! interface). An Android app has neither. The predecessor solved this by running its
//! whole data plane through `su -c app_process`, which meant the protocol lived in a
//! process nobody could debug with a debugger.
//!
//! This binary takes the opposite division: it knows how to move an IPv6 packet between a
//! tunnel and a radio and nothing else. Everything about AirDrop — the request, the plist,
//! the archive — happens on the far side of the tunnel, in the app, where a normal
//! process can bind a socket.
//!
//! ```text
//!   app process                     this process (root)
//!   ┌──────────────────┐            ┌──────────────────────┐
//!   │ airdrop protocol │            │ awdl                 │
//!   │ ServerSocket 8770│            │  tun <-> radio       │
//!   └────────┬─────────┘            └──────────┬───────────┘
//!            │  fd: awdltun0                    │ fd: wondertap0
//!            └──────────────────────────────────┘
//! ```
//!
//! # Usage
//!
//! ```text
//!   awdld [--iface wondertap0] [--tun awdltun0] [--name HOST]
//!         [--channel 149] [--rate 36] [--uid N] [--burst N] [--no-live] [--quiet]
//! ```
//!
//! `--uid` names the process the tunnel belongs to. It is what the policy rule that makes
//! `fe80::` reachable is keyed on, and without it the tunnel is addressed but unreachable.
//!
//! `--burst` sets how many availability windows of one slot a small packet is repeated
//! into, one AW apart. Four is the default and four is what the predecessor measured; the
//! switch exists so the number can be swept on a live link, where a run at one copy and a
//! run at eight say different things about why the peer is missing.
//!
//! It prints `TUN_READY name=... ll=...` once the tunnel has an address, and a status line
//! every five seconds after that.
//!
//! ```text
//!   awdld modcheck [--loaded /proc/modules] [--kallsyms /proc/kallsyms]
//!         [--ref-dir DIR]... [--provides MODULE.ko]... MODULE.ko...
//! ```
//!
//! is a different program sharing the file: it predicts from the phone's own modules
//! whether ours will load, prints `MODCHECK …` lines and exits (`--list` adds every
//! failing symbol, not only the first). So is
//!
//! ```text
//!   awdld abidump [--loaded /proc/modules] [--kallsyms /proc/kallsyms]
//!         [--ref-dir DIR]... [--names FILE]... [--] [MODULE.ko]...
//! ```
//!
//! which writes the same evidence down as a checksummed table (`ABIDUMP …`) for the names
//! listed in `--names` files and imported by the modules given, so a pack can be checked
//! against a phone offline. See `opairdrop_awdl::modcheck`.

/// The app's package name, as the stack script's `APP=` spells it (a unit test keeps the
/// two equal). The SM8850 branch installs as its own package so it can sit beside upstream.
const APP_PACKAGE: &str = "com.oshare.airdrop.sm8850";

/// Whether a `/proc/<pid>/cmdline` is the app's main process: the package name exactly,
/// NUL-terminated, so neither `…:service` processes nor a longer package name match.
fn is_app_cmdline(cmdline: &[u8]) -> bool {
    cmdline.len() > APP_PACKAGE.len()
        && cmdline.starts_with(APP_PACKAGE.as_bytes())
        && cmdline[APP_PACKAGE.len()] == 0
}

#[cfg(test)]
mod app_identity_tests {
    use super::{is_app_cmdline, APP_PACKAGE};

    #[test]
    fn matches_only_the_main_process_of_this_package() {
        assert!(is_app_cmdline(b"com.oshare.airdrop.sm8850\0"));
        assert!(!is_app_cmdline(b"com.oshare.airdrop.sm8850:remote\0"));
        assert!(!is_app_cmdline(b"com.oshare.airdrop\0"));
        assert!(!is_app_cmdline(b"com.oshare.airdrop.sm8850x\0"));
        assert!(!is_app_cmdline(b""));
    }

    #[test]
    fn agrees_with_the_stack_script() {
        let script = include_str!("../../../../tools/awdl-stack.sh");
        let app = script
            .lines()
            .find_map(|l| l.strip_prefix("APP="))
            .expect("APP= in tools/awdl-stack.sh");
        assert_eq!(app.trim(), APP_PACKAGE);
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn main() {
    modcheck_if_asked();
    device::run();
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn main() {
    modcheck_if_asked();
    eprintln!("awdld: this binary needs AF_PACKET and a TUN device; build it for Android or Linux");
    std::process::exit(1);
}

/// `awdld modcheck …` runs the module pre-check and exits before anything opens a socket:
/// the stack script calls it while Wi-Fi still belongs to the factory driver. It lives in
/// this binary because this binary already ships next to the modules it judges.
/// `awdld abidump …` is its read-only sibling and is dispatched the same way, so a host
/// build can run both.
fn modcheck_if_asked() {
    let command = std::env::args_os().nth(1);
    let run = match command.as_deref().and_then(std::ffi::OsStr::to_str) {
        Some("modcheck") => opairdrop_awdl::modcheck::run::<_, _, std::io::StdoutLock<'_>>,
        Some("abidump") => opairdrop_awdl::modcheck::abidump::<_, _, std::io::StdoutLock<'_>>,
        _ => return,
    };
    let code = run(std::env::args_os().skip(2), &mut std::io::stdout().lock());
    std::process::exit(code);
}

/// Platform-independent CLI & control-channel parsers (compiled and unit-tested on all hosts).
#[cfg_attr(not(any(target_os = "linux", target_os = "android")), allow(dead_code))]
mod cli {
    use opairdrop_awdl::SOCIAL_CHANNEL;

    #[derive(Debug, PartialEq, Eq)]
    pub struct Args {
        pub iface: String,
        pub tun: String,
        pub name: String,
        pub channel: u8,
        pub channel_given: bool,
        pub rate: u8,
        pub uid: Option<u32>,
        pub burst: Option<u8>,
        /// Zero-window parking lead in TU before a peer departure; 0 turns it off.
        pub ack_park_tu: u8,
        pub ctl: Option<String>,
        pub no_live: bool,
        pub he80: bool,
        pub tx_addba: bool,
        pub wonder_ven: Option<String>,
        pub wifi_if: String,
        pub rate_wide: String,
        pub rate_busy_bytes: u64,
        /// Optional path to `awdl-stack.sh` for in-process zero-`su` dormant sleep/wake.
        pub stack_script: Option<String>,
        pub quiet: bool,
        /// Receive buffer of the raw socket, in MiB (1-64). Default 4, the value before the
        /// flag existed.
        pub rcvbuf_mb: u16,
        /// Receive coalescing: at most this many TCP segments per tunnel write (2-64);
        /// 0 or 1 is off and opens the tunnel exactly as before the flag existed.
        pub rx_gro: u16,
    }

    impl Args {
        pub fn with_default_name(name: String) -> Self {
            Args {
                iface: "wondertap0".into(),
                tun: "awdltun0".into(),
                name,
                channel: SOCIAL_CHANNEL,
                channel_given: false,
                rate: 36,
                uid: None,
                burst: None,
                ack_park_tu: 6,
                ctl: None,
                no_live: false,
                he80: false,
                tx_addba: false,
                wonder_ven: None,
                wifi_if: "wonder0".into(),
                rate_wide: "2 2 1 2 9".into(),
                rate_busy_bytes: 32_768,
                stack_script: None,
                quiet: false,
                rcvbuf_mb: 4,
                rx_gro: DEFAULT_RX_GRO,
            }
        }
    }

    /// Off until the device A/B has run: the merged packet shape is proven on a host
    /// kernel and read in the device kernel's source, not yet seen on the phone. The arm
    /// to test is 16 (`files/rx-gro`, see `awdl-stack.sh`), not the 47 that fill 64 KB:
    /// 96 % of the per-write saving measured on a host kernel (0.26 against 0.15 µs per
    /// segment), while an ACK of a merged packet still keeps 62 % of an XNU sender's
    /// slow-start credit (its per-ACK cap is ten segments; at 47 it keeps 21 %), and a
    /// refused or pruned write is a third the size.
    pub const DEFAULT_RX_GRO: u16 = 0;

    /// `InCsumErrors` from the `Tcp:` rows of `/proc/net/snmp`.
    pub fn tcp_in_csum_errors(snmp: &str) -> Option<u64> {
        let mut rows = snmp.lines().filter(|l| l.starts_with("Tcp:"));
        let names = rows.next()?;
        let values = rows.next()?;
        names
            .split_whitespace()
            .zip(values.split_whitespace())
            .find(|(name, _)| *name == "InCsumErrors")
            .and_then(|(_, value)| value.parse().ok())
    }

    /// Whether `TcpInCsumErrors` rose by more than the segments coalescing already knew
    /// were bad (each written alone, each counted once by the kernel) while merged packets
    /// were being written: then something merged was refused by the kernel's own check,
    /// and coalescing has to stop. System-wide, so another interface's errors can trip it
    /// too; that errs towards off.
    pub fn merged_csum_errors(
        errors: (u64, u64),
        merged_writes: (u64, u64),
        known_bad: (u64, u64),
    ) -> Option<u64> {
        let rose = errors.1.saturating_sub(errors.0);
        let expected = known_bad.1.saturating_sub(known_bad.0);
        (merged_writes.1 > merged_writes.0 && rose > expected).then_some(rose - expected)
    }

    /// Whether receive coalescing may be asked for, for the life of the process.
    ///
    /// Process-level because the link is rebuilt on every wake: a kernel that refused a
    /// merged packet's header once (`EINVAL`) will refuse it again, and each refusal
    /// costs a replay.
    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub struct GroPolicy {
        cap: u16,
        refused: bool,
    }

    impl GroPolicy {
        /// Coalescing up to `cap` segments; 0 or 1 is off.
        pub fn new(cap: u16) -> Self {
            GroPolicy {
                cap,
                refused: false,
            }
        }

        /// The cap to open the next link with; 0 means a plain tunnel.
        pub fn cap(&self) -> u16 {
            if self.refused || self.cap <= 1 {
                0
            } else {
                self.cap
            }
        }

        /// Record that coalescing must stop for this process: the kernel refused a merged
        /// packet's header, or its checksum count rose while merging. True the first
        /// time, when the caller should say so.
        pub fn refuse(&mut self) -> bool {
            let first = !self.refused && self.cap() > 0;
            self.refused = true;
            first
        }
    }

    pub fn parse_args_from<I, S>(iter: I, default_name: String) -> Result<Args, String>
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut args = Args::with_default_name(default_name);
        let mut it = iter.into_iter();
        while let Some(flag) = it.next() {
            match flag.as_ref() {
                "--iface" => {
                    args.iface = it
                        .next()
                        .ok_or("--iface needs a value")?
                        .as_ref()
                        .to_string()
                }
                "--tun" => args.tun = it.next().ok_or("--tun needs a value")?.as_ref().to_string(),
                "--name" => {
                    args.name = it
                        .next()
                        .ok_or("--name needs a value")?
                        .as_ref()
                        .to_string()
                }
                "--channel" => {
                    args.channel = it
                        .next()
                        .ok_or("--channel needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--channel is not a number")?;
                    args.channel_given = true;
                }
                "--rate" => {
                    args.rate = it
                        .next()
                        .ok_or("--rate needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--rate is not a number")?;
                }
                "--uid" => {
                    args.uid = Some(
                        it.next()
                            .ok_or("--uid needs a value")?
                            .as_ref()
                            .parse()
                            .map_err(|_| "--uid is not a number")?,
                    );
                }
                "--quiet" => args.quiet = true,
                "--no-live" => args.no_live = true,
                "--he80" => args.he80 = true,
                "--tx-addba" => args.tx_addba = true,
                "--wonder-ven" => {
                    args.wonder_ven = Some(
                        it.next()
                            .ok_or("--wonder-ven needs a value")?
                            .as_ref()
                            .to_string(),
                    );
                }
                "--wifi-if" => {
                    args.wifi_if = it
                        .next()
                        .ok_or("--wifi-if needs a value")?
                        .as_ref()
                        .to_string();
                }
                "--rate-wide" => {
                    args.rate_wide = it
                        .next()
                        .ok_or("--rate-wide needs a value")?
                        .as_ref()
                        .to_string();
                }
                "--rate-busy-bytes" => {
                    args.rate_busy_bytes = it
                        .next()
                        .ok_or("--rate-busy-bytes needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--rate-busy-bytes is not a number")?;
                }
                "--stack-script" => {
                    args.stack_script = Some(
                        it.next()
                            .ok_or("--stack-script needs a value")?
                            .as_ref()
                            .to_string(),
                    );
                }
                "--ctl" => {
                    args.ctl = Some(it.next().ok_or("--ctl needs a value")?.as_ref().to_string())
                }
                "--burst" => {
                    args.burst = Some(
                        it.next()
                            .ok_or("--burst needs a value")?
                            .as_ref()
                            .parse()
                            .map_err(|_| "--burst is not a number")?,
                    );
                }
                "--ack-park-tu" => {
                    args.ack_park_tu = it
                        .next()
                        .ok_or("--ack-park-tu needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--ack-park-tu is not a number")?;
                }
                "--rcvbuf-mb" => {
                    let mb: u16 = it
                        .next()
                        .ok_or("--rcvbuf-mb needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--rcvbuf-mb is not a number")?;
                    if !(1..=64).contains(&mb) {
                        return Err("--rcvbuf-mb must be 1-64".into());
                    }
                    args.rcvbuf_mb = mb;
                }
                "--rx-gro" => {
                    let n: u16 = it
                        .next()
                        .ok_or("--rx-gro needs a value")?
                        .as_ref()
                        .parse()
                        .map_err(|_| "--rx-gro is not a number")?;
                    if n > 64 {
                        return Err("--rx-gro must be 0-64".into());
                    }
                    args.rx_gro = n;
                }
                other => return Err(format!("unknown argument {other}")),
            }
        }
        Ok(args)
    }

    /// What the user wants the radio to be doing.
    #[derive(Clone, Copy, PartialEq, Eq, Debug)]
    pub enum Want {
        Share,
        Exclusive,
    }

    impl Want {
        pub fn parse(text: &str) -> Option<Want> {
            match text.trim() {
                "share" => Some(Want::Share),
                "exclusive" => Some(Want::Exclusive),
                _ => None,
            }
        }

        #[cfg(any(target_os = "linux", target_os = "android"))]
        pub fn word(self) -> &'static str {
            match self {
                Want::Share => "share",
                Want::Exclusive => "exclusive",
            }
        }

        #[cfg(any(target_os = "linux", target_os = "android"))]
        pub fn svc_arg(self) -> &'static str {
            match self {
                Want::Share => "enable",
                Want::Exclusive => "enable",
            }
        }
    }

    /// Power-state command written to `<ctl>/power-req` as `sleep <seq>` or `wake <seq>`.
    #[derive(Clone, Copy, PartialEq, Eq, Debug)]
    pub enum PowerCmd {
        Sleep,
        Wake,
    }

    #[derive(Clone, Copy, PartialEq, Eq, Debug)]
    pub struct PowerReq {
        pub cmd: PowerCmd,
        pub seq: u64,
    }

    impl PowerReq {
        pub fn parse(text: &str) -> Option<PowerReq> {
            let mut parts = text.split_whitespace();
            let cmd = match parts.next()? {
                "sleep" => PowerCmd::Sleep,
                "wake" => PowerCmd::Wake,
                _ => return None,
            };
            let seq: u64 = parts.next()?.parse().ok()?;
            if seq == 0 || parts.next().is_some() {
                return None;
            }
            Some(PowerReq { cmd, seq })
        }
    }

    /// Parse the `link-freq` note (MHz) into an AWDL channel number.
    pub fn channel_from_note(text: &str) -> Option<u8> {
        let mhz: u16 = text.trim().parse().ok()?;
        opairdrop_awdl::frame::channel_of_mhz(mhz)
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn parse_args_defaults() {
            let args = parse_args_from::<[&str; 0], &str>([], "TestHost".into()).unwrap();
            assert_eq!(args.iface, "wondertap0");
            assert_eq!(args.tun, "awdltun0");
            assert_eq!(args.name, "TestHost");
            assert_eq!(args.channel, SOCIAL_CHANNEL);
            assert!(!args.channel_given);
            assert_eq!(args.rate, 36);
            assert_eq!(args.uid, None);
            assert_eq!(args.burst, None);
            assert_eq!(args.ack_park_tu, 6);
            assert_eq!(args.ctl, None);
            assert_eq!(args.stack_script, None);
            assert!(!args.he80);
            assert!(!args.tx_addba);
            assert!(!args.no_live);
            assert!(!args.quiet);
            assert_eq!(args.rcvbuf_mb, 4);
            assert_eq!(args.rx_gro, 0, "off until the device A/B");
        }

        #[test]
        fn the_kernels_checksum_counter_is_read_and_judged() {
            let snmp = "Ip: Forwarding DefaultTTL\nIp: 1 64\n\
                        Tcp: RtoAlgorithm RtoMin InSegs InErrs InCsumErrors\n\
                        Tcp: 1 200 123456 7 42\nUdp: InDatagrams\nUdp: 5\n";
            assert_eq!(tcp_in_csum_errors(snmp), Some(42));
            assert_eq!(tcp_in_csum_errors("Tcp: InSegs\nTcp: 5\n"), None);
            assert_eq!(tcp_in_csum_errors(""), None);
            // Rose by exactly the bad segments passed on alone: expected.
            assert_eq!(merged_csum_errors((10, 12), (5, 9), (3, 5)), None);
            // Rose by more while merging: off.
            assert_eq!(merged_csum_errors((10, 13), (5, 9), (3, 5)), Some(1));
            // Rose with no merged writes in the interval: not ours to judge.
            assert_eq!(merged_csum_errors((10, 20), (9, 9), (3, 3)), None);
        }

        #[test]
        fn a_refused_gso_header_keeps_coalescing_off_for_every_later_link() {
            let mut policy = GroPolicy::new(
                parse_args_from(["--rx-gro", "47"], "H".into())
                    .unwrap()
                    .rx_gro,
            );
            assert_eq!(policy.cap(), 47);
            assert!(policy.refuse(), "said once");
            assert!(!policy.refuse());
            // What the wake-time `open_link` is given from then on.
            assert_eq!(policy.cap(), 0);
            assert_eq!(policy.cap(), 0);
            assert_eq!(GroPolicy::new(0).cap(), 0);
            assert_eq!(GroPolicy::new(1).cap(), 0);
            assert!(
                !GroPolicy::new(0).refuse(),
                "nothing to say when it was off"
            );
        }

        #[test]
        fn parse_args_full_android_invocation() {
            let argv = [
                "--uid",
                "10415",
                "--name",
                "OnePlus 13",
                "--he80",
                "--tx-addba",
                "--wonder-ven",
                "/data/user/0/com.oshare.airdrop.sm8850/files/kernel/wonder-ven",
                "--wifi-if",
                "wonder0",
                "--rate-wide",
                "2 2 1 2 9",
                "--rate-busy-bytes",
                "65536",
                "--burst",
                "4",
                "--ack-park-tu",
                "0",
                "--ctl",
                "/data/data/com.oshare.airdrop.sm8850/files",
                "--stack-script",
                "/data/user/0/com.oshare.airdrop.sm8850/files/kernel/awdl-stack.sh",
                "--channel",
                "149",
                "--rcvbuf-mb",
                "16",
                "--rx-gro",
                "0",
            ];
            let args = parse_args_from(argv, "Default".into()).unwrap();
            assert_eq!(args.rcvbuf_mb, 16);
            assert_eq!(args.rx_gro, 0);
            assert_eq!(args.uid, Some(10415));
            assert_eq!(args.name, "OnePlus 13");
            assert!(args.he80);
            assert!(args.tx_addba);
            assert_eq!(args.rate_busy_bytes, 65536);
            assert_eq!(args.burst, Some(4));
            assert_eq!(args.ack_park_tu, 0);
            assert_eq!(
                args.ctl.as_deref(),
                Some("/data/data/com.oshare.airdrop.sm8850/files")
            );
            assert_eq!(
                args.stack_script.as_deref(),
                Some("/data/user/0/com.oshare.airdrop.sm8850/files/kernel/awdl-stack.sh")
            );
            assert_eq!(args.channel, 149);
            assert!(args.channel_given);
        }

        #[test]
        fn parse_args_rejects_invalid_and_missing_values() {
            assert!(parse_args_from(["--unknown"], "H".into()).is_err());
            assert!(parse_args_from(["--uid"], "H".into()).is_err());
            assert!(parse_args_from(["--uid", "abc"], "H".into()).is_err());
            assert!(parse_args_from(["--burst", "999"], "H".into()).is_err());
            assert!(parse_args_from(["--stack-script"], "H".into()).is_err());
            assert!(parse_args_from(["--rcvbuf-mb", "0"], "H".into()).is_err());
            assert!(parse_args_from(["--rcvbuf-mb", "65"], "H".into()).is_err());
            assert!(parse_args_from(["--rcvbuf-mb"], "H".into()).is_err());
            assert!(parse_args_from(["--rx-gro", "65"], "H".into()).is_err());
            assert!(parse_args_from(["--rx-gro", "x"], "H".into()).is_err());
        }

        #[test]
        fn parse_want_variants() {
            assert_eq!(Want::parse("share\n"), Some(Want::Share));
            assert_eq!(Want::parse("  exclusive  "), Some(Want::Exclusive));
            assert_eq!(Want::parse(""), None);
            assert_eq!(Want::parse("auto"), None);
        }

        #[test]
        fn parse_power_req_valid_and_invalid() {
            assert_eq!(
                PowerReq::parse("sleep 42\n"),
                Some(PowerReq {
                    cmd: PowerCmd::Sleep,
                    seq: 42
                })
            );
            assert_eq!(
                PowerReq::parse("  wake   1765432100001  "),
                Some(PowerReq {
                    cmd: PowerCmd::Wake,
                    seq: 1765432100001
                })
            );
            assert_eq!(PowerReq::parse("sleep 0"), None);
            assert_eq!(PowerReq::parse("sleep"), None);
            assert_eq!(PowerReq::parse("sleep 1 extra"), None);
            assert_eq!(PowerReq::parse("reboot 5"), None);
            assert_eq!(PowerReq::parse(""), None);
        }

        #[test]
        fn parse_channel_from_note() {
            assert_eq!(channel_from_note("5745\n"), Some(149));
            assert_eq!(channel_from_note("5220"), Some(44));
            assert_eq!(channel_from_note("2437"), Some(6));
            assert_eq!(channel_from_note("not-a-freq"), None);
        }
    }
}

/// Send-path load over one status interval, printed as its own `TXLOOP` line.
///
/// `STAT` says what crossed the link; it cannot say whether this loop is what limits a
/// send. Three figures can: how much of the interval the loop spent working rather than
/// blocked in `poll`, how many packets each flush found waiting, and how often the radio
/// pushed back. A loop near 100 % busy with a long queue and no backpressure is the
/// limit; a mostly idle loop, or one held up by backpressure, is not.
#[cfg_attr(not(any(target_os = "linux", target_os = "android")), allow(dead_code))]
mod txloop {
    /// Accumulates one interval; [`TxLoop::take_line`] prints it and starts the next.
    #[derive(Debug, Default)]
    pub struct TxLoop {
        idle_us: u64,
        queue_sum: u64,
        queue_n: u64,
        queue_max: usize,
        backpressured: u64,
    }

    impl TxLoop {
        /// Time spent blocked in a `poll` that was allowed to sleep. A zero-timeout
        /// poll is only issued when work is pending, so it counts as busy.
        pub fn note_idle(&mut self, us: u64) {
            self.idle_us += us;
        }

        /// The TX queue as one flush found it, and whether that flush ended on radio
        /// backpressure.
        pub fn note_flush(&mut self, queued: usize, backpressured: bool) {
            self.queue_sum += queued as u64;
            self.queue_n += 1;
            self.queue_max = self.queue_max.max(queued);
            if backpressured {
                self.backpressured += 1;
            }
        }

        /// `TXLOOP busy=<%> txq=<avg>/<max> txbp=<flushes ended by backpressure>`
        /// over `interval_us`, then reset.
        pub fn take_line(&mut self, interval_us: u64) -> String {
            let busy = (self.idle_us.min(interval_us) * 100)
                .checked_div(interval_us)
                .map_or(0, |idle| 100 - idle);
            let avg = self.queue_sum.checked_div(self.queue_n).unwrap_or(0);
            let line = format!(
                "TXLOOP busy={busy}% txq={avg}/{} txbp={}",
                self.queue_max, self.backpressured
            );
            *self = Self::default();
            line
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn an_interval_reports_busy_share_queue_and_backpressure_then_resets() {
            let mut t = TxLoop::default();
            t.note_idle(1_250_000);
            t.note_flush(10, false);
            t.note_flush(30, true);
            t.note_flush(2, false);
            assert_eq!(t.take_line(5_000_000), "TXLOOP busy=75% txq=14/30 txbp=1");
            assert_eq!(t.take_line(5_000_000), "TXLOOP busy=100% txq=0/0 txbp=0");
        }

        #[test]
        fn idle_beyond_the_interval_reads_as_zero_busy_not_an_underflow() {
            let mut t = TxLoop::default();
            t.note_idle(7_000_000);
            assert_eq!(t.take_line(5_000_000), "TXLOOP busy=0% txq=0/0 txbp=0");
            assert_eq!(t.take_line(0), "TXLOOP busy=0% txq=0/0 txbp=0");
        }
    }
}

/// The decisions of the rate controller (`device::RateController`) that do not touch the
/// device, so a host test can check them.
#[cfg_attr(not(any(target_os = "linux", target_os = "android")), allow(dead_code))]
mod ratectl {
    /// The firmware ADDBA kick that goes with widening the vdev.
    ///
    /// The kick makes the firmware send an ADDBA request to the peer at once. Sent while the
    /// believed map has the peer on another channel, the request is lost and the firmware's
    /// retry is seconds away, so a transfer's start runs without aggregation for that long.
    /// So the kick waits for the peer's window. (Upstream cyan-lamp 3faef7d, kept on its
    /// sm8850 branch in 11b5a19 for the SM8850 driver.)
    #[derive(Debug, Default)]
    pub struct AddbaKick {
        pending: bool,
    }

    impl AddbaKick {
        /// The vdev was just widened: kick now when the peer is listening, or remember it.
        pub fn on_wide(&mut self, window_open: bool) -> bool {
            self.pending = !window_open;
            window_open
        }

        /// Every loop turn: a remembered kick goes out once the peer's window opens.
        pub fn on_turn(&mut self, window_open: bool) -> bool {
            if self.pending && window_open {
                self.pending = false;
                return true;
            }
            false
        }

        /// The vdev went narrow or the link went away: nothing is owed any more.
        pub fn cancel(&mut self) {
            self.pending = false;
        }
    }

    /// Whether one tick's traffic is an outbound transfer: more out than in, and busy.
    pub fn outbound(rx_delta: u64, tx_delta: u64, busy_bytes: u64) -> bool {
        tx_delta > rx_delta && tx_delta >= busy_bytes
    }

    /// Whether a wide vdev that went quiet is re-applied (narrow, then wide) on this tick.
    ///
    /// Only after an outbound transfer stalled outright: the second quiet tick, our
    /// channel in at least ten of the peer's sixteen slots, this wide period having carried
    /// an outbound transfer, and nothing at all moving either way this tick. Re-applying
    /// during a receive, whose quiet ticks are the sender's own pauses, interrupted the
    /// incoming transfer with a narrow vdev. (Upstream cyan-lamp 74ac636, kept on its
    /// sm8850 branch.)
    pub fn recover_wide_due(
        quiet_ticks: u32,
        slots_149: usize,
        tx_active: bool,
        rx_delta: u64,
        tx_delta: u64,
    ) -> bool {
        quiet_ticks == 2 && slots_149 >= 10 && tx_active && rx_delta == 0 && tx_delta == 0
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn the_kick_waits_for_the_peers_window_and_goes_once() {
            let mut k = AddbaKick::default();
            assert!(k.on_wide(true), "the peer is listening: now");
            assert!(!k.on_turn(true), "and only once");

            assert!(!k.on_wide(false), "the peer is away: not now");
            assert!(!k.on_turn(false));
            assert!(k.on_turn(true), "the window opened");
            assert!(!k.on_turn(true));

            assert!(!k.on_wide(false));
            k.cancel();
            assert!(
                !k.on_turn(true),
                "went narrow before the window: nothing owed"
            );
        }

        #[test]
        fn only_a_stalled_outbound_transfer_is_re_widened() {
            let busy = 32 * 1024;
            assert!(outbound(1_000, 4 * busy, busy));
            assert!(!outbound(4 * busy, busy, busy), "a receive with its acks");
            assert!(!outbound(0, busy - 1, busy));

            assert!(recover_wide_due(2, 16, true, 0, 0));
            assert!(!recover_wide_due(2, 16, false, 0, 0), "a receive pausing");
            assert!(!recover_wide_due(2, 16, true, 0, 120), "acks still moving");
            assert!(!recover_wide_due(2, 16, true, 300, 0));
            assert!(!recover_wide_due(1, 16, true, 0, 0), "first quiet tick");
            assert!(!recover_wide_due(3, 16, true, 0, 0), "once per quiet run");
            assert!(!recover_wide_due(2, 9, true, 0, 0), "peer mostly away");
        }
    }
}

/// Where the station is, read from `iw` (pure, so a host test can check it).
///
/// Two shapes of `iw dev wlan0 info` exist on our phones while associated with Wi-Fi 7 MLO:
/// no `channel` line at all (the 15T, 2026-12-14; `iw dev wlan0 link` still has `freq:`), or
/// one `channel N (F MHz), width: W MHz` line per link under `MLD with links` (report B: 2462
/// and 5220). The one reported is the one that matters for coexistence, by the rule the app's
/// `StaBand.pickLink` and the script's `pick_sta_link` use too (all three tests read the cases
/// from tools/testdata/sta-link-pick.txt): a link that time-shares with AWDL on 5745 (5 GHz,
/// 5000-5924 MHz, not 5745) first; then a 5745 link narrower than 80 MHz (RadioSession's
/// narrow-149 conflict; 80 MHz or wider, or a width not known, is not a conflict); else the
/// first link. 6 GHz starts at 5935 MHz (channel 2) and is not counted as time-sharing here.
#[cfg_attr(not(any(target_os = "linux", target_os = "android")), allow(dead_code))]
mod stainfo {
    /// One link: its frequency, and its width in MHz (0 when the output does not say).
    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub struct Link {
        pub mhz: u16,
        pub width: u16,
    }

    /// Every link in `iw dev <if> info`, in the order printed.
    pub fn info_links(text: &str) -> Vec<Link> {
        text.lines()
            .filter_map(|line| {
                let rest = line.trim().strip_prefix("channel ")?;
                // `44 (5220 MHz), width: 160 MHz, ...` -> 5220, 160
                let mhz = rest
                    .split('(')
                    .nth(1)?
                    .split_whitespace()
                    .next()?
                    .parse()
                    .ok()?;
                let width = rest
                    .split("width:")
                    .nth(1)
                    .and_then(|w| w.split_whitespace().next())
                    .and_then(|w| w.parse().ok())
                    .unwrap_or(0);
                Some(Link { mhz, width })
            })
            .collect()
    }

    /// Associated (an `ssid` line) but no channel line: the case `iw dev <if> link` answers.
    pub fn associated_without_channel(text: &str) -> bool {
        text.lines().any(|l| l.trim_start().starts_with("ssid "))
            && !text.lines().any(|l| l.trim_start().starts_with("channel "))
    }

    /// Every `freq:` of `iw dev <if> link` when it says `Connected to` (no widths there).
    pub fn link_links(text: &str) -> Vec<Link> {
        if !text.contains("Connected to") {
            return Vec::new();
        }
        text.lines()
            .filter_map(|line| {
                let rest = line.trim().strip_prefix("freq:")?.trim();
                let mhz = rest.split('.').next()?.parse().ok()?;
                Some(Link { mhz, width: 0 })
            })
            .collect()
    }

    /// 5 GHz, not 5745: AWDL on 5745 shares the radio with it.
    pub fn time_shares(mhz: u16) -> bool {
        (5000..5925).contains(&mhz) && mhz != 5745
    }

    /// The link to report, by the rule above.
    pub fn pick(links: &[Link]) -> Option<u16> {
        links
            .iter()
            .find(|l| time_shares(l.mhz))
            .or_else(|| {
                links
                    .iter()
                    .find(|l| l.mhz == 5745 && l.width > 0 && l.width < 80)
            })
            .or_else(|| links.first())
            .map(|l| l.mhz)
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        fn l(mhz: u16, width: u16) -> Link {
            Link { mhz, width }
        }

        const REPORT_B: &str =
            "Interface wlan0\n\tifindex 47\n\tssid X\n\ttype managed\n\twiphy 0\n\
            \tMLD with links:\n\t - link ID  0 link addr 02:00:00:00:00:01\n\
            \t   channel 11 (2462 MHz), width: 20 MHz, center1: 2462 MHz\n\
            \t - link ID  1 link addr 02:00:00:00:00:02\n\
            \t   channel 44 (5220 MHz), width: 160 MHz, center1: 5250 MHz\n";

        /// The shared table, the one file the app's RadioSessionIwTest and the script's
        /// AwdlStackScriptTest read too: `<MHz>/<width> ... -> <MHz>` per case.
        const SHARED_TABLE: &str = include_str!("../../../../tools/testdata/sta-link-pick.txt");

        fn shared_rows() -> Vec<(Vec<Link>, u16)> {
            SHARED_TABLE
                .lines()
                .map(str::trim)
                .filter(|line| !line.is_empty() && !line.starts_with('#'))
                .map(|line| {
                    let (links, want) = line.split_once("->").expect("a case has `->`");
                    let links = links
                        .split_whitespace()
                        .map(|link| {
                            let (mhz, width) = link.split_once('/').expect("<MHz>/<width>");
                            l(mhz.parse().expect("MHz"), width.parse().expect("width"))
                        })
                        .collect();
                    (links, want.trim().parse().expect("the answer"))
                })
                .collect()
        }

        #[test]
        fn the_shared_case_table() {
            let rows = shared_rows();
            assert!(rows.len() >= 9, "{} cases", rows.len());
            for (links, want) in &rows {
                assert_eq!(pick(links), Some(*want), "{links:?}");
            }
            assert_eq!(pick(&[]), None);
            assert!(!time_shares(5935), "6 GHz channel 2");
            assert!(time_shares(5885), "5 GHz channel 177");
        }

        /// The station's `iw dev wlan0 link` in the shapes phones print it (the 15T: one
        /// `Connected to` block per MLO link), with what every reader must take from it -- the
        /// file the script's and the app's tests read too.
        const IW_LINK_CASES: &str = include_str!("../../../../tools/testdata/iw-link-cases.txt");

        fn iw_link_fixture(name: &str) -> &'static str {
            match name {
                "iw-link/15t-mlo-5180-6455.txt" => {
                    include_str!("../../../../tools/testdata/iw-link/15t-mlo-5180-6455.txt")
                }
                "iw-link/15t-5180.txt" => {
                    include_str!("../../../../tools/testdata/iw-link/15t-5180.txt")
                }
                "iw-link/15t-6455.txt" => {
                    include_str!("../../../../tools/testdata/iw-link/15t-6455.txt")
                }
                "iw-link/iw6-mlo-link-n.txt" => {
                    include_str!("../../../../tools/testdata/iw-link/iw6-mlo-link-n.txt")
                }
                "iw-link/not-connected.txt" => {
                    include_str!("../../../../tools/testdata/iw-link/not-connected.txt")
                }
                other => panic!("no fixture {other}"),
            }
        }

        #[test]
        fn every_shape_of_iw_link_picks_the_link_that_counts() {
            let mut n = 0;
            for line in IW_LINK_CASES.lines().map(str::trim) {
                if line.is_empty() || line.starts_with('#') {
                    continue;
                }
                let (file, want) = line.split_once("->").expect("a case has `->`");
                let pick_want: u16 = want
                    .split_whitespace()
                    .find_map(|w| w.strip_prefix("pick="))
                    .expect("pick=")
                    .parse()
                    .expect("MHz");
                let got = pick(&link_links(iw_link_fixture(file.trim()))).unwrap_or(0);
                assert_eq!(got, pick_want, "{file}");
                n += 1;
            }
            assert!(n >= 5, "{n} cases");
        }

        #[test]
        fn report_b_and_the_shapes_of_iw() {
            assert_eq!(info_links(REPORT_B), vec![l(2462, 20), l(5220, 160)]);
            assert_eq!(pick(&info_links(REPORT_B)), Some(5220));
            assert!(!associated_without_channel(REPORT_B));
            let one = "Interface wlan0\n\tssid X\n\tchannel 5 (5975 MHz), width: 160 MHz\n";
            assert_eq!(pick(&info_links(one)), Some(5975));
            // MLO on 5 GHz + 6 GHz (the 15T with 6 GHz enabled), the 6 GHz link printed first:
            // `sta=` names the 5 GHz one, the one that time-shares with AWDL.
            let five_six = "Interface wlan0\n\tssid X\n\ttype managed\n\tMLD with links:\n\
                \t - link ID  0 link addr 02:00:00:00:00:01\n\
                \t   channel 109 (6455 MHz), width: 320 MHz, center1: 6425 MHz\n\
                \t - link ID  1 link addr 02:00:00:00:00:02\n\
                \t   channel 36 (5180 MHz), width: 160 MHz, center1: 5250 MHz\n";
            assert_eq!(info_links(five_six), vec![l(6455, 320), l(5180, 160)]);
            assert_eq!(pick(&info_links(five_six)), Some(5180));
            let info = "Interface wlan0\n\tifindex 148\n\tssid X\n\ttype managed\n\twiphy 35\n";
            assert!(associated_without_channel(info));
            assert!(info_links(info).is_empty());
            assert!(!associated_without_channel(
                "Interface wlan0\n\ttype managed\n"
            ));
            let link = "Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n\
                \tLink 0 BSSID 02:00:00:00:00:03\n\t\tfreq: 2462.0\n\
                \tLink 1 BSSID 02:00:00:00:00:04\n\t\tfreq: 5220.0\n";
            assert_eq!(link_links(link), vec![l(2462, 0), l(5220, 0)]);
            assert_eq!(pick(&link_links(link)), Some(5220));
            assert!(link_links("Not connected.\n").is_empty());
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod device {
    use std::io::{self, Write};
    use std::os::fd::{AsRawFd, RawFd};
    use std::process::Command;

    use crate::cli::{self, Args, GroPolicy};
    use opairdrop_awdl::link::Step;
    use opairdrop_awdl::linux::{poll_fixed, RawSocket, TunDevice};
    use opairdrop_awdl::{Link, Mac, NodeInfo};

    /// The largest frame this link will ever see: a full-size 802.11 A-MSDU (up to 11,454 B)
    /// plus MAC header and radiotap.
    const FRAME_BUF: usize = 12288;
    /// The largest packet the tunnel will hand up: an IPv6 packet at the link's MTU.
    const PACKET_BUF: usize = 2048;
    /// The tunnel's MTU: the largest IPv6 packet the air actually carries.
    ///
    /// Not 1500, which is what this said and what the tun offers by default, and the
    /// difference is the whole of the hole that made a notification take three seconds to
    /// appear. A packet of `p` bytes leaves as an 802.11 frame of `p + 54` — radiotap, the
    /// 802.11 header, QoS control, SNAP and the data head — and the driver refuses anything
    /// past 1512 with `EMSGSIZE`, so 1458 is where the air stops accepting and every packet
    /// above it is dropped on the way out with nothing said to TCP. Measured 2026-11-15,
    /// receiving: the iPhone's first request carried 1428 bytes of payload — our advertised
    /// 1440-byte segment less the 12-byte timestamp option, filling the 1500-byte tunnel
    /// MTU — so the packet was 1500 on the wire and the frame 1554, and it did not arrive on
    /// any of four connections. The peer then spent a retransmission timeout (3.1–3.6 s)
    /// before splitting the same bytes into 1188-byte segments, which fit and went through.
    /// That wait is the delay between tapping 隔空投送 and this phone showing the
    /// notification.
    ///
    /// The sender's segment size is not ours to choose directly. It is whatever our SYN-ACK
    /// advertises, and the kernel derives that from this number: MTU less 60 for IPv6 and
    /// TCP. So the value is also the clamp — 1458 advertises 1398, and 1398 bytes leave as
    /// exactly the 1512-byte frame the driver takes. The earlier injection-based build
    /// arrived at the same 1398 from the same arithmetic (`MSS_CEILING` in `AwdlData.java`,
    /// `MAX_TUN_PACKET - 60 - 3`), and its notes — 512 was too small because
    /// the peer sizes its receive window from the MSS it is given, and 200 stalled the link
    /// outright — are worth recollecting before changing this one.
    const TUN_MTU: usize = 1458;
    /// How many to move per wakeup before returning to the poll. A cap rather than a loop
    /// to exhaustion, so a busy direction cannot starve the presence timer.
    /// 2026-11-26：64 → 256。每帧 1398 字节，64 帧只有 89 KiB，一轮唤醒搬不完内核里
    /// 已经排好的数据就回去 poll 一次；接收侧实测 340 帧/秒，多出来的往返全落在吞吐上。
    /// How many TX packets to move per wakeup before returning to the poll.
    const DRAIN: usize = 512;
    /// Cap RX drain per turn so TCP ACKs generated on `awdltun0` are flushed back over the
    /// air every ~1-2 ms instead of starving for ~20 ms behind 512 serial RX frames.
    const RX_DRAIN: usize = 48;
    /// How often the status line repeats.
    const STATUS_EVERY_US: u64 = 5_000_000;

    pub fn run() {
        if let Err(code) = real_main() {
            std::process::exit(code);
        }
    }

    fn open_link(
        args: &Args,
        last_service_raw: &str,
        rx_gro: u16,
    ) -> Result<Link<RawSocket, TunDevice>, String> {
        let mac = read_mac(&args.iface)
            .map_err(|err| format!("cannot read {}'s address: {err}", args.iface))?;
        // With coalescing off the tunnel is opened exactly as before it existed.
        let tun = if rx_gro > 1 {
            TunDevice::open_vnet(&args.tun).or_else(|err| {
                eprintln!("awdld: IFF_VNET_HDR refused ({err}); receive coalescing off");
                TunDevice::open(&args.tun)
            })
        } else {
            TunDevice::open(&args.tun)
        }
        .map_err(|err| format!("cannot open a TUN device: {err}"))?;
        if let Err(err) = configure_tun(&args.tun, mac, args.uid) {
            eprintln!("awdld: warning: could not configure {}: {err}", args.tun);
        }
        let local = link_local(&args.tun).ok().flatten();
        println!(
            "TUN_READY name={} ll={} mtu={}",
            args.tun,
            local.as_deref().unwrap_or("none"),
            mtu(&args.tun).unwrap_or(0)
        );
        let radio = RawSocket::open_with_rcvbuf(&args.iface, usize::from(args.rcvbuf_mb) << 20)
            .map_err(|err| format!("cannot open {}: {err}", args.iface))?;
        if !args.quiet {
            println!(
                "LINK_UP iface={} ifindex={} mac={} tun={} name={} channel={} rate={}M",
                radio.ifname(),
                radio.ifindex(),
                mac,
                args.tun,
                args.name,
                args.channel,
                args.rate
            );
            let _ = io::stdout().flush();
        }
        let mut node = NodeInfo::master_of(mac, args.name.clone(), args.channel);
        node.he80 = args.he80;
        let start = now_us();
        // Seed `sui` from monotonic milliseconds so `sleep`/`wake` cycles never
        // repeat `0x0008`/`0x0009` against an iPhone that cached the previous run's index.
        node.service_update_index = (((start / 1_000) as u16) & 0x7fff).max(1);
        let mut link = Link::new(radio, tun, node, start, args.rate);
        link.set_dms(true);
        if let Some(copies) = args.burst {
            link.set_burst(copies);
        }
        link.set_ack_park(args.ack_park_tu);
        if args.no_live {
            link.set_live_override(false);
        }
        if args.tx_addba {
            link.set_tx_addba(true);
        }
        link.set_rx_gro(rx_gro);
        if !last_service_raw.is_empty() {
            let active = last_service_raw.starts_with("on");
            let (on, sui) = link.set_service_state(active, start);
            println!("SERVICE_STATE active={on} sui=0x{sui:04x} raw='{last_service_raw}'");
            let _ = io::stdout().flush();
        }
        Ok(link)
    }

    fn real_main() -> Result<(), i32> {
        let mut args = match cli::parse_args_from(std::env::args().skip(1), hostname()) {
            Ok(args) => args,
            Err(err) => {
                eprintln!("awdld: {err}");
                eprintln!("usage: awdld [--iface NAME] [--tun NAME] [--name HOST] [--channel N] [--rate N] [--uid N] [--burst N] [--ctl DIR] [--stack-script PATH] [--no-live] [--he80] [--tx-addba] [--rcvbuf-mb N] [--rx-gro N] [--quiet]");
                return Err(2);
            }
        };

        // The channel this node announces is what the peer schedules its listening
        // against, so it has to be the channel the radio is reachable on. `--channel`
        // cannot know that — it is whatever the caller typed — and on this phone the
        // caller typed 149 for a whole round while the radio sat on the AP's channel,
        // which cost half the pings. `awdl-stack.sh` does know, because it is the thing
        // that feeds the tap and joins the IBSS, so it leaves the number it used next to
        // this binary. An explicit `--channel` still wins: a sweep has to be able to
        // name the number it is testing.
        let channel_src = if args.channel_given {
            "flag"
        } else {
            match link_freq_channel() {
                Some(channel) => {
                    args.channel = channel;
                    "link-freq"
                }
                None => "social-guess",
            }
        };

        // SAFETY: `geteuid` has no preconditions and touches no memory this process owns.
        let uid = unsafe { libc::geteuid() };
        if uid != 0 {
            // The number is in the message because "must run as root" from a shell that
            // has just printed `uid=0` is a sentence with no next step in it.
            eprintln!(
                "awdld: must run as root (euid={uid}, AF_PACKET and TUN both need capabilities)"
            );
            return Err(1);
        }

        let mut gro_policy = GroPolicy::new(args.rx_gro);
        let mut link = match open_link(&args, "", gro_policy.cap()) {
            Ok(link) => Some(link),
            Err(err) => {
                eprintln!("awdld: {err}");
                return Err(1);
            }
        };
        if !args.quiet {
            // Where the number came from, because the three cases are not
            // interchangeable: `flag` is an instruction, `link-freq` is the channel the
            // radio was actually fed, and `social-guess` is the default nobody verified.
            println!("CHANNEL own={} src={channel_src}", args.channel);
            println!(
                "BURST copies={} over={}B",
                link.as_ref().unwrap().burst(),
                opairdrop_awdl::link::BURST_MAX
            );
            let _ = io::stdout().flush();
        }
        if channel_src == "social-guess" {
            eprintln!(
                "awdld: no link-freq beside this binary and no --channel: announcing {} \
                 because something has to be announced, not because the radio is there",
                args.channel
            );
        }
        // Printed unconditionally, unlike BURST: a log that does not say which arm of the
        // A/B it came from is a log that cannot be compared against the other arm.
        println!(
            "LIVE override={} he80={} tx_addba={}",
            if args.no_live { "off" } else { "on" },
            if args.he80 { "on" } else { "off" },
            if args.tx_addba { "on" } else { "off" }
        );
        println!(
            "RX rcvbuf={}MiB gro={} vnet={}",
            args.rcvbuf_mb,
            link.as_ref().unwrap().rx_gro(),
            if link.as_ref().unwrap().tunnel().vnet() {
                "on"
            } else {
                "off"
            }
        );
        let _ = io::stdout().flush();

        let start = now_us();
        let mut radio_fd: RawFd = link.as_ref().unwrap().radio().as_raw_fd();
        let mut tun_fd = link.as_ref().unwrap().tunnel().fd();

        let mut frame_buf = vec![0u8; FRAME_BUF];
        let mut packet_buf = vec![0u8; PACKET_BUF];
        let mut last_status = start;
        let mut txloop = crate::txloop::TxLoop::default();
        let mut last_stats = link.as_ref().unwrap().stats();
        // 只打一次：这台 iPhone 的 presence 帧长什么样，看一行就够。
        let mut tlvs_logged = false;
        let mut mismatch_reported = false;
        // Opened here rather than at the top so `RADIO` lands after `LINK_UP` and
        // `CHANNEL`: a log read top to bottom should describe the link before it
        // describes what else is allowed to touch the radio.
        let mut radio = args
            .ctl
            .as_deref()
            .and_then(|dir| radio::Radio::open(dir, args.uid, now_us()));
        let mut power_ctl = args
            .ctl
            .as_deref()
            .zip(args.stack_script.as_deref())
            .and_then(|(dir, script)| PowerControl::open(dir, script, args.uid));
        let service_state_path = args
            .ctl
            .as_deref()
            .map(|dir| std::path::Path::new(dir).join("service-state"));
        // Event-driven inotify watcher on `--ctl` so `service-state` and `radio-share`
        // changes wake `poll()` immediately without a 50 ms busy-poll timer.
        let ctl_watch = args.ctl.as_deref().and_then(CtlWatch::open);
        let ctl_fd: RawFd = ctl_watch.as_ref().map(|w| w.fd()).unwrap_or(-1);
        let mut last_service_poll = 0u64;
        let mut last_service_raw = String::new();
        let mut rate_ctl = args.wonder_ven.as_deref().map(|bin| {
            RateController::new(
                bin,
                &args.wifi_if,
                &args.tun,
                &args.rate_wide,
                args.rate_busy_bytes,
                now_us(),
            )
        });

        // 评审 P1-11：socket 读错误不再一刀切退出。脚本注释记录过 ENETDOWN 实测
        // （awdl-stack.sh:1688），ifindex 还会从 286 变 303——一次接口抖动就把守护
        // 杀掉，等于断网后永远连不回来。分级：瞬时（EINTR/EAGAIN/ENOBUFS）小睡后
        // 继续；接口没了（ENETDOWN/ENODEV）大睡等接口回来（脚本自己的 guard 会在
        // 链路变化时重建环境）；只有 EPERM/EBADF 这类"描述符本身坏了"才退出。
        fn survivable(err: &std::io::Error) -> bool {
            match err.kind() {
                std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted => return true,
                _ => {}
            }
            matches!(err.raw_os_error(), Some(code) if matches!(
                code,
                libc::EINTR | libc::EAGAIN | libc::ENOBUFS
                    | libc::ENETDOWN | libc::ENODEV | libc::ENETRESET
            ))
        }

        // `PACKET_STATISTICS` totals for the process: the kernel resets its counters on
        // every read, and a wake opens a new socket.
        let mut sock_packets: u64 = 0;
        let mut sock_drops: u64 = 0;
        // (TcpInCsumErrors, merged writes, known-bad segments) at the last STAT tick, while
        // coalescing is on; reset with every new link, whose counters start at zero.
        let mut csum_watch: Option<(u64, u64, u64)> = None;
        let mut rx_wd_last_total: u64 = 0;
        let mut rx_wd_last_rx_us: u64 = 0;
        let mut rx_wd_last_kick_us: u64 = 0;
        let mut rx_wd_had_peer = false;

        loop {
            let active_link = link.as_mut().expect("active link");
            // Both timers, and the wakeup is whichever comes first. A link that only
            // woke for presence frames would sit on a queued packet for up to a period.
            // Asked as one question rather than a `min` here, because an empty queue
            // answers zero to "when may a frame go" and a zero here would mean "wake
            // immediately" — see `Link::wake_in`.
            let due = active_link.wake_in(now_us());
            // Round sub-millisecond waits up to 1 ms so `poll(..., 0)` does not spin at
            // 100% CPU for the final millisecond before every PSF/MIF/burst timer.
            // When `inotify` is watching `--ctl`, remove the 50 ms idle cap and sleep up
            // to the real schedule/rate timer (<= 1000 ms).
            let max_sleep_us = if ctl_fd >= 0 { 1_000_000 } else { 200_000 };
            let wait = if active_link.has_buffered_rx() {
                0
            } else if due == 0 {
                if active_link.tx_backpressured() {
                    1
                } else {
                    0
                }
            } else {
                due.min(max_sleep_us).div_ceil(1000) as i32
            };
            let poll_from = now_us();
            let polled = poll_fixed([radio_fd, tun_fd, ctl_fd], wait.clamp(0, 1000));
            if wait > 0 {
                txloop.note_idle(now_us().saturating_sub(poll_from));
            }
            let ready = match polled {
                Ok(ready) => ready,
                Err(err) => {
                    if survivable(&err) {
                        eprintln!("awdld: poll survived: {err}");
                        std::thread::sleep(std::time::Duration::from_millis(
                            if err.raw_os_error() == Some(libc::ENETDOWN)
                                || err.raw_os_error() == Some(libc::ENODEV)
                            {
                                2000
                            } else {
                                10
                            },
                        ));
                        continue;
                    }
                    eprintln!("awdld: poll failed: {err}");
                    return Err(1);
                }
            };

            let mut rx_moved = 0usize;
            if ready[0] || active_link.has_buffered_rx() {
                // One instant for the whole drain: a frame's phase is measured against
                // the boundary that was current when it was read, and re-reading the
                // clock per frame would stamp the later ones against a boundary they
                // arrived before.
                let stamp = now_us();
                for _ in 0..RX_DRAIN {
                    match active_link.down_step(&mut frame_buf, stamp) {
                        Ok(Step::Forwarded | Step::Discarded) => {
                            rx_moved += 1;
                        }
                        Ok(Step::Empty) => break,
                        Err(err) => {
                            if survivable(&err) {
                                eprintln!("awdld: radio read survived: {err}");
                                std::thread::sleep(std::time::Duration::from_millis(
                                    if err.raw_os_error() == Some(libc::ENETDOWN)
                                        || err.raw_os_error() == Some(libc::ENODEV)
                                    {
                                        2000
                                    } else {
                                        10
                                    },
                                ));
                                break;
                            }
                            eprintln!("awdld: reading the radio failed: {err}");
                            return Err(1);
                        }
                    }
                }
                // Nothing held across the wait: receive coalescing writes its runs now,
                // before the TX drain reads the ACKs they earn.
                active_link.rx_flush();
                if active_link.rx_gro_refused() && gro_policy.refuse() {
                    println!(
                        "RX_GRO refused: the kernel rejected a merged packet (EINVAL); \
                         its segments were written one by one and coalescing is off \
                         for this process"
                    );
                    let _ = io::stdout().flush();
                }
            }
            // Also drain `awdltun0` immediately after an RX burst even if `ready[1]` was
            // false at poll time, so freshly generated TCP ACKs leave the host right away.
            if ready[1] || rx_moved > 0 {
                // One instant for the whole drain, for the reason the radio drain gives:
                // every packet read here was waiting at the same moment, and stamping them
                // one at a time would charge the later ones for the earlier ones' copies.
                let stamp = now_us();
                for _ in 0..DRAIN {
                    match active_link.up_step(&mut packet_buf, stamp) {
                        Ok(Step::Forwarded | Step::Discarded) => {}
                        Ok(Step::Empty) => break,
                        Err(err) => {
                            if survivable(&err) {
                                eprintln!("awdld: tunnel read survived: {err}");
                                std::thread::sleep(std::time::Duration::from_millis(
                                    if err.raw_os_error() == Some(libc::ENETDOWN)
                                        || err.raw_os_error() == Some(libc::ENODEV)
                                    {
                                        2000
                                    } else {
                                        10
                                    },
                                ));
                                break;
                            }
                            eprintln!("awdld: reading the tunnel failed: {err}");
                            return Err(1);
                        }
                    }
                }
            }

            if active_link.announce(now_us()).unwrap_or(false) && !args.quiet {
                // Presence frames are the only sign of life a peer sees, so the first
                // handful are worth a line each.
                if active_link.stats().presence <= 3 {
                    println!(
                        "PRESENCE #{} slot={} next_tu={} aw={}",
                        active_link.stats().presence,
                        active_link.schedule().slot_index(now_us()),
                        active_link.schedule().next_slot_tu(now_us()),
                        active_link.schedule().aw_counter(now_us())
                    );
                    let _ = io::stdout().flush();
                }
            }

            // After the presence frames, so data rides the window a PSF has just named
            // rather than competing with it for the boundary.
            let queued = active_link.queue_len();
            active_link.flush(now_us());
            txloop.note_flush(queued, active_link.tx_backpressured());

            let mut ctl_event = false;
            if ready[2] {
                if let Some(watch) = ctl_watch.as_ref() {
                    watch.drain();
                }
                ctl_event = true;
            }

            // Last, and deliberately so. Everything above is a frame that a peer is
            // waiting for; everything below is housekeeping. A radio request that delays
            // a presence frame trades a guaranteed loss for a preference.
            if let Some(radio) = radio.as_mut() {
                radio.tick(now_us());
            }

            if let Some(path) = service_state_path.as_ref() {
                let poll_now = now_us();
                let poll_gap = if ctl_fd >= 0 { 2_000_000 } else { 200_000 };
                if ctl_event
                    || last_service_poll == 0
                    || poll_now.saturating_sub(last_service_poll) >= poll_gap
                {
                    last_service_poll = poll_now;
                    if let Ok(raw) = std::fs::read_to_string(path) {
                        let trimmed = raw.trim();
                        if !trimmed.is_empty() && trimmed != last_service_raw {
                            last_service_raw = trimmed.to_string();
                            let active = trimmed.starts_with("on");
                            let (on, sui) = active_link.set_service_state(active, poll_now);
                            println!("SERVICE_STATE active={on} sui=0x{sui:04x} raw='{trimmed}'");
                            let _ = io::stdout().flush();
                        }
                    }
                }
            }

            if let Some(rc) = rate_ctl.as_mut() {
                let tick_now = now_us();
                let window_open = active_link.peer_window_open(tick_now);
                rc.tick(tick_now, window_open, || {
                    active_link.schedule().describe_peer()
                });
            }

            let now = now_us();
            // RX-blackout watchdog: when wlan0 switches 5G -> 2.4G DBS mid-transfer,
            // WCN7851's 5 GHz MAC can go completely deaf (~5s post-connect) until
            // re-tuned. Detect 3s of total L2 RX silence while a peer was recently
            // active and kick the driver's DBS/monitor resync before TCP times out.
            {
                let wd_stats = active_link.stats();
                let wd_rx_total = wd_stats.rx_packets.saturating_add(wd_stats.rx_other);
                if active_link.peer().is_some() {
                    rx_wd_had_peer = true;
                }
                if wd_rx_total > rx_wd_last_total {
                    rx_wd_last_total = wd_rx_total;
                    rx_wd_last_rx_us = now;
                } else if rx_wd_had_peer && rx_wd_last_rx_us > 0 {
                    let silent_us = now.saturating_sub(rx_wd_last_rx_us);
                    if (3_000_000..=60_000_000).contains(&silent_us)
                        && now.saturating_sub(rx_wd_last_kick_us) >= 8_000_000
                    {
                        rx_wd_last_kick_us = now;
                        let res = std::fs::write(
                            "/sys/module/qca_cld3_peach_v2/parameters/opairshare_aux_resync",
                            b"1\n",
                        );
                        println!(
                            "RX_WATCHDOG silent_ms={} resync={}",
                            silent_us / 1000,
                            if res.is_ok() { "ok" } else { "err" }
                        );
                        let _ = io::stdout().flush();
                    }
                }
            }
            if now.saturating_sub(last_status) >= STATUS_EVERY_US {
                let txloop_line = txloop.take_line(now.saturating_sub(last_status));
                last_status = now;
                if let Ok((packets, drops)) = active_link.radio().take_stats() {
                    sock_packets += u64::from(packets);
                    sock_drops += u64::from(drops);
                }
                // A merged packet the kernel's checksum refused means the joining code is
                // wrong somewhere: stop, for the process, rather than keep losing runs.
                if active_link.rx_gro() > 1 {
                    let s = active_link.stats();
                    let errors = std::fs::read_to_string("/proc/net/snmp")
                        .ok()
                        .and_then(|t| cli::tcp_in_csum_errors(&t));
                    if let Some(errors) = errors {
                        let tripped = csum_watch.and_then(|(e, m, b)| {
                            cli::merged_csum_errors(
                                (e, errors),
                                (m, s.rx_gso_writes),
                                (b, s.rx_csum_bad),
                            )
                        });
                        if let Some(extra) = tripped {
                            gro_policy.refuse();
                            active_link.set_rx_gro(0);
                            println!(
                                "RX_GRO off: TcpInCsumErrors rose by {extra} more than the \
                                 segments already bad while merging; coalescing off for this \
                                 process"
                            );
                            let _ = io::stdout().flush();
                            csum_watch = None;
                        } else {
                            csum_watch = Some((errors, s.rx_gso_writes, s.rx_csum_bad));
                        }
                    }
                }
                let stats = active_link.stats();
                // A channel that changes under us — the STA roamed, or a coex policy
                // moved the tap — leaves every slot in the schedule open at the wrong
                // frequency, and that is indistinguishable from a peer that left: the
                // frame count still rises, `err` still converges, `peer=` still names a
                // MAC. Said once, because a line every five seconds is a line nobody
                // reads.
                if !mismatch_reported && active_link.off_channel() {
                    mismatch_reported = true;
                    eprintln!(
                        "awdld: CHANNEL_MISMATCH the last frame that carried a frequency \
                         arrived on {} ({} MHz) but this node announces {}",
                        active_link.phy_channel().unwrap_or(0),
                        active_link.phy_mhz().unwrap_or(0),
                        active_link.node().channel
                    );
                }
                if !args.quiet && stats != last_stats {
                    let radio_line = match radio.as_ref() {
                        Some(radio) => radio.describe(),
                        None => "off".to_string(),
                    };
                    println!(
                        "STAT {} phy={} peer={} peer_age={} err={}tu elect={} {} slot={} next_tu={} aw={} own={} radio={} peer_map={} sock={}/{}",
                        stats,
                        match (active_link.phy_channel(), active_link.phy_mhz()) {
                            (Some(ch), Some(mhz)) if active_link.off_channel() =>
                                format!("{ch}!{mhz}MHz"),
                            (Some(ch), _) => ch.to_string(),
                            _ => "?".to_string(),
                        },
                        active_link.peer()
                            .map(|mac| mac.to_string())
                            .unwrap_or_else(|| "none".to_string()),
                        active_link.peer_age_ms(now)
                            .map(|ms| ms.to_string())
                            .unwrap_or_else(|| "none".to_string()),
                        active_link.phase_err_tu(),
                        if active_link.node().height == 0 { "self" } else { "follow" },
                        active_link.election_words(now),
                        active_link.schedule().slot_index(now),
                        active_link.schedule().next_slot_tu(now),
                        active_link.schedule().aw_counter(now),
                        active_link.schedule().describe(),
                        radio_line,
                        active_link.schedule().describe_peer(),
                        sock_packets,
                        sock_drops
                    );
                    if !tlvs_logged {
                        if let Some(list) = active_link.peer_tlvs() {
                            let dumped: Vec<String> = list
                                .iter()
                                .map(|(kind, len)| format!("{kind}:{len}"))
                                .collect();
                            println!("PEER_TLVS {}", dumped.join(" "));
                            tlvs_logged = true;
                        }
                    }
                    let pres_ago_ms = active_link
                        .last_presence_us()
                        .map(|us| now.saturating_sub(us) / 1000);
                    println!(
                        "PRES ago_ms={:?} now_us={} pres_us={:?}",
                        pres_ago_ms,
                        now,
                        active_link.last_presence_us()
                    );
                    println!("{txloop_line}");
                    let _ = io::stdout().flush();
                }
                last_stats = stats;
            }

            // Zero-`su` power control (`power-req` -> `power-state`): checked after active_link
            // borrow ends so `link = None` can drop AF_PACKET + TUN cleanly before `sleep-iface`.
            let power_req = power_ctl
                .as_mut()
                .and_then(|pc| pc.check(ctl_event, now_us()));
            if let Some(req) = power_req {
                let pc = power_ctl.as_mut().unwrap();
                match req.cmd {
                    cli::PowerCmd::Wake => {
                        pc.publish(&format!("working {}", req.seq));
                        let _ = pc.run_script("post-wake");
                        pc.publish(&format!("awake {}", req.seq));
                        println!("POWER_WAKE_ALIVE seq={}", req.seq);
                        let _ = io::stdout().flush();
                    }
                    cli::PowerCmd::Sleep => {
                        pc.publish(&format!("working {}", req.seq));
                        if let Some(rc) = rate_ctl.as_mut() {
                            rc.reset();
                        }
                        drop(link.take());
                        // The link is already dropped, so the dormant loop below is entered even
                        // when `sleep-iface` fails (e.g. the stack lock was busy: rc=23). Remember
                        // that: a later `sleep` must redo the interface step instead of answering
                        // `sleeping` while wonder0 is still up and holding its wakelocks.
                        let mut iface_asleep = pc.sleep_iface(req.seq);
                        // Pure dormant loop: zero network FDs, zero timer wakeups, blocks in
                        // kernel `poll([ctl_fd], -1)` until the app writes `power-req`.
                        loop {
                            let wait_ms = if ctl_fd >= 0 { -1 } else { 500 };
                            let dready = match poll_fixed([ctl_fd], wait_ms) {
                                Ok(r) => r,
                                Err(_) => {
                                    std::thread::sleep(std::time::Duration::from_millis(200));
                                    [false]
                                }
                            };
                            if dready[0] {
                                if let Some(watch) = ctl_watch.as_ref() {
                                    watch.drain();
                                }
                            }
                            if let Some(dreq) = pc.poll_req() {
                                pc.last_seq = dreq.seq;
                                match dreq.cmd {
                                    cli::PowerCmd::Sleep => {
                                        if iface_asleep {
                                            pc.publish(&format!("sleeping {}", dreq.seq));
                                        } else {
                                            pc.publish(&format!("working {}", dreq.seq));
                                            println!("POWER_SLEEP_RETRY seq={}", dreq.seq);
                                            let _ = io::stdout().flush();
                                            iface_asleep = pc.sleep_iface(dreq.seq);
                                        }
                                    }
                                    cli::PowerCmd::Wake => {
                                        // `wake-iface` clears stack-sleeping and runs link_up before
                                        // it can fail, so after any wake attempt the next `sleep`
                                        // has to run `sleep-iface` again.
                                        iface_asleep = false;
                                        // The app times the whole wake; these are its stages
                                        // here (POWER_WAKE), next to the script's own
                                        // (STACK_WAKE_IFACE, STACK_POST_WAKE).
                                        let wake_t0 = std::time::Instant::now();
                                        pc.publish(&format!("working {}", dreq.seq));
                                        if let Err(err) = pc.run_script("wake-iface") {
                                            eprintln!("awdld: POWER_WAKE_FAILED {err}");
                                            pc.publish(&format!("failed {} {err}", dreq.seq));
                                            continue;
                                        }
                                        let wake_iface_ms = wake_t0.elapsed().as_millis();
                                        if !args.channel_given {
                                            if let Some(channel) = link_freq_channel() {
                                                args.channel = channel;
                                            }
                                        }
                                        let open_t0 = std::time::Instant::now();
                                        match open_link(&args, &last_service_raw, gro_policy.cap())
                                        {
                                            Ok(new_link) => {
                                                radio_fd = new_link.radio().as_raw_fd();
                                                tun_fd = new_link.tunnel().fd();
                                                last_stats = new_link.stats();
                                                last_status = now_us();
                                                // The new link's first TXLOOP line must not
                                                // average in the sleep before it.
                                                txloop = crate::txloop::TxLoop::default();
                                                mismatch_reported = false;
                                                rx_wd_last_total = 0;
                                                rx_wd_last_rx_us = 0;
                                                rx_wd_last_kick_us = 0;
                                                rx_wd_had_peer = false;
                                                csum_watch = None;
                                                tlvs_logged = false;
                                                if let Some(rc) = rate_ctl.as_mut() {
                                                    rc.reset();
                                                }
                                                link = Some(new_link);
                                                let open_ms = open_t0.elapsed().as_millis();
                                                let post_t0 = std::time::Instant::now();
                                                let _ = pc.run_script("post-wake");
                                                let post_wake_ms = post_t0.elapsed().as_millis();
                                                pc.publish(&format!("awake {}", dreq.seq));
                                                println!(
                                                    "POWER_WAKE seq={} wake_iface_ms={wake_iface_ms} open_ms={open_ms} post_wake_ms={post_wake_ms} total_ms={}",
                                                    dreq.seq,
                                                    wake_t0.elapsed().as_millis()
                                                );
                                                let _ = io::stdout().flush();
                                                break;
                                            }
                                            Err(err) => {
                                                eprintln!("awdld: POWER_WAKE_OPEN_FAILED {err}");
                                                pc.publish(&format!("failed {} {err}", dreq.seq));
                                                continue;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /// Non-blocking Linux `inotify` watcher on `--ctl` so `service-state` / `radio-share`
    /// writes wake `poll()` immediately without a 50 ms busy-poll timer.
    struct CtlWatch {
        fd: RawFd,
    }

    impl CtlWatch {
        fn open(dir: &str) -> Option<Self> {
            let c_dir = std::ffi::CString::new(dir).ok()?;
            // SAFETY: `inotify_init1` takes flag bits and returns a new fd or -1.
            let fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
            if fd < 0 {
                return None;
            }
            let mask = libc::IN_CLOSE_WRITE | libc::IN_MOVED_TO | libc::IN_CREATE;
            // SAFETY: `fd` is a valid inotify fd and `c_dir` is a valid NUL-terminated path.
            let wd = unsafe { libc::inotify_add_watch(fd, c_dir.as_ptr(), mask) };
            if wd < 0 {
                // SAFETY: `fd` is an open file descriptor owned by this scope.
                unsafe { libc::close(fd) };
                return None;
            }
            Some(Self { fd })
        }

        fn fd(&self) -> RawFd {
            self.fd
        }

        fn drain(&self) {
            let mut buf = [0u8; 512];
            loop {
                // SAFETY: `fd` is open and `buf` is valid writable memory.
                let n = unsafe { libc::read(self.fd, buf.as_mut_ptr().cast(), buf.len()) };
                if n <= 0 {
                    break;
                }
            }
        }
    }

    impl Drop for CtlWatch {
        fn drop(&mut self) {
            if self.fd >= 0 {
                // SAFETY: `self.fd` is owned by `CtlWatch` and closed once on drop.
                unsafe { libc::close(self.fd) };
            }
        }
    }

    /// Built-in 2-phase narrow/wide TX rate & 5G MWS coex controller.
    /// Replaces the external `awdl-stack.sh ratewatch` shell loop (which previously
    /// forked ~10 subprocesses every second) with zero-fork 1 Hz in-process checks.
    struct RateController {
        wonder_ven: String,
        wifi_if: String,
        rx_path: String,
        tx_path: String,
        wide_args: Vec<String>,
        narrow_args: Vec<String>,
        busy_bytes: u64,
        wide: bool,
        addba: crate::ratectl::AddbaKick,
        /// This wide period carried an outbound transfer ([`crate::ratectl::outbound`]).
        tx_active: bool,
        quiet_ticks: u32,
        last_rx: Option<u64>,
        last_tx: Option<u64>,
        last_tick_us: u64,
        last_boost_us: u64,
    }

    impl RateController {
        const TICK_US: u64 = 1_000_000;
        const BOOST_EVERY_US: u64 = 5_000_000;
        const ADDBA_PARAM: &'static str =
            "/sys/module/qca_cld3_peach_v2/parameters/passthru_awdl_fw_addba_trigger";
        const MODEM_ACTIVE_PARAM: &'static str =
            "/sys/module/qca_cld3_peach_v2/parameters/passthru_coex_modem_active";

        fn new(
            wonder_ven: &str,
            wifi_if: &str,
            tun: &str,
            rate_wide: &str,
            busy_bytes: u64,
            now_us: u64,
        ) -> Self {
            let wide_args: Vec<String> = rate_wide
                .split_whitespace()
                .map(ToString::to_string)
                .collect();
            let narrow_args: Vec<String> = ["1", "0", "1", "1", "7"]
                .iter()
                .map(|s| (*s).to_string())
                .collect();
            println!(
                "RATECTL_START cur=narrow wide='{}' narrow='1 0 1 1 7' busy={busy_bytes}",
                wide_args.join(" ")
            );
            let _ = io::stdout().flush();
            Self {
                wonder_ven: wonder_ven.to_string(),
                wifi_if: wifi_if.to_string(),
                rx_path: format!("/sys/class/net/{tun}/statistics/rx_bytes"),
                tx_path: format!("/sys/class/net/{tun}/statistics/tx_bytes"),
                wide_args,
                narrow_args,
                busy_bytes,
                wide: false,
                addba: crate::ratectl::AddbaKick::default(),
                tx_active: false,
                quiet_ticks: 0,
                last_rx: None,
                last_tx: None,
                last_tick_us: now_us,
                last_boost_us: 0,
            }
        }

        /// The tunnel's `(rx_bytes, tx_bytes)`.
        fn read_counters(&self) -> Option<(u64, u64)> {
            let rx = std::fs::read_to_string(&self.rx_path)
                .ok()?
                .trim()
                .parse::<u64>()
                .ok()?;
            let tx = std::fs::read_to_string(&self.tx_path)
                .ok()?
                .trim()
                .parse::<u64>()
                .ok()?;
            Some((rx, tx))
        }

        fn apply_rate(&self, spec: &[String]) -> bool {
            let mut cmd = Command::new(&self.wonder_ven);
            cmd.arg(&self.wifi_if).arg("rate").args(spec);
            cmd.stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null());
            cmd.status().map(|s| s.success()).unwrap_or(false)
        }

        /// Run [`Self::boost_app_cgroups`] off the radio loop, at most once per
        /// [`Self::BOOST_EVERY_US`] and never two at a time.
        ///
        /// It used to run inline on every busy tick. Finding the app means reading
        /// `/proc/<pid>/cmdline` for every process, and each of those reads takes the
        /// target's `mmap` lock: one process in GC or compaction holds the loop for as
        /// long as it holds that lock. Measured 2026-12-14 on a OnePlus 15T (1000
        /// processes): the air→tunnel and tunnel→air latencies of this loop had a p99
        /// of 20 ms / 277 ms with 350 ms outliers, once a second while busy -- long
        /// enough for the iPhone to retransmit segments that had already arrived.
        fn boost_app_cgroups_async(&mut self, now_us: u64) {
            use std::sync::atomic::{AtomicBool, Ordering};
            static RUNNING: AtomicBool = AtomicBool::new(false);
            if self.last_boost_us != 0
                && now_us.saturating_sub(self.last_boost_us) < Self::BOOST_EVERY_US
            {
                return;
            }
            if RUNNING.swap(true, Ordering::AcqRel) {
                return;
            }
            self.last_boost_us = now_us;
            let spawned = std::thread::Builder::new()
                .name("cgroup-boost".into())
                .spawn(|| {
                    Self::boost_app_cgroups();
                    RUNNING.store(false, Ordering::Release);
                });
            if spawned.is_err() {
                RUNNING.store(false, Ordering::Release);
            }
        }

        /// Promote the OPAirDrop app process out of `/background` cpuset/cpuctl/blkio
        /// into `top-app` + root `blkio` during active high-speed transfers so swiping
        /// the app away never strips Prime cores (6-7) or throttles UFS disk writes.
        ///
        /// Runs on a helper thread only (see [`Self::boost_app_cgroups_async`]). The app
        /// pid is cached so the full `/proc` walk happens once per app process, not once
        /// per call.
        fn boost_app_cgroups() {
            use std::sync::atomic::{AtomicU32, Ordering};
            static APP_PID: AtomicU32 = AtomicU32::new(0);
            let is_app = |pid: &str| {
                std::fs::read(format!("/proc/{pid}/cmdline"))
                    .map(|c| crate::is_app_cmdline(&c))
                    .unwrap_or(false)
            };
            let cached = APP_PID.load(Ordering::Relaxed);
            let mut pids: Vec<String> = Vec::new();
            if cached != 0 && is_app(&cached.to_string()) {
                pids.push(cached.to_string());
            } else {
                let Ok(entries) = std::fs::read_dir("/proc") else {
                    return;
                };
                for entry in entries.flatten() {
                    let name = entry.file_name();
                    let Some(pid_str) = name.to_str() else {
                        continue;
                    };
                    if !pid_str.bytes().all(|b| b.is_ascii_digit()) || !is_app(pid_str) {
                        continue;
                    }
                    if let Ok(pid) = pid_str.parse::<u32>() {
                        APP_PID.store(pid, Ordering::Relaxed);
                    }
                    pids.push(pid_str.to_string());
                }
            }
            for pid_str in &pids {
                let pid_str = pid_str.as_str();
                let cgroup_path = format!("/proc/{pid_str}/cgroup");
                let cgroup = std::fs::read_to_string(&cgroup_path).unwrap_or_default();
                if cgroup.contains(":/apps/") {
                    let _ = std::fs::write("/sys/fs/cgroup/system/cgroup.procs", pid_str);
                }
                if !cgroup.contains(":cpuset:/top-app") {
                    let _ = std::fs::write("/dev/cpuset/top-app/cgroup.procs", pid_str);
                }
                if !cgroup.contains(":cpu:/top-app") {
                    let _ = std::fs::write("/dev/cpuctl/top-app/cgroup.procs", pid_str);
                }
                if cgroup.contains(":blkio:/background") {
                    let _ = std::fs::write("/dev/blkio/cgroup.procs", pid_str);
                }
            }
        }

        /// `window_open` is whether the peer is listening on our channel right now
        /// ([`opairdrop_awdl::Link::peer_window_open`]); it is asked every loop turn, so a
        /// kick that had to wait goes out at the start of the peer's next window.
        fn tick<F: FnOnce() -> String>(&mut self, now_us: u64, window_open: bool, peer_map: F) {
            if self.addba.on_turn(window_open) {
                let _ = std::fs::write(Self::ADDBA_PARAM, "all:0");
                println!("RATECTL_ADDBA deferred=1");
                let _ = io::stdout().flush();
            }
            if now_us.saturating_sub(self.last_tick_us) < Self::TICK_US {
                return;
            }
            self.last_tick_us = now_us;
            let peer_map = peer_map();
            let (rx_delta, tx_delta) = match self.read_counters() {
                Some((rx, tx)) => {
                    let drx = self.last_rx.map_or(0, |prev| rx.saturating_sub(prev));
                    let dtx = self.last_tx.map_or(0, |prev| tx.saturating_sub(prev));
                    self.last_rx = Some(rx);
                    self.last_tx = Some(tx);
                    (drx, dtx)
                }
                None => (0, 0),
            };
            let moved = rx_delta.saturating_add(tx_delta);
            let outbound = crate::ratectl::outbound(rx_delta, tx_delta, self.busy_bytes);
            let slots_149 = peer_map.split(',').filter(|s| *s == "149").count();

            if !self.wide && moved >= self.busy_bytes {
                let ok = self.apply_rate(&self.wide_args) || self.apply_rate(&self.wide_args);
                if ok {
                    self.wide = true;
                    self.tx_active = outbound;
                    self.quiet_ticks = 0;
                    if self.addba.on_wide(window_open) {
                        let _ = std::fs::write(Self::ADDBA_PARAM, "all:0");
                    }
                    let _ = std::fs::write(Self::MODEM_ACTIVE_PARAM, "1");
                    self.boost_app_cgroups_async(now_us);
                }
                // `addba=0`: the peer was away; the kick follows as `RATECTL_ADDBA deferred=1`.
                println!(
                    "RATECTL_WIDE ok={ok} moved={moved} slots={slots_149} pm={peer_map} addba={}",
                    u8::from(ok && window_open)
                );
                let _ = io::stdout().flush();
            } else if self.wide {
                self.tx_active |= outbound;
                if moved < self.busy_bytes {
                    self.quiet_ticks += 1;
                } else {
                    self.quiet_ticks = 0;
                    self.boost_app_cgroups_async(now_us);
                }
                if crate::ratectl::recover_wide_due(
                    self.quiet_ticks,
                    slots_149,
                    self.tx_active,
                    rx_delta,
                    tx_delta,
                ) {
                    let _ = self.apply_rate(&self.narrow_args);
                    let ok = self.apply_rate(&self.wide_args);
                    println!(
                        "RATECTL_RECOVER_WIDE ok={ok} moved={moved} slots={slots_149} pm={peer_map}"
                    );
                    let _ = io::stdout().flush();
                } else if self.quiet_ticks >= 6 {
                    let ok = self.apply_rate(&self.narrow_args);
                    if ok {
                        self.wide = false;
                        self.addba.cancel();
                        self.tx_active = false;
                        self.quiet_ticks = 0;
                        let _ = std::fs::write(Self::MODEM_ACTIVE_PARAM, "0");
                    }
                    println!(
                        "RATECTL_NARROW ok={ok} moved={moved} slots={slots_149} pm={peer_map}"
                    );
                    let _ = io::stdout().flush();
                }
            }
        }

        fn reset(&mut self) {
            if self.wide {
                let _ = std::fs::write(Self::MODEM_ACTIVE_PARAM, "0");
            }
            self.wide = false;
            self.addba.cancel();
            self.tx_active = false;
            self.quiet_ticks = 0;
            self.last_rx = None;
            self.last_tx = None;
        }
    }

    /// Zero-`su` dormant sleep/wake controller over `<ctl>/power-req` and `<ctl>/power-state`.
    struct PowerControl {
        req: std::path::PathBuf,
        state: std::path::PathBuf,
        owner: Option<u32>,
        script: String,
        script_dir: std::path::PathBuf,
        last_seq: u64,
        last_poll_us: u64,
    }

    impl PowerControl {
        fn open(ctl_dir: &str, script: &str, owner: Option<u32>) -> Option<Self> {
            let base = std::path::Path::new(ctl_dir);
            let script_path = std::path::Path::new(script);
            if !base.is_dir() || !script_path.is_file() {
                return None;
            }
            let script_dir = script_path.parent()?.to_path_buf();
            let req = base.join("power-req");
            let state = base.join("power-state");
            // Ignore any stale request left on disk from an earlier daemon run.
            let last_seq = std::fs::read_to_string(&req)
                .ok()
                .and_then(|t| cli::PowerReq::parse(&t))
                .map(|r| r.seq)
                .unwrap_or(0);
            let pc = Self {
                req,
                state,
                owner,
                script: script.to_string(),
                script_dir,
                last_seq,
                last_poll_us: 0,
            };
            pc.publish("awake 0");
            println!("POWER_CTL ready=1 script={script} last_seq={last_seq}");
            let _ = io::stdout().flush();
            Some(pc)
        }

        fn check(&mut self, ctl_event: bool, now_us: u64) -> Option<cli::PowerReq> {
            if !ctl_event && now_us.saturating_sub(self.last_poll_us) < 500_000 {
                return None;
            }
            self.last_poll_us = now_us;
            let req = self.poll_req()?;
            self.last_seq = req.seq;
            Some(req)
        }

        fn poll_req(&self) -> Option<cli::PowerReq> {
            use std::os::unix::fs::MetadataExt;
            let meta = std::fs::metadata(&self.req).ok()?;
            if let Some(expected) = self.owner {
                let uid = meta.uid();
                if uid != expected && uid != 0 {
                    return None;
                }
            }
            let text = std::fs::read_to_string(&self.req).ok()?;
            let req = cli::PowerReq::parse(&text)?;
            if req.seq <= self.last_seq {
                return None;
            }
            Some(req)
        }

        fn publish(&self, line: &str) {
            let tmp = self.state.with_extension("tmp");
            if std::fs::write(&tmp, format!("{line}\n")).is_err() {
                return;
            }
            if let Ok(c) = std::ffi::CString::new(tmp.as_os_str().as_encoded_bytes()) {
                // SAFETY: `c` is a valid NUL-terminated path.
                unsafe {
                    libc::chmod(c.as_ptr(), 0o644);
                }
            }
            let _ = std::fs::rename(&tmp, &self.state);
        }

        /// Runs `sleep-iface` for request `seq` and publishes the outcome; true when the
        /// interface is now asleep.
        fn sleep_iface(&self, seq: u64) -> bool {
            match self.run_script("sleep-iface") {
                Ok(()) => {
                    self.publish(&format!("sleeping {seq}"));
                    println!("POWER_SLEEP seq={seq}");
                    let _ = io::stdout().flush();
                    true
                }
                Err(err) => {
                    eprintln!("awdld: POWER_SLEEP_FAILED {err}");
                    self.publish(&format!("failed {seq} {err}"));
                    false
                }
            }
        }

        fn run_script(&self, subcmd: &str) -> Result<(), String> {
            let status = Command::new("/system/bin/sh")
                .arg(&self.script)
                .arg(subcmd)
                .env("BASE", &self.script_dir)
                .status()
                .map_err(|e| format!("{subcmd} spawn: {e}"))?;
            if status.success() {
                Ok(())
            } else {
                Err(format!("{subcmd} rc={}", status.code().unwrap_or(-1)))
            }
        }
    }

    impl Drop for RateController {
        fn drop(&mut self) {
            let _ = std::fs::write(Self::MODEM_ACTIVE_PARAM, "0");
        }
    }

    /// Make the tunnel the address a peer can answer, and put the route where Android looks.
    ///
    /// # The address is not cosmetic
    ///
    /// Left alone, the kernel gives this device a stable-privacy link-local: a hash of a
    /// secret and the interface name. It works in both directions on a link where both
    /// ends already know each other, which is why it went unnoticed here for a while. A
    /// peer starting cold has exactly one input to build a destination MAC from — the
    /// address in our IPv6 header — and the only mapping it has is RFC 4291's modified
    /// EUI-64. A privacy address implies no MAC at all, so the peer cannot address a
    /// reply, and the exchange dies at neighbour discovery without a single frame of ours
    /// looking wrong. The address has to be the MAC's EUI-64, which is exactly what the
    /// frame's own source address says it is.
    ///
    /// `nodad` is not a shortcut. The same link-local can be held by another interface on
    /// this device, and a duplicate-address probe would either refuse the address outright
    /// or leave it tentative for a second — and a tentative address is one source selection
    /// ignores, which reads as a route that was never added.
    ///
    /// # The route is not in the table you would expect
    ///
    /// Android's IPv6 policy chain never consults `main`. It runs `local`, then the rules
    /// netd installed, then `32000: from all unreachable`. So a route written with plain
    /// `ip -6 route` lands in a table nothing reads, and the caller gets `ENETUNREACH`
    /// from `connect()` on a link that is perfectly alive. Table 1087 is where the rule
    /// looks. The rule itself is keyed on a uid rather than on `fe80::/64` outright,
    /// because `fe80::` also covers `wlan0`'s link-local and the router's, and an
    /// unconditional rule would drag those into a tunnel with no path to them.
    fn configure_tun(name: &str, mac: Mac, uid: Option<u32>) -> io::Result<()> {
        // `mtu` is not a default worth leaving alone; see {@link TUN_MTU}. The kernel derives
        // the MSS we advertise from it, so this single number is what keeps a sender's full
        // segment inside the largest frame the driver accepts — and a sender that overshoots
        // it loses the segment silently and waits out a retransmission timeout.
        let mtu = TUN_MTU.to_string();
        exec(
            "ip",
            &["link", "set", name, "up", "mtu", &mtu, "txqueuelen", "2500"],
        )?;
        // Keep RPS on CPUs 1-7 across BLE sleep/wake cycles (which recreate the TUN iface).
        let _ = std::fs::write(
            format!("/sys/class/net/{name}/queues/rx-0/rps_cpus"),
            b"fe\n",
        );
        let _ = std::fs::write("/sys/class/net/wondertap0/queues/rx-0/rps_cpus", b"fe\n");
        // DAD holds the address tentative for a second, and a listener that starts in that
        // second finds no address to bind.
        let dad = format!("/proc/sys/net/ipv6/conf/{name}/accept_dad");
        let _ = std::fs::write(&dad, b"0\n");

        let link = opairdrop_awdl::mac::format_ipv6(&mac.link_local());
        let cidr = format!("{link}/64");
        // Flushed rather than replaced: whatever the kernel generated has to go, or the
        // device keeps two link-locals and source selection can pick either.
        let _ = exec("ip", &["-6", "addr", "flush", "dev", name]);
        exec("ip", &["-6", "addr", "add", &cidr, "dev", name, "nodad"])?;

        exec(
            "ip",
            &[
                "-6",
                "route",
                "replace",
                "fe80::/64",
                "dev",
                name,
                "table",
                "1087",
            ],
        )?;

        if let Some(uid) = uid {
            // Replaced rather than stacked: a node that restarted would otherwise add a
            // second rule at the same preference on every run, and none of them would be
            // wrong, but the list would grow for the life of the boot. The delete is
            // allowed to fail — on the first run there is nothing to remove.
            let range = format!("{uid}-{uid}");
            let _ = exec(
                "ip",
                &[
                    "-6",
                    "rule",
                    "del",
                    "to",
                    "fe80::/64",
                    "uidrange",
                    &range,
                    "lookup",
                    "1087",
                    "pref",
                    "100",
                ],
            );
            exec(
                "ip",
                &[
                    "-6",
                    "rule",
                    "add",
                    "to",
                    "fe80::/64",
                    "uidrange",
                    &range,
                    "lookup",
                    "1087",
                    "pref",
                    "100",
                ],
            )?;
        }

        // mDNS is delivered to a group address; a device that never joined it receives
        // unicast queries only, which is exactly the case this project kept failing.
        let _ = exec("ip", &["-6", "maddr", "add", "ff02::fb", "dev", name]);
        Ok(())
    }

    fn exec(program: &str, args: &[&str]) -> io::Result<()> {
        let output = Command::new(program).args(args).output()?;
        if output.status.success() {
            return Ok(());
        }
        let stderr = String::from_utf8_lossy(&output.stderr);
        Err(io::Error::other(format!(
            "{program} {}: {}",
            args.join(" "),
            stderr.trim()
        )))
    }

    fn read_mac(iface: &str) -> io::Result<Mac> {
        let path = format!("/sys/class/net/{iface}/address");
        let text = std::fs::read_to_string(path.as_str())?;
        Mac::parse(text.trim())
            .ok_or_else(|| io::Error::other(format!("{path} does not hold an address")))
    }

    fn mtu(iface: &str) -> Option<u32> {
        std::fs::read_to_string(format!("/sys/class/net/{iface}/mtu"))
            .ok()?
            .trim()
            .parse()
            .ok()
    }

    /// The channel `awdl-stack.sh` fed the tap, from the note it leaves beside this
    /// binary.
    ///
    /// A note rather than another flag because the flag already exists and is already
    /// the thing callers get wrong: `--channel` is typed by whoever starts the process,
    /// while the radio's channel is decided by whoever feeds the tap. Two processes
    /// spelling the same number from memory is how the announcement and the radio came
    /// apart, so the one that decides writes it down.
    ///
    /// Missing is not an error — this binary also runs where nothing wrote a note — but
    /// it is the difference between an announcement that was measured and one that was
    /// guessed, so the caller is told which it got.
    fn link_freq_channel() -> Option<u8> {
        let exe = std::env::current_exe().ok()?;
        let path = exe.parent()?.join("link-freq");
        cli::channel_from_note(&std::fs::read_to_string(path).ok()?)
    }

    /// The first link-local address on `iface`, from `/proc/net/if_inet6`.
    ///
    /// The file is `address, index, prefix length, scope, flags, name` per line, with the
    /// address as 32 hex digits. Scope `0x20` is link-local.
    fn link_local(iface: &str) -> io::Result<Option<String>> {
        let text = std::fs::read_to_string("/proc/net/if_inet6")?;
        for line in text.lines() {
            let fields: Vec<&str> = line.split_whitespace().collect();
            if fields.len() < 6 || fields[5] != iface || fields[3] != "20" {
                continue;
            }
            let hex = fields[0];
            if hex.len() != 32 {
                continue;
            }
            let mut addr = [0u8; 16];
            let mut ok = true;
            for (i, byte) in addr.iter_mut().enumerate() {
                match u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16) {
                    Ok(value) => *byte = value,
                    Err(_) => {
                        ok = false;
                        break;
                    }
                }
            }
            if ok {
                return Ok(Some(opairdrop_awdl::mac::format_ipv6(&addr)));
            }
        }
        Ok(None)
    }

    fn now_us() -> u64 {
        let mut ts: libc::timespec = unsafe { std::mem::zeroed() };
        // SAFETY: `ts` is a live `timespec` and `CLOCK_MONOTONIC` always exists.
        unsafe {
            libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts);
        }
        ts.tv_sec as u64 * 1_000_000 + ts.tv_nsec as u64 / 1_000
    }

    fn hostname() -> String {
        std::fs::read_to_string("/proc/sys/kernel/hostname")
            .map(|text| text.trim().to_string())
            .ok()
            .filter(|name| !name.is_empty() && name != "localhost")
            .unwrap_or_else(|| "OPAirDrop".to_string())
    }

    /// The Wi-Fi radio, as a thing the user asked for rather than a thing we own.
    ///
    /// `awdl-stack.sh` can put the radio in either state and both are real: exclusive
    /// measured 0% loss over 20 pings, sharing measured 0% when the phone's station
    /// happened to land on 5745 and 45% when it landed on 5220. That range is not ours
    /// to narrow. The tap is pinned to 149 by the driver — `opairshare_pas_rx_fixed_channel()`
    /// in `wma_opairshare_pas_mgmt.h` returns `-EOPNOTSUPP` for every other frequency, and
    /// its own comment calls it the "Fixed149 profile" — and every attempt to move a live
    /// tap onto the station's channel took `wondertap0`, this process and the tunnel with
    /// it. So the switch does not converge the two; it only decides whether the station
    /// competes for the radio at all.
    ///
    /// Nothing here retunes anything. Switching is `svc wifi enable|disable` and nothing
    /// else: measured, that leaves the tap, its ifindex, its MAC and this process
    /// untouched, which is what makes a live switch possible in the first place.
    ///
    /// # Why files and not a socket
    ///
    /// The two sides live in different security domains — the app in `untrusted_app`,
    /// this process in whatever domain `su` transitions to (`ksu` here) — and only one
    /// direction of that crossing was verified to work. A file in the app's private
    /// directory is `drwx------` and owned by the app, so the filesystem already answers
    /// "who may ask" with the kernel's own authority; an abstract socket belongs to
    /// nobody and every app on the phone could connect to it. Measured on this phone
    /// 2026-11-14: app writes, `ksu` reads it with its category intact; `ksu` writes a
    /// file that loses the category but the app reads it anyway, because MLS only asks
    /// that the subject's categories be a superset of the object's.
    ///
    /// # Why not a thread
    ///
    /// `svc wifi` returns in 21 ms and `cmd wifi status` in 15 ms; both are binder calls
    /// that answer "asked", not "done", and the state they ask about takes 1.5 s to
    /// change. So this is a state machine that gets looked at, not an operation that
    /// gets waited on, and it costs the poll loop nothing while settled: reading a file's
    /// mtime is a syscall, not a fork. Only while a request is in flight does this fork
    /// anything, and then only twice a second.
    mod radio {
        use crate::cli::Want;
        use std::os::unix::fs::MetadataExt;
        use std::path::{Path, PathBuf};
        use std::process::Command;
        use std::time::SystemTime;

        /// How often the request file is looked at. A person taps a switch; there is no
        /// producer here that needs a tighter bound, and a `stat` every wakeup would be
        /// ten a second for nothing.
        const POLL_US: u64 = 250_000;
        /// How often an in-flight request is re-checked. Two forks at ~14 ms each, so
        /// about 5% of the radio's time while switching — affordable because switching
        /// is a second and a half, and because the link is already losing frames then.
        const PROBE_US: u64 = 500_000;
        /// How long `exclusive` may take to confirm. Measured 88 ms to report disabled,
        /// so this is two orders of magnitude of slack for a busy framework.
        const OFF_LIMIT_US: u64 = 5_000_000;
        /// How long `share` may take to associate. Measured 1474 ms from command to a
        /// channel; the limit is deliberately far above that, because a station that is
        /// slow to associate is not a failure, and the ones that never do are the case
        /// that has to be reported rather than papered over.
        const ON_LIMIT_US: u64 = 20_000_000;

        /// Where a request stands. `Pending` is a phase and not a wait, so the loop can
        /// keep carrying frames while the framework thinks about it.
        enum Phase {
            Settled,
            Pending {
                since: u64,
            },
            /// The last attempt did not take effect, with the reason kept so the app can
            /// show it. A switch that stays where it was put while claiming success is
            /// the one failure this page must not have.
            Failed {
                why: String,
            },
        }

        pub struct Radio {
            req: PathBuf,
            receipt: PathBuf,
            /// The uid allowed to write the request, when the caller named one. The same
            /// number the tunnel's policy rule is keyed on, because it is the same app:
            /// the one that owns the tunnel is the one that gets to ask for the radio.
            owner: Option<u32>,
            want: Want,
            phase: Phase,
            /// Modification stamp of the request file the last time it was acted on.
            seen: Option<(i64, u32)>,
            next_poll: u64,
            next_probe: u64,
            /// The station's channel, once it has one. Reported because it is the whole
            /// difference between a 0% share and a 45% one.
            sta_mhz: Option<u16>,
            /// The last line written to the receipt, so an unchanged state is not
            /// rewritten twice a second for the life of the process.
            written: String,
        }

        impl Radio {
            /// Open the control channel, or `None` if the directory is not there.
            ///
            /// A missing directory is not an error: this binary is also run by hand and
            /// by tests, and neither has a place to put a receipt.
            pub fn open(dir: &str, owner: Option<u32>, now: u64) -> Option<Radio> {
                let base = Path::new(dir);
                if !base.is_dir() {
                    return None;
                }
                let req = base.join("radio-share");
                let receipt = base.join("radio-state");
                let want = std::fs::read_to_string(&req)
                    .ok()
                    .and_then(|text| Want::parse(&text))
                    .unwrap_or(Want::Share);
                let mut radio = Radio {
                    req,
                    receipt,
                    owner,
                    want,
                    // `Pending`, not `Settled`. The file says what the user wants, not
                    // what the radio is doing, and nothing has been applied yet -- this
                    // process was not running when the request was written. A receipt of
                    // `share confirmed` here would be a switch reporting a state that
                    // nobody had asked the framework for.
                    phase: Phase::Pending { since: now },
                    seen: None,
                    next_poll: 0,
                    next_probe: 0,
                    sta_mhz: None,
                    written: String::new(),
                };
                // Stated once so an operator reading the log knows which mode the daemon
                // believes it is in before the first frame, not after the first switch.
                println!("RADIO want={} ctl={}", want.word(), base.display());
                radio.apply_initial(now);
                Some(radio)
            }

            /// Apply the request that was already on disk when this process started.
            ///
            /// The file outlives the daemon, so a restart must neither leave a stale
            /// `confirmed` standing nor silently adopt the radio as it happens to be:
            /// "the file is the preference" only means something if the daemon acts on
            /// it. Both `svc` calls are idempotent, so re-applying a state that `start`
            /// already put there costs one fork and changes nothing.
            fn apply_initial(&mut self, now: u64) {
                if self.want == Want::Share && wifi_enabled() == Some(false) {
                    // Respect the user's manual Wi-Fi OFF: never silently force-enable Wi-Fi
                    // when opening the AirDrop panel.
                    self.phase = Phase::Settled;
                    self.sta_mhz = None;
                    println!("RADIO_SET share skipped (wifi is off)");
                    self.publish();
                    return;
                }
                match self.apply(self.want) {
                    Ok(()) => {
                        self.phase = Phase::Pending { since: now };
                        self.next_probe = 0;
                        println!("RADIO_SET {} rc=0", self.want.word());
                    }
                    Err(err) => {
                        self.phase = Phase::Failed { why: err.clone() };
                        eprintln!("awdld: radio {} failed: {err}", self.want.word());
                    }
                }
                self.publish();
            }

            /// Called once per wakeup. Cheap while settled: one `stat` four times a
            /// second, and nothing at all for the rest of the loop.
            pub fn tick(&mut self, now: u64) {
                if now >= self.next_poll {
                    self.next_poll = now + POLL_US;
                    self.poll_request(now);
                }
                if let Phase::Pending { since } = self.phase {
                    if now >= self.next_probe {
                        self.next_probe = now + PROBE_US;
                        self.probe(now, since);
                    }
                }
            }

            /// The state as one line, for `STAT` and for anything reading the log.
            pub fn describe(&self) -> String {
                self.line()
            }

            fn line(&self) -> String {
                match &self.phase {
                    Phase::Settled => match (self.want, self.sta_mhz) {
                        (Want::Share, Some(mhz)) => format!("share confirmed sta={mhz}"),
                        _ => format!("{} confirmed", self.want.word()),
                    },
                    Phase::Pending { .. } => format!("{} pending", self.want.word()),
                    Phase::Failed { why } => format!("{} failed {why}", self.want.word()),
                }
            }

            fn poll_request(&mut self, now: u64) {
                // Ownership first, and before the stamp is remembered: a file written by
                // somebody else must not be able to make this process ignore the app's
                // next real request by looking like it was already handled.
                if let Some(owner) = self.owner {
                    match std::fs::metadata(&self.req) {
                        Ok(meta) if meta.uid() == owner => {}
                        _ => return,
                    }
                }
                let stamp = match std::fs::metadata(&self.req).and_then(|meta| meta.modified()) {
                    Ok(time) => time,
                    // Absent is the normal state until the page is first used.
                    Err(_) => return,
                };
                let key = match stamp.duration_since(SystemTime::UNIX_EPOCH) {
                    Ok(delta) => (delta.as_secs() as i64, delta.subsec_nanos()),
                    Err(_) => return,
                };
                if self.seen == Some(key) {
                    return;
                }
                self.seen = Some(key);

                let text = match std::fs::read_to_string(&self.req) {
                    Ok(text) => text,
                    Err(err) => {
                        // Worth a line: the file exists and is ours but cannot be read,
                        // which is a permissions problem and not a missing request.
                        eprintln!("awdld: cannot read {}: {err}", self.req.display());
                        return;
                    }
                };
                let want = match Want::parse(&text) {
                    Some(want) => want,
                    None => {
                        // The app wrote something this build does not understand, which
                        // means a newer page against an older daemon. Say so in the
                        // receipt rather than in a log nobody is watching.
                        self.phase = Phase::Failed {
                            why: format!("unknown request {:?}", text.trim()),
                        };
                        self.publish();
                        return;
                    }
                };
                self.request(want, now);
            }

            fn request(&mut self, want: Want, now: u64) {
                // The newest request wins outright. There is no "busy, try later": one
                // of the two states is always safe to enter, and refusing a switch
                // because a previous one is still settling is how a toggle ends up
                // showing the opposite of what it did.
                if want == self.want && !matches!(self.phase, Phase::Failed { .. }) {
                    // Already heading there or already there; re-state the receipt so a
                    // deleted or truncated file comes back.
                    self.publish();
                    return;
                }
                self.want = want;
                if want == Want::Share && wifi_enabled() == Some(false) {
                    self.phase = Phase::Settled;
                    self.sta_mhz = None;
                    println!("RADIO_SET share skipped (wifi is off)");
                    self.publish();
                    return;
                }
                match self.apply(want) {
                    Ok(()) => {
                        self.phase = Phase::Pending { since: now };
                        self.sta_mhz = None;
                        self.next_probe = 0;
                        println!("RADIO_SET {} rc=0", want.word());
                    }
                    Err(err) => {
                        self.phase = Phase::Failed { why: err.clone() };
                        eprintln!("awdld: radio {} failed: {err}", want.word());
                    }
                }
                self.publish();
            }

            fn apply(&self, want: Want) -> Result<(), String> {
                let arg = want.svc_arg();
                // The absolute path, because this process's `PATH` is whatever `su`
                // handed it and `/system/bin` is the only place `svc` has ever been.
                let output = Command::new("/system/bin/svc")
                    .args(["wifi", arg])
                    .output()
                    .map_err(|err| format!("svc wifi {arg}: {err}"))?;
                if output.status.success() {
                    return Ok(());
                }
                let err = String::from_utf8_lossy(&output.stderr);
                Err(format!(
                    "svc wifi {arg} exited {}: {}",
                    output.status.code().unwrap_or(-1),
                    err.trim()
                ))
            }

            fn probe(&mut self, now: u64, since: u64) {
                let enabled = wifi_enabled();
                match self.want {
                    // 2026-11-25 会话制：独占不再关 Wi-Fi（见 svc_arg），确认条件从
                    // 「Wi-Fi 已禁用」改成「Wi-Fi 已开启」。AP 的断开/恢复由应用侧的
                    // WifiManager 负责，守护只保证 STA 接口存在——应用断开 AP 之后
                    // wlan0 停在 DORMANT（无关联），这属于独占的正常终态。
                    Want::Exclusive => {
                        if enabled == Some(true) {
                            self.phase = Phase::Settled;
                            self.sta_mhz = None;
                            self.publish();
                        } else if now.saturating_sub(since) >= OFF_LIMIT_US {
                            self.phase = Phase::Failed {
                                why: format!("wi-fi still {}", enabled_word(enabled)),
                            };
                            self.publish();
                        }
                    }
                    Want::Share => match enabled {
                        Some(false) => {
                            if now.saturating_sub(since) >= OFF_LIMIT_US {
                                self.phase = Phase::Failed {
                                    why: "wi-fi did not turn on".to_string(),
                                };
                                self.publish();
                            }
                        }
                        Some(true) => {
                            // On is not the same as associated, and only the second one
                            // is what decides the loss: coex scheduling begins with the
                            // association, and the legacy code that waited only for
                            // `cmd wifi status` declared success 1.1 s before the
                            // station had a channel at all.
                            match sta_mhz() {
                                Some(mhz) => {
                                    self.phase = Phase::Settled;
                                    self.sta_mhz = Some(mhz);
                                    self.publish();
                                }
                                None => {
                                    if now.saturating_sub(since) >= ON_LIMIT_US {
                                        self.phase = Phase::Failed {
                                            why: "wi-fi on, no association".to_string(),
                                        };
                                        self.publish();
                                    }
                                }
                            }
                        }
                        None => {
                            if now.saturating_sub(since) >= ON_LIMIT_US {
                                self.phase = Phase::Failed {
                                    why: "cannot read wi-fi state".to_string(),
                                };
                                self.publish();
                            }
                        }
                    },
                }
            }

            /// Write the receipt if it changed.
            ///
            /// Permissions are set explicitly rather than left to the umask: this file
            /// is created by root inside a directory owned by the app, and a `0600` here
            /// would look exactly like the daemon never answering.
            fn publish(&mut self) {
                let line = self.line();
                if line == self.written {
                    return;
                }
                if std::fs::write(&self.receipt, format!("{line}\n")).is_err() {
                    return;
                }
                let _ = Command::new("/system/bin/chmod")
                    .args(["0644", &self.receipt.to_string_lossy()])
                    .output();
                self.written = line;
            }
        }

        fn enabled_word(enabled: Option<bool>) -> &'static str {
            match enabled {
                Some(true) => "on",
                Some(false) => "off",
                None => "unreadable",
            }
        }

        /// The framework's own answer to "is Wi-Fi on".
        ///
        /// Not `/sys/class/net/wlan0/operstate`: that says whether the interface is up,
        /// and a station that is on but associated to nothing still reads `dormant`,
        /// which is indistinguishable from a dozen other states.
        fn wifi_enabled() -> Option<bool> {
            let output = Command::new("/system/bin/cmd")
                .args(["wifi", "status"])
                .output()
                .ok()?;
            if !output.status.success() {
                return None;
            }
            let text = String::from_utf8_lossy(&output.stdout);
            let head = text.lines().next()?;
            if head.contains("disabled") {
                Some(false)
            } else if head.contains("enabled") {
                Some(true)
            } else {
                None
            }
        }

        /// The channel the station associated to, in MHz, or `None` if it has not.
        ///
        /// `iw dev wlan0 info` prints `channel 44 (5220 MHz)` only once the interface is
        /// associated, which is exactly the event that matters: the tap cannot move, so
        /// the only useful thing to report is where the station landed.
        fn sta_mhz() -> Option<u16> {
            let output = Command::new("/system/bin/iw")
                .args(["dev", "wlan0", "info"])
                .output()
                .ok()?;
            if !output.status.success() {
                return None;
            }
            let text = String::from_utf8_lossy(&output.stdout);
            // MLO: one channel line per link, or none at all (see `stainfo`). Without a
            // channel line, `share` used to wait out ON_LIMIT_US and report "no association"
            // on a station that was associated.
            if let Some(mhz) = crate::stainfo::pick(&crate::stainfo::info_links(&text)) {
                return Some(mhz);
            }
            if !crate::stainfo::associated_without_channel(&text) {
                return None;
            }
            let link = Command::new("/system/bin/iw")
                .args(["dev", "wlan0", "link"])
                .output()
                .ok()?;
            if !link.status.success() {
                return None;
            }
            crate::stainfo::pick(&crate::stainfo::link_links(&String::from_utf8_lossy(
                &link.stdout,
            )))
        }
    }
}
