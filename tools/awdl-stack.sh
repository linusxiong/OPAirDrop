#!/system/bin/sh
# Brings the patched Wi-Fi stack up on this phone, and leaves a usable AWDL link.
#
# This is a subset of `legacy/module/bin/control.sh` — the KernelSU module that
# used to do this — with everything belonging to the old product removed: no
# `mosey_server`, no QuickShare/provider plumbing, no supervisor, no callback
# bootstrap. What is left is the part this app actually needs:
#
#   1. stop Wi-Fi                          (the driver cannot be replaced live)
#   2. rmmod qca -> provider -> patched qca -> patched mac80211 -> wonder
#   3. create wonder0 as an IBSS and join Apple's AWDL network — always on the
#      social channel, 149, because that is the only frequency the driver will
#      initialise a tap on (see AWDL_FREQ below)
#   4. put Wi-Fi back if this run was asked to share
#
# Steps 2 and 3 both happen with the vendor HAL stopped; see "When the HAL has to
# be stopped" below for why, and why step 4 is last rather than second.
#
# Step 4 is `legacy/module/bin/awdl-link.sh`, inlined. Three facts from that
# script are load bearing and are repeated at the code that depends on them:
#
#   * the vif must be named `wonder0` — wonder.ko resolves its netdev by name
#     in wonder_start(), before add_interface() has run, so any other name dies
#     with ENODEV;
#   * it must be IFF_ADHOC — wonder_rx_handler() only forwards to mac80211 for
#     ADHOC, everything else falls through to RX_HANDLER_PASS and never reaches
#     wonder0 (the radio hears the frames, the interface counts zero);
#   * the IBSS must be joined with Apple's fixed BSSID — mac80211 otherwise
#     elects a random one and then drops every Apple frame at the addr3 check.
#
# Failure handling follows the same rule as the old script, for the same reason:
# once the driver swap has finished, a later failure must NOT roll the stack
# back. The swapped drivers are valid; rolling back there costs Wi-Fi for a
# problem that lives above them.
#
# Usage: awdl-stack.sh start | boot [name] | stop | status | survey | link | share
#        | exclusive | watch | guard
#   start      full sequence; idempotent while the boot id matches
#   boot       the same sequence, for the app to run on itself (no `am
#              force-stop`, daemon started at the end, receipt written to
#              the app's own directory as `stack-state`); `name` is passed
#              to the daemon as `--name`, default its hostname
#   stop       unload and restore the factory drivers
#   status     what is loaded, what the link looks like
#   survey     how the factory Wi-Fi stack looks to the driver packs (read-only;
#              see `cmd_survey`)
#   link       step 4 only (the drivers are already in place)
#   share      give the radio back to Wi-Fi without touching the link
#   exclusive  take it away again (the default state after `start`)
#   watch      start the freeze guard if it is not running (idempotent, returns
#              at once); this is what the app calls when listening is turned on
#   guard      the guard loop itself; started by `watch`/`boot`, not typed
#
# `start` and `boot` differ in exactly two places, and both come from who the
# caller is. `start` is typed by an operator with a shell: it begins with
# `am force-stop com.oshare.airdrop`, because a receiver left running holds a
# socket on an interface that is about to be recreated. `boot` is that app asking
# for itself, where the same line would kill the caller mid-sentence -- so it
# takes down what is holding the interfaces (`awdld`) and leaves the process
# alone. And `boot` ends by starting the daemon and writing a receipt, because
# its caller cannot see stdout.
#
# When the HAL has to be stopped, and when it does not (measured 2026-11-14).
#
# `legacy/module/bin/control.sh` stopped `vendor.wifi_hal_legacy` before the whole
# swap. Half of that turned out to be unnecessary and half turned out to be load
# bearing, and the two halves fail in ways that look alike, so both are recorded
# here with the numbers.
#
# It is *not* needed for the modules that carry Wi-Fi. With Wi-Fi off and the HAL
# `running` the whole time, the cycle below completed rc=0 at every step and the
# phone associated afterwards:
#
#   rmmod qca_cld3_peach_v2   rc=0
#   insmod provider/qca/mac80211   rc=0 0 0
#   svc wifi enable           station associated, channel 149 (5745)
#
# It *is* needed before `insmod wonder.ko`. With the HAL running, `wonder_probe`
# binds to the provider and then fails to register its mac80211 hardware:
#
#   [wonder][mac80211] Set MAC addrs from wlan0: ...
#   [wonder][mac80211] Failed to register mac80211 hardware. Ret: -12
#
# `insmod` still exits 0 and the module still appears in /proc/modules, so the
# only symptom is that neither netdev exists -- and `link_up` then reports
# "wonder wiphy not present (did wonder.ko load?)" about a module that is loaded.
# It is deterministic, not a race: reproduced on two consecutive loads with the
# HAL up (t=35360 and t=35446), and the same load with the HAL `stopped` binds:
#
#   platform qcom,cnss-vendor-wlan-wonder: vendor wonder bound to master device wonder
#   wonder wonder: wonder_master_bind(): Connected to wlan ver 5 (cur: wonder ver 7)!
#
# So the HAL is stopped in one place only -- immediately before `insmod wonder` --
# and resumed by `cmd_start`/`cmd_boot` once the link is up. The `rmmod` gate below
# still probes the HAL as a fallback, because a refusal there and a refusal before
# `wonder` have the same cause and the same cure.
#
# The stop does *not* cover the first bring-up of `wonder0`, which is worth saying
# because it looks like it does. `ip link set wonder0 up` is the first thing that
# runs `wondertap_init`, and the very first attempt after a swap is refused:
#
#   RTNETLINK answers: Operation not supported on transport endpoint
#
# Measured 2026-11-14 on cold `boot` runs, and the attribution went wrong twice
# before the log settled it. With the HAL up, the error arrives after
# `HAL_RUNNING` and `wondertap0` never appears, so the daemon has no tunnel
# (`awdld: cannot read wondertap0's address`) -- and that reads as "the HAL is
# holding the tap". It is not: the same failure happens with the HAL `stopped`
# the whole time, which is the configuration `cmd_boot` actually runs in. What
# distinguishes the two cases is dmesg -- on failure there is not a single wonder
# line, not even `HW started.`, so the request never reached `wonder_start`;
# mac80211/cfg80211 turned it away. On the attempt that succeeds, the log runs
#
#   OPAIRSHAREAUXREADY: rx=opairsharerx0 vdev=1 target=wondertap0 freq=5745
#   Vendor init successful. State set to UP.
#
# i.e. the provider had registered its vendor ops by then. There is no readable
# flag for that (`wonder_master_bind(): Connected to wlan ver 5` is log-only), so
# `link_up` retries six times three seconds apart and treats the retry as the
# test. Every cold `boot` since has needed exactly one retry. The same lesson is
# in `legacy/module/bin/control.sh`: its `awdl_link_up` allows 20 attempts because
# "the first failure after the swap is normal".
#
# Order was also ruled out as the cause. A `HAL_FIRST` build that resumed the HAL
# before `link_up` failed identically at the first attempt -- and then never got
# to the comparison at all, because `insmod wonder` started returning -12. That
# is a second finding, and it is not about the HAL either: the -12 came with
# `warn_alloc` / `__alloc_pages_slowpath` next to `ieee80211_txq_setup_flows+0x1e8`
# in the trace, so `ieee80211_register_hw` can fail for want of memory even with
# the HAL down. Four retries at three seconds were not enough on that run; the
# loop in `load_stack` now allows six with a backoff and reports free memory.

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
BASE=${BASE:-$SCRIPT_DIR}
STATE=$BASE/state
AWDL_IF=wonder0

# Where the kernel's module list and symbol table are, and where the factory modules
# live. Fixed on a phone; only a test that sources this file for its functions
# (AWDL_STACK_LIB=1) may point them at fixtures.
if [ "${AWDL_STACK_LIB:-}" != 1 ]; then
    PROC_MODULES= PROC_KALLSYMS= STOCK_KO_DIRS= MODCHECK_REF_DIRS= SYS_PCI= BOOT_ID_FILE=
    SYS_MODULE= BOOT_MODULE_PAYLOAD= SYS_NET= SYS_IEEE80211= DATA_DIR=
fi
PROC_MODULES=${PROC_MODULES:-/proc/modules}
PROC_KALLSYMS=${PROC_KALLSYMS:-/proc/kallsyms}
STOCK_KO_DIRS=${STOCK_KO_DIRS:-/vendor/lib/modules /vendor_dlkm/lib/modules /system/lib/modules /odm/lib/modules}
MODCHECK_REF_DIRS=${MODCHECK_REF_DIRS:-/vendor_dlkm/lib/modules /vendor/lib/modules /system_dlkm/lib/modules /odm/lib/modules}
SYS_PCI=${SYS_PCI:-/sys/bus/pci/devices}
BOOT_ID_FILE=${BOOT_ID_FILE:-/proc/sys/kernel/random/boot_id}
SYS_MODULE=${SYS_MODULE:-/sys/module}
SYS_NET=${SYS_NET:-/sys/class/net}
SYS_IEEE80211=${SYS_IEEE80211:-/sys/class/ieee80211}
DATA_DIR=${DATA_DIR:-/data}

# PHY class for the AWDL data frames.
#
# `passthru_awdl_phy` is not a diagnostic knob: it becomes
# `tx_param.preamble_type = BIT(phy)` on every data frame. It used to be pinned
# to 2 (HT) for every profile, including the 80 MHz one, on the belief that 2
# meant VHT. It does not; see below. The value now follows the bandwidth,
# because an HT preamble on an 80 MHz vdev is not a legal rate class.
#
# 2026-11-22: that caveat IS the wide profile's default now, not a fallback.
# `passthru_awdl_phy` is a WMI_RATE_PREAMBLE index -- 0 OFDM, 1 CCK, 2 HT,
# 3 VHT, 4 HE -- NOT the wondertap enum (0 LEGACY, 1 HT, 2 VHT, 3 HE, 4 EHT).
# The two scales coincide only at 2 and 3, which is why `2` looked like VHT and
# shipped as HT for so long. HT caps at 40 MHz and at a 4095-octet MPDU, so an
# 80 MHz vdev transmitting HT preambles cannot carry the 7935-octet A-MSDUs
# `amsdu_bytes` asks for: the oversize ones are exactly the frames that show up
# as `followers_dropped`. VHT is the first preamble class that is both legal on
# 80 MHz and allowed to carry an MPDU that large.
#
# EHT is still not reachable from here. `preamble_type` is a 5-bit field
# (WMI_TX_SEND_PARAM_PREAMBLE_SET(dword1, 15, 5)) and EHT needs BIT(5), which
# masks to zero -- "firmware picks", reported as success. The only EHT channel
# is wmi_vdev_param_fixed_rate (preamble at bit 8), see
# wlan_hdd_wondertap.c::opairshare_wt_set_fixed_rate().
#
# The four knobs below are one decision, not four. VHT on an HT20 vdev is not a
# legal rate class any more than HT is on an 80 MHz one, and 11454 octets is the
# *VHT* A-MSDU ceiling -- an HT vdev cannot carry it. So they follow the same
# `$STATE/wide` switch the join and `passthru_ht` follow, and the narrow profile
# stays byte-identical to the 3.24 MB/s baseline it was measured on.
# Wide (EHT80 / 80 MHz) is the default profile unless `$STATE/narrow` exists or
# `WIDE=0` is explicitly requested: `passthru_ht=0 passthru_chan_11ac=1` brings
# up `chanmode 26 (11BE_EHT80), center_chan 5775, tx_ss=2, rx_ss=2`, while
# keeping discovery TX conservative (HT20 1SS MCS7) until awdld's RateController widens to
# VHT80 2SS MCS9 once data moves.
#
# CRITICAL: `AWDL_PHY_DEF` MUST stay `2` (HT) even in the wide profile --
# passing `passthru_awdl_phy=3` on an 80 MHz vdev triggers firmware hang
# (`mhi cause=7003`) and phone reboot. `AWDL_PHY=2 AWDL_MCS=7` is proven stable
# on the EHT80 vdev while `wonder-ven rate` drives VHT80 during transfer.
WIDE_PROFILE=1
if [ -f "$STATE/narrow" ] || [ "${WIDE:-1}" = 0 ]; then
    WIDE_PROFILE=0
fi
if [ "$WIDE_PROFILE" = 1 ]; then
    # Wide: 80 MHz EHT80 join, safe HT data-bridge preamble, VHT A-MSDU ceiling.
    AWDL_PHY_DEF=2
    AWDL_MCS_DEF=7
    AMSDU_MAX=${AMSDU_MAX:-8}
    AMSDU_BYTES=${AMSDU_BYTES:-11454}
    VEN_PRE_DEF=1; VEN_BW_DEF=0; VEN_GI_DEF=1; VEN_NSS_DEF=1; VEN_MCS_DEF=7
else
    # Narrow: HT20 join, HT preamble, HT A-MSDU ceiling.
    AWDL_PHY_DEF=2
    AWDL_MCS_DEF=7
    AMSDU_MAX=${AMSDU_MAX:-5}
    AMSDU_BYTES=${AMSDU_BYTES:-7935}
    VEN_PRE_DEF=1; VEN_BW_DEF=0; VEN_GI_DEF=1; VEN_NSS_DEF=1; VEN_MCS_DEF=7
fi

# A/B knob for the data-frame rate class, same shape as VEN_* below.
#
# This exists because the wide profile's VHT request is the only untested step
# between the known-good shape and a firmware hang (2026-11-22 10:53,
# `Received firmware hang event`, mhi `cause=7003`, 0.9 s after the IBSS came
# up). Everything else in the wide profile -- EHT80 vdev, 2 SS, bw_mask=80 MHz
# -- was already in place on 2026-11-20 and survived, so the preamble class is
# the variable. `AWDL_PHY=2 AWDL_MCS=7 tools/awdl-stack.sh boot` puts the rate
# class back to HT while keeping the wide join and A-MSDU ceiling, which
# separates "VHT preamble crashes firmware" from "80 MHz join crashes firmware"
# without a rebuild.
AWDL_PHY=${AWDL_PHY:-$AWDL_PHY_DEF}
AWDL_MCS=${AWDL_MCS:-$AWDL_MCS_DEF}

# The vdev's fixed TX rate, in `wonder-ven rate` terms. This is a SECOND enum
# family from AWDL_PHY above and must not be confused with it:
#
#   wonder-ven rate : preamble LEGACY=0 HT=1 VHT=2 HE=3 EHT=4
#   passthru_awdl_phy (WMI_RATE_PREAMBLE): OFDM=0 CCK=1 HT=2 VHT=3 HE=4 EHT=5
#
# They only coincide at 2 and 3, which is exactly why `phy=2` spent so long
# looking like VHT when it was HT. The narrow defaults below are not a guess:
# they are what `wonder-ven feed` already hardcodes, so leaving them in place
# keeps the narrow profile byte-identical to the measured 3.24 MB/s baseline.
#
# Overridable from the environment so a slower knob can be tried without editing
# the file: `VEN_PRE=4 tools/awdl-stack.sh boot`. EHT is deliberately not the
# default -- see the long note at the call site, the vdev is created in chanmode
# VHT80 and a preamble above the vdev's own mode has no rate table to draw from.
VEN_PRE=${VEN_PRE:-$VEN_PRE_DEF}
VEN_BW=${VEN_BW:-$VEN_BW_DEF}
VEN_GI=${VEN_GI:-$VEN_GI_DEF}
VEN_NSS=${VEN_NSS:-$VEN_NSS_DEF}
VEN_MCS=${VEN_MCS:-$VEN_MCS_DEF}

# Does our ADDBA Response advertise A-MSDU Supported?  (`BIT(0)` of the BA
# Parameter Set, which upstream writes as a hard 0.)
#
# This is the receive direction's only lever and it is not bandwidth-dependent,
# so it is not inside the wide/narrow branch. A peer will not put more than one
# MSDU in an MPDU towards a receiver that said it cannot take them -- that is
# the whole 3.42 MB/s -> 13.00 MB/s step in the reference driver, and it is why
# receive sits still no matter how wide the channel is.
#
# Claims like this are safe to test because the REO deaggregates in hardware:
# dp_rx sees an nbuf chain with one MSDU per buffer, not an A-MSDU. Override
# with `BA_AMSDU=0 tools/awdl-stack.sh boot` to get the old byte-for-byte path.
if [ -z "${BA_AMSDU:-}" ] && [ -f "$STATE/ba-amsdu" ]; then
    BA_AMSDU=$(tr -d ' \t\r\n' < "$STATE/ba-amsdu" 2>/dev/null) || true
fi
BA_AMSDU=${BA_AMSDU:-1}
# The frequency to feed the tap and join the IBSS on. It is not a variable: it is
# always the social channel, and `AWDL_FREQ` can only produce a complaint.
#
# Earlier versions of this file spent a lot of words on "follow the STA" and
# treated 5745 as one choice among many. It is not a choice. The driver refuses
# every other frequency: `opairshare_pas_rx_fixed_channel()` in
# `legacy/kernel/driver/wma_opairshare_pas_mgmt.h` returns -EOPNOTSUPP unless the
# requested frequency is exactly 5745, and the comment above that check ends the
# discussion --
#
#     /* Fixed149 profile: this does not establish general hopping support. */
#
# It refuses inside `wonder_start`, i.e. *after* `wonder-ven feed` has already
# answered ok, so a bad frequency looks like a successful feed followed by an
# inexplicable `ip link set wonder0 up` failure ("Operation not supported on
# transport endpoint"). dmesg has the rest: `OPAIRSHARERXAUTO: unsupported
# request freq=5220 ... bandwidth_enum=0` then `Vendor init failed: -95`.
#
# The old "follow the STA" story came from three ping runs -- STA and tap both on
# 5745: 10% loss; STA roamed to 5220 with the tap left on 5745: 72% loss; Wi-Fi
# off, radio exclusive: 0% -- and it read the middle row as "followed, but
# lossy". Nothing was followed. Measured on this phone 2026-11-14, with `awdld`
# live, three ways of moving a link to 5220 all failed the same way: retuning in
# place, `iw dev del` + `interface add` on the new frequency, and `rmmod wonder`
# followed by a fresh `insmod wonder.ko physical_name=wondertap0
# virtual_name=wonder0`. Each one answered -EOPNOTSUPP, and the first two also
# took `wondertap0` and `awdld` down with them and brought the link back on a new
# MAC. So the 72% was the price of the STA going away, not the price of chasing
# it, and there was never a code path that could have chased it.
#
# What is left is honest and smaller: the tap sits on 149, the daemon announces
# 149, and the only thing that varies is whether wlan0 is also on the radio. That
# is `KEEP_WIFI` below, and it costs no reconfiguration at all -- see the numbers
# there.
#
# The `:-` is load bearing: a bare `AWDL_FREQ=` reads as "empty is the default" and
# silently wipes the environment. Found by trying it -- the override this file
# used to document, `AWDL_FREQ=5220 awdl-stack.sh link`, printed
# `link_freq=5745 source=no-sta` and the radio never moved. The override is now
# inert by design, but the assignment is still guarded so that passing one gets a
# message instead of a shrug.
AWDL_FREQ=${AWDL_FREQ:-}
SOCIAL_FREQ=5745

# Whether `start` puts Wi-Fi back the way it found it before bringing the link up.
#
# It used to, unconditionally, which made the tap share the radio with the STA.
# Three runs of this binary against the same peer, 40 pings each at 0.2 s:
#
#   STA on 5745, tap on 5745 (same channel)        10% loss, min RTT   7 ms
#   STA roams to 5220 mid-run, tap still on 5745   72% loss, phy=44! in STAT
#   Wi-Fi off, radio exclusive to the tap           0% loss, min RTT  24 ms
#
# No row here can be blamed on the tap failing to follow, because it cannot
# follow; see the AWDL_FREQ block above. What the rows actually measure is how
# much of the radio the STA is taking. Same AP, so same channel: 10%. Different
# APs on one SSID, phone picking by signal: 72%.
#
# Which leaves the question this variable answers -- is the phone online or not
# -- and the good news is that it is a hot switch: measured on 2026-11-14 with
# one `awdld` and one peer, `ping6 -c 20 -i 0.2`, in three consecutive phases:
#
#   exclusive (Wi-Fi off)                     20/20,  0% loss, rx=96p
#   `svc wifi enable`, STA landed on 5220     11/20, 45% loss, rx=133p
#   `svc wifi disable`                        20/20,  0% loss, rx=181p
#
# Nothing was rebuilt across those phases: tap ifindex stayed 141, `awdld` stayed
# up, the tunnel stayed up. So sharing does not cost a teardown, a new MAC, or a
# dropped daemon -- it costs coexistence, which is 45% here because 5220 is two
# bands of separation away from 149, and would be near 10% against an AP on 149.
#
# Left empty rather than defaulted to 0 so that "the caller said nothing" and
# "the caller said 0" stay different statements: the first follows whatever the
# app's switch was last left at, the second means exclusive regardless of it.
KEEP_WIFI=${KEEP_WIFI:-}

AWDL_SSID=awdl0
AWDL_BSSID=00:25:00:ff:94:73
HAL=vendor.wifi_hal_legacy
PCI=$SYS_NET

# Which driver pack this phone takes (docs/DRIVER-PACKS.md).
#
# The app stages one `pack-<id>.env` per pack it carries, generated at build time from
# `kernel/packs/<id>/pack.json`, next to that pack's modules. Every pack whose board or SoC
# model and kernel glob match this phone is a candidate; `PACK=<id>` forces one.
#
# The model list (`ro.product.model`) is a preference, not a gate. Packs that name this
# phone's model come first ("named"); the others ("compat") follow. Within each of the two,
# a pack built from the same qcacld version as the factory driver (`driver_version`) comes
# first, and id order decides the rest. A compat pack was built for another phone (the 15 and 15T share board, SoC
# and chip but not their factory Wi-Fi modules), so it is only taken after `awdld
# modcheck` says yes and the factory driver is the WCN7851's (see `compat_refusal`). The
# boot autoload takes a pack straight away only when this model is in its
# `devices.verified`; any other pack, named or not, only once it has been installed by hand
# on this kernel and system build (`install_recorded`).
#
#   canoe and the op15-* packs (SM8850, kernel 6.12-android16): the factory image
#         already ships Google's Wonder stack -- `wonder.ko` is loaded at boot, cnss2
#         creates the provider device from DT. (Not every build's mac80211 has a rate
#         control wonder can use: see load_stack.) Only qca and wonder are swapped, and the factory `wonder` has to leave first (it owns the
#         `wonder` wiphy and binds to the same provider): `PACK_FACTORY_WONDER=replace`.
#
# With no pack env at all (modules pushed by hand next to this script) the SM8750 file
# names are assumed, as before packs existed. `insmod` takes the module name from
# .modinfo, never from the file name, so a pack may stage `wonder.canoe.ko`.
pack_matches() {
    # $1 = env file. Runs in a subshell so a non-matching pack leaves nothing behind.
    (
        # shellcheck disable=SC1090
        . "$1" || exit 1
        [ -z "${PACK:-}" ] || { [ "$PACK" = "$PACK_ID" ]; exit $?; }
        _hit=0
        for _b in $PACK_BOARD; do [ "$_b" = "$PACK_HOST_BOARD" ] && _hit=1; done
        for _s in $PACK_SOC; do [ "$_s" = "$PACK_HOST_SOC" ] && _hit=1; done
        [ "$_hit" = 1 ] || exit 1
        [ -n "$PACK_KERNEL" ] || exit 0
        # shellcheck disable=SC2254  # the glob comes from pack.json on purpose
        case "$PACK_HOST_KERNEL" in $PACK_KERNEL) exit 0 ;; esac
        exit 1
    )
}
# Board or SoC alone, for `survey` to tell "another kernel" from "another platform".
pack_platform_matches() {
    (
        # shellcheck disable=SC1090
        . "$1" || exit 1
        for _b in $PACK_BOARD; do [ "$_b" = "$PACK_HOST_BOARD" ] && exit 0; done
        for _s in $PACK_SOC; do [ "$_s" = "$PACK_HOST_SOC" ] && exit 0; done
        exit 1
    )
}
# Whether a pack names this phone's model (case-insensitive, whole string). A pack forced
# with `PACK=<id>` counts as named: whoever forces one has decided it fits.
pack_names_model() {
    (
        PACK_MODEL=
        # shellcheck disable=SC1090
        . "$1" || exit 1
        [ -z "${PACK:-}" ] || exit 0
        _want=$(printf '%s' "$PACK_HOST_MODEL" | tr 'A-Z' 'a-z')
        [ -n "$_want" ] || exit 1
        for _m in $PACK_MODEL; do
            [ "$(printf '%s' "$_m" | tr 'A-Z' 'a-z')" = "$_want" ] && exit 0
        done
        exit 1
    )
}
# Whether a pack was built from qcacld version $2 (`driver_version` in pack.json).
pack_driver_version_is() {
    (
        PACK_DRIVER_VERSION=
        # shellcheck disable=SC1090
        . "$1" || exit 1
        [ -n "$PACK_DRIVER_VERSION" ] && [ -n "$2" ] || exit 1
        [ "$(printf '%s' "$PACK_DRIVER_VERSION" | tr 'a-z' 'A-Z')" = "$(printf '%s' "$2" | tr 'a-z' 'A-Z')" ]
    )
}
# The phone and its pack: the host's board, SoC, model and kernel (getprop, uname), then every
# pack description matched against them (pack_select below). On the phone that is three getprop, a
# uname and a subshell or two per pack description -- some 55 forks and 40 execs -- on every run of
# this file, twice per wake through awdld.
pack_host() {
    PACK_HOST_BOARD=$(getprop ro.board.platform 2>/dev/null || true)
    PACK_HOST_SOC=$(getprop ro.soc.model 2>/dev/null || true)
    PACK_HOST_MODEL=$(getprop ro.product.model 2>/dev/null || true)
    PACK_HOST_KERNEL=$(uname -r 2>/dev/null || true)
}
# The factory qcacld version, once preflight has read it (`factory_driver_version`).
# Empty means unknown, and then each tier keeps id order.
FACTORY_DRV_VER=${FACTORY_DRV_VER:-}
# Every pack that matches this phone, in four groups: named and built from the factory's
# qcacld version, other named, compat and built from it, other compat; id order within each. Several can match:
# the same model and KMI generation can still differ in a vendor module's interface (the
# OnePlus 15's 16.0.10.601 and its ColorOS 17 builds disagree on one cfg80211 CRC), and
# only `select_pack_by_abi` can tell which build fits.
matching_packs() {
    _mp_ns= _mp_n= _mp_cs= _mp_c=
    for _pack_env in "$BASE"/pack-*.env; do
        [ -f "$_pack_env" ] && pack_matches "$_pack_env" || continue
        _mp_same=0
        if [ -n "$FACTORY_DRV_VER" ] && pack_driver_version_is "$_pack_env" "$FACTORY_DRV_VER"; then
            _mp_same=1
        fi
        if pack_names_model "$_pack_env"; then
            if [ "$_mp_same" = 1 ]; then _mp_ns="$_mp_ns $_pack_env"; else _mp_n="$_mp_n $_pack_env"; fi
        else
            if [ "$_mp_same" = 1 ]; then _mp_cs="$_mp_cs $_pack_env"; else _mp_c="$_mp_c $_pack_env"; fi
        fi
    done
    for _pack_env in $_mp_ns $_mp_n $_mp_cs $_mp_c; do
        printf '%s\n' "$_pack_env"
    done
}
use_pack() {
    PACK_MODEL=
    PACK_DRIVER_VERSION=
    # shellcheck disable=SC1090
    . "$1"
    KO_QCA=$PACK_KO_QCA
    KO_WONDER=$PACK_KO_WONDER
    KO_PROVIDER=$PACK_KO_PROVIDER
    KO_MAC=$PACK_KO_MAC
}
PACK_ID=
PACK_SELECTED=
pack_select() {
    [ -z "$PACK_SELECTED" ] || return 0
    PACK_SELECTED=1
    pack_host
    _pack_first=$(matching_packs | head -n 1)
    [ -n "$_pack_first" ] && use_pack "$_pack_first"
    # The pack preflight chose this boot (see `select_pack_by_abi`), so that `stop`,
    # `status` and the guard name the same one.
    if [ -n "$PACK_ID" ] && [ -r "$STATE/pack-chosen" ]; then
        read -r _chosen_boot _chosen_id < "$STATE/pack-chosen" || true
        _cur_boot=$(cut -d- -f1 "$BOOT_ID_FILE" 2>/dev/null)
        if [ -n "$_chosen_id" ] && [ "$_chosen_boot" = "$_cur_boot" ] && [ "$_chosen_id" != "$PACK_ID" ] \
            && [ -f "$BASE/pack-$_chosen_id.env" ] && pack_matches "$BASE/pack-$_chosen_id.env"; then
            use_pack "$BASE/pack-$_chosen_id.env"
        fi
    fi
    if [ -n "$PACK_ID" ]; then
        :
    elif ls "$BASE"/pack-*.env >/dev/null 2>&1; then
        # Packs are present but none is for this phone: preflight says so by name.
        KO_QCA= KO_WONDER= KO_PROVIDER= KO_MAC=
        PACK_FACTORY_WONDER=none
    else
        PACK_ID=legacy
        PACK_FACTORY_WONDER=none
        PACK_QCA_PARAMS=
        KO_QCA=qca_cld3_peach_v2.ko
        KO_WONDER=wonder.ko
        KO_PROVIDER=opairshare_wonder_provider.ko
        KO_MAC=mac80211.ko
    fi
    PACK_QCA_PARAMS=${PACK_QCA_PARAMS:-}
}
# Every entry selects the pack first -- except awdld's own wake and sleep (wake-iface, post-wake,
# sleep-iface), which build and take down the link of the drivers already loaded and use no pack
# word but PACK_ID in two fault slips (note_busy, mark_stop_failed select it themselves). The
# library mode (tests) selects as every entry did.
case "${1:-}" in
    wake-iface|post-wake|sleep-iface) ;;
    *) pack_select ;;
esac
# `auto`: the 15/15T packs. Builds from 16.0.7.x on ship Google's Wonder (replace it);
# earlier ones have none, and the pack's provider stands in for cnss2's hook instead.
replaces_factory_wonder() {
    case "${PACK_FACTORY_WONDER:-none}" in
        replace) return 0 ;;
        # A factory wonder that is loaded, or that we took out this boot, counts even if
        # its file is not in one of the four directories find_stock_ko knows.
        auto) [ -n "$(find_stock_ko wonder.ko 2>/dev/null)" ] || stock_wonder_loaded \
                || same_boot "$STATE/stock-wonder-removed" ;;
        *) return 1 ;;
    esac
}
# Whether cnss2 lacks the Wonder hook our qca calls, so the pack's provider must
# export it. Asked of kallsyms, as upstream does (49cb087); cnss2 stays loaded
# across the qca swap, so the answer does not change under us.
# Decided once per run (preflight asks first, while the factory stack is intact). An
# unreadable kallsyms (a confined temporary root) must not read as "missing": loading
# the provider next to a cnss2 that exports the hook fails as a duplicate export after
# the factory qca is gone. Without kallsyms, a factory wonder.ko means the system has
# Wonder, hence the hook.
provider_needed() {
    if [ -z "${PROVIDER_NEEDED:-}" ]; then
        if head -n 1 "$PROC_KALLSYMS" >/dev/null 2>&1; then
            if grep -qw cnss_set_vendor_wonder_priv_data "$PROC_KALLSYMS" 2>/dev/null; then
                PROVIDER_NEEDED=0
            else
                PROVIDER_NEEDED=1
            fi
        elif [ -n "$(find_stock_ko wonder.ko 2>/dev/null)" ] || stock_wonder_loaded; then
            PROVIDER_NEEDED=0
        else
            PROVIDER_NEEDED=1
        fi
    fi
    [ "$PROVIDER_NEEDED" = 1 ]
}

boot_id() { cat "$BOOT_ID_FILE"; }
# The first group of the UUID, plus a fallback word. The receipt carries this so
# the app can tell "the stack is up" from "the stack was up last time the phone
# was on": `files/stack-state` survives a reboot, so without a boot name a cold
# phone shows the previous run's `daemon=` and calls itself ready.
boot_short() {
    _bs=
    read -r _bs < "$BOOT_ID_FILE" 2>/dev/null
    _bs=${_bs%%-*}
    echo "${_bs:-unknown}"
}
loaded() { grep -q "^$1 " "$PROC_MODULES"; }
# Ours vs the factory one: both are called `wonder`, only ours has `virtual_name`.
# On sun there is no factory wonder, so this is the same as `loaded wonder`.
our_wonder_loaded() { loaded wonder && [ -e "$SYS_MODULE/wonder/parameters/virtual_name" ]; }
stock_wonder_loaded() { loaded wonder && [ ! -e "$SYS_MODULE/wonder/parameters/virtual_name" ]; }
# Ours carries the passthru_* parameters; the factory qca has none.
our_qca_loaded() { loaded qca_cld3_peach_v2 && [ -e "$SYS_MODULE/qca_cld3_peach_v2/parameters/passthru_fwtype" ]; }
same_boot() { [ -r "$1" ] && [ "$(cat "$1" 2>/dev/null)" = "$(boot_id)" ]; }
mark() { boot_id > "$STATE/$1"; }
say() { echo "$*"; }
die() { echo "ERROR: $*"; exit 1; }

mkdir -p "$STATE" && chmod 700 "$STATE"

# ---------------------------------------------------------------------------
# 驱动栈互斥锁
#
# boot / start / stop / sleep / wake / link，以及 awdld 自己调用的 sleep-iface /
# wake-iface，都会动 wonder0、内核模块或 Wi-Fi 开关，同一时刻只能跑一个。App 里的
# `DriverSetup.RUNNING` 只拦得住 App 自己发起的 boot/stop：su 回退的 wake 可能转进整套
# cmd_boot，guard 也会自己拉起 boot。两套换驱动叠在一起，正是会让手机丢掉 Wi-Fi 驱动的
# 那种交错，所以锁放在脚本里，谁来调用都绕不过去。
#
# 用 mkdir 而不用 flock：flock 的 fd 会被后台拉起的 awdld / guard 继承，锁就再也放不掉；
# 目录锁只属于创建它的这个 shell。目录里记「pid 入口」，持有者已经不在（被杀、崩溃）就当
# 残留接管。同一个 shell 里重入（cmd_wake 转进 cmd_boot）直接放行。
STACK_LOCK=$STATE/stack.lock
STACK_LOCK_HELD=
STACK_LOCK_BUSY=

# A process's command line with its NULs as spaces; empty once it has gone.
#
# Not `tr < /proc/<pid>/cmdline`: when the process exits between `kill -0` and the read,
# the read fails with ESRCH, and toybox `tr` (0.8.12 on Android 16) retries it forever at
# full CPU. Found on the 15T: a `watch` from 17:44 still waiting at 22:00 on its `tr`, which
# had used 4 h 16 min of CPU by then. `cat` gives up on the error and closes the pipe, and
# `tr` then reads an end of file.
proc_cmdline() {
    cat "/proc/$1/cmdline" 2>/dev/null | tr '\0' ' '
}

# 打印仍然活着的持锁者「pid 入口」；锁空闲、或持有者已经不在时什么都不打印。
stack_lock_holder() {
    [ -r "$STACK_LOCK/pid" ] || return 0
    _lk_pid=
    _lk_cmd=
    read -r _lk_pid _lk_cmd 2>/dev/null < "$STACK_LOCK/pid"
    [ -n "$_lk_pid" ] || return 0
    # 写着自己 pid 却不是自己拿的锁，只能是 pid 复用后的残留。
    [ "$_lk_pid" = "$$" ] && [ -z "$STACK_LOCK_HELD" ] && return 0
    kill -0 "$_lk_pid" 2>/dev/null || return 0
    # pid 可能已被别的进程复用：只认还在跑本脚本的进程。
    proc_cmdline "$_lk_pid" | grep -q 'awdl-stack' || return 0
    echo "$_lk_pid ${_lk_cmd:-?}"
}

# $1 = 最多等几秒，$2 = 记进锁里的入口名。拿到锁返回 0；等不到返回 1，
# 持锁者留在 STACK_LOCK_BUSY 里。
stack_lock() {
    [ -n "$STACK_LOCK_HELD" ] && return 0
    _lk_left=${1:-0}
    while :; do
        if mkdir "$STACK_LOCK" 2>/dev/null; then
            echo "$$ ${2:-?}" > "$STACK_LOCK/pid"
            STACK_LOCK_HELD=1
            klog_sweep
            return 0
        fi
        STACK_LOCK_BUSY=$(stack_lock_holder)
        if [ -z "$STACK_LOCK_BUSY" ]; then
            # 没有活着的持有者。刚 mkdir、还没写 pid 的那一瞬间也会走到这里，
            # 所以没有 pid 的空锁要放满 5 秒才回收。
            _lk_now=$(date +%s)
            _lk_mtime=$(stat -c %Y "$STACK_LOCK" 2>/dev/null || echo "$_lk_now")
            _lk_age=$(( _lk_now - _lk_mtime ))
            if [ -s "$STACK_LOCK/pid" ] || [ "$_lk_age" -ge 5 ]; then
                say "STACK_LOCK stale ($(cat "$STACK_LOCK/pid" 2>/dev/null || echo 'no pid')); taking over"
                if mv "$STACK_LOCK" "$STACK_LOCK.stale.$$" 2>/dev/null; then
                    rm -rf "$STACK_LOCK.stale.$$"
                fi
                continue
            fi
        fi
        [ "$_lk_left" -gt 0 ] || return 1
        sleep 1
        _lk_left=$((_lk_left - 1))
    done
}

stack_unlock() {
    [ -n "$STACK_LOCK_HELD" ] || return 0
    STACK_LOCK_HELD=
    _lk_pid=
    [ -r "$STACK_LOCK/pid" ] && read -r _lk_pid _lk_cmd 2>/dev/null < "$STACK_LOCK/pid"
    [ "$_lk_pid" = "$$" ] && rm -rf "$STACK_LOCK"
    return 0
}

# 在锁里跑一个会动驱动栈的入口：$1 = 最多等锁几秒，其余是入口函数和它的参数。
# 等不到锁时不写回执、不碰任何东西，只打印 STACK_BUSY 并返回 23，
# 让调用方分得清「这次被拒」和「装/卸失败」。
locked() {
    _lk_wait=$1
    shift
    _lk_entry=${1#cmd_}
    if ! stack_lock "$_lk_wait" "$_lk_entry"; then
        # App 靠这一行区分「root 没拿到」和「脚本跑了但被拒」，被拒也要打。
        say 'STACK_SCRIPT_BEGIN'
        say "STACK_BUSY $_lk_entry refused after ${_lk_wait}s: another stack operation is running (holder=${STACK_LOCK_BUSY:-unknown})"
        return 23
    fi
    # `exit`（例如 die）回不到这里，交给 EXIT trap 放锁；收到 HUP/INT/TERM 时放锁并以标准信号码退出。
    trap 'stack_unlock' EXIT
    trap 'stack_unlock; exit 129' HUP
    trap 'stack_unlock; exit 130' INT
    trap 'stack_unlock; exit 143' TERM
    "$@"
    _lk_rc=$?
    stack_unlock
    trap - EXIT HUP INT TERM
    return "$_lk_rc"
}

# The app that owns the tunnel is also the app that owns the radio switch. Its
# private directory is `drwx------` and one uid wide, so the kernel answers "who
# may ask for the radio" without this script or the daemon inventing a policy:
# uid 10415 and root, nothing else.
#
# Fixed rather than configurable for the same reason `--uid` defaults to it --
# the IPv6 rule for the tunnel is keyed on that number, and a script pointed at
# a different package would quietly ask for a different phone's radio.
# SM8850 分支的包名（上游原版是 com.oshare.airdrop）；组件类仍在 com.oshare.airdrop 下。
APP=com.oshare.airdrop.sm8850
APP_CLASSES=com.oshare.airdrop
BOOT_MODULE_ID=opairdrop_sm8850_boot
# The boot module's payload: its service.sh runs this script with BASE set to it.
BOOT_MODULE_PAYLOAD=${BOOT_MODULE_PAYLOAD:-/data/adb/modules/$BOOT_MODULE_ID/payload}
app_dir() { echo "/data/data/$APP/files"; }
# Whether the app is installed. Not `/data/data/$APP` alone: before the first unlock after a
# boot, file-based encryption leaves the credential-encrypted data directories without their
# names, so the guard the boot module starts read a locked phone as an uninstall and stopped
# the daemon (upstream 7fa8093). The device-encrypted data and the code directory are there.
app_data_readable() { [ -d "$DATA_DIR/data/$APP" ]; }
app_installed() {
    app_data_readable && return 0
    [ -d "$DATA_DIR/user_de/0/$APP" ] && return 0
    # One pattern at a time: `ls -d a b` fails when either is missing, and on Android 11+
    # the second form (no random parent) never exists.
    for _ai in "$DATA_DIR"/app/*/"$APP"-* "$DATA_DIR"/app/"$APP"-*; do
        [ -d "$_ai" ] && return 0
    done
    return 1
}
app_uid() { stat -c %u "/data/data/$APP" 2>/dev/null; }
ctl_req() { echo "$(app_dir)/radio-share"; }
ctl_ack() { echo "$(app_dir)/radio-state"; }

# A numeric awdld knob: the environment value ($1) if set, else the first line
# of a file in the app's files dir ($2); kept only if, once spaces, tabs and a
# trailing CR are dropped, it is 1-4 digits and lies in [$3, $4].
# The file is the switch a released build can reach without a rebuild:
#   su -c 'echo 16 > /data/data/com.oshare.airdrop.sm8850/files/rx-gro'
# and it takes effect at the next daemon start. Anything else -- missing, a
# second line, a sign, a decimal point, out of range -- prints nothing, so the
# daemon keeps its own default: a stray file must never be what stops awdld
# from starting, and `47<newline>0` must not read as 470.
daemon_knob() {
    _v=$1
    if [ -z "$_v" ] && [ -r "$(app_dir)/$2" ]; then
        IFS= read -r _v < "$(app_dir)/$2" 2>/dev/null
    fi
    _v=$(printf '%s' "$_v" | tr -d ' \t\r')
    case "$_v" in ''|*[!0-9]*) return 0 ;; esac
    [ "${#_v}" -le 4 ] || return 0
    if [ "$_v" -ge "$3" ] && [ "$_v" -le "$4" ]; then
        echo "$_v"
    fi
    return 0
}

# `cmd wifi status` prints "Wifi is enabled" / "Wifi is disabled" on a line of its own, and other
# lines after it that may say "disabled" about something else (scanning, verbose logging, a
# network). Only that one line is read: a word anywhere in the output used to read as Wi-Fi off.
# Output without it is rc 3, unknown.
wifi_state() {
    text=$(cmd wifi status 2>/dev/null) || return 3
    case "$(printf '%s\n' "$text" | awk '/^[ \t]*Wifi is (enabled|disabled)/ { print; exit }')" in
        *'Wifi is disabled'*) echo 0 ;;
        *'Wifi is enabled'*) echo 1 ;;
        *) return 3 ;;
    esac
}

# ---------------------------------------------------------------------------
# Keeping the receiving hook schedulable.
#
# The half of the bridge that turns an incoming offer into a dialog lives inside
# `com.coloros.oshare`. That process has no visible component of its own: we
# bring it up with `am startservice`, the service returns within a second, and
# the process falls straight to `oom_score_adj=905` with `cpuset=/background`.
# This ROM freezes anything at or above `freezer_cutoff_adj` (900) into
# `cgroup.freeze`, and a frozen process is not scheduled even when a socket it
# owns has data waiting -- `recvfrom` never returns, the bytes sit in
# `rx_queue`, and the app hears nothing until the sender gives up 30s later.
#
# Measured on this phone: with the hook frozen, every published event was
# written, acknowledged by the kernel, and then delivered minutes later or not
# at all; the three probe runs all ended `503` at 30.0s. `cmd deviceidle
# whitelist +com.coloros.oshare` did not prevent it (whitelisted, still frozen).
# With `cached_apps_freezer disabled`, the same event arrived in the same
# millisecond it was written and the dialog came up, and the probes turned into
# `503` at 8.9s (refused by the user) and `200 OK` at 8.8s (accepted).
#
# So this is not tuning, it is a prerequisite of the same kind as `svc wifi
# disable`: a system-wide resource the share session takes for as long as it
# lasts, and hands back when it ends.
FREEZER_KEY=cached_apps_freezer

freezer_state() {
    settings get global "$FREEZER_KEY" 2>/dev/null || echo null
}

freezer_off() {
    prev=$(freezer_state)
    # First writer wins. A second `boot` in the same session must not overwrite
    # the user's original value with the `disabled` we put there ourselves.
    [ -e "$STATE/freezer-before" ] || echo "$prev" > "$STATE/freezer-before"
    [ "$prev" = disabled ] && return 0
    if settings put global "$FREEZER_KEY" disabled 2>/dev/null; then
        say 'FREEZER_OFF'
        return 0
    fi
    say 'freezer could not be disabled; incoming offers may not reach the hook'
    return 1
}

freezer_restore() {
    prev=$(cat "$STATE/freezer-before" 2>/dev/null)
    rm -f "$STATE/freezer-before"
    case "$prev" in
        enabled|disabled|default) settings put global "$FREEZER_KEY" "$prev" 2>/dev/null ;;
        null|'') settings delete global "$FREEZER_KEY" 2>/dev/null ;;
    esac
    say 'FREEZER_RESTORED'
}

wifi_wait() {
    want=$1
    n=0
    while [ "$n" -lt 20 ]; do
        now=$(wifi_state) || now=unknown
        [ "$now" = "$want" ] && return 0
        sleep 1
        n=$((n + 1))
    done
    say "WIFI_STATE_TIMEOUT want=$want now=$now"
    return 3
}

# Which Wi-Fi state to give back when the stack goes away.
#
# `wifi-before` is what the phone had when the stack first came up this boot. The person
# can change Wi-Fi afterwards -- turn it on long after a `boot` that found it off -- and
# `stop` used to put the old value back, which took Wi-Fi away from someone who had turned
# it on (seen twice on the test phone: an uninstall, a reinstall).
#
# `wifi-stack` is what the stack itself last left Wi-Fi in: the swap of `boot`/`start`,
# `choose_radio`, their failure paths, `restore_drivers`, `stop`, `radio_request`,
# `heal-5g` -- or, once a settle has recorded a person's change, that state. If Wi-Fi is the
# same now, nobody else touched it since and the recorded value stands. If it differs, the
# person changed it, and that is the state to give back, on or off. Every place that is about
# to switch Wi-Fi itself settles first, because its switch hides what the person did before it.
#
# Exclusive mode keeps Wi-Fi on by design, and the daemon turns it on when the app switches
# to it, without a word to this file. So while the app asks for exclusive, Wi-Fi on is the
# stack's own state, whoever else pressed what, and the recorded value stands. A stack
# started by a version that did not write `wifi-stack` cannot tell the person from itself:
# then Wi-Fi that is on now stays on, and otherwise the recorded value stands as before.
#
# Both state directories carry these two files: the boot module's `boot` writes them in its
# payload, and the app adopts them with the other markers (cmd_boot, BootModuleManager).
wifi_stack_set() {
    case "$1" in 0|1) echo "$1" > "$STATE/wifi-stack" 2>/dev/null || true ;; esac
}
wifi_settle_before() {
    _ws_now=$(wifi_state) || return 0
    [ "$_ws_now" = 1 ] && [ "$(radio_want)" = exclusive ] && return 0
    _ws_before=$(cat "$STATE/wifi-before" 2>/dev/null)
    _ws_stack=$(cat "$STATE/wifi-stack" 2>/dev/null)
    case "$_ws_stack" in
        0|1) [ "$_ws_now" = "$_ws_stack" ] && return 0 ;;
        *) [ "$_ws_now" = 1 ] || return 0 ;;
    esac
    [ "$_ws_now" = "$_ws_before" ] && return 0
    echo "$_ws_now" > "$STATE/wifi-before"
    # Accounted for: what the person did is now the state to compare with. Left at the stack's
    # value, a person who turns Wi-Fi off and on again would look as if nobody had touched it,
    # and the `off` recorded in between would be given back -- Wi-Fi left off by us while it was
    # on when the stop or the reload began.
    wifi_stack_set "$_ws_now"
    say "WIFI_BEFORE ${_ws_before:-unset} -> $_ws_now (changed outside the stack${_ws_stack:+ since it set $_ws_stack})"
}

# What `boot` carries across a reload of its own stack (an update swap, a rebind): the
# state `stop` would give back. Without `wifi-stack` (a stack started by an older version)
# it is the state of the moment, as it always was.
wifi_recover_value() {
    if [ -s "$STATE/wifi-stack" ] && [ -s "$STATE/wifi-before" ]; then
        wifi_settle_before
        RECOVER_WIFI=$(cat "$STATE/wifi-before" 2>/dev/null)
        case "$RECOVER_WIFI" in 0|1) return 0 ;; esac
    fi
    RECOVER_WIFI=$(wifi_state 2>/dev/null || echo 1)
}

hal_state() { getprop init.svc.$HAL; }

# Free memory in kB, for the `insmod wonder` retry: `-12` has two causes and the
# number separates them. Silent on failure -- it is a diagnostic, not a gate.
mem_avail_kb() {
    sed -n 's/^MemAvailable: *\([0-9][0-9]*\) kB/\1/p' /proc/meminfo 2>/dev/null
}

# Largest free block in the Normal zone as a buddy order (0 = 4 KB or nothing).
#
# This, not `MemAvailable`, is the number that decides whether `insmod wonder`
# can register: see `defrag_memory`.
mem_max_order() {
    awk '/zone +Normal/ { for (i = NF; i > 4; i--) if ($i != 0) { print i - 5; exit } }' \
        /proc/buddyinfo 2>/dev/null
}

# Makes contiguous memory available before `insmod wonder`.
#
# `ieee80211_txq_setup_flows()` allocates `fq->flows` as a single block (8192
# flows, ~1 MB, i.e. order 8 on this 4K-page kernel) and returns -ENOMEM when
# the buddy lists hold nothing that large. Measured 2026-11-17 on the Normal
# zone, with 6 GB MemAvailable and 4.7 GB of it page cache:
#
#     129329 63105 7962 930 21 4 1 0 0 0 0      <- orders 0..10, order 6+ empty
#
# Six `insmod` attempts, six seconds of backoff and a stopped HAL later, every
# one still failed with `ieee80211_txq_setup_flows+0x1e8` under
# `ieee80211_register_hw` -- so the retry was treating a fragmentation problem
# as a transient one. Dropping the clean page cache and asking for compaction
# took the same zone to
#
#     180383 117747 51894 19149 8695 3081 708 151 86 61 78
#
# (86 blocks at order 8, 78 at order 10) and the next `insmod` registered its
# wiphy on the first attempt. Hence this runs before the first attempt instead
# of being hoped for between attempts.
#
# Both writes are global but harmless: drop_caches drops only clean cache,
# compact_memory migrates only movable pages. Best effort -- `insmod` decides.
defrag_memory() {
    sync
    echo 3 > /proc/sys/vm/drop_caches 2>/dev/null
    echo 1 > /proc/sys/vm/compact_memory 2>/dev/null
    # The sysfs write runs compaction synchronously; the pause is what the
    # measurement above was taken with, and costs one second of a cold path.
    sleep 1
}

# Stops the vendor Wi-Fi HAL and waits for it to be stopped.
#
# Called for two different reasons, which is why it is not named after one of
# them: it is a deliberate step before `insmod wonder` (see the header -- the
# module will not register its mac80211 hardware while the HAL is up), and it is
# a best-effort cure inside the `rmmod` gate, where the caller ignores the answer
# and lets the second `rmmod` decide.
#
# The state is read rather than assumed. An empty answer means `getprop` could
# not see the property -- the shell context cannot, root can -- and that is
# *unreadable*, not *absent*; stopping a service init does not know is a message
# from `stop` and a wasted second. Returning failure there lets the deliberate
# caller try anyway (`insmod` is the real judge) and the best-effort one shrug.
stop_hal() {
    case "$(hal_state)" in
        stopped) say 'HAL already stopped'; mark hal-paused; return 0 ;;
        running) ;;
        *) say "HAL state unreadable ('$(hal_state)'); not stopping it"; return 1 ;;
    esac
    stop $HAL
    n=0
    while [ "$(hal_state)" != stopped ] && [ "$n" -lt 10 ]; do sleep 1; n=$((n + 1)); done
    [ "$(hal_state)" = stopped ] || { say 'HAL did not stop'; return 1; }
    mark hal-paused
    say 'HAL_STOPPED'
}

resume_hal() {
    same_boot "$STATE/hal-paused" || return 0
    start $HAL
    n=0
    while [ "$(hal_state)" != running ] && [ "$n" -lt 10 ]; do sleep 1; n=$((n + 1)); done
    [ "$(hal_state)" = running ] || { say 'HAL did not start'; return 4; }
    rm -f "$STATE/hal-paused"
    say 'HAL_RUNNING'
}

# Locate stock vendor modules dynamically (supports both /vendor/lib/modules and /vendor_dlkm/lib/modules).
find_stock_ko() {
    _name=$1
    _saved=${2:-}
    if [ -n "$_saved" ] && [ -r "$_saved" ]; then
        _p=$(cat "$_saved" 2>/dev/null)
        if [ -n "$_p" ] && [ -r "$_p" ]; then
            echo "$_p"
            return 0
        fi
    fi
    for _d in $STOCK_KO_DIRS; do
        if [ -r "$_d/$_name" ]; then
            echo "$_d/$_name"
            return 0
        fi
    done
    return 1
}

# Temp-root / strict-SELinux compatibility: some temp-root solutions provide uid=0
# without permitting insmod directly from app_data_file (/data/user/0/...).
# Try direct insmod first; on failure, stage a temporary copy under /data/local/tmp
# with shell_data_file context, retry once, and remove the temp copy immediately.
insmod_safe() {
    _ko=$1
    shift
    insmod "$_ko" "$@" && return 0
    case "$_ko" in
        /data/local/tmp/*) return 1 ;;
    esac
    _tmp_dir=/data/local/tmp/opairdrop-ko
    _tmp_ko="$_tmp_dir/$(basename "$_ko")"
    mkdir -p "$_tmp_dir" 2>/dev/null || return 1
    cp -f "$_ko" "$_tmp_ko" 2>/dev/null || return 1
    chmod 0644 "$_tmp_ko" 2>/dev/null || true
    chcon u:object_r:shell_data_file:s0 "$_tmp_ko" 2>/dev/null || true
    say "insmod_safe: direct insmod failed for $(basename "$_ko"); retrying from $_tmp_dir"
    insmod "$_tmp_ko" "$@"
    _rc=$?
    rm -f "$_tmp_ko" 2>/dev/null || true
    return "$_rc"
}

# Another enabled root module (not our own boot module) that ships its own
# qca_cld3_peach_v2.ko or wonder.ko -- e.g. upstream OPAirDrop's opairdrop_boot,
# or owly. Swapping drivers on top of a third party's is a kernel-panic risk, and
# unloading theirs is not ours to do. From upstream 88cdd59.
check_conflicting_modules() {
    _conflicts=
    for _m in /data/adb/modules/*; do
        [ -d "$_m" ] || continue
        _mn=$(basename "$_m")
        [ "$_mn" = "$BOOT_MODULE_ID" ] && continue
        { [ -e "$_m/disable" ] || [ -e "$_m/remove" ]; } && continue
        if [ -n "$(find "$_m" -maxdepth 6 \( -name 'qca_cld3_peach_v2.ko' -o -name 'wonder.ko' \) 2>/dev/null | head -n 1)" ]; then
            _conflicts="${_conflicts:+$_conflicts,}$_mn"
        fi
    done
    if [ -n "$_conflicts" ]; then
        PREFLIGHT_RC=24
        PREFLIGHT_DETAIL="conflicting root module: $_conflicts (ships qca_cld3_peach_v2.ko/wonder.ko)"
        say "PREFLIGHT_FAILED rc=24 $PREFLIGHT_DETAIL"
        return 24
    fi
    return 0
}

# Pre-flight validation before touching Wi-Fi or unloading stock modules:
#   rc=20  missing or empty .ko payload
#   rc=21  kernel vermagic mismatch (e.g. after system OTA), or a system build
#          older than the one the pack was built for (detail "system too old")
#   rc=22  unsupported hardware platform or Wi-Fi chip
#   rc=24  another enabled root module ships its own qca/wonder driver
# (rc=23 is taken too: another entry holds the stack lock -- see `locked`. It is
# not a preflight failure and writes no receipt.)
preflight_check() {
    PREFLIGHT_RC=0
    PREFLIGHT_DETAIL=
    _plat=$PACK_HOST_BOARD
    if [ -z "$PACK_ID" ]; then
        PREFLIGHT_RC=22
        PREFLIGHT_DETAIL="no driver pack for this phone: board=${_plat:-?} soc=${PACK_HOST_SOC:-?} model=${PACK_HOST_MODEL:-?} kernel=${PACK_HOST_KERNEL:-?} (packs: $(ls "$BASE"/pack-*.env 2>/dev/null | sed 's|.*/pack-||; s|\.env$||' | tr '\n' ' '))"
        say "PREFLIGHT_FAILED rc=22 $PREFLIGHT_DETAIL"
        return 22
    fi
    if [ "$PACK_ID" = legacy ] && [ -n "$_plat" ] && [ "$_plat" != sun ]; then
        PREFLIGHT_RC=22
        PREFLIGHT_DETAIL="unsupported platform: $_plat (expected sun / SM8750)"
        say "PREFLIGHT_FAILED rc=22 $PREFLIGHT_DETAIL"
        return 22
    fi
    _pci_wifi_seen=0
    _pci_match=0
    _pci_list=
    for _pdev in "$SYS_PCI"/*; do
        [ -r "$_pdev/vendor" ] && [ -r "$_pdev/device" ] || continue
        _pv=$(cat "$_pdev/vendor" 2>/dev/null || true)
        _pd=$(cat "$_pdev/device" 2>/dev/null || true)
        _pc=$(cat "$_pdev/class" 2>/dev/null || true)
        _pitem="${_pv#0x}:${_pd#0x}(${_pc#0x})"
        _pci_list="${_pci_list:+$_pci_list,}$_pitem"
        if [ "$_pv" = 0x17cb ] && [ "$_pd" = 0x110e ]; then
            _pci_wifi_seen=1
            _pci_match=1
            break
        fi
        # Only network-class PCIe endpoints (0x02xxxx) identify the Wi-Fi chip;
        # ignore PCIe root ports / bridges (0x06xxxx) which remain visible when Wi-Fi is off.
        case "$_pc" in
            0x02*) _pci_wifi_seen=1 ;;
        esac
    done
    if [ "$_pci_match" = 0 ]; then
        _loaded_qca=$(awk '$1 ~ /^qca_cld3_/ {print $1}' "$PROC_MODULES" 2>/dev/null | tr '\n' ',' | sed 's/,$//')
        _stock_qca=
        for _sf in /vendor_dlkm/lib/modules/qca_cld3*.ko /vendor/lib/modules/qca_cld3*.ko; do
            [ -e "$_sf" ] || continue
            _bn=$(basename "$_sf")
            case ",$_stock_qca," in
                *",$_bn,"*) ;;
                *) _stock_qca="${_stock_qca:+$_stock_qca,}$_bn" ;;
            esac
        done
        if [ "$_pci_wifi_seen" = 1 ]; then
            PREFLIGHT_RC=22
            PREFLIGHT_DETAIL="unsupported Wi-Fi chip (expected WCN7851 17cb:110e; pci=${_pci_list:-none}; loaded=${_loaded_qca:-none}; stock=${_stock_qca:-none})"
            say "PREFLIGHT_FAILED rc=22 $PREFLIGHT_DETAIL"
            return 22
        elif [ -n "$_loaded_qca" ] && [ "$_loaded_qca" != qca_cld3_peach_v2 ]; then
            PREFLIGHT_RC=22
            PREFLIGHT_DETAIL="unsupported Wi-Fi driver loaded (expected qca_cld3_peach_v2; pci=${_pci_list:-none}; loaded=${_loaded_qca}; stock=${_stock_qca:-none})"
            say "PREFLIGHT_FAILED rc=22 $PREFLIGHT_DETAIL"
            return 22
        elif [ -n "$_pci_list" ]; then
            say "PREFLIGHT_WARN no active Wi-Fi PCIe endpoint (pci=${_pci_list}; Wi-Fi may be off); proceeding"
        fi
    fi
    # At boot the payload carries only the packs the autoload may load, so a missing module
    # there is a choice, not a broken install: select_pack_by_abi skips that pack.
    if ! boot_autoload; then
        for _ko in $KO_PROVIDER $KO_QCA $KO_MAC $KO_WONDER; do
            if [ ! -s "$BASE/$_ko" ]; then
                PREFLIGHT_RC=20
                PREFLIGHT_DETAIL="missing kernel module: $_ko"
                say "PREFLIGHT_FAILED rc=20 $PREFLIGHT_DETAIL"
                return 20
            fi
        done
    fi
    _kver=$(uname -r 2>/dev/null || true)
    _vm=$(grep -ao 'vermagic=[^ ]*' "$BASE/$KO_WONDER" 2>/dev/null | head -n 1 | sed 's/^vermagic=//')
    if [ -n "$_kver" ] && [ -n "$_vm" ] && [ "$_kver" != "$_vm" ]; then
        # Android GKI modules use a KMI vermagic (e.g. 6.6.118-android15-8-o-4k) that loads
        # on any GKI kernel sharing the same major.minor, androidXX-Y KMI, and page-size suffix.
        _k_mm=$(printf '%s' "$_kver" | cut -d. -f1-2)
        _m_mm=$(printf '%s' "$_vm" | cut -d. -f1-2)
        _k_kmi=$(printf '%s' "$_kver" | sed -n 's/.*-\(android[0-9][0-9]*-[0-9][0-9]*\)-.*/\1/p')
        _m_kmi=$(printf '%s' "$_vm" | sed -n 's/.*-\(android[0-9][0-9]*-[0-9][0-9]*\)-.*/\1/p')
        _k_pg=$(printf '%s' "$_kver" | sed -n 's/.*-\([0-9][0-9]*k\)$/\1/p')
        _m_pg=$(printf '%s' "$_vm" | sed -n 's/.*-\([0-9][0-9]*k\)$/\1/p')
        _mismatch=0
        if [ "$_k_mm" != "$_m_mm" ]; then
            _mismatch=1
        elif [ -n "$_k_kmi" ] && [ -n "$_m_kmi" ] && [ "$_k_kmi" != "$_m_kmi" ]; then
            _mismatch=1
        elif [ -n "$_k_pg" ] && [ -n "$_m_pg" ] && [ "$_k_pg" != "$_m_pg" ]; then
            _mismatch=1
        fi
        if [ "$_mismatch" = 1 ]; then
            PREFLIGHT_RC=21
            PREFLIGHT_DETAIL="kernel mismatch: device=$_kver module=$_vm"
            say "PREFLIGHT_FAILED rc=21 $PREFLIGHT_DETAIL"
            return 21
        fi
    fi
    _sq=$(find_stock_ko qca_cld3_peach_v2.ko || true)
    _sm=$(find_stock_ko mac80211.ko || true)
    [ -n "$_sq" ] && printf '%s\n' "$_sq" > "$STATE/stock-qca-path" 2>/dev/null || true
    [ -n "$_sm" ] && printf '%s\n' "$_sm" > "$STATE/stock-mac-path" 2>/dev/null || true
    if [ -z "$_sq" ]; then
        say 'PREFLIGHT_WARN stock qca_cld3_peach_v2.ko not found in standard module dirs'
    fi
    if [ -z "$_sm" ]; then
        say 'PREFLIGHT_WARN stock mac80211.ko not found in standard module dirs'
    fi
    if [ "${PACK_FACTORY_WONDER:-none}" != none ]; then
        _sw=$(find_stock_ko wonder.ko || true)
        [ -n "$_sw" ] && printf '%s\n' "$_sw" > "$STATE/stock-wonder-path" 2>/dev/null || true
        # A pack that replaces the factory Wonder was built against a system that has
        # one: its qca calls into the factory cnss2's Wonder hooks. A build without
        # wonder.ko predates them, and the kernel refuses our qca ("Unknown symbol
        # cnss_set_vendor_wonder_priv_data") only after the factory driver is gone and
        # Wi-Fi has dropped. Measured 2026-12-16 on a 15T running PLZ110_16.0.5.701.
        # A pack with a provider brings the hook itself; `select_pack_by_abi`
        # then decides whether the rest of that system fits.
        if [ -z "$_sw" ] && [ -z "$KO_PROVIDER" ]; then
            PREFLIGHT_RC=21
            PREFLIGHT_DETAIL="system too old: no factory wonder.ko (pack $PACK_ID needs a system build that ships Wonder)"
            say "PREFLIGHT_FAILED rc=21 $PREFLIGHT_DETAIL"
            return 21
        fi
    fi
    select_pack_by_abi || return "$PREFLIGHT_RC"
    # Asked now, while the factory stack is intact (see provider_needed).
    if [ -n "$KO_PROVIDER" ]; then
        provider_needed && say 'PREFLIGHT cnss2 lacks the Wonder hook; the provider will be loaded' || true
    fi
    check_conflicting_modules || return 24
    return 0
}

# A refusal after this run already took a live stack down (RECOVER_WIFI is set):
# restore_drivers ran with wifi-before=0 for the swap, so put Wi-Fi back as it was.
wifi_back_after_refusal() {
    [ "${RECOVER_WIFI:-}" = 1 ] || return 0
    echo 1 > "$STATE/wifi-before" 2>/dev/null || true
    svc wifi enable 2>/dev/null || true
    wifi_stack_set 1
    say 'WIFI_RESTORED after a refusal'
}

# Ask awdld whether one pack's modules fit the running system: every symbol they
# import must carry the CRC that the loaded factory modules were accepted with,
# and must exist (kallsyms, the factory modules, or the pack itself). This is
# what the kernel checks at insmod -- after the factory driver is gone and Wi-Fi
# has dropped -- asked beforehand from files alone. Prints awdld's MODCHECK
# lines; returns 0 fits, 1 does not, 2 broken (no awdld, a missing module), 3 no
# verdict (no factory module to compare with). `$2 = --list` also names every
# mismatched and missing symbol, for `survey`.
pack_modcheck() {
    (
        # shellcheck disable=SC1090
        . "$1" || exit 2
        [ -x "$BASE/awdld" ] || { echo "MODCHECK error no awdld"; exit 2; }
        _mods= _prov=
        for _ko in $PACK_KO_PROVIDER $PACK_KO_QCA $PACK_KO_MAC $PACK_KO_WONDER; do
            [ -s "$BASE/$_ko" ] || { echo "MODCHECK error missing $_ko"; exit 2; }
            _mods="$_mods $BASE/$_ko"
            _prov="$_prov --provides $BASE/$_ko"
        done
        # shellcheck disable=SC2086  # one argument per word; no path here has spaces
        "$BASE/awdld" modcheck ${2:-} --loaded "$PROC_MODULES" --kallsyms "$PROC_KALLSYMS" \
            $(modcheck_ref_args) $_prov -- $_mods
    )
}
modcheck_ref_args() {
    for _d in $MODCHECK_REF_DIRS; do
        [ -d "$_d" ] && printf ' --ref-dir %s' "$_d"
    done
}

# The qcacld version the factory driver was built from (`5.2.1.144V`): a constant string
# in the module's .rodata, the only one of that shape in the file. Read from the file,
# once per run; empty when there is no factory module or no such string, and then compat
# packs keep id order.
factory_driver_version() {
    [ -z "${FACTORY_DRV_VER_READ:-}" ] || return 0
    FACTORY_DRV_VER_READ=1
    _fdv_ko=$(find_stock_ko qca_cld3_peach_v2.ko 2>/dev/null || true)
    [ -n "$_fdv_ko" ] && FACTORY_DRV_VER=$(driver_version_of "$_fdv_ko")
    return 0
}
driver_version_of() {
    LC_ALL=C grep -aoE '[0-9]\.[0-9]\.[0-9]{1,2}\.[0-9]{1,4}[A-Z]' "$1" 2>/dev/null \
        | sort | uniq -c | sort -rn | awk 'NR == 1 { print $2 }'
}

# The factory Wi-Fi driver this boot loaded: qca_cld3_peach_v2 (WCN7851), another
# qca_cld3 variant (kiwi_v2, wcn7750: other chips), or nothing.
loaded_qca_variant() {
    _lq=$(awk '$1 ~ /^qca_cld3_/ { print $1 }' "$PROC_MODULES" 2>/dev/null | sort)
    # shellcheck disable=SC2086  # flattened on purpose: one module name per word
    case " $(echo $_lq) " in
        *' qca_cld3_peach_v2 '*) echo qca_cld3_peach_v2 ;;
        *) printf '%s\n' "$_lq" | head -n 1 ;;
    esac
}

# The boot autoload (the boot module's service.sh, or the app's job after BOOT_COMPLETED)
# rather than a person pressing install.
boot_autoload() {
    [ "${BOOT_AUTOLOAD:-}" = 1 ] || [ "$STATE" = "$BOOT_MODULE_PAYLOAD/state" ]
}

# Whether this phone's model is in the pack's `devices.verified`: tested on a real phone
# with this very pack, hence this pack's kernel. A model verified in one pack counts for
# no other.
pack_verified_for_model() {
    (
        PACK_VERIFIED=
        # shellcheck disable=SC1090
        . "$1" || exit 1
        _want=$(printf '%s' "$PACK_HOST_MODEL" | tr 'A-Z' 'a-z')
        [ -n "$_want" ] || exit 1
        for _m in $PACK_VERIFIED; do
            [ "$(printf '%s' "$_m" | tr 'A-Z' 'a-z')" = "$_want" ] && exit 0
        done
        exit 1
    )
}

# The system a pack was installed on by hand: `pack=<id> kernel=<uname -r>
# build=<ro.build.fingerprint>`. The boot autoload takes a pack that has not been tested on
# this model (`pack_verified_for_model`) only when this line matches the running system
# exactly, so after an OTA such a pack waits for the next manual install. The boot
# module's guard builds the same line (BootModuleManager.packGuard), and so does the app
# (KernelPayload.installLine).
install_line() {
    _il_build=$(getprop ro.build.fingerprint 2>/dev/null)
    [ -n "$_il_build" ] || _il_build=$(getprop ro.build.display.id 2>/dev/null)
    printf 'pack=%s kernel=%s build=%s' "$1" "$PACK_HOST_KERNEL" "$_il_build"
}
install_recorded() {
    [ -r "$STATE/manual-install" ] \
        && [ "$(cat "$STATE/manual-install" 2>/dev/null)" = "$(install_line "$1")" ]
}
# A file the app can read in its own files directory ($1 = name, $2 = one line). Written
# only when that directory exists: before the first unlock it does not, and the app then
# asks root for the boot module's copy instead.
publish_app_file() {
    _pf_dir=$(app_dir)
    [ -d "$_pf_dir" ] || return 0
    printf '%s\n' "$2" > "$_pf_dir/$1.new" 2>/dev/null || { rm -f "$_pf_dir/$1.new"; return 0; }
    _pf_uid=$(app_uid)
    [ -n "$_pf_uid" ] && chown "$_pf_uid" "$_pf_dir/$1.new" 2>/dev/null
    chmod 0644 "$_pf_dir/$1.new" 2>/dev/null
    mv -f "$_pf_dir/$1.new" "$_pf_dir/$1" 2>/dev/null || rm -f "$_pf_dir/$1.new" 2>/dev/null
    return 0
}
# After a manual install put a working link up. Written three times: in this run's state,
# in the boot module's payload (its service.sh reads it before the phone is unlocked; the
# app also copies it there when it deploys the module), and in the app's files (the job
# fallback asks it before loading at boot).
record_install() {
    _ri_line=$(install_line "$PACK_ID")
    printf '%s\n' "$_ri_line" > "$STATE/manual-install" 2>/dev/null || true
    _ri_mod=$BOOT_MODULE_PAYLOAD
    if [ "$STATE" != "$_ri_mod/state" ] && [ -d "$_ri_mod" ]; then
        mkdir -p "$_ri_mod/state" 2>/dev/null \
            && printf '%s\n' "$_ri_line" > "$_ri_mod/state/manual-install" 2>/dev/null || true
    fi
    publish_app_file manual-install "$_ri_line"
    say "INSTALL_RECORDED $PACK_ID kernel=$PACK_HOST_KERNEL"
    sync_boot_payload
}

# The boot module's payload holds only the modules of the packs the boot autoload may load:
# a candidate tested on this model (`devices.verified`) or the one in the manual-install
# record ($PACK_ID right after record_install). BootModuleManager writes the same set when
# it deploys the module; this keeps it right after a manual install changed the record.
# Copied from this run's BASE (the app's directory, which keeps every candidate).
sync_boot_payload() {
    _sp=$BOOT_MODULE_PAYLOAD
    [ -d "$_sp" ] && [ "$BASE" != "$_sp" ] || return 0
    _sp_keep=
    for _sp_env in "$_sp"/pack-*.env; do
        [ -f "$_sp_env" ] && pack_matches "$_sp_env" || continue
        _sp_id=$(basename "$_sp_env" .env); _sp_id=${_sp_id#pack-}
        if [ "$_sp_id" = "$PACK_ID" ] || pack_verified_for_model "$_sp_env"; then
            # shellcheck disable=SC1090
            _sp_keep="$_sp_keep $( . "$_sp_env"; echo "$PACK_KO_PROVIDER $PACK_KO_QCA $PACK_KO_MAC $PACK_KO_WONDER" )"
        fi
    done
    for _sp_f in "$_sp"/*.ko; do
        [ -f "$_sp_f" ] || continue
        case " $_sp_keep " in *" ${_sp_f##*/} "*) ;; *) rm -f "$_sp_f" ;; esac
    done
    for _sp_ko in $_sp_keep; do
        [ -s "$BASE/$_sp_ko" ] || continue
        cmp -s "$BASE/$_sp_ko" "$_sp/$_sp_ko" 2>/dev/null && continue
        cp -f "$BASE/$_sp_ko" "$_sp/$_sp_ko.new" 2>/dev/null && chmod 0644 "$_sp/$_sp_ko.new" \
            && mv -f "$_sp/$_sp_ko.new" "$_sp/$_sp_ko" || rm -f "$_sp/$_sp_ko.new"
    done
    say "BOOT_PAYLOAD modules:${_sp_keep:- none}"
}

# Whether every module of a pack ($1 = env) is in this run's BASE.
pack_modules_present() {
    (
        # shellcheck disable=SC1090
        . "$1" || exit 1
        for _ko in $PACK_KO_PROVIDER $PACK_KO_QCA $PACK_KO_MAC $PACK_KO_WONDER; do
            [ -s "$BASE/$_ko" ] || exit 1
        done
        exit 0
    )
}

# ---------------------------------------------------------------------------
# Crash guard for the boot autoload.
#
# A driver that panics the kernel while the boot autoload loads it would do it again at
# every boot. So the autoload arms a marker -- this boot's id, synced to disk -- right
# before it swaps the drivers, and disarms it when the swap fails the ordinary way (the
# factory driver is back), or once the phone has stayed up CRASH_HOLD_S seconds after the
# load (`crash-hold`, detached). A marker from another boot at the next autoload means that
# boot loaded our driver and went down inside the window: this boot does not load.
#
# The window, 240 s after the load. The panics a driver load sets off are reported within
# it: a soft lockup at 20 s and an RCU stall at 21 s (the GKI defaults), the WLAN firmware
# and SSR watchdogs our qca can trip within tens of seconds, and a hung task (if the ROM
# panics on one) at the first check after its 120 s timeout -- up to 240 s. Any longer and
# more ordinary reboots land inside it.
#
# The threshold, two such boots in a row (a boot that stays up for the window resets the
# count), unless the boot reason settles it at once. `sys.boot.reason` (bootstat; else
# `ro.boot.bootreason`) naming a panic or a watchdog stops the autoload on the first one.
# Naming a reboot or shutdown someone asked for (userrequested, shell/adb, OTA, recovery,
# bootloader) does not count at all; that boot is only skipped. Anything else -- empty,
# a bare `reboot`, a cold power-on after a hard freeze -- counts once. So an ordinary
# reboot inside the window costs at most one boot without the autoload, and never stops it
# for good; a real crash loop is stopped after its second crash at the latest.
#
# Stopped means `autoload-stopped` holds the reason; every later autoload exits before
# loading (rc=25, no receipt) until the person turns the autoload back on, which clears
# these files (BootModuleManager.enableWithCheck). The app reads the reason and says it.
#
# One set of files for both autoload paths whenever the boot module is installed (its
# payload state, readable before the first unlock), so that the app's job after unlock --
# which runs `boot` itself when service.sh deferred to it -- sees what service.sh saw. A
# boot that was skipped is remembered (`autoload-skip`), so the job cannot load what
# service.sh refused in the same boot. Without the module (job-only mode) they live in
# this run's state.
CRASH_HOLD_S=240
CRASH_STRIKES_MAX=2
crash_dir() {
    _cdm=$BOOT_MODULE_PAYLOAD
    if [ -d "$_cdm" ]; then
        mkdir -p "$_cdm/state" 2>/dev/null
        echo "$_cdm/state"
    else
        echo "$STATE"
    fi
}
boot_reason() {
    _br=$(getprop sys.boot.reason 2>/dev/null)
    [ -n "$_br" ] || _br=$(getprop ro.boot.bootreason 2>/dev/null)
    printf '%s' "$_br"
}
# A reboot someone asked for, by the framework's own record, when the boot reason does not say.
#
# ColorOS reports a bare `reboot` for a kernel panic and for a reboot from the power menu alike
# (the 15T, 2026-12-16), so on these phones every reboot inside the window used to read as
# `unknown` and count a strike -- the person who restarts the phone right after a load (or right
# after the app's restart of the stack, which arms the same marker) cost the next boot its
# autoload and, the second time, stopped it for good. The framework keeps its own record:
# ShutdownThread writes a file into /data/system/shutdown-checkpoints for every shutdown or
# reboot it carries out, one `Shutdown request from <origin> for reason <reason> at ...` line per
# request. A kernel panic or a watchdog reset never runs it, so it writes nothing.
#
# So the arm keeps the names of the files there (autoload-loading.ckpt), and a marker of another
# boot is judged against them: a file that is new since the arm, whose every request names a
# reason someone asks for (userrequested, shell, recovery, bootloader, an OTA: crash_evidence),
# turns an `unknown` boot reason into `user`. Nothing else moves -- a reason the boot names stays
# as it was; no new file, a request without a reason, or one like RescueParty, stays `unknown`;
# without the directory or the list (an older arm) nothing changes -- so a crash loop is caught
# as before. A user reboot still skips that one boot, as it always has; it only adds no strike.
SHUTDOWN_CKPT_DIR=$DATA_DIR/system/shutdown-checkpoints
CRASH_CKPT_FILE=autoload-loading.ckpt

# The reasons in the shutdown checkpoints written since the arm whose list is $1, one per line;
# 0 when there is at least one and every one of them is a reason someone asks for.
shutdown_asked_since_arm() {
    [ -r "$1" ] && [ -d "$SHUTDOWN_CKPT_DIR" ] || return 1
    _sa_seen=0
    for _sa_f in "$SHUTDOWN_CKPT_DIR"/*; do
        [ -f "$_sa_f" ] || continue
        grep -qxF "${_sa_f##*/}" "$1" 2>/dev/null && continue
        _sa_r=$(sed -n 's/^Shutdown request from [^ ]* for reason \([^ ]*\) at .*/\1/p' "$_sa_f" 2>/dev/null)
        [ -n "$_sa_r" ] || return 1
        for _sa_x in $_sa_r; do
            [ "$(crash_evidence "reboot,$_sa_x")" = user ] || return 1
            echo "$_sa_x"
            _sa_seen=1
        done
    done
    [ "$_sa_seen" = 1 ]
}

# panic, user or unknown, for a boot reason.
crash_evidence() {
    case "$1" in
        *panic*|*watchdog*|*wdog*|*wdt*|*hw_reset*|*oops*|*crash*|*abnormal*) echo panic ;;
        *userrequested*|reboot,shell*|reboot,adb*|*,ota*|reboot,recovery*|reboot,bootloader*|shutdown,*) echo user ;;
        *) echo unknown ;;
    esac
}
# 0: go ahead. 25: not this boot, CRASH_GUARD_WHY says why (`autoload stopped:` when it is
# for good).
crash_guard_check() {
    CRASH_GUARD_WHY=
    _cg_dir=$(crash_dir)
    if [ -s "$_cg_dir/autoload-stopped" ]; then
        CRASH_GUARD_WHY="autoload stopped: $(head -n 1 "$_cg_dir/autoload-stopped")"
        return 25
    fi
    _cg_boot=$(boot_id)
    if [ -n "$_cg_boot" ] && [ "$(cat "$_cg_dir/autoload-skip" 2>/dev/null)" = "$_cg_boot" ]; then
        CRASH_GUARD_WHY="not this boot: already skipped once in this boot"
        return 25
    fi
    _cg_mark=$(cat "$_cg_dir/autoload-loading" 2>/dev/null)
    if [ -z "$_cg_mark" ] || [ "$_cg_mark" = "$_cg_boot" ]; then
        return 0
    fi
    rm -f "$_cg_dir/autoload-loading"
    _cg_reason=$(boot_reason)
    _cg_n=$(cat "$_cg_dir/autoload-strikes" 2>/dev/null)
    case "$_cg_n" in ''|*[!0-9]*) _cg_n=0 ;; esac
    _cg_ev=$(crash_evidence "$_cg_reason")
    _cg_how=$_cg_ev
    if [ "$_cg_ev" = unknown ] && _cg_ask=$(shutdown_asked_since_arm "$_cg_dir/$CRASH_CKPT_FILE"); then
        _cg_ev=user
        _cg_how="user, by the shutdown checkpoint: $(echo $_cg_ask)"
    fi
    rm -f "$_cg_dir/$CRASH_CKPT_FILE"
    case "$_cg_ev" in
        panic) _cg_n=$CRASH_STRIKES_MAX ;;
        user) ;;
        *) _cg_n=$((_cg_n + 1)) ;;
    esac
    echo "$_cg_n" > "$_cg_dir/autoload-strikes"
    _cg_what="the driver was loaded at boot and the phone went down within ${CRASH_HOLD_S}s (boot reason ${_cg_reason:-unknown}: $_cg_how"
    if [ "$_cg_n" -ge "$CRASH_STRIKES_MAX" ]; then
        _cg_line="$_cg_what; $_cg_n in a row)"
        printf '%s\n' "$_cg_line" > "$_cg_dir/autoload-stopped"
        publish_app_file autoload-stopped "$_cg_line"
        CRASH_GUARD_WHY="autoload stopped: $_cg_line"
    else
        echo "$_cg_boot" > "$_cg_dir/autoload-skip"
        CRASH_GUARD_WHY="not this boot: $_cg_what; $_cg_n of $CRASH_STRIKES_MAX)"
    fi
    sync
    return 25
}
crash_guard_arm() {
    _ca_dir=$(crash_dir)
    # The shutdowns the framework has recorded so far (see shutdown_asked_since_arm); before the
    # marker, so that a marker always has its list. No directory yet: none so far. One that cannot
    # be listed: no list, and so no evidence later.
    if [ -d "$SHUTDOWN_CKPT_DIR" ]; then
        ls "$SHUTDOWN_CKPT_DIR" > "$_ca_dir/$CRASH_CKPT_FILE" 2>/dev/null || rm -f "$_ca_dir/$CRASH_CKPT_FILE"
    else
        : > "$_ca_dir/$CRASH_CKPT_FILE" 2>/dev/null
    fi
    boot_id > "$_ca_dir/autoload-loading" 2>/dev/null
    sync
    say "CRASH_GUARD armed for ${CRASH_HOLD_S}s"
}
crash_guard_disarm() {
    rm -f "$(crash_dir)/autoload-loading" "$(crash_dir)/$CRASH_CKPT_FILE"
    sync
}
# The phone stayed up for the window after this boot's load: the load is good, the count
# starts again. Detached, so that it outlives the caller (service.sh, or su for the app).
crash_guard_hold() {
    _ch_launcher=
    command -v setsid >/dev/null 2>&1 && _ch_launcher=setsid
    $_ch_launcher sh "$0" crash-hold "$(boot_id)" </dev/null >/dev/null 2>&1 &
}
cmd_crash_hold() {
    sleep "$CRASH_HOLD_S"
    _ch_dir=$(crash_dir)
    [ "$(cat "$_ch_dir/autoload-loading" 2>/dev/null)" = "${2:-}" ] || return 0
    rm -f "$_ch_dir/autoload-loading" "$_ch_dir/autoload-strikes" "$_ch_dir/$CRASH_CKPT_FILE"
    sync
}

# ---------------------------------------------------------------------------
# The restart the app asks for when wakes keep failing (BOOT_REBIND=1)
#
# Report B: after one start of the tap was refused (EBUSY), every later start answered
# EALREADY, through the daemon and through su alike, until the driver was reinstalled. The
# app (AwdlPower) asks for one restart of the stack when two wakes in a row fail the same
# way at link_up, at most once per run of failures, never during a transfer. This is the
# script's half: `boot` with BOOT_REBIND=1 skips the fast path's link_up and takes the
# rebind branch -- the link's stop judged as every automatic stop is (link_teardown; frames
# still out is rc 27, nothing unloaded and the stack left asleep for the app's next wake, see
# rebind_postponed; a failed stop is rc 26 and the boot is marked), the factory drivers back,
# then the cold path with its preflight.
#
# Refused, with no receipt and nothing changed (REBIND_SKIPPED_RC), when there is no stack of
# this boot to restart, or while the crash guard is engaged: the autoload stopped for good,
# skipped in this boot, or inside the window after this boot's autoload. A load the guard
# would not allow at boot is not one to make on its own here.
REBIND_SKIPPED_RC=25
rebind_allowed() {
    REBIND_WHY=
    if ! same_boot "$STATE/stack-boot" && ! same_boot "$BOOT_MODULE_PAYLOAD/state/stack-boot"; then
        REBIND_WHY='no stack of this boot to restart'
        return 1
    fi
    # One per boot: a second run of failures in the same boot is paused and reported instead.
    if same_boot "$STATE/rebind-done"; then
        REBIND_WHY='a restart was already made in this boot'
        return 1
    fi
    _rb_dir=$(crash_dir)
    if [ -s "$_rb_dir/autoload-stopped" ]; then
        REBIND_WHY="crash guard: autoload stopped ($(head -n 1 "$_rb_dir/autoload-stopped"))"
        return 1
    fi
    _rb_boot=$(boot_id)
    if [ "$(cat "$_rb_dir/autoload-skip" 2>/dev/null)" = "$_rb_boot" ]; then
        REBIND_WHY='crash guard: the autoload was skipped in this boot'
        return 1
    fi
    if [ "$(cat "$_rb_dir/autoload-loading" 2>/dev/null)" = "$_rb_boot" ]; then
        REBIND_WHY="crash guard: inside the ${CRASH_HOLD_S}s window after this boot's autoload"
        return 1
    fi
    return 0
}

# Why a compat pack ($1 = env) may not be tried here, or nothing. Asked before modcheck:
# a pack built for another model is only for the same chip, whose factory driver must be
# loaded so there is something to compare with.
compat_refusal() {
    _cr_q=$(loaded_qca_variant)
    case "$_cr_q" in
        qca_cld3_peach_v2) ;;
        '')
            echo 'factory Wi-Fi driver qca_cld3_peach_v2 not loaded; nothing to compare with'
            return 0 ;;
        *)
            echo "chip: the factory Wi-Fi driver is $_cr_q, not qca_cld3_peach_v2 (WCN7851)"
            return 0 ;;
    esac
    return 0
}

choose_pack() {
    use_pack "$1"
    PACK_TIER=$2
    printf '%s %s\n' "$(boot_short)" "$PACK_ID" > "$STATE/pack-chosen" 2>/dev/null || true
    say "PACK_SELECTED $PACK_ID tier=$PACK_TIER${3:+ $3}"
}

# Among the packs that match this phone, in `matching_packs` order, take the first whose
# modules fit the running system (`pack_modcheck`).
#
# A named pack (built for this model) that does not fit, or whose own modules are missing
# or unreadable (exit 1 or 2), is out. A "cannot judge" answer (exit 3: no factory module
# to compare with) only counts when no pack fits; then the first such named pack is taken,
# as before this check existed -- and so is the first named pack when there is no awdld.
#
# A compat pack (built for another model) needs a yes: no awdld, a missing module or
# "cannot judge" refuses it, and so does anything `compat_refusal` says.
#
# The boot autoload skips, before anything else, a pack this model has not been tested with
# (`devices.verified`) unless a person installed it on this kernel and system build.
#
# Nothing left: rc=21 before anything is touched, naming the first mismatched symbol of
# each pack (`driver interface mismatch:`), or why none could be checked (`driver
# interface unverified:`); rc=22 when the factory driver is another chip's; rc=25 when the
# boot autoload only had packs waiting for a manual install (`autoload pending:`).
select_pack_by_abi() {
    _sel_fail= _sel_unv= _sel_nov= _sel_chip= _sel_wait= _sel_other=
    PACK_TIER=
    factory_driver_version
    [ -n "$FACTORY_DRV_VER" ] && say "PACK_ABI factory driver version $FACTORY_DRV_VER"
    for _env in $(matching_packs); do
        _id=$(basename "$_env" .env); _id=${_id#pack-}
        _tier=compat
        pack_names_model "$_env" && _tier=named
        # The boot autoload: tested on this model, or installed by hand on this system.
        if boot_autoload && ! pack_verified_for_model "$_env" && ! install_recorded "$_id"; then
            say "PACK_ABI $_id autoload refused: not verified on this model and not yet installed by hand on this kernel and system build"
            _sel_wait="${_sel_wait:+$_sel_wait }$_id"
            continue
        fi
        # The boot module's payload carries only the packs it may load (sync_boot_payload);
        # one whose modules are not there is not a candidate at boot, and not a fault.
        if boot_autoload && ! pack_modules_present "$_env"; then
            say "PACK_ABI $_id autoload skipped: its modules are not in this payload"
            _sel_wait="${_sel_wait:+$_sel_wait }$_id"
            continue
        fi
        if [ "$_tier" = compat ]; then
            _why=$(compat_refusal "$_env")
            if [ -n "$_why" ]; then
                say "PACK_ABI $_id compat refused: $_why"
                case "$_why" in chip:*) _sel_chip=${_why#chip: } ;; *) _sel_other=1 ;; esac
                _sel_unv="${_sel_unv:+$_sel_unv; }$_id: ${_why#chip: }"
                continue
            fi
        fi
        if [ ! -x "$BASE/awdld" ]; then
            if [ "$_tier" = named ]; then
                say 'PACK_ABI no awdld; the first named pack goes unchecked'
                choose_pack "$_env" named
                return 0
            fi
            say "PACK_ABI $_id compat refused: no awdld to check it"
            _sel_unv="${_sel_unv:+$_sel_unv; }$_id: no awdld to check it"
            _sel_other=1
            continue
        fi
        _out=$(pack_modcheck "$_env" 2>/dev/null)
        _rc=$?
        printf '%s\n' "$_out" | while IFS= read -r _l; do [ -n "$_l" ] && say "PACK_ABI $_id $_l"; done
        case "$_rc" in
            0)
                choose_pack "$_env" "$_tier"
                return 0 ;;
            3)
                if [ "$_tier" = named ]; then
                    [ -n "$_sel_nov" ] || _sel_nov=$_env
                else
                    _sel_unv="${_sel_unv:+$_sel_unv; }$_id: no factory module to compare with"
                    _sel_other=1
                fi ;;
            *)
                _why=$(printf '%s\n' "$_out" | sed -n 's/^MODCHECK \([^ ]*\) fail .*\(first_differ=[^ ]*\).*/\1 \2/p; s/^MODCHECK \([^ ]*\) fail .*\(first_missing=[^ ]*\).*/\1 \2/p' | head -n 1)
                [ -n "$_why" ] || _why=$(printf '%s\n' "$_out" | sed -n 's/^MODCHECK error //p' | head -n 1)
                if [ "$_rc" = 1 ] || [ "$_tier" = named ]; then
                    _sel_fail="${_sel_fail:+$_sel_fail; }$_id: ${_why:-mismatch}"
                else
                    _sel_unv="${_sel_unv:+$_sel_unv; }$_id: ${_why:-cannot check}"
                    _sel_other=1
                fi ;;
        esac
    done
    if [ -n "$_sel_nov" ]; then
        use_pack "$_sel_nov"
        for _ko in $KO_PROVIDER $KO_QCA $KO_MAC $KO_WONDER; do
            if [ ! -s "$BASE/$_ko" ]; then
                PREFLIGHT_RC=20
                PREFLIGHT_DETAIL="missing kernel module: $_ko"
                say "PREFLIGHT_FAILED rc=20 $PREFLIGHT_DETAIL"
                return 20
            fi
        done
        choose_pack "$_sel_nov" named '(no factory module to compare with)'
        return 0
    fi
    if [ -n "$_sel_fail" ]; then
        PREFLIGHT_RC=21
        PREFLIGHT_DETAIL="driver interface mismatch: $_sel_fail${_sel_unv:+; $_sel_unv}"
        # No factory Wonder and nothing fits even with the provider: an old build whose
        # other interfaces moved too. Updating the system is the answer, so say that.
        if [ "${PACK_FACTORY_WONDER:-none}" != none ] && [ -z "$(find_stock_ko wonder.ko 2>/dev/null)" ]; then
            PREFLIGHT_DETAIL="system too old: no factory wonder.ko and no bundled driver fits ($_sel_fail)"
        fi
    elif [ -n "$_sel_chip" ]; then
        # Every candidate was a compat pack and this phone's Wi-Fi is another chip: the same
        # sentence as the chip check in preflight, which the app already turns into words.
        PREFLIGHT_RC=22
        PREFLIGHT_DETAIL="unsupported Wi-Fi driver loaded (expected qca_cld3_peach_v2; loaded=$(loaded_qca_variant))"
    elif [ -n "$_sel_other" ]; then
        PREFLIGHT_RC=21
        PREFLIGHT_DETAIL="driver interface unverified: $_sel_unv"
    elif [ -n "$_sel_wait" ]; then
        # Not a failure: the boot autoload leaves these to a person. No receipt (cmd_boot).
        PREFLIGHT_RC=25
        PREFLIGHT_DETAIL="autoload pending: $_sel_wait (untested on this model and not installed by hand on this kernel and system build, or its modules are not in the boot payload)"
    else
        return 0
    fi
    say "PREFLIGHT_FAILED rc=$PREFLIGHT_RC $PREFLIGHT_DETAIL"
    return "$PREFLIGHT_RC"
}

# ---------------------------------------------------------------------------
# Taking the link down without taking the kernel with it.
#
# Our qca driver stops its WonderTap side inside mac80211's `.stop`, which runs when the last
# interface of the wonder phy goes down: `ip link set wonder0 down` (wonder_stop ->
# wondertap_deinit -> wlan_hdd_wondertap_deinit). The stop drains the frames the bridge still
# has with the firmware, waiting 3 s at most; when they do not come back it gives up and keeps
# the adapter, its route and their device references. Measured on the 15T with a round-2 test
# driver that leaked 7 frames -- the `ip` that took wonder0 down printed
#
#   OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=7 timeout; retain resources
#   wlan_hdd_wondertap_deinit: WonderTap stop failed -110; retaining adapter and sync
#
# and returned; 172 ms later the `iw` that deleted the next interface hit
# `kernel BUG at net/core/dev.c:10888` in netdev_run_todo and the phone panicked. The test
# driver's leak was the cause, but the timeout path and its "retain" are in every shipped
# driver: any frame the firmware holds for more than 3 s at a stop would do the same.
#
# So the stop is a step of its own, judged before anything is deleted or unloaded:
#  1. the frames still with the firmware get time to complete first -- late completions are
#     what usually makes a drain slow -- by polling the driver's own counter, the one its
#     drain waits for (`opairshare_bridge_pending`), up to STOP_DRAIN_TRIES x 0.5 s;
#  2. `ip link set wonder0 down` is the stop;
#  3. the driver's verdict: its read-only parameter STOP_RETAINED_PARAM when it has one,
#     else kernel log lines newer than this stop (driver_stop_failed).
# Deleting an interface that is still up stops the driver inside the delete, where nothing
# can look in between; so wonder0 is never deleted while up.
#
# The stop cannot be retried. A second `down` of a down interface does nothing, and `up` runs
# the vendor init again, which does not look for a retained context: it would allocate a new
# one over it, and the old adapter with its references would then block the module's unload
# for good. So there are two outcomes, and only one of them is a failure:
#
#  - the frames do not drain in time: the stop is not attempted, nothing is broken, the driver
#    is loaded and consistent, and a later try can succeed. DRIVER_BUSY_RC, no marker. The
#    counter can be busy on a healthy phone: our poll runs while the bridge still accepts
#    (the driver's own drain closes it first), so a neighbour's ADDBA can keep adding work,
#    and frames sit 1-1.5 s in the firmware during a transfer. A sleep stays awake and tries
#    again at its next chance; a stop waits longer (STOP_DRAIN_TRIES_STOP) and then asks the
#    person to try again later. Only a counter that has not fallen at all across several
#    tries over minutes is reported, once (note_busy), and still nothing is disabled;
#  - the stop was attempted and the driver says it failed: nothing more is touched, the boot is
#    marked (`driver-stop-failed`, in every state directory this boot can use), the person is
#    told to restart, and from then on every command that would delete, unload, bring the link
#    up or swap drivers refuses at once with DRIVER_STOP_RC -- the guard and the app included,
#    so nothing tries it again behind them. A restart clears it: the marker names the boot.
DRIVER_STOP_RC=26
DRIVER_BUSY_RC=27
# 4 s: the driver's own ADDBA responses and unfinished frames can hold the counter for up to
# ~1.5 s during a transfer (kernel/packs/fixes/README.md); longer than this is a stuck frame.
STOP_DRAIN_TRIES_SLEEP=${STOP_DRAIN_TRIES_SLEEP:-8}
STOP_DRAIN_TRIES_STOP=${STOP_DRAIN_TRIES_STOP:-30}
BUSY_REPORT_TRIES=3
BUSY_REPORT_SPAN_S=120
STOP_RETAINED_PARAM=${STOP_RETAINED_PARAM:-opairshare_wondertap_retained}
# Drivers with kernel/packs/fixes/0002-0003 can finish a failed stop: root writes 1 to this
# write-only parameter, the driver reruns the stop under RTNL, and the write returns 0 when it
# finished or EBUSY while it is still retained. Before each write the frames get the same
# 4 s as before a stop. A stop a person asked for tries a few times; an automatic one once.
STOP_RETRY_PARAM=${STOP_RETRY_PARAM:-opairshare_teardown_retry}
STOP_DRAIN_TRIES_RETRY=${STOP_DRAIN_TRIES_RETRY:-8}
STOP_RETRY_TRIES_USER=3
STOP_RETRY_TRIES_AUTO=1
STOP_FAIL_RE='OPAIRSHAREBRIDGEDRAIN:.*timeout|WonderTap stop failed|retain(ing)? adapter|OPAIRSHAREAUXSTOPFAIL'
# Without the drain line: a drain can also time out at a pause in the middle of a link's life
# and recover, so over a whole life only what the stop itself says counts.
STOP_FAIL_RE_LIFE='WonderTap stop failed|retain(ing)? adapter|OPAIRSHAREAUXSTOPFAIL'

qca_param() { cat "$SYS_MODULE/qca_cld3_peach_v2/parameters/$1" 2>/dev/null; }

# IFF_UP, from the interface's flags (hex): odd last digit.
iface_up() {
    case "$(cat "$PCI/$1/flags" 2>/dev/null)" in
        *[13579bBdDfF]) return 0 ;;
    esac
    return 1
}

# 0 when the frames the bridge handed to the firmware have all come back (or the driver has
# no such counter, and its own drain decides); $1 = how many half seconds to give them.
# BRIDGE_PENDING keeps the last count, BRIDGE_SAMPLES every count read, BRIDGE_FIRST and
# BRIDGE_MIN the first and the lowest.
bridge_drained() {
    _bd_n=0
    BRIDGE_SAMPLES=
    BRIDGE_FIRST=
    BRIDGE_MIN=
    while :; do
        BRIDGE_PENDING=$(qca_param opairshare_bridge_pending)
        BRIDGE_SAMPLES="${BRIDGE_SAMPLES:+$BRIDGE_SAMPLES,}${BRIDGE_PENDING:-none}"
        case "$BRIDGE_PENDING" in
            ''|*[!0-9]*|0) return 0 ;;
        esac
        [ -n "$BRIDGE_FIRST" ] || BRIDGE_FIRST=$BRIDGE_PENDING
        if [ -z "$BRIDGE_MIN" ] || [ "$BRIDGE_PENDING" -lt "$BRIDGE_MIN" ]; then
            BRIDGE_MIN=$BRIDGE_PENDING
        fi
        [ "$_bd_n" -ge "${1:-$STOP_DRAIN_TRIES_SLEEP}" ] && return 1
        sleep 0.5
        _bd_n=$((_bd_n + 1))
    done
}

# Hundredths of a second since boot into the variable named $1, with no fork (the shell's own read):
# a wake times its stages with it, and a timing must not be what slows the wake down.
cs_now() {
    read -r _cn _ < /proc/uptime 2>/dev/null || _cn=0.0
    _cn=${_cn%.*}${_cn#*.}
    while :; do case "$_cn" in 0?*) _cn=${_cn#0} ;; *) break ;; esac; done
    case "$_cn" in ''|*[!0-9]*) _cn=0 ;; esac
    eval "$1=\$_cn"
}

# Hundredths of a second since boot, for how long a check took.
uptime_cs() {
    _uc=$(cut -d' ' -f1 /proc/uptime 2>/dev/null)
    _uc=${_uc%%.*}${_uc#*.}
    case "$_uc" in ''|*[!0-9]*) echo 0 ;; *) echo "$_uc" | sed 's/^0*//; s/^$/0/' ;; esac
}

# A stop that waited for frames that did not come back in time. Nothing is broken; but a
# counter that has not fallen at all across BUSY_REPORT_TRIES tries over BUSY_REPORT_SPAN_S
# seconds is something a driver developer wants to see, once per boot. The record goes when
# a stop gets through (wonder_down_checked).
note_busy() {
    pack_select
    _nb_now=$(date +%s)
    _nb_boot= _nb_first= _nb_firstp= _nb_minp= _nb_n= _nb_rep=
    read -r _nb_boot _nb_first _nb_firstp _nb_minp _nb_n _nb_rep < "$STATE/driver-busy" 2>/dev/null
    if [ "$_nb_boot" != "$(boot_id)" ]; then
        _nb_first=$_nb_now _nb_firstp=$BRIDGE_FIRST _nb_minp=$BRIDGE_MIN _nb_n=0 _nb_rep=0
    fi
    _nb_n=$((_nb_n + 1))
    [ "$BRIDGE_MIN" -lt "$_nb_minp" ] 2>/dev/null && _nb_minp=$BRIDGE_MIN
    if [ "$_nb_rep" = 0 ] && [ "$_nb_n" -ge "$BUSY_REPORT_TRIES" ] \
        && [ $((_nb_now - _nb_first)) -ge "$BUSY_REPORT_SPAN_S" ] && [ "$_nb_minp" -ge "$_nb_firstp" ] 2>/dev/null; then
        say "DRIVER_BUSY_STUCK opairshare_bridge_pending has not fallen below $_nb_firstp in $_nb_n tries over $((_nb_now - _nb_first))s"
        note_fault driver-busy "reason=opairshare_bridge_pending has not fallen below $_nb_firstp in $_nb_n tries over $((_nb_now - _nb_first))s
pack=${PACK_ID:-?} kernel=$(uname -r 2>/dev/null)" "bridge=pending=$(qca_param opairshare_bridge_pending) submitted=$(qca_param opairshare_bridge_submitted) completed=$(qca_param opairshare_bridge_completed) dropped=$(qca_param opairshare_bridge_dropped) last_status=$(qca_param opairshare_bridge_last_status)
samples=$BRIDGE_SAMPLES"
        _nb_rep=1
    fi
    printf '%s %s %s %s %s %s\n' "$(boot_id)" "$_nb_first" "$_nb_firstp" "$_nb_minp" "$_nb_n" "$_nb_rep" > "$STATE/driver-busy" 2>/dev/null
}

# The timestamp of this link's start: the last OPAIRSHAREBRIDGESTART, or nothing.
last_bridge_start() {
    klog | awk '/OPAIRSHAREBRIDGESTART:/ { s = $0; sub(/^\[ */, "", s); sub(/\].*/, "", s); t = s } END { if (t != "") print t }'
}

# Did the driver's stop fail? $1 = the kernel log stamp the stop began after; lines at or
# before it are an older stop's and do not count. $2 = the pattern (STOP_FAIL_RE). The
# driver's own parameter, when it has one, decides alone. DRIVER_STOP_WHY says what was
# seen; DRIVER_STOP_LINES are the lines.
driver_stop_failed() {
    DRIVER_STOP_WHY=
    DRIVER_STOP_LINES=
    _ds_p=$(qca_param "$STOP_RETAINED_PARAM")
    if [ -n "$_ds_p" ]; then
        case "$_ds_p" in
            0|N|n) return 1 ;;
        esac
        DRIVER_STOP_WHY="$STOP_RETAINED_PARAM=$_ds_p"
        return 0
    fi
    # No stamp, or none that is a time (`param`: the driver's own word was expected): no lines to judge.
    case "${1:-}" in ''|*[!0-9.]*) return 1 ;; esac
    DRIVER_STOP_LINES=$(klog | awk -v t0="$1" -v re="${2:-$STOP_FAIL_RE}" '
        { s = $0; sub(/^\[ */, "", s); sub(/\].*/, "", s); if (s + 0 <= t0 + 0) next }
        $0 ~ re { print substr($0, 1, 300) }' | tail -n 6)
    [ -n "$DRIVER_STOP_LINES" ] || return 1
    DRIVER_STOP_WHY=$(printf '%s\n' "$DRIVER_STOP_LINES" | tail -n 1 | sed 's/^\[[^]]*\]//; s/^\[[^]]*\]//; s/^ *//' | cut -c1-160)
    return 0
}

# Every state directory this boot may run the script from: ours, the boot module's payload,
# the app's (the daemon a module started calls the module's copy, the app calls its own).
stop_marker_dirs() {
    {
        printf '%s\n' "$STATE"
        [ -d "$BOOT_MODULE_PAYLOAD/state" ] && printf '%s\n' "$BOOT_MODULE_PAYLOAD/state"
        [ -d "$(app_dir)/kernel/state" ] && printf '%s\n' "$(app_dir)/kernel/state"
    } | sort -u
}

stop_failed_this_boot() {
    for _sm in $(stop_marker_dirs); do
        same_boot "$_sm/driver-stop-failed" && { STOP_MARK_DIR=$_sm; return 0; }
    done
    return 1
}

stop_failure_why() {
    stop_failed_this_boot && head -n 1 "$STOP_MARK_DIR/driver-stop-why" 2>/dev/null
}

# Records the failure once: the marker, the reason, a log line, and a slip for the crash
# reporter with the few kernel lines (or the bridge's counters) and nothing else.
mark_stop_failed() {
    pack_select
    for _sm in $(stop_marker_dirs); do
        mkdir -p "$_sm" 2>/dev/null
        boot_id > "$_sm/driver-stop-failed" 2>/dev/null
        if driver_can_retry; then
            printf '%s (retry possible)\n' "$1" > "$_sm/driver-stop-why" 2>/dev/null
        else
            printf '%s\n' "$1" > "$_sm/driver-stop-why" 2>/dev/null
        fi
    done
    say "DRIVER_STOP_FAILED $1; nothing deleted or unloaded; $(restart_advice 'the phone needs a restart')"
    _ms_counts="pending=$(qca_param opairshare_bridge_pending) submitted=$(qca_param opairshare_bridge_submitted) completed=$(qca_param opairshare_bridge_completed) dropped=$(qca_param opairshare_bridge_dropped) last_status=$(qca_param opairshare_bridge_last_status)"
    note_fault driver-stop-failed "reason=$1
bridge=$_ms_counts
pack=${PACK_ID:-?} kernel=$(uname -r 2>/dev/null)" "${DRIVER_STOP_LINES:-no kernel lines: the stop was not attempted}"
}

# After a teardown that found the frames still out (DRIVER_BUSY_RC) but had already stopped
# the daemon: the link is still up and joined again (LINK_KEPT), so bring the daemon back and say
# so in the receipt. The guard comes back if something is listening, as after a wake. A link that
# could not be joined again keeps neither: the stack sleeps (link_lost_sleeps), and 1.
stack_kept_running() {
    if [ "${LINK_KEPT:-}" != joined ]; then
        link_lost_sleeps
        return 1
    fi
    [ -n "${BOOT_NAME:-}" ] || BOOT_NAME=$(cat "$STATE/boot-name" 2>/dev/null) || BOOT_NAME=
    DAEMON_PID=
    DAEMON_TUN=absent
    start_daemon "$BOOT_NAME" || say 'the daemon did not come back; the receipt will say so'
    ensure_tun_route 2>/dev/null || true
    listening 2>/dev/null && { start_guard || true; }
    boot_receipt 0
}

# For the entry points: 0 (refuse) when a stop failed earlier in this boot and the driver does
# not say it has finished it since (stop_failure_lifted). The refusal quotes what the driver says
# now, when it can say anything, next to what the mark recorded then.
stop_failure_refuses() {
    stop_failed_this_boot || return 1
    stop_failure_lifted && return 1
    _sr_live=$(stop_state_live) || _sr_live=
    say "DRIVER_STOP_FAILED_EARLIER $1 refused: the driver could not stop its link earlier in this boot ($(stop_failure_why))${_sr_live:+; the driver says now: $_sr_live}; $(restart_advice 'restart the phone')"
    return 0
}

# What the loaded driver says about a stop it kept, on a driver that has the parameters
# (kernel/packs/fixes): its retained count, and its teardown state's first line when it has that
# too. 1, and nothing, without them.
stop_state_live() {
    _sl_r=$(qca_param "$STOP_RETAINED_PARAM")
    [ -n "$_sl_r" ] || return 1
    _sl_t=$(qca_param opairshare_teardown_state | head -n 1 | cut -c1-160)
    printf '%s=%s%s' "$STOP_RETAINED_PARAM" "$_sl_r" "${_sl_t:+, $_sl_t}"
}

# 0 when the driver says the stop is finished: nothing retained, and its teardown state -- when
# it has that parameter -- `state=ok`.
stop_finished_live() {
    case "$(qca_param "$STOP_RETAINED_PARAM")" in
        0|N|n) ;;
        *) return 1 ;;
    esac
    [ -e "$SYS_MODULE/qca_cld3_peach_v2/parameters/opairshare_teardown_state" ] || return 0
    case " $(qca_param opairshare_teardown_state | head -n 1) " in
        *' state=ok '*) return 0 ;;
    esac
    return 1
}

# A stop marked failed earlier in this boot that the driver has finished since -- its retry,
# written by anyone (a person's `echo 1 > opairshare_teardown_retry`, another run). Only a driver
# that says so through its own parameters lifts the mark; with an older one it stands until the
# restart, as before. Nothing is retried here: after the mark only a person's stop asks the driver
# to retry (recover_failed_stop) -- each try reruns its stop under RTNL, and the page already
# offers that. On 0 the mark is gone from every state directory and the receipt says what is there
# now, so the app stops treating the boot as one that needs a restart.
stop_failure_lifted() {
    stop_finished_live || return 1
    for _sm in $(stop_marker_dirs); do
        rm -f "$_sm/driver-stop-failed" "$_sm/driver-stop-why"
    done
    say "DRIVER_STOP_RECOVERED the driver reports the stop finished ($(stop_state_live)); the boot is no longer marked"
    DAEMON_PID=$(ctl_daemon 2>/dev/null) || DAEMON_PID=
    DAEMON_TUN=$(tun_dev >/dev/null 2>&1 && echo up || echo absent)
    boot_receipt 0
    return 0
}

driver_can_retry() { [ -e "$SYS_MODULE/qca_cld3_peach_v2/parameters/$STOP_RETRY_PARAM" ]; }

# What a person can do about a stop the driver could not make, said where it is refused. A driver
# that can retry it (STOP_RETRY_PARAM) finishes it at a person's stop -- the page's Uninstall,
# recover_failed_stop -- so that comes first, and the restart only if that is refused again; an
# older driver keeps it until the restart, and its lines keep their old words ($1).
# restart_needed is the short form for one-line reasons.
restart_advice() {
    if driver_can_retry; then
        echo 'stop the driver from the app page (Uninstall) to finish it; restart the phone only if that is refused again'
    else
        echo "$1"
    fi
}
restart_needed() {
    if driver_can_retry; then
        echo 'stop it from the app page first, restart only if that is refused'
    else
        echo 'restart needed'
    fi
}

# One write of a write-only driver parameter; its status is the driver's answer.
qca_param_write() {
    printf '%s' "$2" > "$SYS_MODULE/qca_cld3_peach_v2/parameters/$1" 2>/dev/null
}

# Finishes a failed stop through the driver's retry, $1 tries. 0: the driver says it is done
# (its retained count reads 0). One STOP_RETRY line per try.
retry_driver_stop() {
    _rs_n=0
    while [ "$_rs_n" -lt "${1:-$STOP_RETRY_TRIES_AUTO}" ]; do
        _rs_n=$((_rs_n + 1))
        if bridge_drained "$STOP_DRAIN_TRIES_RETRY"; then
            if qca_param_write "$STOP_RETRY_PARAM" 1; then _rs_w=ok; else _rs_w=busy; fi
        else
            _rs_w=not-written
        fi
        _rs_r=$(qca_param "$STOP_RETAINED_PARAM")
        say "STOP_RETRY try=$_rs_n pending=$BRIDGE_SAMPLES write=$_rs_w retained=${_rs_r:-?}"
        if [ "$_rs_w" = ok ]; then
            case "$_rs_r" in ''|0) return 0 ;; esac
        fi
    done
    return 1
}

# A start the driver could not clean up after (kernel/packs/fixes/0010): `up` failed, and the
# init's own unwind failed too (the aux monitor or the bridge would not stop). The driver then
# keeps that start's context, adapter and monitor exactly as it keeps a stop that failed: its
# retained count is non-zero (`opairshare_teardown_state` says reason=init_cleanup), every init,
# open and delete is refused, and its retry finishes the cleanup instead of running a stop. So
# it is handled as one: the driver's retry once, and if that does not finish it the boot is
# marked, nothing is deleted or unloaded, and the caller answers DRIVER_STOP_RC. Not a wake
# failure, and nothing a restart of the stack could fix -- the unload would wait on what the
# driver holds. $1 = /proc/uptime in centiseconds when the attempt began (for the kernel lines).
# 0: retained, and the boot is marked; 1: not retained (or the retry finished it).
start_failure_retained() {
    _sf_r=$(qca_param "$STOP_RETAINED_PARAM")
    case "$_sf_r" in ''|0|N|n) return 1 ;; esac
    DRIVER_STOP_WHY="$STOP_RETAINED_PARAM=$_sf_r, $(qca_param opairshare_teardown_state | head -n 1 | cut -c1-120)"
    DRIVER_STOP_LINES=$(kernel_lines_since "$(attempt_stamp "${1:-0}")" \
        'OPAIRSHAREINIT:|OPAIRSHARETEARDOWN:|OPAIRSHARERXSESSION:|OPAIRSHAREAUXSTOPFAIL' 200 | tail -n 6)
    say "START_RETAINED the driver kept a failed start ($DRIVER_STOP_WHY)"
    if driver_can_retry && retry_driver_stop "$STOP_RETRY_TRIES_AUTO"; then
        say "DRIVER_STOP_RECOVERED the failed start's cleanup was finished by the driver's retry"
        return 1
    fi
    mark_stop_failed "a failed start could not clean up: $DRIVER_STOP_WHY"
    return 0
}

# A person's stop after a failed one, on a driver that can finish it: try, and if it finishes,
# the boot is no longer marked. Old drivers keep the marker until the restart.
recover_failed_stop() {
    driver_can_retry || return 1
    if [ "$(qca_param "$STOP_RETAINED_PARAM")" != 0 ]; then
        retry_driver_stop "$STOP_RETRY_TRIES_USER" || return 1
    fi
    for _sm in $(stop_marker_dirs); do
        rm -f "$_sm/driver-stop-failed" "$_sm/driver-stop-why"
    done
    say "DRIVER_STOP_RECOVERED the driver finished the stop it had kept; the boot is no longer marked"
    return 0
}

# Takes wonder0 down the checked way and deletes it; $1 = half seconds to give the frames
# (STOP_DRAIN_TRIES_SLEEP by default). 0: gone (or never there); DRIVER_BUSY_RC: frames still
# with the firmware, the stop not attempted, wonder0 still up and joined to its IBSS again
# (LINK_KEPT=joined) or not (=lost, see link_rejoin); DRIVER_STOP_RC: the driver could not stop,
# and wonder0 is left as it is. One STOP_CHECK line says what was seen.
#
# The IBSS is left before the frames' verdict, not after it: the leave is what lets them drain.
# It takes the carrier away (linkwatch puts the noop qdisc on wonder0, so nothing the stack sends
# reaches the driver), flushes the stations and stops the beacon -- nothing new enters the bridge
# while the wait runs, and what is counted is only what was already handed to the firmware. Left
# joined, a transfer's own frames would keep the count up and the wait would rarely end in
# anything but busy. So a stop that is not attempted has to give the join back (link_rejoin).
wonder_down_checked() {
    LINK_KEPT=
    stop_failure_refuses "taking $AWDL_IF down" && return "$DRIVER_STOP_RC"
    DRIVER_STOP_LINES=
    [ -e "$PCI/$AWDL_IF" ] || return 0
    _wd_c0=$(uptime_cs)
    # A driver that reports its stop (STOP_RETAINED_PARAM) is judged by that alone
    # (driver_stop_failed): no kernel log stamp is taken for it -- one read of a long log is
    # 140-150 ms of every sleep. An older driver's stop is judged by its lines after the stamp.
    _wd_own=0
    [ -n "$(qca_param "$STOP_RETAINED_PARAM")" ] && _wd_own=1
    # The stop sets the driver's country to the tap's cached one: make that the current one
    # first, so nothing runs between the frames' verdict and the down (still part of pre_ms).
    iface_up "$AWDL_IF" && tap_country_refresh
    iw dev "$AWDL_IF" ibss leave 2>/dev/null || true
    if iface_up "$AWDL_IF"; then
        if ! bridge_drained "${1:-$STOP_DRAIN_TRIES_SLEEP}"; then
            say "STOP_CHECK pending=$BRIDGE_SAMPLES verdict=busy check_ms=$(( ($(uptime_cs) - _wd_c0) * 10 ))"
            say "DRIVER_BUSY frames still with the firmware (opairshare_bridge_pending=$BRIDGE_PENDING); the stop was not attempted, nothing changed"
            note_busy
            link_rejoin || true
            return "$DRIVER_BUSY_RC"
        fi
        if [ "$_wd_own" = 1 ]; then _wd_t0=param; else _wd_t0=$(dmesg_now); fi
        _wd_re=$STOP_FAIL_RE
        _wd_d0=$(uptime_cs)
        ip link set "$AWDL_IF" down 2>/dev/null
        _wd_d1=$(uptime_cs)
    else
        # Down already: its stop ran at that earlier down. Judge that one, by what a stop says.
        BRIDGE_SAMPLES=down-already
        if [ "$_wd_own" = 1 ]; then _wd_t0=param; else _wd_t0=$(last_bridge_start); fi
        _wd_re=$STOP_FAIL_RE_LIFE
        _wd_d0=$(uptime_cs)
        _wd_d1=$_wd_d0
    fi
    [ -n "$_wd_t0" ] || say "STOP_CHECK no kernel log stamp to judge the stop by; only $STOP_RETAINED_PARAM can say"
    # The split: before the down (leave + the frames' wait + a log stamp), the down itself
    # (the driver's stop and whatever the kernel finishes before `ip` returns), the verdict.
    _wd_v=ok
    if driver_stop_failed "$_wd_t0" "$_wd_re"; then
        _wd_v=failed
        if driver_can_retry && retry_driver_stop "${2:-$STOP_RETRY_TRIES_AUTO}"; then
            _wd_v=recovered
        fi
    fi
    _wd_e=$(uptime_cs)
    say "STOP_CHECK pending=$BRIDGE_SAMPLES t0=${_wd_t0:-none} verdict=$_wd_v pre_ms=$(( (_wd_d0 - _wd_c0) * 10 )) down_ms=$(( (_wd_d1 - _wd_d0) * 10 )) verdict_ms=$(( (_wd_e - _wd_d1) * 10 )) check_ms=$(( (_wd_e - _wd_c0) * 10 ))"
    case "$_wd_v" in
        failed)
            mark_stop_failed "the driver's stop failed: $DRIVER_STOP_WHY"
            return "$DRIVER_STOP_RC"
            ;;
        recovered)
            say "DRIVER_STOP_RECOVERED the driver's stop failed ($DRIVER_STOP_WHY) and its retry finished it"
            ;;
    esac
    rm -f "$STATE/driver-busy"
    iw dev "$AWDL_IF" del 2>/dev/null || ip link del "$AWDL_IF" 2>/dev/null
    return 0
}

# The IBSS join link_up makes (see there for why every word of it is load bearing): the SSID, the
# frequency $1, the width (80 MHz in the wide profile, HT20 otherwise), fixed-freq, the BSSID.
ibss_join() {
    JOIN_WIDTH=HT20
    [ "$WIDE_PROFILE" = 1 ] && JOIN_WIDTH=80MHz
    iw dev "$AWDL_IF" ibss join "$AWDL_SSID" "$1" "$JOIN_WIDTH" fixed-freq "$AWDL_BSSID" 2>/dev/null
}

# wonder0 in its IBSS: carrier, and `iw dev wonder0 link` not saying `Not connected.`.
link_joined() {
    grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null || return 1
    ! iw dev "$AWDL_IF" link 2>/dev/null | grep -q 'Not connected'
}

# After a busy verdict (wonder_down_checked): wonder0 joined again as link_up joined it -- on the
# frequency link_up last noted, 5745 without one -- and checked, so that whoever goes on as if the
# link were as before ("kept") has a link that is. LINK_KEPT=joined when carrier and `iw link` say
# so; =lost otherwise, LINK_LOST_WHY saying what was seen (see link_lost_sleeps).
link_rejoin() {
    _lr_f=$(cat "$BASE/link-freq" 2>/dev/null)
    case "$_lr_f" in ''|*[!0-9]*) _lr_f=$SOCIAL_FREQ ;; esac
    if ibss_join "$_lr_f"; then _lr_j=ok; else _lr_j=refused; fi
    if wait_carrier "$AWDL_IF" && link_joined; then
        LINK_KEPT=joined
        say "LINK_REJOINED $AWDL_IF joined its IBSS again on $_lr_f; the link is as it was before the stop was tried"
        return 0
    fi
    LINK_KEPT=lost
    LINK_LOST_WHY="the join on $_lr_f was $_lr_j, carrier=$(cat "$PCI/$AWDL_IF/carrier" 2>/dev/null || echo none)"
    say "LINK_NOT_REJOINED $AWDL_IF could not join its IBSS again ($LINK_LOST_WHY)"
    return 1
}

# A teardown answered DRIVER_BUSY_RC and wonder0 could not be joined again (LINK_KEPT=lost). No
# daemon and no guard go on over a vif outside its IBSS: its tunnel would read to the app as a link
# that is up, nothing would rebuild it, and the peer would get the 0.4 MB/s the phone measured for
# ten minutes with `Not connected.`. The stack is marked sleeping, as a postponed restart leaves it
# (rebind_postponed): no tunnel, so the app's next need wakes it, and the wake rebuilds the link the
# checked way (link_up: the feed refused on the up vif, wonder_down_checked, a fresh vif). The
# receipt is left as it is -- this boot's, the sleep said next to it. $1 = keep-daemon when the
# caller is the daemon itself (sleep-iface: its socket and tunnel are closed already).
link_lost_sleeps() {
    date +%s > "$STATE/stack-sleeping"
    stop_guard || true
    [ "${1:-}" = keep-daemon ] || stop_daemon || true
    rm -f "$STATE/boot-running"
    say "LINK_LOST $AWDL_IF is outside its IBSS ($LINK_LOST_WHY); nothing was unloaded; the stack sleeps until the next wake rebuilds the link"
}

# The whole link after a stack ran: wonder0 the checked way, then the driver's monitor
# interface; $1, $2 as for wonder_down_checked. Nothing is deleted unless the stop went through.
link_teardown() {
    wonder_down_checked "${1:-}" "${2:-}"
    _lt_rc=$?
    [ "$_lt_rc" = 0 ] || return "$_lt_rc"
    if [ -e "$PCI/opairsharerx0" ]; then
        ip link set opairsharerx0 down 2>/dev/null
        iw dev opairsharerx0 del 2>/dev/null || ip link del opairsharerx0 2>/dev/null
    fi
    return 0
}

# Put the factory build back. Only called while the swap is half done or from
# `stop`; never after a successful swap in the same run.
# Best-effort: never exits early before attempting `resume_hal` and Wi-Fi restore,
# so a partial rollback failure cannot leave the phone offline until reboot.
restore_drivers() {
    # Never unload under a driver whose stop failed: the unload unregisters the netdevs its
    # retained resources point at (see wonder_down_checked). And whatever interfaces are still
    # on the modules go first, the checked way, so that the stop never happens inside an rmmod.
    stop_failure_refuses 'unloading the drivers' && return "$DRIVER_STOP_RC"
    if [ -e "$PCI/$AWDL_IF" ] || [ -e "$PCI/opairsharerx0" ]; then
        link_teardown "$STOP_DRAIN_TRIES_STOP"
        _rd_rc=$?
        [ "$_rd_rc" = 0 ] || return "$_rd_rc"
    fi
    _err=0
    # When the pack replaces a factory wonder, that one is part of the stock state,
    # so only ours goes.
    if { replaces_factory_wonder && our_wonder_loaded; } || \
       { ! replaces_factory_wonder && loaded wonder; }; then
        rmmod wonder 2>/dev/null || { say 'restore: rmmod wonder failed'; _err=10; }
    fi
    if same_boot "$STATE/qca-swapped"; then
        if loaded qca_cld3_peach_v2; then
            # Same gate as `load_stack`, in the other direction: refused once
            # means something is holding it, and the HAL is the only plausible
            # something. `stop` used to stop the HAL unconditionally up front,
            # which made this the one branch that could never be reached here.
            rmmod qca_cld3_peach_v2 || {
                stop_hal || true
                rmmod qca_cld3_peach_v2 || { say 'restore: rmmod qca_cld3_peach_v2 failed'; _err=11; }
            }
        fi
        if loaded opairshare_wonder_provider; then
            rmmod opairshare_wonder_provider || { say 'restore: rmmod provider failed'; [ "$_err" = 0 ] && _err=12; }
        fi
        if ! loaded qca_cld3_peach_v2; then
            _stock_qca=$(find_stock_ko qca_cld3_peach_v2.ko "$STATE/stock-qca-path" || echo /vendor/lib/modules/qca_cld3_peach_v2.ko)
            if insmod "$_stock_qca"; then
                rm -f "$STATE/qca-swapped"
            else
                say "restore: insmod $_stock_qca failed"
                [ "$_err" = 0 ] && _err=13
            fi
        else
            rm -f "$STATE/qca-swapped"
        fi
    elif same_boot "$STATE/provider-added" || loaded opairshare_wonder_provider; then
        if loaded opairshare_wonder_provider; then
            rmmod opairshare_wonder_provider || { say 'restore: rmmod provider failed'; [ "$_err" = 0 ] && _err=12; }
        fi
        rm -f "$STATE/provider-added"
    fi
    if same_boot "$STATE/mac-swapped"; then
        if loaded mac80211; then
            rmmod mac80211 || { say 'restore: rmmod mac80211 failed'; [ "$_err" = 0 ] && _err=14; }
        fi
        if ! loaded mac80211; then
            _stock_mac=$(find_stock_ko mac80211.ko "$STATE/stock-mac-path" || echo /vendor/lib/modules/mac80211.ko)
            if insmod "$_stock_mac"; then
                rm -f "$STATE/mac-swapped"
            else
                say "restore: insmod $_stock_mac failed"
                [ "$_err" = 0 ] && _err=15
            fi
        else
            rm -f "$STATE/mac-swapped"
        fi
    fi
    # factory_wonder=replace (canoe): put the factory wonder back after the factory qca, the same state the
    # phone booted with. Only if we took it out in this boot.
    if same_boot "$STATE/stock-wonder-removed" && ! loaded wonder; then
        _stock_wonder=$(find_stock_ko wonder.ko "$STATE/stock-wonder-path" || echo /vendor_dlkm/lib/modules/wonder.ko)
        if insmod "$_stock_wonder"; then
            rm -f "$STATE/stock-wonder-removed"
        else
            say "restore: insmod $_stock_wonder failed"
            [ "$_err" = 0 ] && _err=16
        fi
    elif same_boot "$STATE/stock-wonder-removed" && stock_wonder_loaded; then
        rm -f "$STATE/stock-wonder-removed"
    fi
    resume_hal || { say 'restore: resume_hal failed'; [ "$_err" = 0 ] && _err=4; }
    desired=$(cat "$STATE/wifi-before" 2>/dev/null || echo 1)
    case "$desired" in 0|1) svc wifi "$([ "$desired" = 1 ] && echo enable || echo disable)"; wifi_stack_set "$desired" ;; esac
    if [ "$_err" = 0 ]; then
        say 'STOCK_DRIVERS_RESTORED'
    else
        say "STOCK_DRIVERS_RESTORE_PARTIAL err=$_err"
    fi
    return "$_err"
}

# The qca passthru arguments. Copied verbatim from control.sh (the values were
# tuned on this phone; every one of them is read by the patched driver).
load_stack() {
    stop_failure_refuses 'loading the drivers' && return "$DRIVER_STOP_RC"
    # canoe: the factory wonder holds the `wonder` wiphy and is bound to the
    # provider component; ours cannot register next to it. It leaves first and
    # `restore_drivers` brings it back. A refusal here is the HAL holding the
    # wiphy, same cure as the qca gate below.
    if replaces_factory_wonder && stock_wonder_loaded; then
        if ! rmmod wonder; then
            say 'factory wonder is still held; stopping the HAL and retrying once'
            stop_hal || true
            rmmod wonder || { say 'cannot unload the factory wonder driver'; return 17; }
        fi
        mark stock-wonder-removed
    fi
    if ! _rm_err=$(rmmod qca_cld3_peach_v2 2>&1); then
        # EPERM is not the HAL: root without CAP_SYS_MODULE, or a hide/security
        # module blocking unloads. No retry cures it (upstream 88cdd59).
        case "$_rm_err" in
            *'Operation not permitted'*|*'Permission denied'*)
                say "DRIVER_RMMOD_EPERM $_rm_err"
                return 18 ;;
        esac
        # The gate. Everything the swap needs is "the factory module is gone", and
        # that is asked directly instead of being arranged for ahead of time --
        # the header has the measurement: a refusal here is the HAL, and a stop
        # plus one retry is the whole cure.
        say "qca is still held (${_rm_err:-busy}); stopping the HAL and retrying once"
        stop_hal || true
        rmmod qca_cld3_peach_v2 || { say 'cannot unload the factory qca driver'; return 10; }
    fi
    mark qca-swapped
    # On systems with Wonder, cnss2 exports the hook and creates
    # `qcom,cnss-vendor-wlan-wonder` from DT; the provider does both where it does not.
    if [ -n "$KO_PROVIDER" ] && provider_needed; then
        say 'cnss2 has no cnss_set_vendor_wonder_priv_data; loading the provider'
        insmod_safe "$BASE/$KO_PROVIDER" || return 11
        mark provider-added
    fi
    # --- the throughput tuning set, 2026-11-18 -----------------------------------
    #
    # This block is the measured best, not a guess. Same 24.7 MB video, same phone,
    # same receiver, 1-second granularity on `awdltun0/tx_bytes`:
    #
    #   2.08 MB/s   A-MSDU 4x6000, nss=1, capacity=32
    #   2.25 MB/s   A-MSDU 5x7935, nss=2, capacity=32
    #   2.59 MB/s   A-MSDU 5x7935, nss=2, capacity=256   <- this file
    #   3.24 MB/s   the same run, steady state (last 6 s); peak 3.48
    #
    # The single change between the last two rows was capacity 32 -> 256 /
    # lowmark 16 -> 128, and it bought +15% average / +30% steady. It looks
    # backwards -- a deeper queue on a 17 ms link -- but the queue was not
    # buffering, it was throttling: `wma_opairshare_pas_mgmt.h:1403` stops the
    # flow once `opairshare_bridge_pending >= passthru_awdl_capacity`, and at 32
    # that put the TCP congestion window at ~34 segments (2.2 MB/s x 20.6 ms /
    # 1386 B). Window headroom was 89 KB, i.e. 5.0 MB/s. The queue, not the air,
    # was the ceiling.
    #
    # nss=2 is what the 3.2 MB/s snapshot actually ran (`opairshare_tx_pack_stats`
    # printed `nss=2`); this file had never set it, so every measurement before
    # 2026-11-18 was single-stream and half the airtime. `phy=2` (HT) is what makes
    # the second stream legal, and `iw ... ibss join ... HT20` below is what makes
    # phy=2 reachable -- a NOHT vdev silently pins the rate to the highest legacy
    # mandatory rate, 24 Mb/s.
    #
    # A-MSDU 5 x 7935: 7935 is the largest value the driver accepts, and the 5th
    # slot only fits because the PPDU is HT (`:477` — a non-HT PPDU may not carry
    # an MPDU above 2346 octets). Before the HT20 join `p5` was 0; after it, 5878
    # packets. Bigger is *not* automatically better: 4x6000 gives 4150 B per
    # aggregate at 27.8 ms, 5x7935 gives 5641 B at 41.5 ms on a NOHT link, which is
    # why the pair only pays off together with HT20 (now 17.2 ms at 5x7935).
    #
    # collect_us turns the aggregation timer on. At 0
    # `opairshare_collect_delay_locked()` returns on its first line, so an A-MSDU
    # ships only when the ring happens to fill: 3.6 msdu/agg, `deferrals` 0. At
    # 1500 the timer defers and the average went to 4.54 msdu/agg.
    #
    # It is now 2000 because the driver clamps it there anyway
    # (`if (wait_us > 2000) wait_us = 2000;` in opairshare_collect_remaining),
    # so anything above 2000 is the same number wearing a different label.
    # Note what the timer cannot do: the goal is `amsdu_max` frames, and the
    # wait only continues while more frames are actually queued. A queue that
    # holds one frame per 2 ms produces one-frame aggregates no matter what
    # this value says -- measured 2026-11-21, 58% of transmissions were single
    # frames at 1500 us.
    #
    # retry=0 and tid=-1 are negative results, kept as defaults because both were
    # measured to hurt:
    #   * `passthru_awdl_retry=1` (link-layer NO_ACK retransmit) maps 1:1 onto the
    #     drop counter (+590 retransmits / +590 `status3`, `retry_gaveup=0`): it
    #     resends the same frame inside the same 28 ms slot, so it cannot recover a
    #     loss and still burns the slot.
    #   * `passthru_awdl_tid=100` (QoS byte rotating 0..7) splits the BlockAck
    #     session per TID; the iPhone then reorders per TID and the sender's
    #     `ssthresh` collapsed 1400 -> 28, 2.08 -> 0.93 MB/s.
    #
    # These are module parameters, so insmod is the durable way to set them: they
    # are correct from the first frame, before any traffic exists. (`apply_tuning`
    # below re-asserts them at runtime for the paths that skip the reload.)
    TUNE_INSMOD="
        passthru_awdl_amsdu=2 passthru_awdl_amsdu_max=$AMSDU_MAX passthru_awdl_amsdu_bytes=$AMSDU_BYTES
        passthru_awdl_collect_us=${AWDL_COLLECT_US:-0}
        passthru_awdl_phy=$AWDL_PHY passthru_awdl_mcs=$AWDL_MCS passthru_awdl_rate_mbps=54 passthru_awdl_nss=2
        passthru_awdl_capacity=2048 passthru_awdl_lowmark=1024 passthru_awdl_backpressure=1
        passthru_awdl_attempts=3 passthru_awdl_retry=0 passthru_awdl_retry_max=8
        passthru_awdl_retry_budget_ms=500
        passthru_awdl_ba_window=256 passthru_awdl_addba=1 passthru_awdl_ack_policy=0
        passthru_awdl_ba_amsdu=$BA_AMSDU
        passthru_awdl_ackfilter=1 passthru_awdl_tid=0 passthru_awdl_host_seq=1
        passthru_awdl_dp_tx=${AWDL_DP_TX:-2}
        passthru_tx_encap=${PASSTHRU_TX_ENCAP:-1}
        passthru_awdl_fw_addba=${PASSTHRU_AWDL_FW_ADDBA:-1}
        passthru_awdl_rx_order_ms=0"
    # Both `passthru_ht` and `passthru_chan_11ac` are module parameters, so the
    # wide profile has to be decided before insmod, not at retune time.
    #
    # `passthru_ht=0` is what actually gets a wide vdev: with ht=1 the start
    # command goes out as `chanmode 5 (11NG_HT20)` and the computed 80 MHz
    # centre is dropped; with ht=0 the same request lands as
    # `chanmode 26 (11BE_EHT80), center_chan 5775, Tx SS 2`. Measured 2026-11-20,
    # 126.8 MB transferred at 1.28 MB/s with `bad=0` on that shape -- the width
    # was reserved and never used, because the TX path still asked for 20 MHz.
    #
    # `passthru_chan_11ac=1` is still what lets an 80 MHz request past the
    # concurrency gate; it no longer forces a VHT phy mode (see
    # wlan_hdd_wondertap.c), so the bring-up above stays 11be.
    WIDE_CHAN_PARAM=0
    HT_PARAM=1
    if [ "$WIDE_PROFILE" = 1 ]; then
        WIDE_CHAN_PARAM=1
        HT_PARAM=0
    fi
    # The 6 GHz band, when the person chose it and this qca has the parameter (see band_choice).
    band_insmod_args
    # shellcheck disable=SC2086  # word splitting is the point: one insmod argument per word
    insmod_safe "$BASE/$KO_QCA" \
        passthru_ht=$HT_PARAM passthru_chan_11ac=$WIDE_CHAN_PARAM \
        passthru_awdl_addba=1 passthru_awdl_native_rx=1 passthru_fwtype=${PASSTHRU_FWTYPE:-2} \
        passthru_mon_rings=0 passthru_dry_run=0 passthru_mon_chan_sync=1 passthru_ndi_peer=1 \
        passthru_ndi_no_up=${PASSTHRU_NDI_NO_UP:-0} passthru_ap_no_ps=0 passthru_mgmt_bridge=1 passthru_aux_monitor=${AUX_MON:-1} \
        passthru_aux_wide=${AUX_WIDE:-1} passthru_tx_audit=1 \
        passthru_ndi_fw_authorize=0 passthru_awdl_wmi_raw=1 passthru_awdl_target_mac="" \
        passthru_awdl_target_auto=1 passthru_awdl_target_enable=1 passthru_awdl_target_auth=2 \
        passthru_awdl_target_assoc=1 \
        passthru_native_data_rx=1 passthru_awdl_raw_rx=1 passthru_awdl_rx_dedup=1 \
        passthru_awdl_rx_auto=1 passthru_awdl_rx_rearm=1 \
        passthru_sta_coexist=${STA_COEXIST:-5} passthru_sta_regular_rx=1 passthru_sta_action_rx=${PASSTHRU_STA_ACTION_RX:-0} \
        passthru_coex_modem_mode=${COEX_MODEM_MODE:-2} \
        passthru_pas_discovery_actions=1 \
        $TUNE_INSMOD $PACK_QCA_PARAMS $BAND_INSMOD \
        || return 12
    band_after_load
    # A pack without mac80211 (canoe) keeps the factory one. Not every factory mac80211 has a
    # rate control algorithm wonder can use: generation-5 builds up to 16.0.5 have none
    # (report A: `Failed to select rate control algorithm`, see wonder_probe_reason). The fixed
    # wonder falls back to its own then, and says which it uses in
    # /sys/module/wonder/parameters/rate_control (`mac80211` or `driver`).
    if [ -n "$KO_MAC" ]; then
        rmmod mac80211 || return 13
        mark mac-swapped
        insmod_safe "$BASE/$KO_MAC" || return 14
    fi
    # The one step that needs the HAL gone. `wonder_probe` binds to the provider
    # and then fails to register its mac80211 hardware (`Ret: -12`) while the HAL
    # holds the master device -- and `insmod` still exits 0, so the failure would
    # surface two steps later as "wonder wiphy not present" about a module that
    # is loaded. See the header for both measurements.
    #
    # Not fatal if it refuses: `insmod` is the real judge, and a HAL that cannot
    # be stopped is worth trying past rather than dying on.
    #
    # Retried because `init.svc` saying `stopped` is the *process* leaving, and
    # the master device is released a moment later. Measured: the same insmod
    # that fails with `Ret: -12` immediately after `stop` succeeds after a few
    # seconds of quiet, so the retry is the difference between the two and not
    # superstition. A retry means removing the failed instance first -- the
    # module stays in /proc/modules after -12, and `insmod` onto it would only
    # report EEXIST.
    #
    # There is a second source of the same -12, and it is not the HAL: measured
    # 2026-11-14 with the HAL `stopped` throughout, four loads in a row failed
    # while `warn_alloc` / `__alloc_pages_slowpath` sat next to
    # `ieee80211_txq_setup_flows+0x1e8` in the trace, i.e. `ieee80211_register_hw`
    # ran out of memory. Four attempts at three seconds did not outlast it, so
    # this went to six with a backoff. Measured again 2026-11-17: six attempts
    # did not outlast it either, because the shortage is contiguous memory and
    # no amount of waiting creates it. `defrag_memory` is now called before the
    # first attempt and between attempts, and the retry prints the largest free
    # buddy order -- that is the number that separates the two causes: a leaking
    # HAL shows up as plenty of order-10 blocks with the insmod still failing,
    # fragmentation shows up as order 6+ empty with MemAvailable in the GB.
    #
    # The memory and the HAL are not the only causes, and the kernel says which one it was:
    # report A (a 15T on 16.0.5.701) failed all six probes, over two boots, with
    # `Failed to select rate control algorithm` and `Ret: -2` while 3 GB were free -- the
    # system's mac80211 has no rate control the probe can use, and no retry or defrag changes
    # that. Each probe's own lines are read (wonder_probe_reason): a cause no retry can fix
    # ends the loop at once, and every retry line and the receipt say what the cause was.
    defrag_memory
    stop_hal || say 'HAL would not stop; wonder.ko may fail to register'
    load_wonder || return $?
    WONDER_RC_LINE=$(wonder_rate_control_line)
    say "DRIVER_SWAP_DONE $WONDER_RC_LINE"
}

# Debug only, never set by the app: `WONDER_RATE_CONTROL=driver` makes the fixed wonder use its
# own rate control even where mac80211 has one, so that fallback can be tested on a phone whose
# mac80211 has minstrel. Unset (the default), wonder is loaded exactly as before; an older wonder
# without the parameter would refuse the insmod, so it is never passed by default.
WONDER_RATE_CONTROL=${WONDER_RATE_CONTROL:-}

# wonder.ko until it registers its wiphy (see load_stack): 0, or 15 (insmod refused), or 16.
load_wonder() {
    # It unloads a wonder that registered nothing: behind the same check as every unload.
    stop_failure_refuses 'loading wonder' && return "$DRIVER_STOP_RC"
    n=0
    delay=3
    WONDER_PROBE_WHY=
    WONDER_PROBE_FATAL=0
    while :; do
        _wp_t0=$(dmesg_now)
        insmod_safe "$BASE/$KO_WONDER" physical_name=wondertap0 virtual_name=wonder0 \
            ${WONDER_RATE_CONTROL:+rate_control=$WONDER_RATE_CONTROL} || return 15
        find_wonder_phy >/dev/null && break
        rmmod wonder 2>/dev/null
        n=$((n + 1))
        wonder_probe_reason "$_wp_t0"
        if [ "$WONDER_PROBE_FATAL" = 1 ]; then
            say "WONDER_PROBE_FAILED $WONDER_PROBE_WHY; no retry can fix this, not retrying"
            return 16
        fi
        if [ "$n" -ge 6 ]; then
            say "wonder.ko loaded but registered no wiphy (${WONDER_PROBE_WHY:-no reason in the kernel log}); see dmesg for wonder_probe"
            return 16
        fi
        say "wonder registered no wiphy (${WONDER_PROBE_WHY:-no reason in the kernel log}; mem=$(mem_avail_kb)k max_order=$(mem_max_order)); retry $n in ${delay}s"
        defrag_memory
        sleep "$delay"
        delay=$((delay + 2))
    done
    return 0
}

# Which rate control the loaded wonder uses (the fixed wonder's parameter), as one field.
wonder_rate_control_line() {
    _wrc=$(cat "$SYS_MODULE/wonder/parameters/rate_control" 2>/dev/null)
    echo "rate_control=${_wrc:-unknown}"
}

# Why wonder_probe registered no wiphy, from the kernel's lines after stamp $1. Sets
# WONDER_PROBE_WHY (a phrase, or empty when the log names nothing) and WONDER_PROBE_FATAL (1
# when no retry can fix it). The lines are wonder's own (`[wonder][mac80211] ... Ret: <n>`)
# and mac80211's about the wonder wiphy (`ieee80211 wonder: ...`).
wonder_probe_reason() {
    WONDER_PROBE_WHY=
    WONDER_PROBE_FATAL=0
    _wp_l=$(kernel_lines_since "${1:-}" 'wonder' 40)
    _wp_ret=$(printf '%s\n' "$_wp_l" | sed -n 's/.*register mac80211 hardware\. Ret: \(-*[0-9][0-9]*\).*/\1/p' | tail -n 1)
    case "$_wp_l" in
        *'Failed to select rate control algorithm'*|*'Failed to initialize rate control algorithm'*)
            WONDER_PROBE_WHY="wonder_probe: mac80211 has no rate control algorithm for it (Failed to select rate control algorithm${_wp_ret:+, Ret: $_wp_ret})"
            WONDER_PROBE_FATAL=1
            return 0 ;;
    esac
    case "$_wp_ret" in
        -12) WONDER_PROBE_WHY='wonder_probe: out of memory (Ret: -12)' ;;
        -16) WONDER_PROBE_WHY='wonder_probe: device busy (Ret: -16)' ;;
        '') ;;
        *) WONDER_PROBE_WHY="wonder_probe: mac80211 registration failed (Ret: $_wp_ret)" ;;
    esac
    return 0
}

# The receipt's detail for a failed driver swap at rc $1: the kernel's refusal of one of our
# modules (module_refusal after stamp $2), or a wonder_probe cause no retry can fix, as
# `; kernel: <phrase>` -- the app reads that as "this system cannot take this driver" and the
# crash report groups by it -- else a probe cause that may pass, as `; <phrase>`.
swap_failure_detail() {
    _sf_why=$(module_refusal "${2:-}")
    _sf_probe=
    if [ -z "$_sf_why" ] && [ "$1" = 16 ] && [ -n "${WONDER_PROBE_WHY:-}" ]; then
        if [ "${WONDER_PROBE_FATAL:-0}" = 1 ]; then
            _sf_why=$WONDER_PROBE_WHY
        else
            _sf_probe="; $WONDER_PROBE_WHY"
        fi
    fi
    printf 'the driver swap failed at rc=%s%s%s' "$1" "$_sf_probe" "${_sf_why:+; kernel: $_sf_why}"
}

find_wonder_phy() {
    # canoe: the factory wonder also registers a wiphy named `wonder`; that one
    # is not ours to drive.
    stock_wonder_loaded && return 1
    # Ours names its wiphy `wonder`. Never wondertap0's phy80211: wondertap0 is the qca
    # driver's netdev, so that link leads to the qca wiphy, and `interface add` there would
    # build wonder0 on the wrong radio (upstream b288125). It was reached whenever wonder0
    # was gone and wondertap0 was not, e.g. a tap the driver kept after a failed stop.
    [ -e "$SYS_IEEE80211/wonder" ] && { echo wonder; return 0; }
    link="$PCI/$AWDL_IF/phy80211"
    [ -e "$link" ] && { basename "$(readlink -f "$link")"; return 0; }
    for phy in "$SYS_IEEE80211"/*; do
        [ -e "$phy" ] || continue
        [ "$(cat "$phy/name" 2>/dev/null)" = wonder ] && { basename "$phy"; return 0; }
    done
    return 1
}

link_local_for() {
    mac=$(cat "$PCI/$1/address" 2>/dev/null) || return 1
    [ -n "$mac" ] || return 1
    set -- $(echo "$mac" | tr ':' ' ')
    first=$(printf '%02x' $((0x$1 ^ 2)))
    printf 'fe80::%s%s:%sff:fe%s:%s%s\n' "$first" "$2" "$3" "$4" "$5" "$6"
}

# wonder0 and the driver's tap both carrying, and its monitor interface there (unless the
# aux monitor is off): a link worth keeping. See link_up.
link_whole() {
    grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null || return 1
    grep -q '^1$' "$PCI/wondertap0/carrier" 2>/dev/null || return 1
    [ "${AUX_MON:-1}" = 0 ] || [ -e "$PCI/opairsharerx0" ]
}

wait_carrier() {
    n=0
    while [ "$n" -lt 100 ]; do
        grep -q '^1$' "$PCI/$1/carrier" 2>/dev/null && return 0
        sleep 0.1
        n=$((n + 1))
    done
    return 1
}

# Where the STA is, in MHz, or nothing when it is not associated.
#
# `iw dev wlan0 info` prints `channel 44 (5220 MHz), width: 20 MHz, ...`; only
# the parenthesised number is stable across iw versions, so that is what is
# matched.
# The frequency an interface is sitting on, in MHz. Echoes nothing and returns
# non-zero when the interface has no channel, so callers can tell "no answer"
# from "the answer is empty".
iface_freq() {
    mhz=$(iw dev "$1" info 2>/dev/null \
        | sed -n 's/.*channel [0-9][0-9]* (\([0-9][0-9]*\) MHz).*/\1/p' \
        | head -1)
    [ -n "$mhz" ] || return 1
    echo "$mhz"
}

sta_freq() {
    # Wi-Fi 7 MLO (OnePlus 15T, 2026-12-14): `iw dev wlan0 info` carries no
    # `channel` line while associated; `iw dev wlan0 link` still prints `freq:`.
    # Other builds print one `channel` line per link (report B: 2462 and 5220). The link
    # that counts is pick_sta_link's, not the first one printed.
    mhz=$(iw dev wlan0 info 2>/dev/null | sta_links_of_info | pick_sta_link)
    [ -n "$mhz" ] || mhz=$(iw dev wlan0 link 2>/dev/null | awk '/freq:/ {print int($2)}' | pick_sta_link)
    [ -n "$mhz" ] && [ "$mhz" != 0 ] || return 1
    echo "$mhz"
}

# ---------------------------------------------------------------------------
# The country the tap carries
#
# wlan_hdd_wondertap_init sets the whole driver's country to the one wonder hands it
# (hdd_reg_set_country, at the tap's start and again at its stop), and wonder's is what
# `wonder-ven feed` cached -- which, without a country argument, is wonder-ven's built-in CN.
# Every report shows it: `Country: CN`, `set regulatory cc:CN curr_cc:CN` at every tap init.
# So each AirDrop start and stop put a phone abroad on China's rules: no 6 GHz channel at all,
# 5 GHz as China has it, until the framework set its own country again.
#
# The tap now gets the country the driver already has (tap_country), so a start or a stop
# changes nothing. Two exceptions keep the old behaviour (no country; wonder-ven's CN), each
# said in the log: the driver names no country, or 5745 MHz is not fully usable under its
# country (disabled, no-IR, or not listed) -- the tap only starts on 5745, and a link that
# worked under the forced CN is not taken away here (Japan has no channel 149).

# The qca wiphy as `phy#<index>` (iw takes that form), from wlan0; nothing without wlan0.
sta_phy() {
    _sp=$(iw dev wlan0 info 2>/dev/null | sed -n 's/^[[:space:]]*wiphy \([0-9][0-9]*\)[[:space:]]*$/\1/p' | head -n 1)
    [ -n "$_sp" ] || return 1
    echo "phy#$_sp"
}

# The country the driver has now: its wiphy's block in `iw reg get`, else the global one;
# nothing when neither names a country (`00` is the world domain, not a country).
driver_country() {
    _dc=$(sta_phy); _dc=${_dc#phy#}
    reg_country "$_dc"
}

# The same from `iw reg get` alone, for a wiphy index already known ($1; empty: global only).
reg_country() {
    iw reg get 2>/dev/null | awk -v phy="${1:-none}" '
        /^global/ { blk = "global"; next }
        /^phy#/ { p = $1; sub(/^phy#/, "", p); blk = (p == phy) ? "ours" : "other"; next }
        /^country [A-Z0-9][A-Z0-9]:/ {
            cc = substr($2, 1, 2)
            if (blk == "ours") ours = cc; else if (blk == "global") glob = cc
        }
        END { c = ours; if (c == "") c = glob; if (c ~ /^[A-Z][A-Z]$/) print c }'
}

# Every channel of the qca wiphy as `<MHz> ok|noir|disabled`, from `iw phy#N info` ($1, the
# `phy#N` when already known).
phy_channels() {
    _pc=${1:-}
    [ -n "$_pc" ] || _pc=$(sta_phy) || return 1
    iw "$_pc" info 2>/dev/null | awk '
        /^[[:space:]]*\* [0-9.]+ MHz \[[0-9]+\]/ {
            f = $2 + 0; s = "ok"
            if ($0 ~ /disabled/) s = "disabled"
            else if ($0 ~ /no IR|no-IR|passive scan/) s = "noir"
            print f, s
        }'
}

# Sets TAP_CC (the country for `wonder-ven feed`, or empty), TAP_CC_WHY (why empty) and
# TAP_PHY_IDX (the qca wiphy's index, for the stop's cheap re-read). Only the driver's own
# current country: a code the framework has not pushed to the driver yet (Wi-Fi off when it
# was set) was never checked against 5745, and the tap must not be the one to push it.
tap_country() {
    TAP_CC=
    TAP_CC_WHY=
    _tp=$(sta_phy) || _tp=
    TAP_PHY_IDX=${_tp#phy#}
    _tc=$(reg_country "$TAP_PHY_IDX")
    if [ -z "$_tc" ]; then
        TAP_CC_WHY="the driver names no country"
        return 1
    fi
    # Only a fully usable 5745 (`ok`): disabled, no-IR / passive, or not listed keeps the old
    # feed -- as the fixed driver does, which keeps the current country only when the channel's
    # state is ENABLE and applies the fed one otherwise.
    _t5745=$(phy_channels "$_tp" | awk '$1 == 5745 { print $2; exit }')
    if [ "$_t5745" != ok ]; then
        TAP_CC_WHY="5745 MHz, the only channel the tap starts on, is ${_t5745:-not listed} under $_tc"
        return 1
    fi
    TAP_CC=$_tc
    return 0
}

# What the tap was fed at its start, for its stop: `<boot> <CC|default> <wiphy index>`.
TAP_CC_FILE=tap-country
note_tap_country() {
    printf '%s %s %s\n' "$(boot_short)" "${TAP_CC:-default}" "${TAP_PHY_IDX:-}" > "$STATE/$TAP_CC_FILE" 2>/dev/null || true
}

# Before the tap stops: its stop sets the driver to the country it cached at its start, which
# may no longer be the driver's (a country the framework pushed since -- after a cold start,
# or a `country set`). `wonder-ven reg` only updates that cache. Every sleep stops the tap, so
# the usual case costs one `iw reg get`: the driver's country is still what the tap was fed,
# and nothing else runs. Its time is part of the stop's pre_ms. Nothing without wonder-ven or
# wonder0, or when the driver names no country.
tap_country_refresh() {
    [ -x "$BASE/wonder-ven" ] && [ -e "$PCI/$AWDL_IF" ] || return 0
    _tr_boot= _tr_fed= _tr_phy=
    [ -r "$STATE/$TAP_CC_FILE" ] && read -r _tr_boot _tr_fed _tr_phy < "$STATE/$TAP_CC_FILE" 2>/dev/null
    [ "$_tr_boot" = "$(boot_short)" ] || { _tr_fed=; _tr_phy=; }
    if [ -n "$_tr_phy" ]; then _tr_now=$(reg_country "$_tr_phy"); else _tr_now=$(driver_country); fi
    [ -n "$_tr_now" ] || return 0
    [ "$_tr_now" = "$_tr_fed" ] && return 0
    "$BASE/wonder-ven" "$AWDL_IF" reg "$_tr_now" >/dev/null 2>&1 || return 0
    TAP_CC=$_tr_now TAP_PHY_IDX=$_tr_phy
    note_tap_country
    say "tap_country=$_tr_now kept for the stop (fed ${_tr_fed:-?} at the start)"
}

# ---------------------------------------------------------------------------
# `country set <CC>` / `country clear` / `country status`: the phone's Wi-Fi country code
#
# For the app's opt-in setting (WifiCountry.java): a China model has CN, under which no 6 GHz
# channel exists, and a person abroad may choose another code. Only the framework's own way is
# used: `cmd wifi force-country-code enabled <CC>` (`disabled` to clear), the same override
# the framework's shell offers; it lasts until the framework restarts (a reboot), so the app
# applies it again after each boot. No driver-private command is sent. What happened is read
# back -- the framework (`cmd wifi get-country-code`), the driver (`iw reg get`), and the
# 6 GHz channels the driver enables (`iw phy`, 5935-7115 MHz, not disabled) -- and published
# to the app as `files/country-state`, one line.
#
# A code under which AirDrop's channel (5745 MHz) is disabled is undone at once and refused
# (rc 31). The framework refusing is rc 30, with its words. Never while a stack start, stop,
# sleep or wake runs (the stack lock); the app does not ask during a transfer.
COUNTRY_FILE=country-forced
COUNTRY_SETTLE_TRIES=${COUNTRY_SETTLE_TRIES:-10}

country_valid() {
    case "$1" in
        [A-Z][A-Z]) return 0 ;;
        *) return 1 ;;
    esac
}

# The code this boot's `country set` asked for, from any of our state directories.
our_country() {
    for _ocd in $(stop_marker_dirs); do
        [ -r "$_ocd/$COUNTRY_FILE" ] || continue
        read -r _ocb _occ < "$_ocd/$COUNTRY_FILE" 2>/dev/null || continue
        if [ "$_ocb" = "$(boot_id)" ] && country_valid "$_occ"; then
            echo "$_occ"
            return 0
        fi
    done
    return 1
}

framework_country() {
    cmd wifi get-country-code 2>/dev/null \
        | sed -n 's/.*=[[:space:]]*\([A-Za-z0-9][A-Za-z0-9]\)[[:space:]]*$/\1/p' | head -n 1 | tr 'a-z' 'A-Z'
}

# The framework's answer to force-country-code is a refusal when it says so in words.
country_refused() {
    case "$1" in
        *Invalid*|*invalid*|*Unknown*|*unknown*|*Exception*|*rror*|*denied*|*not\ allowed*|*permission*) return 0 ;;
    esac
    return 1
}

# The station's link set, from one `iw dev wlan0 link`: `sta_links=<n> active=<MHz,...>
# inactive=<MHz,...>` (`-` for none). Inactive is associated but kept disabled by the driver -- a
# multi-link partner while AirDrop's link is up -- which iw shows as signal -128 dBm or an unknown
# bitrate. A link starts at a `Connected to` line -- the 15T prints one such block per Wi-Fi 7 MLO
# link -- or at iw 6.x's `Link N` line under one; `Not connected.` is 0. The shapes are
# tools/testdata/iw-link/, read by this file's tests and the app's and awdld's.
sta_link_words() {
    iw dev wlan0 link 2>/dev/null | awk '
        function flush_link() {
            if (f > 0) {
                n++
                if (sig == "-128" || br ~ /unknown/) idle = idle (idle == "" ? "" : ",") f
                else act = act (act == "" ? "" : ",") f
            }
            f = 0; sig = ""; br = ""
        }
        /^Connected to/ { flush_link(); next }
        /^[[:space:]]*Link [0-9]/ { flush_link(); next }
        /freq:/ { f = int($2) }
        /signal:/ { sig = $2 }
        /tx bitrate:/ { br = $0 }
        END {
            flush_link()
            printf "sta_links=%d active=%s inactive=%s", n, (act == "" ? "-" : act), (idle == "" ? "-" : idle)
        }'
}

# At a wake: the link set in the wake's own line, and `files/sta-links` for the app's snapshot.
# Read once the link is up (or the wake has failed): never before the hot part of a wake. $1 = the
# words (sta_link_words).
note_sta_links() {
    # Unchanged since the last wake of this boot: the file says it already (and its time is the
    # first wake that saw it). Five forks fewer on most wakes.
    _nsl=
    read -r _nsl < "$(app_dir)/sta-links" 2>/dev/null
    _nsl_b=$(boot_short)
    case "$_nsl" in
        "$1 at="*" boot=$_nsl_b") return 0 ;;
    esac
    publish_app_file sta-links "$1 at=$(date +%s) boot=$_nsl_b"
}

# The highest frequency of the station's links in `iw dev wlan0 link` on stdin, 0 for none: heal-5g
# asks whether the station is on 5 or 6 GHz at all, whichever of its links iw prints first.
sta_highest_freq() {
    awk '/freq:/ { f = int($2); if (f > m) m = f } END { print m + 0 }'
}

# The station's 6 GHz link, from one `iw dev wlan0 link`: `active`; `inactive` -- associated, but
# the driver keeps it disabled (a multi-link partner while AirDrop's link is up), which iw shows as
# signal -128 dBm or an unknown bitrate; or `none`. As of the moment it is read.
sta_six_ghz_link() {
    iw dev wlan0 link 2>/dev/null | awk '
        function flush_link() {
            if (f >= 5935 && f <= 7115) {
                if (sig == "-128" || br ~ /unknown/) idle = 1; else act = 1
            }
            f = 0; sig = ""; br = ""
        }
        /^Connected to/ { flush_link(); next }
        /^[[:space:]]*Link [0-9]/ { flush_link(); next }
        /freq:/ { f = $2 + 0 }
        /signal:/ { sig = $2 }
        /tx bitrate:/ { br = $0 }
        END { flush_link(); if (act) print "active"; else if (idle) print "inactive"; else print "none" }'
}

# Prints and publishes the `country ...` line. COUNTRY_STEP says what was just done.
country_status() {
    _cs_fw=$(framework_country)
    _cs_drv=$(driver_country)
    _cs_ours=$(our_country) || _cs_ours=
    _cs_ch=$(phy_channels)
    # listed, usable (not disabled), of those no-IR (a client may join, not start)
    _cs_6=$(printf '%s\n' "$_cs_ch" | awk '$1 >= 5935 && $1 <= 7115 { n++; if ($2 != "disabled") u++; if ($2 == "noir") r++ }
        END { printf "%d %d %d", n, u, r }')
    _cs_5745=$(printf '%s\n' "$_cs_ch" | awk '$1 == 5745 { print $2; exit }')
    _cs_src=system
    [ -n "$_cs_ours" ] && _cs_src=ours
    # shellcheck disable=SC2086  # three numbers
    set -- $_cs_6
    COUNTRY_LINE="country effective=${_cs_drv:-${_cs_fw:-?}} framework=${_cs_fw:-?} driver=${_cs_drv:-?} source=$_cs_src ours=${_cs_ours:--} six_ghz=${2:-0} six_ghz_noir=${3:-0} six_ghz_listed=${1:-0} awdl_5745=${_cs_5745:-?} step=${COUNTRY_STEP:-status} boot=$(boot_short) at=$(date +%s) sta6=$(sta_six_ghz_link)"
    say "COUNTRY $COUNTRY_LINE"
    publish_app_file country-state "$COUNTRY_LINE"
}

# Waits (half seconds) for the driver to report $1; 0 when it does.
country_settle() {
    _cst=0
    while [ "$_cst" -lt "$COUNTRY_SETTLE_TRIES" ]; do
        [ "$(driver_country)" = "$1" ] && return 0
        sleep 0.5
        _cst=$((_cst + 1))
    done
    return 1
}

# The stack lock for one change of the country (the framework command, an undo): never held
# through a wait, so a wake or a sleep (3 s for the lock) is not refused because of us.
country_lock() {
    if stack_lock "${1:-3}" country; then
        trap 'stack_unlock' EXIT
        return 0
    fi
    say "STACK_BUSY country refused after ${1:-3}s: another stack operation is running (holder=${STACK_LOCK_BUSY:-unknown})"
    return 23
}

# The tap's cache follows the driver's country now, if the stack is free this moment; a wake
# or a sleep holding it reads the driver's country itself.
country_tap_refresh() {
    stack_lock 0 country || return 0
    tap_country_refresh
    stack_unlock
}

cmd_country() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    # Every answer below is the script's, not root's refusal: the app tells the two apart by
    # this line (DriverSetup.detectRootFailure), so a busy lock (23), the framework's no (30)
    # and an undone code (31) reach WifiCountry as what they are.
    say 'STACK_SCRIPT_BEGIN'
    mkdir -p "$STATE"
    case "${2:-status}" in
        status)
            COUNTRY_STEP=status
            country_status
            return 0
            ;;
        set)
            _cc_want=$(printf '%s' "${3:-}" | tr 'a-z' 'A-Z')
            if ! country_valid "$_cc_want"; then
                say "COUNTRY_REFUSED '${3:-}' is not a country code (two letters, A-Z)"
                return 2
            fi
            country_lock || return 23
            _cc_out=$(cmd wifi force-country-code enabled "$_cc_want" 2>&1)
            _cc_rc=$?
            if [ "$_cc_rc" != 0 ] || country_refused "$_cc_out"; then
                stack_unlock
                COUNTRY_STEP=framework-refused
                say "COUNTRY_SET_FAILED step=framework rc=$_cc_rc: $(printf '%s' "${_cc_out:-no output}" | head -n 1 | cut -c1-200)"
                country_status
                return 30
            fi
            printf '%s %s\n' "$(boot_id)" "$_cc_want" > "$STATE/$COUNTRY_FILE" 2>/dev/null
            stack_unlock
            say "COUNTRY_SET step=framework cmd wifi force-country-code enabled $_cc_want: ok"
            # The wait for the driver, outside the lock.
            if country_settle "$_cc_want"; then
                if [ "$(phy_channels | awk '$1 == 5745 { print $2; exit }')" = disabled ]; then
                    if ! country_lock; then
                        # Not undone now: the app's next apply finds it again (its status
                        # does not hold) and undoes it then.
                        COUNTRY_STEP=undo-pending
                        country_status
                        return 23
                    fi
                    cmd wifi force-country-code disabled >/dev/null 2>&1
                    for _ccd in $(stop_marker_dirs); do rm -f "$_ccd/$COUNTRY_FILE"; done
                    stack_unlock
                    COUNTRY_STEP=refused-awdl-channel
                    say "COUNTRY_REFUSED $_cc_want disables 5745 MHz (channel 149), the only channel AirDrop runs on; undone"
                    country_status
                    return 31
                fi
                COUNTRY_STEP=applied
            else
                # The framework took it; the driver follows when Wi-Fi is on (or the
                # framework is not pushing it at all -- the status line says which).
                COUNTRY_STEP=framework-only
                say "COUNTRY_PENDING the framework has $_cc_want; the driver still says $(driver_country || true)"
            fi
            country_tap_refresh
            country_status
            return 0
            ;;
        clear)
            # Only a code this app set in this boot is cleared: the framework's override may be
            # someone else's, and after a reboot ours is gone anyway.
            if ! our_country >/dev/null; then
                COUNTRY_STEP=clear-not-ours
                say 'COUNTRY_CLEAR_SKIPPED no code of ours in this boot; nothing cleared'
                country_status
                return 0
            fi
            country_lock || return 23
            _cc_out=$(cmd wifi force-country-code disabled 2>&1)
            _cc_rc=$?
            if [ "$_cc_rc" != 0 ] || country_refused "$_cc_out"; then
                # Still ours: the record stays, so the status says so.
                stack_unlock
                COUNTRY_STEP=clear-refused
                say "COUNTRY_CLEAR_FAILED step=framework rc=$_cc_rc: $(printf '%s' "${_cc_out:-no output}" | head -n 1 | cut -c1-200)"
                country_status
                return 30
            fi
            for _ccd in $(stop_marker_dirs); do rm -f "$_ccd/$COUNTRY_FILE"; done
            stack_unlock
            say 'COUNTRY_CLEARED step=framework cmd wifi force-country-code disabled: ok'
            # Give the framework a moment to push the system's own code (outside the lock), then
            # make the tap's stop restore that one rather than ours.
            _fw_now=$(framework_country)
            [ -n "$_fw_now" ] && country_settle "$_fw_now" || true
            country_tap_refresh
            COUNTRY_STEP=cleared
            country_status
            return 0
            ;;
        *)
            say 'usage: awdl-stack.sh country set <CC>|clear|status'
            return 2
            ;;
    esac
}

# ---------------------------------------------------------------------------
# The 6 GHz band: the app's opt-in setting (SixGhz.java)
#
# OPLUS's Wi-Fi ini says `BandCapability=3` (2.4 + 5 GHz, "disable WIFI 6G capability"), so no
# driver registers the 6 GHz band and no country code can bring it up. Our qca can be told
# otherwise when it loads: `passthru_band_capability=<bitmap>` (1 = 2.4, 2 = 5, 4 = 6 GHz; 0 =
# follow the ini; read-only after load). Measured on the 15T with 7: `iw phy` listed Band 4 with
# 58 usable channels under US, the framework joined its network as MLO 5180 + 6455, and AirDrop on
# 5745 kept working through sleep and wake with both links up.
#
# The choice is the person's and off by default -- nothing is passed then, and the ini decides
# exactly as before. The app writes it as `files/wifi-band-6ghz` (`on` / `off`). A run that can
# read the app's files takes it from there and mirrors it into its own state and the boot module's
# (BOOT_MODULE_PAYLOAD/state), which is where the boot autoload, before the first unlock, finds it;
# the module's deploy copies it there too (BootModuleManager.moduleSyncScript). It is passed only
# to a qca that has the parameter, which is read from the file itself (its .modinfo names
# `parmtype=passthru_band_capability:uint`; any type is taken) and remembered per file hash -- not
# from insmod's answer, since a module logs an unknown parameter and ignores it, and an older one
# must not be handed one at all. A bitmap without the 5 GHz bit is ignored by the driver; 7 has it. What the loaded driver then took is read back (the parameter, and its
# `OPAIRSHAREBAND: ... final band_capability=N (6 GHz on|off)` line) into the driver diagnostics
# and `files/band-state`, next to the country status that counts the usable 6 GHz channels.
BAND_FILE=wifi-band-6ghz
BAND_PARAM=passthru_band_capability
BAND_ALL=7
BAND_STATE_FILE=band-state
BAND_CACHE=qca-band-param

# `on` or `off`. The app's file when the app's files can be read (no file: off), mirrored into this
# run's state and the boot module's; else (before the first unlock) the last mirrored copy here.
band_choice() {
    if [ -d "$(app_dir)" ]; then
        _bc=$(head -n 1 "$(app_dir)/$BAND_FILE" 2>/dev/null | tr -d ' \t\r')
        [ "$_bc" = on ] || _bc=off
        for _bm in "$STATE" "$BOOT_MODULE_PAYLOAD/state"; do
            # Only a payload that exists: the module is not created here.
            [ -d "${_bm%/state}" ] || continue
            [ "$(cat "$_bm/$BAND_FILE" 2>/dev/null)" = "$_bc" ] && continue
            mkdir -p "$_bm" 2>/dev/null && printf '%s\n' "$_bc" > "$_bm/$BAND_FILE" 2>/dev/null
        done
    else
        _bc=$(head -n 1 "$STATE/$BAND_FILE" 2>/dev/null | tr -d ' \t\r')
        [ "$_bc" = on ] || _bc=off
    fi
    echo "$_bc"
}

# 0 when this pack's qca ($1, default KO_QCA) has the parameter, read without loading it.
qca_has_band_param() {
    _qb_ko=$BASE/${1:-$KO_QCA}
    [ -f "$_qb_ko" ] || return 1
    _qb_sha=$(sha256sum "$_qb_ko" 2>/dev/null | awk '{print $1}')
    _qb_hit=
    [ -n "$_qb_sha" ] && _qb_hit=$(awk -v h="$_qb_sha" '$1 == h { print $2; exit }' "$STATE/$BAND_CACHE" 2>/dev/null)
    if [ -z "$_qb_hit" ]; then
        _qb_n=$(grep -ac "parmtype=$BAND_PARAM:" "$_qb_ko" 2>/dev/null)
        case "$_qb_n" in ''|0|*[!0-9]*) _qb_hit=no ;; *) _qb_hit=yes ;; esac
        [ -n "$_qb_sha" ] && printf '%s %s\n' "$_qb_sha" "$_qb_hit" >> "$STATE/$BAND_CACHE" 2>/dev/null
    fi
    [ "$_qb_hit" = yes ]
}

# Decides what the qca's insmod gets (BAND_INSMOD: the argument, or nothing) and says it in one
# line. BAND_CHOICE, BAND_PASSED (the bitmap or `none`) and BAND_WHY (off | no-param | on) stay
# for the line after the load; BAND_T0 is the kernel log's stamp before it.
band_insmod_args() {
    BAND_INSMOD=
    BAND_PASSED=none
    BAND_T0=$(dmesg_now)
    BAND_CHOICE=$(band_choice)
    # Asked whatever the choice (cached per file hash): the app offers the setting only for a pack
    # whose qca has the option (band-state's option=).
    if qca_has_band_param; then BAND_OPTION=yes; else BAND_OPTION=no; fi
    if [ "$BAND_CHOICE" != on ]; then
        BAND_WHY=off
        _ba_words='the 6 GHz band is off: nothing passed, the Wi-Fi ini decides'
    elif [ "$BAND_OPTION" != yes ]; then
        BAND_WHY=no-param
        _ba_words="the 6 GHz band is on, but this pack's qca ($KO_QCA) has no $BAND_PARAM; nothing passed"
    else
        BAND_WHY=on
        BAND_PASSED=$BAND_ALL
        BAND_INSMOD="$BAND_PARAM=$BAND_ALL"
        _ba_words='the 6 GHz band is on: 2.4 + 5 + 6 GHz'
    fi
    say "BAND_CAPABILITY passed=$BAND_PASSED why=$BAND_WHY ($_ba_words)"
}

# What the loaded qca says it took: its parameter (absent on an older module) and the driver's own
# line of this load. One word list, for the driver diagnostics and band-state.
band_loaded_words() {
    _bl_p=$(qca_param "$BAND_PARAM")
    _bl_l=$(kernel_lines_since "${BAND_T0:-0}" 'OPAIRSHAREBAND:.*final' 50 | tail -n 1)
    [ -n "${BAND_T0:-}" ] || _bl_l=$(dmesg 2>/dev/null | grep 'OPAIRSHAREBAND:.*final' | tail -n 1)
    _bl_f=$(printf '%s\n' "$_bl_l" | sed -n 's/.*final band_capability=\([^ ]*\).*/\1/p')
    case "$_bl_l" in
        *'(6 GHz on)'*) _bl_6=on ;;
        *'(6 GHz off)'*) _bl_6=off ;;
        *) _bl_6='?' ;;
    esac
    printf 'param=%s final=%s six_ghz=%s' "${_bl_p:-absent}" "${_bl_f:-?}" "$_bl_6"
}

# The driver diagnostics' band lines: the choice and what the driver took, then its own
# OPAIRSHAREBAND lines of this boot (the ini's value and the override, an ignored bitmap, the
# mlme/reg/dot11mode targets, the final word), the last few.
band_diag() {
    say "DIAG_BAND choice=$(band_choice) $(band_loaded_words)"
    dmesg 2>/dev/null | grep 'OPAIRSHAREBAND:' | tail -n 6 | while IFS= read -r _bd_l; do
        say "DIAG_BAND_LOG $_bd_l"
    done
}

# After the qca's insmod: the line, and `files/band-state` for the app's 6 GHz status.
band_after_load() {
    _bal=$(band_loaded_words)
    say "BAND_CAPABILITY_LOADED $_bal"
    publish_app_file "$BAND_STATE_FILE" "band choice=${BAND_CHOICE:-off} passed=${BAND_PASSED:-none} why=${BAND_WHY:-off} option=${BAND_OPTION:-no} $_bal boot=$(boot_short)"
}

# `iw dev <if> info` in, one `<MHz> <width MHz>` line per link out (no width: just the MHz).
sta_links_of_info() {
    sed -n -e 's/.*channel [0-9][0-9]* (\([0-9][0-9]*\) MHz), width: \([0-9][0-9]*\) MHz.*/\1 \2/p' -e t \
        -e 's/.*channel [0-9][0-9]* (\([0-9][0-9]*\) MHz).*/\1/p'
}

# `<MHz> [<width MHz>]` per line in, the link that matters out. One rule, the same as the app's
# StaBand.pickLink and the daemon's stainfo::pick (all three tests read tools/testdata/sta-link-pick.txt): a
# link that time-shares with AWDL on 5745 -- 5 GHz, 5000-5924 MHz, not 5745 -- first; then a
# 5745 link narrower than 80 MHz (80 or wider, or no width given, is no conflict); else the
# first. 6 GHz starts at 5935 MHz (channel 2).
pick_sta_link() {
    awk '{ f[NR] = $1 + 0; w[NR] = $2 + 0 }
        END {
            for (i = 1; i <= NR; i++) if (f[i] >= 5000 && f[i] < 5925 && f[i] != 5745) { print f[i]; exit }
            for (i = 1; i <= NR; i++) if (f[i] == 5745 && w[i] > 0 && w[i] < 80) { print f[i]; exit }
            if (NR > 0) print f[1]
        }'
}

# Echo `<freq> <source>` for the link to use. The frequency is always the social
# channel; `<source>` says what the STA was doing, because that is the only part
# that varies and it is what decides whether the link can hear the peer at all.
#
# This used to follow the STA, on the theory that tap and STA had to share a
# channel and the tap could be retuned onto it. The second half is false on this
# driver: `opairshare_pas_rx_fixed_channel()` in wma_opairshare_pas_mgmt.h refuses
# every frequency but 5745 with -EOPNOTSUPP -- its own comment calls it the
# "Fixed149 profile: this does not establish general hopping support" -- and it
# refuses at `wonder_start`, after `wonder-ven feed` has already answered ok.
# Measured on this phone 2026-11-14: retuning a live link to 5220 failed at
# `ip link set wonder0 up`, took `wondertap0` and `awdld` with it, and came back
# with a new MAC; deleting and re-adding the vif failed the same way, and so did
# reloading wonder.ko. So the earlier 72% figure was never "followed but lossy" --
# the tap sat on 149 while the STA roamed, and there was no code path that could
# have moved it. What is left for this function is to say which world the STA is
# in, so `status` and the daemon's `phy=` line can be read against each other.
pick_freq() {
    if [ -n "$AWDL_FREQ" ] && [ "$AWDL_FREQ" != "$SOCIAL_FREQ" ]; then
        # Left as a one-line escape hatch for a driver that does support hopping,
        # but on today's driver obeying it can only produce a link that will not
        # come up, so it is reported and then ignored.
        say "AWDL_FREQ=$AWDL_FREQ ignored: fixed149 profile refuses any other frequency"
    fi
    mhz=$(sta_freq)
    if [ -z "$mhz" ]; then echo "$SOCIAL_FREQ no-sta"; return 0; fi
    if [ "$mhz" = "$SOCIAL_FREQ" ]; then echo "$SOCIAL_FREQ sta"; return 0; fi
    echo "$SOCIAL_FREQ sta-on-$mhz"
}

# Wait for the STA to have a channel, up to `n` seconds.
#
# A fresh association takes seconds: the HAL has just restarted, so the supplicant
# has to scan and authenticate, and `iw` reports no channel at all until it is done.
# Resolving before that reads "no STA" and pins the link to the social channel —
# which is the behaviour this replacement exists to stop having, arrived at by
# accident instead of by a constant.
wait_sta() {
    n=0
    while [ "$n" -lt "$1" ]; do
        [ -n "$(sta_freq)" ] && return 0
        sleep 1
        n=$((n + 1))
    done
    return 1
}

# The tuning set, re-asserted at runtime.
#
# `load_stack` passes every one of these to insmod, and on a cold boot that is the
# only place they need to exist -- the values are right before the first frame is
# built. This exists for the paths that do not reload: `start`/`boot` when the
# stack is already swapped for this boot id, a bare `link`, and the case where an
# older build's script left a module loaded with the previous numbers. A stale
# `capacity` is not cosmetic -- 32 instead of 256 is 2.25 vs 2.59 MB/s -- so
# "already loaded" is worth one read-back rather than an assumption.
#
# A refused write is reported, not retried: `backpressure` is compiled in (0444)
# and everything else is writable. A value that reads back different from what was
# written means the driver clamped it, which is the one thing worth knowing.
TUNE_RUNTIME="amsdu=2 amsdu_max=$AMSDU_MAX amsdu_bytes=$AMSDU_BYTES collect_us=${AWDL_COLLECT_US:-0} phy=$AWDL_PHY mcs=$AWDL_MCS
    rate_mbps=54 nss=2 capacity=2048 lowmark=1024 attempts=3 retry=0 retry_max=8
    retry_budget_ms=500 ba_window=256 ack_policy=0 ackfilter=1 tid=0 host_seq=1
    dp_tx=${AWDL_DP_TX:-2} target_assoc=1 ba_amsdu=$BA_AMSDU rx_order_ms=0"

passthru_dir() { echo /sys/module/qca_cld3_peach_v2/parameters; }

apply_tuning() {
    P=$(passthru_dir)
    [ -d "$P" ] || return 0
    bad=
    for kv in $TUNE_RUNTIME; do
        k=${kv%%=*}
        v=${kv#*=}
        f="$P/passthru_awdl_$k"
        [ -w "$f" ] || continue
        printf '%s' "$v" > "$f" 2>/dev/null || { bad="$bad $k=refused"; continue; }
        got=$(cat "$f" 2>/dev/null)
        # bools read back as Y/N, so accept either spelling of the same intent.
        case "$v" in
            1) { [ "$got" = 1 ] || [ "$got" = Y ]; } || bad="$bad $k=$got" ;;
            0) { [ "$got" = 0 ] || [ "$got" = N ]; } || bad="$bad $k=$got" ;;
            *) [ "$got" = "$v" ] || bad="$bad $k=$got" ;;
        esac
    done
    if [ -n "$bad" ]; then
        say "TUNING_MISMATCH${bad}"
    else
        say 'TUNING ok'
    fi

    # Backlog. A transfer stopped mid-flight leaves frames owned by the bridge
    # worker, and the next `send` queues behind them. `opairshare_bridge_pending`
    # is read-only (0444), so this cannot clear the count -- what it can do is
    # wait for the worker to drain it, which is what actually happens once the
    # flow is resumed, and say so when it does not. A number that stays put is
    # the difference between "slow first transfer" and "the link is wedged".
    first=$(cat "$P/opairshare_bridge_pending" 2>/dev/null)
    case "$first" in
        ''|0) ;;
        *)
            n=0
            while [ "$n" -lt 10 ]; do
                [ "$(cat "$P/opairshare_bridge_pending" 2>/dev/null)" = 0 ] && break
                sleep 0.3
                n=$((n + 1))
            done
            now=$(cat "$P/opairshare_bridge_pending" 2>/dev/null)
            if [ "$now" = 0 ]; then
                say "BRIDGE_BACKLOG drained ($first -> 0)"
            else
                say "BRIDGE_BACKLOG stuck=${now:-?} (was $first); a stopped flow is holding it"
            fi
            ;;
    esac
}

# ---------------------------------------------------------------------------
# TCP tuning: the congestion control, and the queue it paces from
#
# The driver set above decides how much air one frame gets. This decides how many
# frames TCP keeps in flight, and on this link that was the second half of the
# gap. Measured 2026-11-20, same phone, same receiver, 20 x 14 MiB of `/dev/urandom`
# (incompressible, so wire bytes and disk bytes are the same number), rate taken
# from the app's own per-decile progress lines:
#
#   2.75 MB/s   cubic + pfifo_fast   per-decile 2.75 2.81 2.83 2.86 2.76 2.54 ...
#   3.14 MB/s   bbr   + fq           per-decile 2.93 3.25 3.10 3.12 3.13 3.14 ...
#   2.97 MB/s   bbr   + fq  (rerun)
#
# The dip is the whole story. `ss -tin` read mid-transfer showed `retrans 0/1120`
# against 114244 segments out -- 0.98% -- and cubic halves its window on every
# one of those, then spends the next segments climbing back. That sawtooth is the
# 2.54 entry, and it is why the average sits 0.4 MB/s under where the curve
# otherwise runs. BBR does not look at loss, so the sawtooth is gone and the +11%
# with it. `fq` is not decoration: BBR paces, and fq is the clock it paces
# against. `pfifo_fast` has no pacing clock at all, so `cc=bbr` alone on this
# phone is half a change.
#
# Both runs land at 2.97-3.14, i.e. the change is real and small. The comment is
# here mainly to stop the ceiling being re-read into it: this does not raise the
# ceiling. Mid-transfer the same session sat at `cwnd 46-56` segments (~77 KB)
# against a peer that advertised `wscale:9` (32 MB), with `minrtt 3.413 ms` and a
# live `rtt 17.9 ms` -- ~45 KB, ~14 ms of queue sitting between `awdltun0` and
# the passthru bridge. That queue is the cap, at ~26 Mbps, and two parallel
# streams measured the same day did not add: 140 KB in flight between them, the
# same ~3.2 MB/s, and `rtt` pushed to 19-23 ms. What this buys is a constant
# factor on a link that was leaving 11% on the floor; what it cannot buy is the
# ~20% the queue itself is holding.
#
# Runtime rather than insmod parameters, because that is what these are: a sysctl
# and a qdisc. Neither survives a reboot, and the qdisc does not even survive a
# daemon restart (the tunnel is recreated), which is why this is re-asserted at
# every daemon start instead of written once.
# 2026-12-05: Switch default CC from bbr -> cubic (with hystart=0): on AWDL
# with hardware DP TX, min_rtt is ~2.2-2.5 ms while real transfer RTT is
# 15-45 ms across periodic channel-6 slots. BBR's 2*bw*min_rtt cwnd cap
# starved the pipe at 72-82 segments (~5 MB/s), whereas cubic + 1 MiB SO_SNDBUF
# opens cwnd to 350-430+ segments and sustains 7.1-8.45 MB/s TX (50+ MB/s RX).
TUNE_CC=cubic
TUNE_QDISC=fq
# Where tune_tcp and restore_cc write: the phone's own; a test points them at files of its own.
TCP_SYSCTL=${TCP_SYSCTL:-/proc/sys/net}
TCP_CUBIC_PARAMS=${TCP_CUBIC_PARAMS:-/sys/module/tcp_cubic/parameters}

# The tunnel belongs to `awdld`, so its name is not ours to assume. `awdltun0` is
# what this build creates; the glob covers a daemon that was handed another index
# after an earlier run left the first name taken by a dying process.
tun_dev() {
    for d in awdltun0 awdltun1; do
        [ -e "/sys/class/net/$d" ] && { echo "$d"; return 0; }
    done
    for p in /sys/class/net/awdltun*; do
        [ -e "$p" ] || continue          # an unmatched glob stays literal
        echo "${p##*/}"
        return 0
    done
    return 1
}

tune_tcp() {
    # The sysctl first and unconditionally: `boot` can be asked for the stack
    # while the daemon is still coming up, and the congestion control is worth
    # setting whether or not there is a tunnel to put it on yet.
    # Read with the shell's own `read`, written with its own printf: post-wake runs this before
    # awdld answers the app's wake, and every fork there is part of the wake.
    cc= avail=
    read -r cc < "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null
    read -r avail < "$TCP_SYSCTL/ipv4/tcp_available_congestion_control" 2>/dev/null
    case " $avail " in
        *" $TUNE_CC "*)
            if [ "$cc" != "$TUNE_CC" ]; then
                # The first value this boot saw, so `stop` can hand it back. Not
                # overwritten on a second `boot`: that would record `cubic` and
                # leave `stop` restoring what it just set.
                [ -e "$STATE/cc-before" ] || printf '%s\n' "$cc" > "$STATE/cc-before"
                printf '%s' "$TUNE_CC" > "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null
                read -r cc < "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null
            fi
            if [ "$cc" = cubic ]; then
                printf '0' > "$TCP_CUBIC_PARAMS/hystart" 2>/dev/null || true
                [ -e "$STATE/cubic-beta-before" ] || cat "$TCP_CUBIC_PARAMS/beta" > "$STATE/cubic-beta-before" 2>/dev/null || true
                # Soften multiplicative decrease from 0.70 (717) -> 0.85 (870) so an isolated
                # AWDL slot-boundary RF drop doesn't slash HE80 cwnd by 30%.
                printf '870' > "$TCP_CUBIC_PARAMS/beta" 2>/dev/null || true
                printf '0' > "$TCP_SYSCTL/ipv4/tcp_slow_start_after_idle" 2>/dev/null || true
                printf '1' > "$TCP_SYSCTL/ipv4/tcp_no_metrics_save" 2>/dev/null || true
                # AWDL is a 1-hop link-local tunnel (fixed MTU 1458). ColorOS 17 defaults
                # tcp_mtu_probing=1 + tcp_min_snd_mss=48, which mistakes brief RF/slot-8
                # RTOs for an ICMP blackhole and collapses MSS 1386 -> 689 -> 170 -> 48 B!
                printf '0' > "$TCP_SYSCTL/ipv4/tcp_mtu_probing" 2>/dev/null || true
                [ -e "$STATE/wmem-before" ] || cat "$TCP_SYSCTL/core/wmem_max" > "$STATE/wmem-before" 2>/dev/null || true
                [ -e "$STATE/tcp-wmem-before" ] || cat "$TCP_SYSCTL/ipv4/tcp_wmem" > "$STATE/tcp-wmem-before" 2>/dev/null || true
                printf '16777216' > "$TCP_SYSCTL/core/wmem_max" 2>/dev/null || true
                printf '524288 2097152 16777216' > "$TCP_SYSCTL/ipv4/tcp_wmem" 2>/dev/null || true
            fi
            ;;
        *)
            say "TCP_TUNING cc=$TUNE_CC unavailable (have:${avail:-none}), leaving $cc"
            ;;
    esac

    command -v tc >/dev/null 2>&1 || { say "TCP_TUNING cc=$cc qdisc=no-tc"; return 0; }
    dev=$(tun_dev) || { say "TCP_TUNING cc=$cc qdisc=no-tun"; return 0; }
    have=$(tc qdisc show dev "$dev" 2>/dev/null)
    have=${have%%
*}
    case "$have" in
        "qdisc $TUNE_QDISC "*) ;;
        *)
            # `replace`, not `add`: a tunnel that came back keeps nothing, and a
            # tunnel that never went away already has a root qdisc. Both are the
            # same command. Raise fq flow_limit from 100p -> 1000p so cubic's
            # 350-430+ segment cwnd is never dropped inside the TUN qdisc.
            # What it is after a replace that worked is known; no second `tc` to read it.
            if tc qdisc replace dev "$dev" root "$TUNE_QDISC" flow_limit 4000 2>/dev/null \
                || tc qdisc replace dev "$dev" root "$TUNE_QDISC" 2>/dev/null; then
                have="qdisc $TUNE_QDISC replaced"
            fi
            ;;
    esac
    _tq_len=
    read -r _tq_len < "/sys/class/net/$dev/tx_queue_len" 2>/dev/null
    [ "$_tq_len" = 2500 ] || ip link set dev "$dev" txqueuelen 2500 2>/dev/null || true
    # Offload softirq / TCP stack processing off CPU 0 (100% WLAN DP IRQ) onto CPUs 1-7 (including Prime cores 6-7).
    for rps_if in wondertap0 "$dev"; do
        for rps_f in /sys/class/net/"$rps_if"/queues/rx-*/rps_cpus; do
            [ -w "$rps_f" ] && printf 'fe' > "$rps_f" 2>/dev/null || true
        done
    done
    # Keep awdld off CPU 0 so it does not compete with WLAN DP IRQ / softirq. A daemon keeps its
    # affinity: post-wake names its caller (TUNE_DAEMON_PID, awdld itself) and the one already set
    # is not set again; anywhere else every awdld is.
    _ta=
    read -r _ta < "$STATE/affinity-pid" 2>/dev/null
    if [ -z "${TUNE_DAEMON_PID:-}" ] || [ "$_ta" != "$TUNE_DAEMON_PID" ]; then
        _ta=
        for dpid in $(pidof awdld 2>/dev/null); do
            taskset -p fe "$dpid" >/dev/null 2>&1 && _ta="${_ta:+$_ta }$dpid"
        done
        printf '%s\n' "$_ta" > "$STATE/affinity-pid" 2>/dev/null
    fi
    _tq=${have#qdisc }
    say "TCP_TUNING cc=$cc qdisc=${_tq%% *} dev=$dev rps=fe"
}

# Hand the congestion control back.
#
# `stop` means the phone goes back to the user, and this is a global sysctl: it
# was raised for a 17 ms AWDL link, and leaving a machine-wide knob changed for a
# link that no longer exists is the same mistake as leaving Wi-Fi off. The qdisc
# needs no equivalent -- it lives on the tunnel, and the tunnel goes with the
# daemon.
restore_cc() {
    if [ -e "$STATE/cubic-beta-before" ]; then
        beta_was=$(cat "$STATE/cubic-beta-before" 2>/dev/null)
        [ -n "$beta_was" ] && printf '%s' "$beta_was" > "$TCP_CUBIC_PARAMS/beta" 2>/dev/null || true
        rm -f "$STATE/cubic-beta-before"
    fi
    if [ -e "$STATE/wmem-before" ]; then
        wmem_was=$(cat "$STATE/wmem-before" 2>/dev/null)
        [ -n "$wmem_was" ] && printf '%s' "$wmem_was" > "$TCP_SYSCTL/core/wmem_max" 2>/dev/null || true
        rm -f "$STATE/wmem-before"
    fi
    if [ -e "$STATE/tcp-wmem-before" ]; then
        twmem_was=$(cat "$STATE/tcp-wmem-before" 2>/dev/null)
        [ -n "$twmem_was" ] && printf '%s' "$twmem_was" > "$TCP_SYSCTL/ipv4/tcp_wmem" 2>/dev/null || true
        rm -f "$STATE/tcp-wmem-before"
    fi
    was=$(cat "$STATE/cc-before" 2>/dev/null)
    [ -n "$was" ] || return 0
    cur=$(cat "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null)
    if [ "$cur" != "$was" ]; then
        printf '%s' "$was" > "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null
        cur=$(cat "$TCP_SYSCTL/ipv4/tcp_congestion_control" 2>/dev/null)
    fi
    say "TCP_RESTORED cc=$cur"
    rm -f "$STATE/cc-before"
}

link_up() {
    # 每个失败出口都写一句原因：cmd_boot 快路径按它决定要不要整套重绑，日志也照抄它。
    LINK_UP_ERR=
    # Stage times for the wake's line (LINK_UP_TIMES): the feed, the first `up` (the tap's init),
    # the join and its carrier, the whole. Nothing here waits for them.
    LINK_UP_TIMES=
    cs_now _lu_c0
    # `up` would run the vendor init over the context a failed stop retained (wonder_down_checked).
    if stop_failure_refuses 'bringing the link up'; then
        LINK_UP_ERR="driver stop failed; $(restart_needed)"
        return "$DRIVER_STOP_RC"
    fi
    phy=$(find_wonder_phy) || {
        LINK_UP_ERR='wonder phy absent'
        say 'wonder wiphy not present (did wonder.ko load?)'
        return 1
    }
    say "wonder_phy=$phy"

    # Only worth waiting for when the STA is supposed to exist *and* something is
    # actually up to associate. With the radio exclusive it was taken from Wi-Fi
    # before this ran, so "no STA" is the expected state; and on the cold path of
    # `start`/`boot` the HAL is deliberately still stopped here (the link has to
    # be built before `resume_hal`), so there is nothing to wait for either --
    # 15 s of it on every cold start for an answer the order already knows.
    #
    # Resolved here as well as in `start` because `link` is an entry point of its
    # own with no start around it, and a `link` that skipped this would read
    # source=no-sta on a station that is about to associate.
    if [ "$FAST_WAKE" = 1 ]; then
        # 休眠快速唤醒路径：AWDL 固定跑 5745 MHz，跳过 `settings get` (JVM 冷启动 ~300-500ms) 与 wait_sta。
        freq=$SOCIAL_FREQ
        freq_source=fast-wake
        say "link_freq=$freq source=$freq_source"
    else
        [ -n "$RADIO_WANT" ] || RADIO_WANT=$(radio_want)
        # 2026-12-05: 仅在 Wi-Fi 开关开启且 wlan0 已 UP 时才短等（最多 2 秒）读 STA 信道用于日志；
        # 之前无条件 wait_sta 15 导致关闭 Wi-Fi 后每次 cmd_wake 都会白白死等 15 秒才拉起 wonder0！
        # （AWDL 固定跑 5745 MHz，根本不依赖 STA 关联完成。）
        if [ "$RADIO_WANT" = share ] && [ "$(hal_state)" = running ]; then
            _wifi_on=$(settings get global wifi_on 2>/dev/null || echo 0)
            if [ "$_wifi_on" = 1 ] && [ "$(cat /sys/class/net/wlan0/operstate 2>/dev/null)" = up ]; then
                wait_sta 2 || true
            fi
        fi

        # Resolved here rather than at the top of the file, because on the `link`
        # entry point the STA may have associated since the caller last looked. The
        # frequency no longer depends on it -- only the `source=` tag does, which is
        # what makes `status` readable next to STAT. On the cold path of
        # `start`/`boot` the HAL is still stopped, so this reads `no-sta` and that is
        # the truth for that moment; `choose_radio` reports the radio state after.
        pair=$(pick_freq)
        freq=${pair% *}
        freq_source=${pair#* }
        say "link_freq=$freq source=$freq_source"
    fi
    cs_now _lu_cp

    if [ ! -e "$PCI/$AWDL_IF" ]; then
        iw phy "$phy" interface add "$AWDL_IF" type ibss 2>/dev/null \
            || iw phy "$phy" interface add "$AWDL_IF" type managed 2>/dev/null \
            || { LINK_UP_ERR='interface add failed'; say "$LINK_UP_ERR"; return 1; }
        say "created $AWDL_IF"
    else
        # A vif that already exists is left exactly where it is. It has to be:
        # an interface that is up cannot be retuned (the vendor command answers
        # -95 EOPNOTSUPP, or -22 if it races the join), and taking it down to
        # retune is worse than leaving it -- measured, that took `wondertap0` and
        # `awdld` down with it and the link came back with a new MAC. A live link
        # on the "wrong" channel still carries frames; a dead one carries none
        # and takes the app's tunnel with it.
        #
        # `freq` is 5745 unconditionally now, so the only way to land in the
        # first branch is a link left on something else by an older build of this
        # script. Keeping it then is still the right answer: it is the only link
        # there is, and it is still the one the peer knows about.
        here=$(iface_freq "$AWDL_IF" 2>/dev/null)
        if [ -n "$here" ] && [ "$here" != "$freq" ]; then
            say "refuse retune $here -> $freq: a loaded tap cannot be moved; keeping $here"
            freq=$here
        elif [ -z "$here" ] && [ "$freq" != "$SOCIAL_FREQ" ]; then
            say "refuse $freq: the tap only initialises on $SOCIAL_FREQ; using $SOCIAL_FREQ"
            freq=$SOCIAL_FREQ
        fi
    fi
    cs_now _lu_ca
    # A link that is whole is kept as it is (upstream fe80535, 558a8b1). `feed` is refused on
    # a tap that is up, and the retry below would take a healthy link down the checked way and
    # build it again: a daemon restart, a new join, and one more start/stop of the driver's
    # tap for nothing (a boot that adopts the boot module's stack, a wake whose daemon had
    # died). Whole means wonder0 and wondertap0 both have carrier and the driver's monitor is
    # there; anything less goes on and is rebuilt.
    if link_whole; then
        say "link already up and joined; keeping the live $AWDL_IF"
        apply_tuning
        cs_now _lu_c1
        LINK_UP_TIMES="link_ms=$(( (_lu_c1 - _lu_c0) * 10 )) kept=1"
        say "AWDL_LINK_UP iface=$AWDL_IF freq=$(cat "$BASE/link-freq" 2>/dev/null || echo "$freq") source=kept ll=$(link_local_for "$AWDL_IF" 2>/dev/null || echo none)"
        return 0
    fi

    # DAD would keep the link-local tentative for ~1s and leave a server that
    # binds right after `up` without an address.
    echo 0 > "/proc/sys/net/ipv6/conf/$AWDL_IF/accept_dad" 2>/dev/null

    # The four vendor caches have to be filled while the link is still down:
    # after `up` the setters take the radio path against a tap that failed to
    # initialise, and wondertap0 never leaves DOWN.
    #
    # The country is the driver's own (see tap_country): the tap's start and stop set it
    # driver-wide, so anything else would move the phone's Wi-Fi onto another country's rules.
    if tap_country; then
        say "tap_country=$TAP_CC (the driver's own)"
    else
        say "tap_country=default ($TAP_CC_WHY; wonder-ven's built-in one, as before)"
    fi
    cs_now _lu_cf
    # shellcheck disable=SC2086  # an empty TAP_CC is no argument, and that is the point
    if "$BASE/wonder-ven" "$AWDL_IF" feed "$freq" "$AWDL_BSSID" $TAP_CC; then
        note_tap_country
    else
        # A vif that was up is down and retuned but may still be holding the
        # radio; a vif that never existed never has this problem. One retry
        # from scratch, because the difference between the two states is not
        # something the caller can see.
        say 'feed refused; recreating the interface and retrying once'
        # It may have been up: down the checked way, never a delete of an up interface.
        wonder_down_checked
        _lu_rc=$?
        case "$_lu_rc" in
            0) ;;
            "$DRIVER_BUSY_RC") LINK_UP_ERR='frames still with the firmware; try again later'; return "$_lu_rc" ;;
            *) LINK_UP_ERR="driver stop failed; $(restart_needed)"; return "$_lu_rc" ;;
        esac
        iw phy "$phy" interface add "$AWDL_IF" type ibss 2>/dev/null \
            || { LINK_UP_ERR='interface add failed on retry'; say "$LINK_UP_ERR"; return 1; }
        echo 0 > "/proc/sys/net/ipv6/conf/$AWDL_IF/accept_dad" 2>/dev/null
        # shellcheck disable=SC2086
        "$BASE/wonder-ven" "$AWDL_IF" feed "$freq" "$AWDL_BSSID" $TAP_CC || {
            LINK_UP_ERR='wonder-ven feed failed'
            say 'wonder-ven feed failed; wondertap0 will not come up'
            return 1
        }
        note_tap_country
    fi
    cs_now _lu_cf1

    # Wide profile, off unless `$STATE/wide` exists.
    #
    # wonder.ko only accepts SET_FREQUENCY while the tap is inactive and caches
    # it for the start_ap that `up` triggers, so the 80 MHz request has to be
    # written here -- after the caches, before the interface is ever opened.
    # A down/up cycle cannot be used instead: it loses the IBSS join and
    # wonder0 sits at NO-CARRIER even at 20 MHz (measured 2026-11-20).
    #
    # What this buys, measured on the same date: the vdev starts as
    # `chanmode 10 (VHT80), center_chan 5775, Tx SS 2` instead of
    # `chanmode 5 (HT20)` with the wide centre silently dropped.
    if [ "$WIDE_PROFILE" = 1 ]; then
        "$BASE/wonder-ven" "$AWDL_IF" freq "$freq" 2 >/dev/null \
            || { LINK_UP_ERR='wide: freq 80 refused'; say "$LINK_UP_ERR"; return 1; }
        say 'wide: cached 80 MHz before first up'
    fi

    # The vdev's fixed TX rate, cached before the same first `up` and for the
    # same reason as the frequency: wonder.ko pushes cached_tx_rate into the vdev
    # inside `wondertap_init` and only caches it afterwards, so a value written
    # after `up` never reaches firmware except through the provider's probe hook,
    # which only prints.
    #
    # This was the missing line. `wonder-ven feed` fills four caches and its rate
    # default is 1/0/1/1/7 -- HT, 20 MHz, 1 SS, MCS7 -- and dmesg has been saying
    # so all along:
    #
    #   Set fixed TX rate: preamble=1, bw=0, gi=1, nss=1, mcs=7
    #
    # `__wlan_hdd_wondertap_set_fixed_tx_rate()` then feeds that `bw` straight
    # into `wmi_vdev_param_chwidth`, so the vdev that `freq 80` had just widened
    # is narrowed back to 20 MHz one call later, and `wmi_vdev_param_fixed_rate`
    # pins every frame on the vdev to a single HT20 rate. That is the observed
    # "TX is still 20 MHz on an 80 MHz link", and it also explains a geometry
    # mismatch that nothing else did: the peer descriptor a few lines further
    # down takes its bandwidth from `params->channel.bandwidth` (80), while the
    # vdev runs at `params->tx_rate.bw` (20).
    #
    # EHT is not the answer at this layer even though the driver maps it
    # (`wlan_hdd_convert_wonder_preamble_to_wmi()` has an EHT case and
    # ASSEMBLE_RATECODE_V1 puts preamble at bit 8, so it is not masked off like
    # the 5-bit `preamble_type` field is). The vdev is created in chanmode VHT80;
    # a fixed rate above the vdev's own mode has no rate table behind it. Making
    # EHT real means raising the vdev mode, not this number.
    #
    # Failure here is not fatal -- worse rates than we have now is the worst case
    # and the defaults are still in the cache from `feed`, so complain and go on.
    if ! "$BASE/wonder-ven" "$AWDL_IF" rate "$VEN_PRE" "$VEN_BW" "$VEN_GI" \
            "$VEN_NSS" "$VEN_MCS"; then
        say "fixed rate $VEN_PRE/$VEN_BW/$VEN_GI/$VEN_NSS/$VEN_MCS refused;" \
            'the vdev keeps the feed defaults (HT20 / 1 SS / MCS7)'
    else
        say "fixed rate cached: pre=$VEN_PRE bw=$VEN_BW gi=$VEN_GI" \
            "nss=$VEN_NSS mcs=$VEN_MCS"
    fi

    # `ip link set up` is the first thing that runs the vendor tap's
    # initialisation, and it is refused while the provider is still settling:
    # measured 2026-11-14, the first attempt after a cold `insmod wonder` returns
    #
    #   RTNETLINK answers: Operation not supported on transport endpoint
    #
    # with nothing in dmesg at all, and the same command seconds later returns 0
    # and logs `Vendor init successful. State set to UP.` (which itself takes ~5 s
    # inside `wondertap_init`, waiting for the vendor's aux rx interface). The
    # retry is the judge: there is no readable flag for "the provider has
    # registered its vendor ops", and `wonder_master_bind()` completing is only
    # visible in the log. Same lesson as the 20-attempt `awdl_link_up` in
    # `legacy/module/bin/control.sh`: a first failure here is normal.
    LINK_UP_ERR=
    max_tries=${LINK_UP_MAX_TRIES:-6}
    n=0
    cs_now _lu_cu
    _lu_u0=$_lu_cu
    while :; do
        err=$(ip link set "$AWDL_IF" up 2>&1)
        rc=$?
        [ "$rc" = 0 ] && break
        LINK_UP_ERR=$err
        n=$((n + 1))
        # The init failed and could not clean up after itself: from here every `up` is refused,
        # and the driver holds what a stop would have to free (start_failure_retained).
        if start_failure_retained "$_lu_u0"; then
            LINK_UP_ERR="the driver kept a failed start; $(restart_needed)"
            return "$DRIVER_STOP_RC"
        fi
        # canoe: after a few failed tap inits ColorOS sets
        # sys.oplus.wifi.driver.reload=1 and init runs /odm/bin/wlan_ko_insmod.sh,
        # which rmmods ours and insmods the factory qca under us. A later `up`
        # then "succeeds" on the factory driver (measured 2026-12-14, PLZ110),
        # which is not our link. Stop and say so instead of retrying into it.
        if ! our_qca_loaded; then
            LINK_UP_ERR='qca replaced by the factory driver (ColorOS wifiDriverReload)'
            say "link up aborted: $LINK_UP_ERR"
            return 1
        fi
        if [ "$n" -ge "$max_tries" ]; then
            say "link up failed after $n tries: $err"
            say 'see dmesg for wonder_start'
            return 1
        fi
        say "link up refused (${err:-rc=$rc}); retry $n in 3s"
        sleep 3
    done
    say 'WONDER0_UP'
    cs_now _lu_cu1

    if grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null; then
        say 'ibss already joined'
    else
        iw dev "$AWDL_IF" ibss leave 2>/dev/null
        # HT20 is load bearing for throughput, not decoration. Without it the
        # join lands on NL80211_CHAN_WIDTH_20_NOHT (`iw dev wonder0 info` says
        # `width: 20 MHz (no HT)`), and every HT rate handed down afterwards is
        # ignored by firmware: `wonder-ven rate 1 0 1 2 7` still logs
        # `nss:2 mcs:7` at the vdev, yet the measured air rate stays at the
        # highest *mandatory* legacy rate, 24 Mbps (band_config.c keeps only
        # 6/12/24 as mandatory in 5 GHz). That is the whole 2 MB/s ceiling:
        # 4200 B / 24 Mbps + 0.6 ms = 2.0 ms per aggregate. Asking for HT20 at
        # join is the only way to make the vdev HT -- the tx_param and
        # fixed-rate paths cannot promote a non-HT vdev on their own.
        # fixed-freq is load bearing: without it mac80211 keeps rescanning to
        # merge with other IBSS networks of the same SSID, taking the radio off
        # this channel every 30s.
        #
        # The width here is mac80211's view, and it is what the peer reads out
        # of the beacons' HT/VHT IEs. HT20 was the only option while the vdev
        # was HT; in the wide profile the join asks for 80 MHz so the two agree.
        ibss_join "$freq" || say 'ibss join failed'
        wait_carrier "$AWDL_IF" || say 'carrier still down after 10s'
    fi
    cs_now _lu_cj1

    ll=$(link_local_for "$AWDL_IF" 2>/dev/null)
    if [ -n "$ll" ]; then
        ip -6 addr show dev "$AWDL_IF" 2>/dev/null | grep -qF "inet6 $ll/" \
            || ip -6 addr add "$ll/64" dev "$AWDL_IF" 2>/dev/null
    fi
    ip -6 maddr show dev "$AWDL_IF" 2>/dev/null | grep -q 'inet6 ff02::fb' \
        || ip -6 maddr add ff02::fb dev "$AWDL_IF" 2>/dev/null
    cs_now _lu_cd
    # The daemon announces this number in every frame, so it is written only
    # once the tap has actually taken it. Writing it before the feed is how a
    # failed retune turned into a note claiming 5220 while the radio sat on
    # 5745 -- the same announcement/radio split this file exists to remove,
    # reintroduced by ordering instead of by a constant. A failure above leaves
    # the previous note alone, which still describes the radio as it stands.
    echo "$freq" > "$BASE/link-freq" 2>/dev/null
    # Last, not first: the parameters describe how to build a frame on a link that
    # exists. Running this after the join means the read-back also proves the
    # values survived the vdev coming up, which is where HT20 and nss=2 get their
    # teeth.
    apply_tuning
    cs_now _lu_c1
    # Every stage, in order, adding up to link_ms: the phy and the frequency, the interface add,
    # link_whole + tap_country, the feed, the width and rate caches, the first `up` (the tap's
    # init), the join and its carrier, the addresses, apply_tuning.
    LINK_UP_TIMES="link_ms=$(( (_lu_c1 - _lu_c0) * 10 )) phy_ms=$(( (_lu_cp - _lu_c0) * 10 )) add_ms=$(( (_lu_ca - _lu_cp) * 10 )) tap_ms=$(( (_lu_cf - _lu_ca) * 10 )) feed_ms=$(( (_lu_cf1 - _lu_cf) * 10 )) cache_ms=$(( (_lu_cu - _lu_cf1) * 10 )) up_ms=$(( (_lu_cu1 - _lu_cu) * 10 )) join_ms=$(( (_lu_cj1 - _lu_cu1) * 10 )) addr_ms=$(( (_lu_cd - _lu_cj1) * 10 )) tuning_ms=$(( (_lu_c1 - _lu_cd) * 10 ))"
    say "AWDL_LINK_UP iface=$AWDL_IF freq=$freq source=$freq_source ll=${ll:-none}"
}

# Which radio state this run ends in, resolved once and applied here.
#
# Leaving Wi-Fi off is what makes the radio exclusive; see KEEP_WIFI at the top
# for the measurement that shaped this. "Asked for" has two possible authors --
# `KEEP_WIFI` when an operator set it for this run, and otherwise the app's
# switch, whose file the daemon goes on reading after this process exits -- so it
# is answered in exactly one place. Two places is how `link_up` and the `svc wifi`
# below end up describing different radios.
choose_radio() {
    wifi_before=$1
    if [ -n "$KEEP_WIFI" ]; then
        case "$KEEP_WIFI" in
            1) RADIO_WANT=share ;;
            *) RADIO_WANT=exclusive ;;
        esac
        say "RADIO_WANT=$RADIO_WANT source=KEEP_WIFI"
    else
        RADIO_WANT=$(radio_want)
        say "RADIO_WANT=$RADIO_WANT source=app note=KEEP_WIFI overrides this"
    fi

    if [ "$RADIO_WANT" = share ]; then
        if [ "$wifi_before" = 1 ]; then
            svc wifi enable
            wifi_wait 1 || say 'Wi-Fi did not come back to the previous state'
        fi
        # Left as the phone had it: off stays off (the swap turned it off).
        wifi_stack_set "$([ "$wifi_before" = 1 ] && echo 1 || echo 0)"
    else
        # 2026-11-25 会话制：独占不再关 Wi-Fi（与 awdld 的 svc_arg 同步改）——两种状态
        # 都保持 Wi-Fi 开启，AP 的断开/恢复由应用的 WifiManager 负责。这里把 Wi-Fi
        # 打开，让守护与应用有 STA 接口可用；此前这一支什么都不做，Wi-Fi 停在关机前
        # 的状态（多半是关）。
        svc wifi enable
        wifi_stack_set 1
        say 'RADIO_WANT=exclusive Wi-Fi stays ON; the app drops the AP for the session'
    fi
}

cmd_status() {
    say "kernel=$(uname -r) boot=$(boot_id)"
    # The daemon's own words rather than a re-derivation. `cmd wifi status` can
    # say the radio is on; it cannot say who turned it on, or whether the link
    # was meant to survive without it -- which is the whole question here.
    say "wifi=$(wifi_state || echo unknown) hal=$(hal_state) radio=$(radio_state_line)"
    for m in opairshare_wonder_provider qca_cld3_peach_v2 mac80211 wonder; do
        if loaded "$m"; then say "module $m=loaded"; else say "module $m=absent"; fi
    done
    say "pack=${PACK_ID:-none} board=${PACK_HOST_BOARD:-?} soc=${PACK_HOST_SOC:-?}"
    if our_wonder_loaded; then say "wonder=ours"; elif stock_wonder_loaded; then say "wonder=factory"; fi
    if our_qca_loaded; then say "qca=ours"; elif loaded qca_cld3_peach_v2; then say "qca=factory"; fi
    if [ -e "$PCI/$AWDL_IF" ]; then
        say "iface $AWDL_IF mac=$(cat "$PCI/$AWDL_IF/address") operstate=$(cat "$PCI/$AWDL_IF/operstate" 2>/dev/null) carrier=$(cat "$PCI/$AWDL_IF/carrier" 2>/dev/null)"
        iw dev "$AWDL_IF" info 2>/dev/null | grep -E 'ssid|type|channel'
        # What the daemon will announce, and where the STA is: the two lines that
        # have to agree, printed together so a disagreement is visible here rather
        # than inferred from a ping.
        say "link_freq=$(cat "$BASE/link-freq" 2>/dev/null || echo '?') sta_freq=$(sta_freq || echo none)"
        ip -6 addr show dev "$AWDL_IF" 2>/dev/null | grep inet6
    else
        say "iface $AWDL_IF=absent"
    fi
    # Read back rather than re-derived from the config above: this is the one line
    # that answers "is the tuning actually in the phone", and a receipt that
    # repeats what the script meant to do is not a receipt.
    tun=$(tun_dev)
    if [ -n "$tun" ]; then
        say "tcp cc=$(cat /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null || echo '?') dev=$tun qdisc=$(tc qdisc show dev "$tun" 2>/dev/null | head -n 1 | cut -d' ' -f2)"
    else
        say "tcp cc=$(cat /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null || echo '?') dev=absent"
    fi
}

# ---------------------------------------------------------------------------
# Diagnostics helpers (privacy-safe: no SSID, BSSID, MAC, IP or user paths)
# ---------------------------------------------------------------------------
dump_driver_diag() {
    local krel pagesz arch ko_path ko_sz ko_sha vmods mods
    krel="$(uname -r 2>/dev/null || echo unknown)"
    pagesz="$(getconf PAGESIZE 2>/dev/null || echo unknown)"
    arch="$(uname -m 2>/dev/null || echo unknown)"
    say "DIAG_KERNEL uname=$krel pagesize=$pagesz arch=$arch"
    # Who we are when insmod/rmmod is refused with EPERM (rc=18): a root without
    # CAP_SYS_MODULE, modules_disabled, or a confining SELinux context. From upstream 88cdd59.
    say "DIAG_PERM uid=$(id -u 2>/dev/null || echo ?) ctx=$(id -Z 2>/dev/null || echo ?)" \
        "cap_eff=$(awk '/^CapEff:/ {print $2}' /proc/self/status 2>/dev/null || echo ?)" \
        "nnp=$(awk '/^NoNewPrivs:/ {print $2}' /proc/self/status 2>/dev/null || echo ?)" \
        "modules_disabled=$(cat /proc/sys/kernel/modules_disabled 2>/dev/null || echo ?)" \
        "selinux=$(getenforce 2>/dev/null || echo ?)"
    ko_path="$BASE/$KO_QCA"
    if [ -f "$ko_path" ]; then
        ko_sz="$(wc -c < "$ko_path" 2>/dev/null | tr -d ' ')"
        ko_sha="$(sha256sum "$ko_path" 2>/dev/null | cut -c1-16)"
        say "DIAG_KO_FILE size=${ko_sz:-0} sha256=${ko_sha:-unknown}"
    else
        say "DIAG_KO_FILE missing"
    fi
    say "DIAG_PACK ${PACK_ID:-none} board=${PACK_HOST_BOARD:-?} soc=${PACK_HOST_SOC:-?} model=${PACK_HOST_MODEL:-?} kernel=${PACK_HOST_KERNEL:-?}"
    vmods="$(ls /vendor/lib/modules/qca_cld3*.ko /vendor/lib/modules/*wlan*.ko /vendor_dlkm/lib/modules/qca_cld3*.ko /vendor_dlkm/lib/modules/wonder.ko 2>/dev/null | tr '\n' ',' | sed 's/,$//')"
    [ -n "$vmods" ] && say "DIAG_VENDOR_MODS $vmods"
    mods="$(awk '$1 ~ /qca|wlan|mac80211|wonder|cnss/ {printf "%s(%s),",$1,$3}' /proc/modules 2>/dev/null | sed 's/,$//')"
    [ -n "$mods" ] && say "DIAG_LSMOD $mods"
    say "DIAG_WONDER $(wonder_rate_control_line)"
    band_diag
    dmesg 2>/dev/null \
        | grep -iE 'qca_cld3|module|symbol|vermagic|passthru|wonder|cnss|disagrees|unknown parameter|invalid' \
        | tail -n 12 \
        | while IFS= read -r line; do
            say "DIAG_DMESG $line"
        done
}

# The kernel log. On a boot that has run for hours it is long (17,568 lines on the phone) and one
# read costs 140-150 ms, so an operation that parses it several times -- a failed wake: its stage,
# a firmware restart before it, the slip's lines -- reads it once: klog_hold copies it to a file
# that klog answers from until klog_drop. Held only after the attempt, so every line after the
# attempt's stamp is in the copy; never across anything that changes the driver (a rebind drops it
# first). Unheld, klog is dmesg.
klog() {
    if [ -n "${KLOG_HELD:-}" ] && [ -f "$KLOG_HELD" ]; then
        cat "$KLOG_HELD"
    else
        dmesg 2>/dev/null
    fi
}
klog_hold() {
    klog_sweep
    KLOG_HELD=$STATE/klog-held.$$
    dmesg > "$KLOG_HELD" 2>/dev/null || { rm -f "$KLOG_HELD"; KLOG_HELD=; }
}

# A run killed between klog_hold and klog_drop leaves its copy -- megabytes of kernel log -- in the
# state directory. Removed here, at every hold and when an operation takes the stack lock: any copy
# not ours whose run is gone, or that is older than KLOG_HELD_MAX_S (a hold lasts seconds; a pid
# alive that long is another process by now).
KLOG_HELD_MAX_S=${KLOG_HELD_MAX_S:-600}
klog_sweep() {
    _ks_now=$(date +%s)
    for _ks_f in "$STATE"/klog-held.*; do
        [ -f "$_ks_f" ] || continue
        _ks_pid=${_ks_f##*.}
        [ "$_ks_pid" = "$$" ] && continue
        _ks_m=$(stat -c %Y "$_ks_f" 2>/dev/null || echo 0)
        if kill -0 "$_ks_pid" 2>/dev/null && [ $((_ks_now - _ks_m)) -lt "$KLOG_HELD_MAX_S" ]; then
            continue
        fi
        rm -f "$_ks_f"
        say "KLOG_SWEPT ${_ks_f##*/} (left by a run that did not finish)"
    done
}
klog_drop() {
    [ -n "${KLOG_HELD:-}" ] && rm -f "$KLOG_HELD"
    KLOG_HELD=
}

# The newest kernel log line's timestamp, on dmesg's own clock. Not /proc/uptime:
# printk's clock stops in suspend and uptime does not, so on a phone that has
# slept the two are minutes apart.
dmesg_now() {
    klog | tail -n 1 | sed -n 's/^\[ *\([0-9][0-9]*\.[0-9]*\)\].*/\1/p'
}

# Why the kernel refused one of our modules after the stamp $1, as one phrase
# ("unknown symbol <name> in <module>"), or nothing. insmod alone only prints
# "No such file or directory" for a missing symbol (finit_module's -ENOENT); the
# symbol is named in dmesg alone. The receipt carries the phrase so the app and
# the crash report can show it.
module_refusal() {
    # Without a stamp an older refusal (an earlier attempt) could be reported as this one's.
    [ -n "${1:-}" ] || return 0
    dmesg 2>/dev/null | awk -v t0="$1" '
        {
            s = $0; sub(/^\[ */, "", s); sub(/\].*/, "", s)
            if (s + 0 <= t0 + 0) next
        }
        /: (Unknown symbol|disagrees about version of symbol|no symbol version for) / {
            mod = ""; sym = ""
            n = split($0, w, " ")
            for (i = 1; i <= n; i++) {
                if (mod == "" && w[i] ~ /^[A-Za-z0-9_]+:$/) mod = substr(w[i], 1, length(w[i]) - 1)
                if ((w[i] == "symbol" || w[i] == "for") && i < n) sym = w[i + 1]
            }
            if (mod !~ /^(qca_cld3_peach_v2|wonder|mac80211|opairshare_wonder_provider)$/) next
            if ($0 ~ /Unknown symbol/) kind = "unknown symbol"
            else if ($0 ~ /disagrees/) kind = "symbol version mismatch"
            else kind = "no symbol version"
            last = kind " " sym " in " mod
        }
        END { if (last != "") print last }'
}

dump_radio_snapshot() {
    local summary coex modem fwtype _ws _sta_conn _sta_freq _sta_std _sta_rssi _sta_link _sta_mlo
    summary="$(iw dev 2>/dev/null | awk '
        /^[[:space:]]*Interface / { iface=$2; type=""; next }
        /^[[:space:]]*type / { type=$2; next }
        /^[[:space:]]*channel / {
            ch=$2; freq=""; width="";
            for (i=1; i<=NF; i++) {
                if ($i ~ /^\([0-9]+$/) { gsub(/^\(/, "", $i); freq=$i }
                if ($i == "width:" && (i+1)<=NF) { width=$(i+1) }
            }
            if (type == "managed" || type == "AP" || type == "IBSS") {
                printf "%s(%s:ch%s/%sMHz/%sMHz) ", iface, type, ch, freq, width
            }
        }' | sed 's/[[:space:]]*$//')"
    coex="$(cat /sys/module/qca_cld3_peach_v2/parameters/passthru_sta_coexist 2>/dev/null || echo -)"
    modem="$(cat /sys/module/qca_cld3_peach_v2/parameters/passthru_coex_modem_mode 2>/dev/null || echo -)"
    fwtype="$(cat /sys/module/qca_cld3_peach_v2/parameters/passthru_fwtype 2>/dev/null || echo -)"
    say "DIAG_RADIO ifaces=[${summary:-none}] coex=$coex modem=$modem fwtype=$fwtype"
    band_diag
    COUNTRY_STEP=diag
    country_status | sed 's/^COUNTRY /DIAG_COUNTRY /'
    # 只抠排查要用的值。WifiInfo 是一整行，按行 grep 会把 SSID、BSSID、MAC、IP 和 AP MLD
    # 地址一起带进日志（实测一行 2229 字符），所以逐个取值；信道带宽已经在上面的 DIAG_RADIO 里。
    _ws=$(cmd wifi status 2>/dev/null)
    [ -n "$_ws" ] || return 0
    case "$_ws" in
        *'Wifi is connected'*) _sta_conn=yes ;;
        *) _sta_conn=no ;;
    esac
    _sta_freq=$(printf '%s\n' "$_ws" | grep -oE 'Frequency: [0-9]+' | head -n 1 | tr -dc '0-9')
    _sta_std=$(printf '%s\n' "$_ws" | grep -oE 'Wi-Fi standard: [0-9A-Za-z_.]+' | head -n 1 | sed 's/^Wi-Fi standard: //')
    _sta_rssi=$(printf '%s\n' "$_ws" | grep -oE 'RSSI: -?[0-9]+' | head -n 1 | tr -dc '0-9-')
    _sta_link=$(printf '%s\n' "$_ws" | grep -oE ', Link speed: [0-9]+' | head -n 1 | tr -dc '0-9')
    # 只说有没有 MLO，不带地址。
    case "$(printf '%s\n' "$_ws" | grep -oE 'AP MLD Address: [^,]*' | head -n 1)" in
        ''|*'<none>'*|*null*) _sta_mlo=no ;;
        *) _sta_mlo=yes ;;
    esac
    say "DIAG_STA connected=$_sta_conn freq=${_sta_freq:--} std=${_sta_std:--} rssi=${_sta_rssi:--} link=${_sta_link:--}Mbps mlo=$_sta_mlo"
}

cmd_start() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    stop_failure_refuses start && return "$DRIVER_STOP_RC"

    # Order matters here, and it was wrong. This branch used to sit below the
    # module guard, so the second `start` in a boot died with "unexpected live
    # module wonder" -- even though the modules being live is precisely what a
    # second start means. It was hit in the field twice; both times the way out
    # was `awdl-stack.sh link`, which skips the Wi-Fi bookkeeping this function
    # exists for and so quietly skipped half the recovery.
    rm -f "$STATE/stack-sleeping"
    if same_boot "$STATE/stack-boot"; then
        # The patched stack is already live in this boot. Any failure from here
        # on is recoverable and must not touch the drivers.
        say 'stack already swapped this boot'
        freezer_off || true
        link_up
        _st_lk=$?
        cmd_status
        [ "$_st_lk" = "$DRIVER_STOP_RC" ] && return "$DRIVER_STOP_RC"
        return 0
    fi

    # Cold path only. Modules loaded without a matching boot id means a stack
    # swapped by something else, or a `stack-boot` marker lost with $STATE;
    # `load_stack` cannot work on top of either, and guessing which one it is
    # would be worse than saying so.
    our_wonder_loaded && die "unexpected live module wonder (a stack is already up; use link, or stop first)"
    loaded opairshare_wonder_provider && die "unexpected live module opairshare_wonder_provider (a stack is already up; use link, or stop first)"

    wifi_before=$(wifi_state) || die 'cannot read Wi-Fi state'
    echo "$wifi_before" > "$STATE/wifi-before"
    mark stack-boot
    say "WIFI_BEFORE=$wifi_before"
    freezer_off || true

    # Our own receiver probes the link; leaving it running across a HAL restart
    # leaves it holding a socket on an interface that is about to disappear.
    am force-stop "$APP"
    svc wifi disable
    wifi_stack_set 0
    wifi_wait 0 || { rm -f "$STATE/stack-boot"; wifi_stack_set "$wifi_before"; die 'Wi-Fi did not disable'; }

    # Not `if ! load_stack; then rc=$?`: the `!` inverts the status, so `$?` is
    # always 0 there and the failure is reported as `DRIVER_SWAP_FAILED rc=0` --
    # which is how a real -16 from `insmod` got logged as a success code once.
    _dm_t0=$(dmesg_now)
    load_stack
    rc=$?
    if [ "$rc" != 0 ]; then
        say "DRIVER_SWAP_FAILED rc=$rc"
        _why=$(module_refusal "$_dm_t0")
        [ -n "$_why" ] && say "DRIVER_REFUSED $_why"
        dump_driver_diag || true
        restore_drivers || true
        rm -f "$STATE/stack-boot" "$STATE/stack-sleeping"
        if [ "$wifi_before" = 1 ]; then
            svc wifi enable || true
        fi
        wifi_stack_set "$wifi_before"
        freezer_restore || true
        return "$rc"
    fi

    # Link first, HAL second. Both orders hit the same one-off `ip link up`
    # refusal, so the retry -- not the order -- is what fixed the cold path; the
    # order was kept as it is because that is the one measured: four cold `boot`
    # runs in a row ended `stack up`, and the `HAL_FIRST` comparison never got
    # past `insmod wonder` (see the -12 note on `load_stack`).
    link_up
    _st_lk=$?
    [ "$_st_lk" = 0 ] || say 'link did not come up; the app will report no-vif'

    # From here the drivers are valid; a failure below is not a driver problem. (After a start
    # the driver kept, they are loaded and stay: Wi-Fi comes back on them; DRIVER_STOP_RC below.)
    resume_hal || true

    # Wi-Fi comes back only if asked for. `choose_radio` runs after `link_up`
    # because a station that associates can still be reported (`source=sta-on-*`)
    # but it no longer decides the frequency -- see `pick_freq`.
    choose_radio "$wifi_before"
    cmd_status
    [ "$_st_lk" = "$DRIVER_STOP_RC" ] && return "$DRIVER_STOP_RC"
    return 0
}

cmd_stop() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    # The 6 GHz choice follows into the boot module's state even when what follows is refused:
    # the next boot's autoload loads with what the person chose last.
    band_choice >/dev/null
    # After a failed stop: a driver that can finish it gets one more try, because a person
    # asked; old drivers, and a try that fails again, keep the refusal until the restart.
    if stop_failed_this_boot && ! recover_failed_stop && stop_failure_refuses stop; then
        boot_receipt "$DRIVER_STOP_RC" driver-stop "$(stop_failure_why)"
        return "$DRIVER_STOP_RC"
    fi
    # The guard first: it would revive the daemon while the check below waits for frames.
    _was_guard=0
    guard_alive && _was_guard=1
    stop_guard || true
    # Stop awdld before tearing down interfaces / rmmod so it doesn't hold wondertap0 or /dev/tun.
    stop_daemon || true
    # The driver's stop, judged before anything is deleted or unloaded (`link_teardown`),
    # after up to STOP_DRAIN_TRIES_STOP half seconds for the frames still with the firmware.
    # Still out after that: nothing was touched but the daemon, which comes back, and the
    # person is asked to try again later. The stop failed: the drivers stay, Wi-Fi is left as
    # the person has it, and the person is told to restart; what `stop` gives back to the user
    # regardless (the freezer policy, the congestion control, no guard loop) still goes back.
    link_teardown "$STOP_DRAIN_TRIES_STOP" "$STOP_RETRY_TRIES_USER"
    case $? in
        0) ;;
        "$DRIVER_BUSY_RC")
            stack_kept_running && [ "$_was_guard" = 1 ] && { start_guard || true; }
            return "$DRIVER_BUSY_RC"
            ;;
        *)
            stop_guard || true
            freezer_restore || true
            restore_cc || true
            boot_receipt "$DRIVER_STOP_RC" driver-stop "$(stop_failure_why)"
            return "$DRIVER_STOP_RC"
            ;;
    esac
    # Before the disable below hides it: has the person changed Wi-Fi since the stack
    # last set it? Then that is what goes back (`wifi_settle_before`).
    wifi_settle_before
    svc wifi disable
    wifi_wait 0 || true
    # No HAL stop here any more. It used to be `pause_hal || true` before
    # `restore_drivers`, i.e. a service restart on every teardown to arrange for
    # an `rmmod` that usually does not need it. `restore_drivers` now asks the
    # module directly and stops the HAL only if the answer is no.
    restore_drivers || say "restore reported rc=$?"

    # `start` may have taken the radio for the duration, so the state recorded
    # there is what the phone had before any of this. Restoring it here is the
    # other half of that trade: without it, every run ends with the phone offline
    # and the user reaching for the quick-settings tile.
    was=$(cat "$STATE/wifi-before" 2>/dev/null)
    case "$was" in
        1)
            svc wifi enable
            wifi_wait 1 || say 'Wi-Fi did not come back'
            ;;
    esac
    case "$was" in 0|1) wifi_stack_set "$was" ;; esac

    rm -f "$STATE/stack-boot" "$STATE/stack-sleeping"
    # No stack of this boot is left, so no receipt either. The last one would go on saying what it
    # said -- this boot's `stack up`, or, after a stop this run finished (recover_failed_stop), the
    # failed stop's `rc=26` -- about drivers that are gone. The app reads no receipt as "not
    # installed" (its page also keeps its own uninstall flag), and nothing wakes or sleeps it then.
    unpublish_receipt
    # After the radio is back, so the phone is never left both offline and
    # un-throttled. `freezer_restore` is a no-op when `boot` never had to set
    # it, which is the case for a `start`/`stop` pair that never shared a link.
    freezer_restore || true
    # And the one sysctl this script changes on purpose. Same principle, same
    # place: `stop` means the phone goes back to the user, and `bbr` was raised
    # for a 17 ms link that no longer exists.
    restore_cc || true
    # Same principle, one layer up: `stop` means the phone goes back to the
    # user, and a root loop that writes `cgroup.procs` every 2 s is not part of
    # "back to the user". The app keeps whatever freezer policy the ROM wants
    # for it -- which is the whole reason this guard exists, and also the whole
    # reason it must not outlive the link.
    stop_guard || true
    clear_ko_fp || true
    # The app's request file is deliberately left alone. It is the user's
    # preference and not state of this run, so `stop` restoring Wi-Fi above is
    # the end of the teardown, not a silent edit of what the switch will be next
    # time -- and the next `start` reads it back to decide the same question
    # again. The pre-daemon copy under $STATE is removed by hand: nothing reads
    # it now, and a stale file that looks authoritative is worse than none.
    cmd_status
}

# ---------------------------------------------------------------------------
# `boot`: the app's entry point
#
# Everything below exists because the caller is a GUI with no shell. It cannot
# read stdout, it cannot be force-stopped by the command it just ran, and it has
# to put a sentence on a screen when the answer is no.

# Stop the daemon, and wait for it to actually be gone.
#
# `pkill -x` matches the process name exactly, which is the whole point of this
# file having a `boot` at all: the app's package name and the daemon's name are
# different strings, so one cannot take the other down by accident.
#
# The wait is not politeness. `rmmod` on a module whose netdev is still open
# fails, and a daemon on its way out still holds the tun, the nl80211 socket and
# `wondertap0` -- measured: skipping the wait turns the swap into rc=10 with the
# module still loaded and no explanation.
stop_daemon() {
    pid=$(pidof awdld 2>/dev/null)
    [ -n "$pid" ] || return 0
    say "stopping awdld pid=$pid"
    pkill -x awdld 2>/dev/null || kill "$pid" 2>/dev/null
    n=0
    while [ "$n" -lt 10 ]; do
        pidof awdld >/dev/null 2>&1 || { say 'awdld gone'; return 0; }
        sleep 1
        n=$((n + 1))
    done
    say 'awdld ignored TERM; killing it'
    pkill -9 -x awdld 2>/dev/null
    n=0
    while [ "$n" -lt 5 ]; do
        pidof awdld >/dev/null 2>&1 || { say 'awdld killed'; return 0; }
        sleep 1
        n=$((n + 1))
    done
    say 'awdld will not die; the swap will probably fail'
    return 1
}

# Whether the running daemon $1 is not the packaged binary ($BASE/awdld), by content. An app update
# replaces the file -- unpack deletes it and writes a new one, so a new inode -- and the daemon that
# was running goes on running the old image: nothing but a person's uninstall and install, or a
# reboot, restarted it (device phase 5: a daemon of the previous build ran the new script for a
# whole session). By content, not inode: a daemon the boot module started runs the payload's copy,
# which is the same build in another file. DAEMON_STALE_WHY says which images.
daemon_stale() {
    DAEMON_STALE_WHY=
    [ -r "/proc/$1/exe" ] && [ -f "$BASE/awdld" ] || return 1
    _dsr=$(sha256sum "/proc/$1/exe" 2>/dev/null | cut -c1-12)
    _dsp=$(sha256sum "$BASE/awdld" 2>/dev/null | cut -c1-12)
    [ -n "$_dsr" ] && [ -n "$_dsp" ] && [ "$_dsr" != "$_dsp" ] || return 1
    DAEMON_STALE_WHY="running $_dsr, packaged $_dsp"
    return 0
}

# The app's call once it has unpacked a new awdld: a daemon that is not the packaged one goes at the
# first safe moment. Asleep (the script's own mark), it is stopped now -- dormant, it carries
# nothing, and the next wake starts $BASE/awdld; awake, nothing is touched here (rc 25) and the
# app's next sleep, which stops the daemon, replaces it. Under the stack lock, as every wake and
# sleep is.
cmd_daemon_refresh() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    if ! _dr_pid=$(ctl_daemon); then
        say 'DAEMON_REFRESH_NONE no daemon is running; the next start runs the packaged awdld'
        return 0
    fi
    if ! daemon_stale "$_dr_pid"; then
        say "DAEMON_CURRENT pid=$_dr_pid runs the packaged awdld"
        return 0
    fi
    if [ ! -e "$STATE/stack-sleeping" ]; then
        say "DAEMON_STALE pid=$_dr_pid ($DAEMON_STALE_WHY) and the stack is awake: replaced at the next sleep"
        return "$REBIND_SKIPPED_RC"
    fi
    stop_daemon
    say "DAEMON_REFRESHED pid=$_dr_pid ($DAEMON_STALE_WHY) stopped while the stack sleeps; the next wake starts $BASE/awdld"
}

# Start the daemon that owns the tunnel, unless one is already watching the
# control directory.
#
# `--uid` and `--ctl` are spelled out rather than left to the daemon's defaults,
# even though they match them on this phone: the app is now the caller, and a
# default that drifts is a radio switch that quietly stops answering.
#
# It is started inside a subshell that `exec`s it, so the pid `pidof` reports is
# the daemon and not a shell wrapping it. `setsid` is used when the ROM has it,
# because the parent is `su -c` and a process that dies with the su session would
# make boot look like it worked right up until the screen was redrawn.
start_daemon() {
    BOOT_NAME_ARG=$1
    if DAEMON_PID=$(ctl_daemon); then
        DAEMON_TUN=$(grep -q TUN_READY "$STATE/awdld.log" 2>/dev/null && echo up || echo unknown)
        if daemon_stale "$DAEMON_PID"; then
            # Kept here (this may be a stop that found frames still out, or a boot over a live link):
            # the app replaces it at the first safe moment (cmd_daemon_refresh, or its next sleep).
            say "DAEMON_ALREADY pid=$DAEMON_PID (not the packaged awdld: $DAEMON_STALE_WHY; replaced at the next sleep)"
        else
            say "DAEMON_ALREADY pid=$DAEMON_PID"
        fi
        # Re-asserted even though nothing was started: the sysctl survived the
        # previous run, the qdisc did not, because the tunnel it hangs on is
        # recreated by every daemon start. One `tc` on a path that already forks.
        tune_tcp
        return 0
    fi
    [ -x "$BASE/awdld" ] || { say "no $BASE/awdld to start"; DAEMON_TUN=absent; return 1; }
    uid=$(app_uid)
    [ -n "$uid" ] || { say "no /data/data/$APP on this phone; a daemon there would have no tunnel"; DAEMON_TUN=absent; return 1; }

    rm -f "$STATE/awdld.log"
    launcher=
    command -v setsid >/dev/null 2>&1 && launcher=setsid
    (
        if [ -n "$BOOT_NAME_ARG" ]; then set -- --name "$BOOT_NAME_ARG"; else set --; fi
        if [ "$WIDE_PROFILE" = 1 ]; then set -- "$@" --he80; fi
        if [ "${TX_ADDBA:-0}" = 1 ]; then set -- "$@" --tx-addba; fi
        knob=$(daemon_knob "${RCVBUF_MB:-}" rcvbuf-mb 1 64)
        if [ -n "$knob" ]; then set -- "$@" --rcvbuf-mb "$knob"; fi
        # Receive coalescing cap (awdld default 0, off until the device A/B);
        # 16 turns it on: `su -c 'echo 16 > /data/data/com.oshare.airdrop.sm8850/files/rx-gro'`.
        knob=$(daemon_knob "${RX_GRO:-}" rx-gro 0 64)
        if [ -n "$knob" ]; then set -- "$@" --rx-gro "$knob"; fi
        if [ -x "$BASE/wonder-ven" ]; then
            set -- "$@" --wonder-ven "$BASE/wonder-ven" --wifi-if "$AWDL_IF" \
                --rate-wide "$RATE_WIDE" --rate-busy-bytes "$RATE_BUSY_BYTES"
        fi
        exec $launcher "$BASE/awdld" --uid "$uid" "$@" --burst 4 --ctl "$(app_dir)" --stack-script "$BASE/awdl-stack.sh"
    ) > "$STATE/awdld.log" 2>&1 &

    DAEMON_PID=
    DAEMON_TUN=absent
    n=0
    while [ "$n" -lt 50 ]; do
        sleep 0.2
        n=$((n + 1))
        DAEMON_PID=$(ctl_daemon) && break
    done
    if [ -z "$DAEMON_PID" ]; then
        # Either it never ran or it ran and died. The log's last line is the only
        # account of which, and it goes into the receipt rather than into a guess.
        DAEMON_WHY=$(tail -n 1 "$STATE/awdld.log" 2>/dev/null)
        say "awdld did not stay up: ${DAEMON_WHY:-no output}"
        return 1
    fi
    taskset -p fe "$DAEMON_PID" >/dev/null 2>&1 || true
    say "DAEMON_STARTED pid=$DAEMON_PID"

    # `TUN_READY` is the daemon's own word for "the tunnel has an address", which
    # is a stronger statement than "the process is running" -- the same reason
    # `radio-state` is written by the actor and not re-derived here.
    DAEMON_TUN=pending
    n=0
    while [ "$n" -lt 100 ]; do
        if grep -q TUN_READY "$STATE/awdld.log" 2>/dev/null; then
            DAEMON_TUN=up
            say "DAEMON_TUN $(grep -m 1 TUN_READY "$STATE/awdld.log")"
            # The only moment the tunnel is known to be new. `TUN_READY` is the
            # daemon's word for "it has an address", which is also the first
            # moment a root qdisc can be attached to it.
            tune_tcp
            return 0
        fi
        pidof awdld >/dev/null 2>&1 || { DAEMON_TUN=gone; break; }
        sleep 0.2
        n=$((n + 1))
    done
    [ "$DAEMON_TUN" = gone ] && say "awdld exited before the tunnel came up: $(tail -n 1 "$STATE/awdld.log" 2>/dev/null)"
    [ "$DAEMON_TUN" = pending ] && say 'awdld is up but has not announced TUN_READY yet'
    return 1
}

# ---------------------------------------------------------------------------
# Keeping the app schedulable
#
# The freezer above is AOSP's, and on this ROM it is not the one that decides.
# ColorOS ships a second one -- HANS, `oplus_sys_hans` driven over netlink by
# the `oplus.hans` userspace daemon -- and it parks every third-party app that
# is not on screen. Measured on this phone 2026-11-18 17:57:
#
#   17:57:45.598  unfreeze uid: 10456 reason: W_AsyncBinder
#   17:57:45.599  F exit(), F stay=83
#   17:57:48.602  F enter(), M stay=3
#   17:57:48.603  freeze uid: 10456 scene: LcdOn
#
# Three seconds of running per external event, and `F stay=3` is the whole of
# it. The app read utime/stime 47/18 from /proc/<pid>/stat and was still 47/18
# twelve seconds later, while `awdld` on the same phone went 94/196 -> 97/205 in
# the same window. An app parked like that cannot announce -- the mDNS ticker is
# a timer, so nothing external ever wakes it -- and cannot answer on 8770. A
# cold `boot` measured 289 s wall against the 25 s this script needs, because
# the work had finished long before the app was given a slice to read it.
#
# It is a cgroup, and only the app is inside it: the app sits at
# `/apps/uid_10456/pid_N`, this script and `awdld` both sit at `0::/` because
# `su` starts them there, and `cgroup.freeze` lives on the app's subtree. So the
# fix is not to negotiate with the vendor -- the deviceidle whitelist, the
# standby bucket, `cached_apps_freezer` and a foreground service with an ongoing
# notification are all already in place and none of them touches HANS -- it is
# to move the app into a subtree nobody freezes. `/sys/fs/cgroup/system` is a
# leaf of the same hierarchy, so memory and io accounting stay in the unified
# tree, and it carries no freeze of its own.
#
# Measured after the move: 51/23 -> 54/28 over 24 s, and not one HANS line for
# the uid in the following five minutes.
#
# A loop rather than a one-shot because the app is replaced (systemui rebinds
# the tile, `am force-stop`, an update) and because AMS re-files a process whose
# importance changes. Re-asserting costs one `cat` of /proc/<pid>/cgroup per pid
# every two seconds, and nothing at all when the app is already where it should
# be.
FREEZE_ROOT=/sys/fs/cgroup
UNFROZEN_GROUP=$FREEZE_ROOT/system
GUARD_PID=$STATE/guard.pid
GUARD_LOG=$STATE/guard.log

# The two things the guard reads to decide whether it still has a job.
#
# `receive.manual` is the person's intent, and the app keeps it in its own
# SharedPreferences file -- root reads the XML directly rather than asking the app,
# because the app may be exactly the frozen thing this loop exists for, and a
# question put to a parked process is not answered. The foreground marker is a file
# `MainActivity` creates in `onResume` and deletes in `onPause`: of everything in
# this system, existence is the cheapest thing that cannot lie, and it is what tells
# the loop it can skip a tick without guessing.
PREF_FILE=/data/data/$APP/shared_prefs/opairdrop.xml
FRONT_FLAG=/data/data/$APP/files/foreground

# Is the person still asking to receive?
#
# Read with the shell's own `read` rather than `grep`: at twenty seconds a tick the
# fork would cost more than the answer, and the file is four lines of XML.
listening() {
    [ -r "$PREF_FILE" ] || return 1
    while IFS= read -r line; do
        case "$line" in
            *'name="receive.manual" value="true"'*) return 0 ;;
        esac
    done < "$PREF_FILE"
    return 1
}

# Move every pid of the app out of the frozen subtree AND out of throttled background
# cpuset/cpuctl/blkio cgroups (background strips Prime cores 6-7, cuts cpu.shares 5x,
# and throttles UFS disk writes, collapsing background RX from 70+ MB/s to ~22 MB/s).
keep_unfrozen() {
    moved=0
    boosted=0
    for p in $(pidof "$APP" 2>/dev/null); do
        where=$(sed -n 's/^0:://p' "/proc/$p/cgroup" 2>/dev/null)
        case "$where" in
            /apps/*)
                echo "$p" > "$UNFROZEN_GROUP/cgroup.procs" 2>/dev/null && moved=$((moved + 1))
                ;;
        esac
        cset=$(sed -n 's/^[0-9]*:cpuset://p' "/proc/$p/cgroup" 2>/dev/null)
        case "$cset" in
            *background*)
                echo "$p" > /dev/cpuset/foreground/cgroup.procs 2>/dev/null && boosted=$((boosted + 1))
                echo "$p" > /dev/cpuctl/foreground/cgroup.procs 2>/dev/null || true
                echo "$p" > /dev/blkio/cgroup.procs 2>/dev/null || true
                ;;
        esac
    done
    [ "$moved" -gt 0 ] && echo "UNFROZEN pids=$moved at $(date +%H:%M:%S)"
    [ "$boosted" -gt 0 ] && echo "CGROUP_BOOSTED pids=$boosted to foreground at $(date +%H:%M:%S)"
    return 0
}

# 应用进程整个不在了（从最近任务划掉 = force-stop）时，把接收服务拉起来。
#
# 为什么非要这一支：`Force stopping <pkg> ... o-stop(40)` 不只是杀进程，它把包置成
# stopped 状态——之后系统不会因为粘性服务、广播或闹钟把它拉回来，直到用户自己点开。
# 2026-11-23 18:49 实测：划掉之后 iPhone 发文件，这边什么都不弹；18:51 才因别的原因
# 重新 announce，中间两分钟机身是"AirDrop 开着但没人接"。
#
# 守护进程是 root，显式启动组件可以清掉那个 stopped 状态，这是应用自己做不到的事。
#
# 节流六十秒：guard 每 20 秒一轮，拉起失败时（用户禁了自启动之类）不该每轮都敲系统。
revive_app_at=0
revive_app() {
    [ -n "$(pidof "$APP" 2>/dev/null)" ] && return 0
    now=$(date +%s)
    [ $((now - revive_app_at)) -ge 60 ] || return 0
    revive_app_at=$now
    say "REVIVE_APP process gone; starting ReceiveService"
    am start-foreground-service -n "$APP/$APP_CLASSES.ReceiveService" >/dev/null 2>&1
    return 0
}

stop_guard() {
    guard_alive || { rm -f "$GUARD_PID"; return 0; }
    kill "$(cat "$GUARD_PID")" 2>/dev/null
    say 'GUARD_STOPPED'
    rm -f "$GUARD_PID"
}

# Is the pid in the file still our loop?
#
# `$STATE` lives in /data/local/tmp and survives a reboot, a pid does not: after
# one, the number belongs to whatever the kernel handed it to next, and both
# `kill` and "already running" would act on a stranger. The cmdline is the only
# thing that distinguishes a reused pid from the process we left behind.
guard_alive() {
    pid=$(cat "$GUARD_PID" 2>/dev/null)
    [ -n "$pid" ] || return 1
    kill -0 "$pid" 2>/dev/null || return 1
    proc_cmdline "$pid" | grep -q 'awdl-stack\.sh guard'
}

# Idempotent: a second `boot` in the same session keeps the guard it has and
# only re-asserts the one position that may have changed since.
start_guard() {
    stop_failure_refuses 'the guard' && return "$DRIVER_STOP_RC"
    if guard_alive; then
        say "GUARD_ALREADY pid=$(cat "$GUARD_PID")"
        keep_unfrozen
        return 0
    fi
    launcher=
    command -v setsid >/dev/null 2>&1 && launcher=setsid
    # Re-exec this file rather than inline the loop: `setsid` needs a program to
    # start, and a guard that dies with the `su -c` that launched it would stop
    # watching exactly when the app stops being talked to.
    #
    # The pid is *not* taken from `$!`. With `setsid` in front, `$!` is the
    # parent that may fork and exit at once, and a pid file pointing at a
    # wrapper is a pid file that cannot be stopped -- `cmd_guard` writes its own
    # `$$` instead, which is true whatever the launcher does.
    rm -f "$GUARD_LOG" "$GUARD_PID"
    $launcher sh "$0" guard </dev/null >"$GUARD_LOG" 2>&1 &
    n=0
    while [ "$n" -lt 20 ]; do
        guard_alive && break
        sleep 0.1
        n=$((n + 1))
    done
    if guard_alive; then
        say "GUARD_STARTED pid=$(cat "$GUARD_PID") $(tail -n 1 "$GUARD_LOG" 2>/dev/null)"
        return 0
    fi
    say 'the guard did not stay up; the app will be frozen between events'
    return 1
}

# `awdld` has exactly one fatal failure, and nothing above it notices.
#
# An error out of the packet socket is not a transient the read loop retries:
# `awdld.rs` treats it as the end of the run and exits 1. The case that produces
# it is the one the bring-up causes itself -- `wonder-ven freq` answers -EBUSY on
# a tap that is already up, `link_up` recreates the interface to get round that,
# and the netdev the AF_PACKET socket is pinned to is destroyed underneath it
# (`awdld: reading the radio failed: Network is down (os error 100)`, measured
# with `ifindex` going 286 -> 303). After that the daemon is gone for the rest of
# the boot: the tap is up, the app looks like it is listening, and the phone is
# invisible to every peer at once.
#
# This loop is the only thing still running at that moment, so it is where the
# second chance has to live. Bounded on purpose: a daemon that dies because there
# is nothing to bind to will die again, and a guard that respawns it every two
# seconds turns one broken boot into a fork bomb with a log. The budget is five
# per boot, not five in a row -- it is deliberately not reset by a successful
# revive, because a counter that resets itself cannot tell "the link hiccuped
# once" from "the interface is being recreated in a loop".
DAEMON_REVIVE_MAX=5
revive_daemon() {
    pidof awdld >/dev/null 2>&1 && return 0
    # Nothing to revive against: `stop` ran, the phone rebooted, or the stack was
    # never built. The interface is the test, not the pid file -- `stop` removes
    # it first, so a link that is already down cannot be resurrected into one.
    [ -e "$PCI/wondertap0" ] || return 0
    same_boot "$STATE/stack-boot" || return 0
    # Not onto a vif outside its IBSS: the tunnel would read as a link that is up, and nothing
    # would rebuild it. Without a daemon the app's next need wakes the stack, and that wake
    # rebuilds the link. Said once for as long as it lasts.
    if ! grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null; then
        if [ "${revive_unjoined:-0}" = 0 ]; then
            say "DAEMON_REVIVE_SKIPPED $AWDL_IF is not joined to its IBSS; no daemon is revived onto it (the next wake rebuilds the link)"
            revive_unjoined=1
        fi
        return 0
    fi
    revive_unjoined=0
    if [ "$revive_n" -ge "$DAEMON_REVIVE_MAX" ]; then
        # Said once. Repeating it every tick would bury the line that matters --
        # and the daemon's own reason is still on the last line of its log.
        if [ "$revive_n" -eq "$DAEMON_REVIVE_MAX" ]; then
            say "DAEMON_REVIVE_GAVEUP tries=$revive_n why=$(tail -n 1 "$STATE/awdld.log" 2>/dev/null)"
            note_fault awdld-gaveup
        fi
        revive_n=$((revive_n + 1))
        return 0
    fi
    # Before start_daemon: it truncates awdld.log, and the dead daemon's last words
    # are what the slip is for.
    note_fault awdld-revive
    revive_n=$((revive_n + 1))
    say "DAEMON_REVIVE try=$revive_n the link is up and nothing is reading it"
    if start_daemon ''; then
        say "DAEMON_REVIVED pid=$DAEMON_PID tun=$DAEMON_TUN"
        # The receipt in `files/stack-state` names the pid it was published for,
        # and the app reads it to decide whether the stack is up. Left alone it
        # goes on naming the daemon that died, which is the one thing the app
        # cannot check for itself -- it has no business calling `pidof`.
        boot_receipt 0
    else
        say "DAEMON_REVIVE failed: $(tail -n 1 "$STATE/awdld.log" 2>/dev/null)"
    fi
}

# The loop itself.
#
# Its lifetime is the person's intent, not the stack's. While `receive.manual` is
# true the app has to stay schedulable -- that is the whole function -- and when it
# goes false there is nothing left worth a wake-up, so the loop ends and the phone
# gets its idle back. The three minutes of patience before it ends are deliberate:
# the tile is a one-second switch, and the documented way to use this is to turn it
# off, look at the iPhone, turn it back on. A guard that left on the first `false`
# would reopen the hole it was written to close, and would do it silently.
#
# The cadence is two seconds for the first minute, twenty after. Two is not a
# re-assertion rate: the move is sticky (measured -- one `echo <pid> >
# cgroup.procs` and then five minutes with not a single HANS line for the uid,
# utime advancing all the while), so what the loop actually watches for is the app
# being *replaced* by a new pid: systemui rebinding the tile, an update, a
# `force-stop` and relaunch. Twenty seconds is still well inside the time it takes
# a person to walk to the other phone and conclude this one is missing.
revive_link() {
    same_boot "$STATE/stack-boot" || return 0
    [ -e "$PCI/$AWDL_IF" ] && return 0
    [ "$revive_n" -ge "$DAEMON_REVIVE_MAX" ] && return 0
    revive_n=$((revive_n + 1))
    say "GUARD_LINK_MISSING $AWDL_IF absent while listening (attempt $revive_n/$DAEMON_REVIVE_MAX); running boot under the unattended rules"
    _bname=$(cat "$STATE/boot-name" 2>/dev/null || true)
    # GUARD_BOOT: the boot rebuilds the link of the loaded drivers; a reload (the rebind a link_up
    # refusal asks for) only under the app's restart's rules -- this boot's one, never under the
    # crash guard, the guard armed around the load -- and never an update (unattended_restart).
    GUARD_BOOT=1 sh "$0" boot "$_bname" || true
}

cmd_guard() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    echo $$ > "$GUARD_PID"
    born=$(date +%s)
    quiet=
    revive_n=0
    while :; do
        if ! app_installed; then
            say 'GUARD_EXIT app uninstalled; stopping awdld'
            stop_daemon || true
            break
        fi
        if [ -e "$STATE/stack-sleeping" ]; then
            say 'GUARD_EXIT stack is sleeping (zero-poll power save)'
            break
        fi
        if stop_failed_this_boot; then
            say 'GUARD_EXIT the driver could not stop its link; nothing is revived until a restart'
            break
        fi
        if ! app_data_readable; then
            # Installed, its data still locked (before the first unlock): nothing below
            # can be read yet, and none of it is wrong. Look again shortly.
            sleep 2
            continue
        fi
        if [ -e "$STATE/boot-running" ]; then
            _bpid=$(cat "$STATE/boot-running" 2>/dev/null || true)
            if [ -n "$_bpid" ] && kill -0 "$_bpid" 2>/dev/null; then
                sleep 2
                continue
            fi
            rm -f "$STATE/boot-running" 2>/dev/null || true
        fi
        # 别的入口正拿着驱动栈锁（装/卸驱动、休眠/唤醒）时，这一轮什么都不做：它们会自己把
        # wonder0 和 awdld 收拾好，这里再 revive 只会叠出第二套换驱动（例如卸载拆掉 wonder0
        # 的那几秒里，revive_link 会当成链路丢了去跑 boot）。
        if [ -n "$(stack_lock_holder)" ]; then
            sleep 2
            continue
        fi
        now=$(date +%s)
        if listening; then
            quiet=
            # A foreground app is out of the freezer's reach anyway; skipping here
            # saves a `cat` of /proc per pid for an answer already known. Skipping
            # only this tick, never the loop: "in front now" says nothing about the
            # next tick, and whoever presses home does not come back to warn us.
            [ -e "$FRONT_FLAG" ] || keep_unfrozen
            # Wi-Fi 开关/HAL 重建 wiphy 会把 wonder0 清掉，而旧 awdld 可能仍活着狂刷 txerr；
            # 先于 revive_daemon 检查 wonder0 是否存在，缺失时触发 boot（含 EOPNOTSUPP 自动重绑）。
            revive_link
            # After the unfreeze, because the revive blocks for as long as it
            # takes to get a pid and a tunnel -- up to 30 s in the bad case, which
            # is 30 s of the app being freezable if this ran the other way round.
            revive_daemon
            ensure_tun_route
            # 最后再看一眼进程还在不在：前两步都假定它还在（unfreeze 要 pid，
            # revive_daemon 拉的是守护进程），而人被划掉之后这两步都无事可做。
            revive_app
        else
            [ -n "$quiet" ] || quiet=$now
            if [ $((now - quiet)) -ge 180 ]; then
                say "GUARD_EXIT receive.manual has been off for $((now - quiet)) s"
                break
            fi
        fi
        # 进程不在时每 3 秒看一次，而不是 20 秒。
        #
        # 3 秒不是拍出来的：人被划掉之后再发文件，等的就是这一段。20 秒的轮询意味着
        # 「AirDrop 开着，但对面发过来要等半分钟」——实测比杀进程本身还让人以为坏了。
        # 代价只是多几次 pidof（读 /proc，微秒级），而这段时间本来也只在异常态。
        if ! pidof "$APP" >/dev/null 2>&1; then
            sleep 3
        elif [ $((now - born)) -lt 60 ]; then
            sleep 2
        else
            sleep 20
        fi
    done
    # Only if the file still names us: a newer guard may have claimed it while this
    # one was on its way out, and deleting its pid would leave an orphan nobody can
    # stop.
    [ "$(cat "$GUARD_PID" 2>/dev/null)" = "$$" ] && rm -f "$GUARD_PID"
    return 0
}

# `guard`, as the app asks for it: start the loop if it is not already there.
#
# A second verb because the loop and the request for it are different things. The
# app calls this the moment the person turns listening on, and `boot` is the wrong
# trigger for that: building the stack and wanting to receive are two separate
# presses, in either order. The common one is boot first, tile second -- and a
# guard started by `boot` would read `receive.manual` false, wait out its three
# minutes and leave before the person ever reached the tile.
cmd_watch() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    start_guard
}

# Where the answer goes: the app's own directory, next to `radio-share` and
# `radio-state`, because that is the one place this process and the app already
# agree on.
#
# Ownership is what makes it readable, not the path. Root writing into the app's
# directory leaves root as the owner with 0600, and a receipt the caller cannot
# open is indistinguishable from one that was never written -- the same failure
# the daemon's request file had before it was chowned, measured twice.
#
# Replaced atomically for the reader's sake: the app polls this file, and half a
# line is worse than the previous answer.
publish() {
    PUBLISH_LINE=$1
    if [ -n "${STATE:-}" ] && [ -d "$STATE" ]; then
        printf '%s\n' "$PUBLISH_LINE" > "$STATE/stack-state.new" 2>/dev/null \
            && chmod 0644 "$STATE/stack-state.new" 2>/dev/null \
            && mv -f "$STATE/stack-state.new" "$STATE/stack-state" 2>/dev/null || true
    fi
    dir=$(app_dir)
    [ -d "$dir" ] || { say "PUBLISH $PUBLISH_LINE (no $dir to write into; saved to $STATE/stack-state)"; return 1; }
    printf '%s\n' "$PUBLISH_LINE" > "$dir/stack-state.new" \
        || { say "PUBLISH $PUBLISH_LINE (cannot write $dir/stack-state.new)"; return 1; }
    uid=$(app_uid)
    [ -n "$uid" ] && chown "$uid" "$dir/stack-state.new" 2>/dev/null
    chmod 0644 "$dir/stack-state.new" 2>/dev/null
    mv -f "$dir/stack-state.new" "$dir/stack-state" \
        || { say "PUBLISH $PUBLISH_LINE (cannot rename into place)"; return 1; }
    say "PUBLISHED $dir/stack-state <- $PUBLISH_LINE"
}

# The receipt withdrawn: in this run's state and in the app's files (when they can be written).
unpublish_receipt() {
    rm -f "$STATE/stack-state" "$STATE/stack-state.new" 2>/dev/null
    _ur_dir=$(app_dir)
    [ -d "$_ur_dir" ] && rm -f "$_ur_dir/stack-state" "$_ur_dir/stack-state.new" 2>/dev/null
    say 'RECEIPT_CLEARED no stack of this boot is left'
}

# A fault slip for the app's crash reporter (crash/CrashReporter.java in the app).
#
# The daemon dying under a live link is the one failure nobody else sees: it is not
# the app's process, so it never shows up in the app's exit reasons, and the guard
# quietly restarts it. The slip is a `key=value` head, `---`, then the tail of
# `awdld.log` (a Rust panic prints its message there). The app reads it at its next
# start or driver operation, redacts it, uploads it if the person left crash
# reports on, and deletes it either way.
#
# Written into the app's own files dir and chowned like the receipt, for the same
# reason: a root-owned 0600 file the app cannot open was never written. Capped at
# ten slips so a daemon dying in a loop cannot fill the app's storage.
note_fault() {
    _fk=$1
    _fhead=${2:-}
    _fbody=${3:-}
    _fdir=$(app_dir)
    [ -d "$_fdir" ] || return 0
    _fn=$(ls "$_fdir" 2>/dev/null | grep -c '^fault-')
    [ "${_fn:-0}" -ge 10 ] && return 0
    _ff="$_fdir/fault-$(date +%s)-$$-$_fk.txt"
    {
        echo "kind=$_fk"
        echo "boot=$(boot_short)"
        if [ -n "$_fhead" ]; then
            printf '%s\n' "$_fhead"
        else
            echo "revive_n=${revive_n:-0}"
        fi
        echo '---'
        # A slip that brings its own lines carries only those (driver-stop-failed: a few
        # kernel lines, nothing else); the daemon's slips carry its log.
        if [ -n "$_fbody" ]; then
            printf '%s\n' "$_fbody"
        else
            tail -n 60 "$STATE/awdld.log" 2>/dev/null
        fi
    } > "$_ff.new" 2>/dev/null || { rm -f "$_ff.new"; return 0; }
    _fu=$(app_uid)
    [ -n "$_fu" ] && chown "$_fu" "$_ff.new" 2>/dev/null
    chmod 0644 "$_ff.new" 2>/dev/null
    mv -f "$_ff.new" "$_ff" 2>/dev/null || rm -f "$_ff.new"
}

# The receipt itself.
#
# The first word is derived, never asserted: `stack up` requires the vif to exist
# *and* the daemon to have said `TUN_READY`. Drivers in place with no link is
# `stack partial`, which is a different sentence and a different next step than
# both `stack up` and `stack failed` -- collapsing it into either one is how a
# screen ends up saying "done" over a phone that cannot be seen.
#
# The second word is the boot the receipt belongs to, and it is there because the
# receipt outlives the thing it describes. `files/stack-state` is an ordinary file
# in the app's data directory; nothing clears it at shutdown, so after a reboot it
# still names the previous run's `daemon=` pid and the app has no way to tell that
# pid is a corpse. The app compares this word against its own boot id and demotes
# the line to "last boot" instead of saying ready.
boot_receipt() {
    rc=$1
    stage=${2:-unknown}
    detail=${3:-}
    boot=$(boot_short)
    if [ "$rc" != 0 ]; then
        line="stack failed boot=$boot rc=$rc stage=$stage${detail:+ detail=$detail}"
    else
        if [ -e "$PCI/$AWDL_IF" ]; then iface=$AWDL_IF; else iface=absent; fi
        ll=$(link_local_for "$AWDL_IF" 2>/dev/null)
        if [ "$iface" = "$AWDL_IF" ] && [ "$DAEMON_TUN" = up ]; then
            word='stack up'
        else
            word='stack partial'
        fi
        line="$word boot=$boot iface=$iface freq=$(cat "$BASE/link-freq" 2>/dev/null || echo '?') ll=${ll:-none} wifi=$(wifi_state || echo unknown) daemon=${DAEMON_PID:-none} tun=${DAEMON_TUN:-absent}"
    fi
    say "BOOT_RESULT $line"
    publish "$line"
    # Rate switching is now handled natively inside `awdld` (--wonder-ven) with zero
    # shell fork/exec overhead. Clean up any legacy external `ratewatch` loop if present.
    pkill -f "[a]wdl-stack.sh ratewatch" 2>/dev/null || true
}

# `start`, for the app to run on itself.
#
# The two differences from `start` are in the header. What is added here is the
# third thing a caller without a shell needs: an answer on disk, at every exit,
# including the ones that only produce a protocol number.
# Switch to the matching pack whose qca + wonder hashes are $1, and remember it.
adopt_pack_by_fp() {
    for _env in $(matching_packs); do
        _fp=$( ( . "$_env" || exit 1
                 _p=$(sha256sum "$BASE/$PACK_KO_QCA" 2>/dev/null | awk '{print $1}')
                 _w=$(sha256sum "$BASE/$PACK_KO_WONDER" 2>/dev/null | awk '{print $1}')
                 [ -n "$_p" ] && [ -n "$_w" ] && printf '%s:%s' "$_p" "$_w" ) )
        if [ -n "$_fp" ] && [ "$_fp" = "$1" ]; then
            use_pack "$_env"
            printf '%s %s\n' "$(boot_short)" "$PACK_ID" > "$STATE/pack-chosen" 2>/dev/null || true
            say "PACK_ADOPTED $PACK_ID (it is the one loaded)"
            return 0
        fi
    done
    return 1
}

ko_fingerprint() {
    _p=$(sha256sum "$BASE/$KO_QCA" 2>/dev/null | awk '{print $1}')
    _w=$(sha256sum "$BASE/$KO_WONDER" 2>/dev/null | awk '{print $1}')
    [ -n "$_p" ] && [ -n "$_w" ] && printf '%s:%s' "$_p" "$_w"
}

publish_ko_fp() {
    _fp=$(ko_fingerprint)
    [ -n "$_fp" ] || return 0
    printf '%s\n' "$_fp" > "$STATE/stack-ko-sha" 2>/dev/null || true
    _dir=$(app_dir)
    if [ -d "$_dir" ]; then
        printf '%s\n' "$_fp" > "$_dir/stack-ko-sha.new" 2>/dev/null || return 0
        _uid=$(app_uid)
        [ -n "$_uid" ] && chown "$_uid" "$_dir/stack-ko-sha.new" 2>/dev/null || true
        chmod 0644 "$_dir/stack-ko-sha.new" 2>/dev/null || true
        mv -f "$_dir/stack-ko-sha.new" "$_dir/stack-ko-sha" 2>/dev/null || true
    fi
}

clear_ko_fp() {
    rm -f "$STATE/stack-ko-sha" 2>/dev/null || true
    _dir=$(app_dir)
    [ -d "$_dir" ] && rm -f "$_dir/stack-ko-sha" 2>/dev/null || true
}

# cmd_boot's exit when a teardown inside it met a driver that could not stop: the drivers
# stay, Wi-Fi is not touched (the swap had not begun), the guard goes, the receipt says why.
boot_stop_failed() {
    stop_guard || true
    rm -f "$STATE/boot-running"
    boot_receipt "$DRIVER_STOP_RC" driver-stop "$(stop_failure_why)"
}

# A load nobody is watching: the boot autoload, or the restart the app asked for.
unattended_load() { boot_autoload || unattended_restart; }

# A reload nobody asked for here: the app's restart (BOOT_REBIND=1), or the guard's boot when
# wonder0 went missing while listening (GUARD_BOOT=1, revive_link). Both take this boot's one
# restart (rebind-done), both are refused under the crash guard (rebind_allowed), and the guard
# arms around their load. The guard's is asked only where a reload would begin: rebuilding the
# link of the loaded drivers needs no rule.
unattended_restart() { [ "${BOOT_REBIND:-}" = 1 ] || [ "${GUARD_BOOT:-}" = 1 ]; }

# The restart's stop found frames still out. Nothing was unloaded or deleted, but the daemon is
# stopped (wonder0 joined its IBSS again, or could not -- link_rejoin -- and either way the link
# the wakes could not use is not one to hand back as it stands): it is left as a sleep leaves it. The sleeping mark, so
# the guard does not revive a daemon onto a link outside the IBSS (its tunnel would read as a
# link that is up, and nothing would rebuild it). No receipt: the one there is this boot's and
# not a failure -- the wakes that asked for the restart ran under it -- so the app's next wake
# goes ahead and rebuilds the link the checked way (link_up: the feed refused on the up vif,
# wonder_down_checked, a fresh vif). Not this boot's one restart either: rebind-done is written
# only after a stop that went through, so a later one may still be asked for.
rebind_postponed() {
    date +%s > "$STATE/stack-sleeping"
    stop_guard || true
    rm -f "$STATE/boot-running"
    say 'REBIND_POSTPONED frames still with the firmware; nothing was unloaded; the stack sleeps until the next wake'
}

# The fast path's link_up met frames still out where it rebuilds the vif (the feed's retry): the
# link was not rebuilt, so this boot is no success -- no `stack up` for it -- and nothing is broken
# either: DRIVER_BUSY_RC, as for a stop or a sleep that met them ("try again in a moment"). wonder0
# joined again: the stack is left as it was before this boot (the daemon as it was, the receipt as
# it was); not joined: it sleeps until the next wake rebuilds it (link_lost_sleeps).
boot_link_busy() {
    rm -f "$STATE/boot-running"
    if [ "$LINK_KEPT" = joined ]; then
        say "BOOT_LINK_BUSY frames still with the firmware; the link was not rebuilt and is kept as it was ($AWDL_IF joined again); try again later"
        return 0
    fi
    link_lost_sleeps
}

# The same exit when the frames were still out: nothing was taken down and nothing is
# marked; a rebind of a link that is already broken waits for a later try.
boot_busy() {
    stop_guard || true
    rm -f "$STATE/boot-running"
    boot_receipt "$DRIVER_BUSY_RC" driver-busy 'frames still with the firmware; nothing changed, try again later'
}

cmd_boot() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    band_choice >/dev/null
    BOOT_NAME=${2:-}
    mkdir -p "$STATE"
    if [ -n "$BOOT_NAME" ]; then
        printf '%s' "$BOOT_NAME" > "$STATE/boot-name"
    elif [ -f "$STATE/boot-name" ]; then
        BOOT_NAME=$(cat "$STATE/boot-name" 2>/dev/null) || BOOT_NAME=
    fi
    # Nothing is loaded, swapped or brought up over a driver whose stop failed this boot.
    if stop_failure_refuses boot; then
        boot_receipt "$DRIVER_STOP_RC" driver-stop "$(stop_failure_why)"
        return "$DRIVER_STOP_RC"
    fi
    # A restart the app asked for (BOOT_REBIND=1): asked before anything here changes, and
    # answered with no receipt when it may not run, so the stack and its receipt stay as
    # they are.
    if [ "${BOOT_REBIND:-}" = 1 ]; then
        if ! rebind_allowed; then
            say "REBIND_SKIPPED $REBIND_WHY"
            return "$REBIND_SKIPPED_RC"
        fi
        say "REBIND_REQUESTED ${REBIND_REASON:-by the app}"
    fi
    # First thing, before the branch and before any driver work.
    #
    # The caller is the app, and on this ROM the caller is parked. Measured: a
    # cold `boot` took 289 s of wall time for 25 s of work, because the script
    # finished and then the app sat frozen, unable to read a pipe that already
    # had EOF on it, until something unrelated gave it a HANS window. Starting
    # the guard at the end would fix the *next* boot and leave every cold one --
    # the exact case this is for -- as slow as it was. It goes here so the
    # caller is schedulable for the whole call, not once it is over.
    rm -f "$STATE/stack-sleeping"
    start_guard || true
    # 建链/换驱动期间置位 boot-running，防止后台 guard 在 wonder0 尚未重建完成时抢先拉起僵尸 awdld。
    echo $$ > "$STATE/boot-running"
    # EXIT 时连同驱动栈锁一起放（`exit` 回不到 `locked` 里）；收到 HUP/INT/TERM 时
    # 清理 boot-running 并放锁后按标准信号码退出，避免删掉标记后继续执行。
    trap 'rm -f "$STATE/boot-running"; stack_unlock' EXIT
    trap 'rm -f "$STATE/boot-running"; stack_unlock; exit 129' HUP
    trap 'rm -f "$STATE/boot-running"; stack_unlock; exit 130' INT
    trap 'rm -f "$STATE/boot-running"; stack_unlock; exit 143' TERM
    RECOVER_WIFI=
    # If early-boot module `service.sh` already swapped the driver stack in this boot
    # (recording markers under `/data/adb/modules/opairdrop_boot/payload/state`), adopt
    # those markers into the current `$STATE` so the post-unlock app boot takes the fast
    # already-swapped path instead of misidentifying live modules as LEGACY_STACK_DETECTED.
    _mod_state="$BOOT_MODULE_PAYLOAD/state"
    if ! same_boot "$STATE/stack-boot" && [ "$STATE" != "$_mod_state" ] \
        && same_boot "$_mod_state/stack-boot"; then
        # Not one left over from an earlier boot when the module's script did not write it.
        rm -f "$STATE/wifi-stack"
        for _mf in stack-boot mac-swapped qca-swapped provider-added stock-wonder-removed stock-mac-path stock-qca-path stock-wonder-path stack-ko-sha wifi-before wifi-stack pack-chosen; do
            [ -f "$_mod_state/$_mf" ] && cp -f "$_mod_state/$_mf" "$STATE/$_mf" 2>/dev/null || true
        done
        say "ADOPTED_BOOT_MODULE_STATE from=$_mod_state"
    fi
    if same_boot "$STATE/stack-boot"; then
        _cur_fp=$(cat "$STATE/stack-ko-sha" 2>/dev/null || cat "$(app_dir)/stack-ko-sha" 2>/dev/null || true)
        _new_fp=$(ko_fingerprint || true)
        # The loaded stack may be another candidate than the first match (chosen by an
        # earlier run's preflight, possibly the boot module's): that is not an update.
        if [ -n "$_cur_fp" ] && [ "$_cur_fp" != "$_new_fp" ] && adopt_pack_by_fp "$_cur_fp"; then
            _new_fp=$_cur_fp
        fi
        if [ -n "$_new_fp" ] && [ "$_cur_fp" != "$_new_fp" ] && [ "${GUARD_BOOT:-}" = 1 ]; then
            # Never from the guard: an update is a person's (the page) or the next boot's.
            say "GUARD_BOOT_KEEPS_DRIVERS loaded=${_cur_fp:-legacy} target=$_new_fp; the guard only rebuilds the link of the loaded drivers"
            _new_fp=$_cur_fp
        fi
        if [ -n "$_new_fp" ] && [ "$_cur_fp" != "$_new_fp" ]; then
            wifi_recover_value
            say "DRIVER_UPDATE_DETECTED loaded=${_cur_fp:-legacy} target=$_new_fp; swapping to new kernel modules (wifi=$RECOVER_WIFI)"
            stop_daemon || true
            link_teardown "$STOP_DRAIN_TRIES_STOP"
            case $? in
                0) ;;
                "$DRIVER_BUSY_RC")
                    if [ "${BOOT_REBIND:-}" = 1 ]; then
                        # The app's restart of a broken link: left asleep, as any postponed one.
                        rebind_postponed
                    else
                        # The old stack stays as it was; the update waits for a later try.
                        rm -f "$STATE/boot-running"
                        stack_kept_running
                    fi
                    return "$DRIVER_BUSY_RC"
                    ;;
                *)
                    boot_stop_failed
                    return "$DRIVER_STOP_RC"
                    ;;
            esac
            # The stop went through: a restart the app asked for is this boot's one, whether it
            # rebuilds the stack it had or, as here, the update's.
            [ "${BOOT_REBIND:-}" = 1 ] && mark rebind-done
            echo 0 > "$STATE/wifi-before"
            restore_drivers || true
            rm -f "$STATE/stack-boot" "$STATE/stack-sleeping"
            clear_ko_fp
        else
            # Already swapped in this boot with matching kernel modules. Try fast link recovery.
            say 'stack already swapped this boot'
            freezer_off || true
            had_vif=0
            [ -e "$PCI/$AWDL_IF" ] && had_vif=1
            _rebind_why=
            if [ "${BOOT_REBIND:-}" = 1 ]; then
                # No link_up first: the wakes that asked for this have just run it, twice.
                _rebind_why="restart asked for (${REBIND_REASON:-by the app})"
            else
                LINK_UP_MAX_TRIES=2
                link_up
                _fp_rc=$?
                if [ "$_fp_rc" = 0 ]; then
                    LINK_UP_MAX_TRIES=
                    if [ "$had_vif" = 0 ]; then
                        stop_daemon || true
                    fi
                    DAEMON_PID=
                    DAEMON_TUN=absent
                    start_daemon "$BOOT_NAME" || true
                    ensure_tun_route || true
                    rm -f "$STATE/boot-running"
                    clear_wake_failure
                    boot_receipt 0
                    return 0
                fi
                LINK_UP_MAX_TRIES=
                if stop_failed_this_boot; then
                    boot_stop_failed
                    return "$DRIVER_STOP_RC"
                fi
                if [ "$_fp_rc" = "$DRIVER_BUSY_RC" ]; then
                    boot_link_busy
                    return "$DRIVER_BUSY_RC"
                fi
                # link_up 的每个失败出口都写了 LINK_UP_ERR。这里列的都是接口或驱动本身起不来，
                # 只能整套重绑；空串兜住将来新加却忘了写原因的出口，日志如实写 unknown。
                case "$LINK_UP_ERR" in
                    *'Operation not supported'*|*'Invalid argument'*|*'No such device'*|*'wonder'*|*'interface add failed'*|*'freq 80 refused'*|'')
                        _rebind_why="link_up failed (${LINK_UP_ERR:-unknown})" ;;
                esac
            fi
            case "$_rebind_why" in
                ?*)
                    # The app's restart asked before anything changed; the guard's here, where its
                    # reload would begin. Refused: nothing changed, no receipt.
                    if [ "${GUARD_BOOT:-}" = 1 ] && ! rebind_allowed; then
                        say "REBIND_SKIPPED $REBIND_WHY (the guard's boot: $_rebind_why; the link is left as it is)"
                        rm -f "$STATE/boot-running"
                        return "$REBIND_SKIPPED_RC"
                    fi
                    [ "${GUARD_BOOT:-}" = 1 ] && say "REBIND_REQUESTED by the guard ($_rebind_why)"
                    wifi_recover_value
                    say "$_rebind_why; rebinding full driver stack (wifi=$RECOVER_WIFI)"
                    stop_daemon || true
                    link_teardown "$STOP_DRAIN_TRIES_STOP"
                    case $? in
                        0) ;;
                        "$DRIVER_BUSY_RC") if unattended_restart; then rebind_postponed; else boot_busy; fi; return "$DRIVER_BUSY_RC" ;;
                        *) boot_stop_failed; return "$DRIVER_STOP_RC" ;;
                    esac
                    # The stop went through: from here on this boot's one restart is used.
                    unattended_restart && mark rebind-done
                    echo 0 > "$STATE/wifi-before"
                    restore_drivers || true
                    rm -f "$STATE/stack-boot" "$STATE/stack-sleeping"
                    clear_ko_fp
                    ;;
                *)
                    if [ "$had_vif" = 0 ]; then
                        stop_daemon || true
                    fi
                    DAEMON_PID=
                    DAEMON_TUN=absent
                    start_daemon "$BOOT_NAME" || true
                    ensure_tun_route || true
                    rm -f "$STATE/boot-running"
                    boot_receipt 0
                    return 0
                    ;;
            esac
        fi
    fi

    # Before the cold path below may unload a live wonder: if it is a third party's,
    # it is not ours to unload.
    if ! check_conflicting_modules; then
        wifi_back_after_refusal
        stop_guard || true
        rm -f "$STATE/boot-running"
        boot_receipt "$PREFLIGHT_RC" preflight "$PREFLIGHT_DETAIL"
        return "$PREFLIGHT_RC"
    fi

    # Cold path. If `wonder` or `opairshare_wonder_provider` is already loaded without a
    # marker in the current `$STATE` (e.g., upgrading directly from v1.0.0 whose state lived
    # in `/data/local/tmp/opairdrop/state`), cleanly unload the legacy stack first instead of
    # failing with rc=3.
    if our_wonder_loaded || loaded opairshare_wonder_provider; then
        [ -n "$RECOVER_WIFI" ] || RECOVER_WIFI=$(wifi_state 2>/dev/null || echo 1)
        say "LEGACY_STACK_DETECTED live modules without current-dir marker; unloading before swap (wifi=$RECOVER_WIFI)"
        stop_daemon || true
        pkill -f "[a]wdl-stack.sh ratewatch" 2>/dev/null || true
        link_teardown "$STOP_DRAIN_TRIES_STOP"
        case $? in
            0) ;;
            "$DRIVER_BUSY_RC") boot_busy; return "$DRIVER_BUSY_RC" ;;
            *) boot_stop_failed; return "$DRIVER_STOP_RC" ;;
        esac
        echo 0 > "$STATE/wifi-before"
        restore_drivers || true
        rm -f "$STATE/stack-boot" "$STATE/stack-sleeping"
        clear_ko_fp
    fi
    for m in wonder opairshare_wonder_provider; do
        if [ "$m" = wonder ] && ! our_wonder_loaded; then continue; fi
        if loaded "$m"; then
            say "unexpected live module $m; a stack is up without a marker for this boot"
            wifi_back_after_refusal
            boot_receipt 3 precondition "module $m is live and there is no marker for this boot"
            return 3
        fi
    done

    # The boot autoload's crash guard: a boot that went down right after the last autoload
    # does not load again (see "Crash guard" above). Not a failure, so no receipt.
    if boot_autoload && ! crash_guard_check; then
        say "AUTOLOAD_SKIPPED $CRASH_GUARD_WHY"
        wifi_back_after_refusal
        stop_guard || true
        rm -f "$STATE/boot-running"
        return 25
    fi

    if ! preflight_check; then
        wifi_back_after_refusal
        stop_guard || true
        rm -f "$STATE/boot-running"
        if [ "$PREFLIGHT_RC" = 25 ]; then
            say "AUTOLOAD_SKIPPED $PREFLIGHT_DETAIL"
            return 25
        fi
        boot_receipt "$PREFLIGHT_RC" preflight "$PREFLIGHT_DETAIL"
        return "$PREFLIGHT_RC"
    fi

    if [ -n "$RECOVER_WIFI" ]; then
        wifi_before=$RECOVER_WIFI
    else
        wifi_before=$(wifi_state) || {
            say 'cannot read Wi-Fi state'
            stop_guard || true
            rm -f "$STATE/boot-running"
            boot_receipt 2 wifi 'cannot read the Wi-Fi state'
            return 2
        }
    fi
    echo "$wifi_before" > "$STATE/wifi-before"
    mark stack-boot
    say "WIFI_BEFORE=$wifi_before"

    # Before the radio goes away, because this is the only step that depends on
    # a process outside this script staying schedulable -- see `freezer_off`.
    # A failure here is reported but not fatal: the drivers can still come up,
    # and the app should get its receipt rather than a silent no-op.
    freezer_off || true

    # Not `am force-stop com.oshare.airdrop`: that is the caller. `awdld` is what
    # holds the interfaces, and it is exactly what the swap needs gone.
    stop_daemon || true
    svc wifi disable
    wifi_stack_set 0
    wifi_wait 0 || {
        rm -f "$STATE/stack-boot" "$STATE/stack-sleeping" "$STATE/boot-running"
        # Restore Wi-Fi, freezer policy, and guard cleanly before bailing out.
        if [ "$wifi_before" = 1 ]; then
            svc wifi enable || true
        fi
        wifi_stack_set "$wifi_before"
        freezer_restore || true
        stop_guard || true
        say 'Wi-Fi did not disable'
        boot_receipt 4 wifi 'Wi-Fi did not disable'
        return 4
    }

    # Same reason as in `cmd_start`: `if ! load_stack` would report rc=0.
    # An unattended load arms the crash guard: the boot autoload's, and the restart the app asks
    # for (BOOT_REBIND) -- a panic inside it is then recorded, and the next boot's autoload held.
    unattended_load && crash_guard_arm
    _dm_t0=$(dmesg_now)
    load_stack
    rc=$?
    if [ "$rc" != 0 ]; then
        # The ordinary way to fail: the factory driver goes back, nothing crashed.
        unattended_load && crash_guard_disarm
        say "DRIVER_SWAP_FAILED rc=$rc"
        _why=$(module_refusal "$_dm_t0")
        [ -n "$_why" ] && say "DRIVER_REFUSED $_why"
        dump_driver_diag || true
        restore_drivers || true
        rm -f "$STATE/stack-boot" "$STATE/stack-sleeping" "$STATE/boot-running"
        if [ "$wifi_before" = 1 ]; then
            svc wifi enable || true
        fi
        wifi_stack_set "$wifi_before"
        freezer_restore || true
        stop_guard || true
        boot_receipt "$rc" driver-swap "$(swap_failure_detail "$rc" "$_dm_t0")"
        return "$rc"
    fi

    # Link first, HAL second; see the note in `cmd_start` for why the order is
    # not what fixes this and the retry inside `link_up` is.
    link_up
    _bt_lk=$?
    [ "$_bt_lk" = 0 ] || say 'link did not come up; the receipt will say iface=absent'
    resume_hal || true
    choose_radio "$wifi_before"
    if [ "$_bt_lk" = "$DRIVER_STOP_RC" ]; then
        # The driver kept a failed start (start_failure_retained): the boot is marked as after a
        # failed stop. The drivers stay loaded and Wi-Fi is back on them; no daemon, no install
        # record (the link never came up). The load itself did not crash: the guard holds as
        # after any load that stayed up.
        unattended_load && crash_guard_hold
        boot_stop_failed
        return "$DRIVER_STOP_RC"
    fi
    # 冷启动刚重建了全新 wonder0（新 ifindex / 新 MAC），启动前强制清掉任何残留僵尸 awdld。
    stop_daemon || true
    start_daemon "$BOOT_NAME" || say 'the daemon did not start; the receipt says what it said'
    rm -f "$STATE/boot-running"
    publish_ko_fp || true
    dump_radio_snapshot || true
    # A pack a person installed, with the link up: it is now known to load on this kernel
    # and system build, and the boot autoload may take it (`install_recorded`).
    if ! boot_autoload && [ -e "$PCI/$AWDL_IF" ]; then
        record_install
    fi
    [ -e "$PCI/$AWDL_IF" ] && clear_wake_failure
    boot_receipt 0
    if unattended_load; then
        crash_guard_hold
    fi
    return 0
}

# Runtime radio sharing -- the two states the switch on the app's feature page
# toggles between.
#
# These are deliberately not `start`/`stop`. `start` may swap drivers and its
# first act is `am force-stop com.oshare.airdrop`, which from inside that app
# would be suicide; toggling sharing has to be safe while `awdld` is live and the
# tunnel is carrying frames. That is exactly what was measured on 2026-11-14,
# one daemon and one peer, `ping6 -c 20 -i 0.2 fe80::...%awdltun0`:
#
#   exclusive, Wi-Fi off                   20/20,  0% loss, min 38 ms, rx=96p
#   share, `svc wifi enable`, STA on 5220  11/20, 45% loss, min 27 ms, rx=133p
#   exclusive again                        20/20,  0% loss, min 6.4 ms, rx=181p
#
# Nothing was rebuilt across those three: tap ifindex stayed 141, `awdld` stayed
# on the same pid, the tunnel never went down, and STAT never printed a `!`. So
# sharing costs coexistence and nothing else.
#
# The 45% is not a property of sharing, it is a property of one channel pair: the
# STA sat on 5220 while AWDL was on 149. Which channel it sits on is decided by
# the AP and it is sticky -- the same test run again later landed on 149 ten times
# out of ten (`sta=5745`), and there the loss was around 10%. That is why nothing
# in the UI quotes a percentage: the receipt prints `sta=` in MHz instead, which
# is the one number that predicts how bad it will be, and the feature page's
# sentence says only that some packets are lost, not how many.
#
# ---------------------------------------------------------------------------
# Where the request lives, and why it moved
#
# It used to be `$STATE/radio-share`, under root's private tree. That was fine
# while the script was the only reader, and became a bug the moment `awdld` grew
# a control channel: the app writes `/data/data/$APP/files/radio-share` and the
# daemon polls *that* file, with an owner check. Two files, two writers, one
# radio -- and the app's switch would have been the one silently losing.
#
# So there is now exactly one file, in the app's directory, and three parties
# around it:
#
#   app    writes it (uid 10415)          the switch on the feature page
#   script writes it, then chowns it      this file, for ops and for testing
#   awdld  reads it, runs `svc wifi`,     the only process that acts on it
#          writes `radio-state`
#
# The ownership check on the daemon's side is what makes the `chown` below load
# bearing rather than tidy. Root writing into the app's directory leaves root as
# the owner, and a request the daemon is right to ignore looks exactly like a
# request nobody answered: no error, no log line, just a switch that does not
# move. Measured, twice, before the chown was added.
#
# What that buys is a receipt. `radio-state` is written by the process that did
# the work, after the work is visible in the world -- `share confirmed sta=5745`
# is printed only once the station has a channel, not when `svc wifi enable`
# returned. That is a stronger statement than the old `wifi_wait`, which declared
# success 1.1 s before the association existed.
radio_want() {
    # The same file the daemon reads, asked before the daemon exists. `start`
    # needs the answer to know whether to wait for an association, and it runs
    # while the app is force-stopped.
    want=$(cat "$(ctl_req)" 2>/dev/null)
    case "$want" in
        share|exclusive) echo "$want" ;;
        *) echo share ;;
    esac
}

radio_state_line() {
    # The server's own words, or a statement that there is no server. Never
    # `unknown`: a phone with no receipt still has a preference on disk, and that
    # is the one thing the operator can still act on.
    ack=$(cat "$(ctl_ack)" 2>/dev/null)
    [ -n "$ack" ] || ack="$(radio_want) unconfirmed"
    printf '%s' "$ack"
}

# The pid of an `awdld` that is watching the control directory, if there is one.
#
# Read from `cmdline` rather than inferred from the name. An `awdld` started
# without `--ctl` is precisely the process that will not read the request, and
# treating it as the driver would produce a switch that writes a file and waits
# 25 s for an answer that was never coming.
ctl_daemon() {
    for pid in $(pidof awdld 2>/dev/null); do
        if proc_cmdline "$pid" | grep -q -- '--ctl'; then
            echo "$pid"
            return 0
        fi
    done
    return 1
}

# Ask for a radio state, and let whoever is actually driving the radio reach it.
#
# Two processes can be driving it. Normally `awdld --ctl` is: it polls this file
# four times a second, runs `svc wifi`, and writes `radio-state` when the state
# it asked for really exists. Before the first `start` there is no daemon at all,
# and a request that only wrote a file would be a switch that reports moving and
# does not -- the one failure this page must not have.
#
# So: write the file, then find out who is listening. If it is the daemon, wait
# for its verdict instead of judging the radio here -- it is the process that
# knows whether the station ever associated. If nobody is listening, do what it
# would have done. The two paths cannot fight, because both ask for the same
# state and `svc wifi enable` twice is `svc wifi enable` once.
radio_request() {
    # `ASK` and not `want`, because `wifi_wait` assigns `want` and shell functions
    # have no locals: the first version of this printed `RADIO_REQUEST 0
    # result=confirmed`, having handed `exclusive` to `wifi_wait 0` and got the
    # target back in its own variable. The file's habit -- uppercase for what
    # crosses a call, lowercase for what stays inside one -- is load bearing.
    ASK=$1
    case "$ASK" in
        share|exclusive) ;;
        *) say "radio_request: '$ASK' is not a radio state"; return 2 ;;
    esac

    req=$(ctl_req)
    ack=$(ctl_ack)
    uid=$(app_uid)

    if [ -z "$uid" ]; then
        # No app means no control file and nobody polling one. Recorded rather
        # than fatal: the radio can still be switched, just not on behalf of a
        # switch that does not exist yet.
        say "no /data/data/$APP on this phone; the radio will be switched here"
    else
        printf '%s\n' "$ASK" > "$req" || { say "cannot write $req"; return 4; }
        chown "$uid" "$req" || { say "cannot give $req to uid $uid"; return 4; }
        chmod 0600 "$req" 2>/dev/null
    fi

    pid=
    [ -n "$uid" ] && pid=$(ctl_daemon)

    if [ -n "$pid" ]; then
        # `pending` is a phase, not an answer, so keep reading until it ends. The
        # daemon's own limits are 5 s to go off and 20 s to associate; this waits
        # past both and then reports whatever it last said, because a timeout
        # here is the daemon's problem to explain, not this script's to paper
        # over with a second guess.
        settled=$(cat "$ack" 2>/dev/null)
        n=0
        while [ "$n" -lt 25 ]; do
            case "$settled" in
                "$ASK confirmed"*|"$ASK failed"*) break ;;
            esac
            sleep 1
            settled=$(cat "$ack" 2>/dev/null)
            n=$((n + 1))
        done
        case "$settled" in
            "$ASK confirmed"*)
                say "RADIO_REQUEST $ASK result=confirmed source=daemon pid=$pid word='$settled'"
                ;;
            "$ASK failed"*)
                say "RADIO_REQUEST $ASK result=failed source=daemon pid=$pid word='$settled'"
                return 1
                ;;
            *)
                say "RADIO_REQUEST $ASK result=timeout source=daemon pid=$pid word='${settled:-no-receipt}'"
                return 1
                ;;
        esac
        # Said once per switch because it is repeatedly mistaken for a fault:
        # the loss that comes with `share` is coexistence on one radio, not a
        # broken link, and nothing in the log will ever show a teardown.
        [ "$ASK" = share ] && say 'note: the loss while sharing is coexistence, not a link failure'
        return 0
    fi

    # Nobody is watching. The file above is still written, so the next `awdld`
    # starts on this preference rather than undoing it a minute later.
    #
    # The sentences here are the daemon's sentences, word for word, because the
    # app reads this file and cannot tell which process wrote it. In particular
    # `share confirmed` means "the station has a channel" and not "the radio is
    # on": on is not associated, the difference is the 45% measured in the header
    # of this file, and `wifi_wait` only answers the first question. So the
    # channel is looked for before the word is used.
    wifi_settle_before
    case "$ASK" in
        exclusive)
            svc wifi disable
            wifi_stack_set 0
            if wifi_wait 0; then
                verdict='exclusive confirmed'
                rc=0
            else
                verdict='exclusive failed wi-fi still on'
                rc=1
            fi
            ;;
        share)
            svc wifi enable
            wifi_stack_set 1
            if ! wifi_wait 1; then
                verdict='share failed wi-fi did not turn on'
                rc=1
            else
                # Twenty seconds, the daemon's own limit. A station that is slow
                # to associate is not a failure; one that never does is the case
                # that has to be reported rather than papered over.
                mhz=
                n=0
                while [ "$n" -lt 20 ]; do
                    mhz=$(sta_freq 2>/dev/null)
                    [ -n "$mhz" ] && break
                    sleep 1
                    n=$((n + 1))
                done
                if [ -n "$mhz" ]; then
                    verdict="share confirmed sta=$mhz"
                    rc=0
                else
                    verdict='share failed wi-fi on, no association'
                    rc=1
                fi
            fi
            ;;
    esac
    say "RADIO_REQUEST $ASK result=${verdict#* } source=script"

    # And write the record, because this path is the actor. The daemon's last
    # line is still sitting there -- it was killed a second ago, and it says
    # whatever it said about a radio that no longer exists. Measured: `exclusive`
    # with no daemon printed `wifi=0 ... radio=share confirmed sta=5220` straight
    # from a dead process's receipt, which is the same lie as a switch that does
    # not move, only told about the past.
    if [ -n "$uid" ]; then
        printf '%s\n' "$verdict" > "$ack" 2>/dev/null && chmod 0644 "$ack" 2>/dev/null
    fi
    return "$rc"
}

cmd_share() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    # Not refused any more. With no stack up there is no link to share the radio
    # with, so this only turns Wi-Fi on -- worth saying, not worth blocking, and
    # the preference is exactly the one to keep for the next `start`.
    same_boot "$STATE/stack-boot" \
        || say 'no patched stack this boot: no link to share with; this only turns Wi-Fi on'
    radio_request share
    rc=$?
    cmd_status
    return $rc
}

cmd_exclusive() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    radio_request exclusive
    rc=$?
    cmd_status
    return $rc
}

# Two-phase data rate -- the one lever this whole day found that pays.
#
# Discovery has to stay at HT20 / 1 SS / MCS7. A peer in its non-transfer state
# holds a 20 MHz receiver: an 80 MHz PPDU is undecodable to it, and on
# 2026-11-22 05:30 fixing the vdev width without keeping the rate narrow is what
# made the two phones disappear from each other entirely.
#
# Its slot map is the tell. 8x149 + 1x6 (or sparser) is "not transferring";
# 15x149 + 1x6 is "transferring". So watch that one field and move the tap's
# fixed rate only while it is full:
#
#   full  -> wonder-ven rate 2 2 1 2 9   VHT / 80 MHz / SGI / 2 SS / MCS9
#   empty -> wonder-ven rate 1 0 1 1 7   back to the feed default
#
# Measured 2026-11-22 22:25 on the shipped `152b93ad` bytes, same iPhone, same
# ko, only this switch moving: 0.46 MB/s -> 2.09 MB/s average over the transfer
# with a 3.68 MB/s peak. The reverting half is not politeness -- if the wide
# rate turns out to be undecodable the map goes sparse by itself and this drops
# back within a few seconds instead of stranding the link.
#
# The trigger used to be "the peer has 14 or more 149 slots", i.e. it waited for
# a full transfer map before widening. One of the two iPhones on this desk never
# produces one: measured 2026-11-29/30, it sits at 3 slots while sending the
# whole 44.8 MiB video, so the watcher stayed narrow for the entire transfer and
# that phone ran at 238 KB/s instead of the 635 KB/s the wide rate gives it
# (same file, same minute, measured both ways).
#
# So the trigger is now "bytes are moving": the tunnel's own rx_bytes counter
# growing is observable for every peer, whatever its slot map looks like, and it
# is the only signal that means "a transfer is running right now" rather than
# "this peer is present". Idle presence frames move a few KB/s; a transfer moves
# hundreds. RATE_BUSY_BYTES is the line between them.
#
# Narrow stays the resting state on purpose: 2x2 at MCS9 with a VHT80 descriptor
# on a 20 MHz tap is a shape the far end has to be able to decode, and there is
# no reason to ask for it while nothing is being sent.
# Transfer-phase fixed TX rate.
#
# 2026-12-05: With passthru_fwtype=1 (AP RAW) + passthru_awdl_dp_tx=2 (direct
# hardware DP TX 8-subframe A-MSDU), `2 2 1 2 9` (VHT80 2SS MCS9, 866.7 Mbps)
# runs at 99.86% ACK with zero blackout and sustains 7.1-8.45 MB/s outbound TX
# while preserving 50+ MB/s EHT80 RX. Overridable via `$STATE/rate-wide`.
RATE_WIDE=${RATE_WIDE:-'2 2 1 2 9'}
if [ -f "$STATE/rate-wide" ]; then
    _rw=$(tr -s ' \t' ' ' < "$STATE/rate-wide" 2>/dev/null | sed 's/^ //; s/ $//') || true
    [ -n "$_rw" ] && RATE_WIDE=$_rw
fi
RATE_NARROW='1 0 1 1 7'
RATE_BUSY_BYTES=${RATE_BUSY_BYTES:-32768}

# ---------------------------------------------------------------------------
# Lightweight power sleep / wake (no rmmod/insmod, zero Wi-Fi blink)
#
# Tears down only awdld + guard + wonder0 + opairsharerx0 so the driver
# releases both `wlan_passthrough` (+ PCIe runtime PM lock) and
# `monitor_mode_wakelock`, allowing full SoC deep sleep while keeping the
# patched qca_cld3_peach_v2.ko loaded and wlan0 untouched. `wake` brings the
# link back in ~1 s.
# ---------------------------------------------------------------------------
cmd_sleep() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    mkdir -p "$STATE"
    if stop_failure_refuses sleep; then stop_failed_answer; return "$DRIVER_STOP_RC"; fi
    date +%s > "$STATE/stack-sleeping"
    _sl_guard=0
    guard_alive && _sl_guard=1
    stop_guard || true
    stop_daemon || true
    _sl_coex=$(qca_param passthru_coex_modem_active)
    printf '0' > "$SYS_MODULE/qca_cld3_peach_v2/parameters/passthru_coex_modem_active" 2>/dev/null || true
    link_teardown
    case $? in
        0) ;;
        "$DRIVER_BUSY_RC")
            # Awake only over a link joined again; otherwise the sleep stands (link_lost_sleeps).
            if [ "$LINK_KEPT" = joined ]; then
                sleep_busy_undo "$_sl_coex"
                stack_kept_running
                [ "$_sl_guard" = 1 ] && { start_guard || true; }
            else
                link_lost_sleeps
            fi
            return "$DRIVER_BUSY_RC"
            ;;
        *)
            stop_failed_answer
            return "$DRIVER_STOP_RC"
            ;;
    esac
    say 'STACK_SLEEPING wakelocks released'
}

# A sleep that met frames still out, over a link joined again (LINK_KEPT=joined): stays awake.
# Undoes what it had done -- the `stack-sleeping` mark and the coex flag; the caller brings back
# the daemon (if it had stopped it) and then the guard -- and the next idle moment tries again.
sleep_busy_undo() {
    rm -f "$STATE/stack-sleeping"
    case "$1" in
        ''|*[!0-9]*) ;;
        *) printf '%s' "$1" > "$SYS_MODULE/qca_cld3_peach_v2/parameters/passthru_coex_modem_active" 2>/dev/null || true ;;
    esac
    say 'STACK_AWAKE_KEPT frames still with the firmware; the next idle moment tries again'
}

# A sleep or a wake that met a driver that could not stop (its teardown, a start it kept, or a
# stop that failed earlier in this boot): not asleep and not awake (the link is as the driver left
# it), and the receipt says so -- the app then stops sleeping and waking it, and its feature page
# says the phone needs a restart -- as after a boot or an uninstall that met it.
stop_failed_answer() {
    rm -f "$STATE/stack-sleeping"
    boot_receipt "$DRIVER_STOP_RC" driver-stop "$(stop_failure_why)"
}

# Lightweight interface-only suspend invoked by `awdld` itself via `--ctl` power-req:
# tears down guard, wonder0, and opairsharerx0 so kernel wakelocks are released while
# `awdld` remains alive in a zero-CPU dormant `poll([ctl_fd], -1)` loop.
cmd_sleep_iface() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    mkdir -p "$STATE"
    if stop_failure_refuses sleep-iface; then stop_failed_answer; return "$DRIVER_STOP_RC"; fi
    date +%s > "$STATE/stack-sleeping"
    _sl_guard=0
    guard_alive && _sl_guard=1
    stop_guard || true
    _sl_coex=$(qca_param passthru_coex_modem_active)
    printf '0' > "$SYS_MODULE/qca_cld3_peach_v2/parameters/passthru_coex_modem_active" 2>/dev/null || true
    # awdld called this after closing its packet socket and tunnel: it sends nothing now. On
    # DRIVER_BUSY_RC it reports the sleep failed and the app falls back to `sleep`, whose own
    # check decides again (and brings a daemon back on the still-up link if it is busy too).
    link_teardown
    case $? in
        0) ;;
        "$DRIVER_BUSY_RC")
            if [ "$LINK_KEPT" = joined ]; then
                sleep_busy_undo "$_sl_coex"
                [ "$_sl_guard" = 1 ] && { start_guard || true; }
            else
                link_lost_sleeps keep-daemon
            fi
            return "$DRIVER_BUSY_RC"
            ;;
        *)
            stop_failed_answer
            return "$DRIVER_STOP_RC"
            ;;
    esac
    say 'STACK_SLEEPING_IFACE wakelocks released'
}

# ---------------------------------------------------------------------------
# The first failed wake keeps its kernel lines
#
# When automatic wake gives up (the app pauses it after three failures in a row), its
# report is collected then, and the kernel log tail it carries shows only the last attempts.
# In report B the decisive line was the first attempt's: `Device or resource busy` at the
# first `up` after a sleep, after which every start answered EALREADY. So the first failure
# of a run of them writes its own lines into the app's files (`wake-fail-first`): who failed
# (wake or wake-iface), the reason, and the kernel's lines from the attempt, the first
# WAKE_DMESG_MAX of them. Later failures leave it alone; a wake that works, or a boot that
# brings the link up, removes it, and so does the app when it starts counting again.
#
# The attempt's start is taken from /proc/uptime, not from dmesg: one read of the whole
# kernel log on every wake is what a wake should not pay for. Over the few seconds of one
# attempt the two clocks run together; WAKE_DMESG_SLACK_CS covers the difference.
WAKE_FAIL_FILE=wake-fail-first
WAKE_DMESG_RE='wonder|OPAIRSHARE|wondertap|vdev_mgr_start|vdev_start_resp|passthru'
WAKE_DMESG_MAX=32
WAKE_DMESG_SLACK_CS=100

# The kernel's lines after stamp $1 that match $2, the first $3, each cut to 240 characters.
kernel_lines_since() {
    [ -n "${1:-}" ] || return 0
    klog | awk -v t0="$1" -v re="$2" '
        { s = $0; sub(/^\[ */, "", s); sub(/\].*/, "", s); if (s + 0 <= t0 + 0) next }
        $0 ~ re { print substr($0, 1, 240) }' | head -n "${3:-$WAKE_DMESG_MAX}"
}

# $1 = /proc/uptime in centiseconds when the attempt began, $2 = entry, $3 = reason.
note_wake_failure() {
    _wf_sta=$(sta_link_words)
    note_sta_links "$_wf_sta"
    say "WAKE_STA $2 $_wf_sta"
    _wf_dir=$(app_dir)
    [ -d "$_wf_dir" ] || return 0
    _wf=$_wf_dir/$WAKE_FAIL_FILE
    [ "$(sed -n '1s/^boot=//p' "$_wf" 2>/dev/null)" = "$(boot_short)" ] && return 0
    _wf_t0=$(attempt_stamp "${1:-0}")
    {
        echo "boot=$(boot_short)"
        echo "entry=$2"
        echo "reason=$3"
        echo "at=$(date +%s)"
        echo "sta=$_wf_sta"
        echo '---'
        kernel_lines_since "$_wf_t0" "$WAKE_DMESG_RE" "$WAKE_DMESG_MAX"
    } > "$_wf.new" 2>/dev/null || { rm -f "$_wf.new"; return 0; }
    _wf_u=$(app_uid)
    [ -n "$_wf_u" ] && chown "$_wf_u" "$_wf.new" 2>/dev/null
    chmod 0644 "$_wf.new" 2>/dev/null
    mv -f "$_wf.new" "$_wf" 2>/dev/null || rm -f "$_wf.new"
    say "WAKE_FAIL_NOTED $2 kept the first failure's kernel lines for the report"
}

clear_wake_failure() { rm -f "$(app_dir)/$WAKE_FAIL_FILE" 2>/dev/null; }

# The kernel log stamp an attempt began at, from its /proc/uptime start $1 (see above).
attempt_stamp() {
    _as_now=$(dmesg_now)
    [ -n "$_as_now" ] || return 0
    awk -v now="$_as_now" -v el="$(( $(uptime_cs) - ${1:-0} + WAKE_DMESG_SLACK_CS ))" \
        'BEGIN { if (el <= 0 || el > 6000) el = 6000; printf "%.6f", now - el / 100 }'
}

# What a failed wake says to the app: link_up's error ($2), and the stage the fixed driver
# names in its last `OPAIRSHAREINIT: ... stage=<x> rc=<n>` line of the attempt that began at
# /proc/uptime $1, when there is one -- the app's "same way twice" then tells stages apart.
#
# One case is named on its own: `OPAIRSHARERXSESSION: start refused ... (quarantined)` (fixes/0005)
# -- the RX filter of an earlier session whose vdev the firmware never confirmed deleted. Only a
# reload of the driver forgets it, so it is the one failure the stack's restart is for, and two
# wakes refused by it look the same to the app.
# Why the Wi-Fi driver was just coming back. Two different things print some of the same lines:
#   a firmware restart -- the lines only it prints, the same anchors as the reports' firmware
#   section (DiagBundle): the cnss assert, the hang event, hdd_wlan_shutdown (the SSR shutdown,
#   not the unload), the wonder SSR hook;
#   a reload of the driver -- ours (a stop, an install, a restart of the stack) or anyone's: the
#   qca's de-init and load lines, and a QMI disconnect that no firmware restart explains.
# A firmware restart's own QMI disconnect follows its anchors within FW_FOLLOW_S and is its own.
FW_RESTART_RE='cnss: .*Asserted in|Received firmware hang event|hdd_wlan_shutdown|\[wonder\]\[ssr\]'
DRIVER_RELOAD_RE='qca_cld3_peach_v2: (Driver De-initialized|Loading driver)|QMI WLFW service disconnected'
FW_RECENT_S=${FW_RECENT_S:-90}
FW_FOLLOW_S=${FW_FOLLOW_S:-60}

# The seconds, said next to a wake failure marked as either. $1 = the wake's start (uptime_cs),
# $2 = its reason.
say_fw_before() {
    case "$2" in
        *fw-restarted*|*driver-reloaded*)
            set -- "$(wifi_back_before "$(attempt_stamp "${1:-0}")")"
            case "$1" in
                firmware\ *) say "FW_RESTART_BEFORE_WAKE the firmware restarted ${1#firmware }s before this wake" ;;
                reload\ *) say "DRIVER_RELOAD_BEFORE_WAKE the Wi-Fi driver was reloaded ${1#reload }s before this wake (no firmware restart)" ;;
            esac
            ;;
    esac
}

# `firmware <s>` or `reload <s>`: the last time this boot's Wi-Fi driver came back, and why, when
# it was no more than FW_RECENT_S before the kernel stamp $1 (0 s when it came during the
# attempt); nothing otherwise.
wifi_back_before() {
    klog | grep -E "$FW_RESTART_RE|$DRIVER_RELOAD_RE" \
        | awk -v t0="${1:-0}" -v win="$FW_RECENT_S" -v follow="$FW_FOLLOW_S" '
        { s = $0; sub(/^\[ */, "", s); sub(/\].*/, "", s); t = s + 0 }
        /QMI WLFW service disconnected/ { if (kind == "firmware" && t - at <= follow) next; kind = "reload"; at = t; next }
        /qca_cld3_peach_v2: (Driver De-initialized|Loading driver)/ { kind = "reload"; at = t; next }
        { kind = "firmware"; at = t }
        END { if (kind != "" && t0 - at <= win) printf "%s %d", kind, (t0 - at < 0 ? 0 : t0 - at) }'
}

wake_failure_reason() {
    _wr_l=$(kernel_lines_since "$(attempt_stamp "${1:-0}")" \
        'OPAIRSHAREINIT:|OPAIRSHARERXSESSION: start refused|OPAIRSHARECOEXTOPO: refused' 200)
    _wr_st=$(printf '%s\n' "$_wr_l" \
        | sed -n 's/.*OPAIRSHAREINIT:.*stage=\([^ ]*\) rc=\(-\{0,1\}[0-9][0-9]*\).*/stage=\1 rc=\2/p' | tail -n 1)
    case "$_wr_l" in
        *'OPAIRSHARERXSESSION: start refused'*quarantin*)
            _wr_st="${_wr_st:+$_wr_st; }rx filter quarantined (an earlier session's vdev not confirmed deleted)" ;;
    esac
    case "$_wr_l" in
        *'OPAIRSHARECOEXTOPO: refused'*)
            _wr_st="${_wr_st:+$_wr_st; }$(coex_refusal_words "$_wr_l")" ;;
    esac
    # Refused while the station reconnects, right after the Wi-Fi driver came back: the next try
    # works (it did every time on the phone). Said as which it was -- `fw-restarted` after a
    # firmware restart, `driver-reloaded` after a reload (our own included: a restart of the stack
    # there would only reload again) -- and the app asks no restart of the stack for either. How
    # long before is said apart (FW_RESTART_BEFORE_WAKE / DRIVER_RELOAD_BEFORE_WAKE), not in the
    # reason, so that two of them read the same.
    case "$_wr_st" in
        *'stage=sta-connection-in-progress '*)
            case "$(wifi_back_before "$(attempt_stamp "${1:-0}")")" in
                firmware\ *) _wr_st="$_wr_st; fw-restarted: Wi-Fi restarted, reconnecting" ;;
                reload\ *) _wr_st="$_wr_st; driver-reloaded: the Wi-Fi driver was reloaded, reconnecting" ;;
            esac
            ;;
    esac
    printf '%s%s' "${2:-unknown}" "${_wr_st:+; $_wr_st}"
}

# A wake whose link_up met frames still with the firmware where it rebuilds the vif (the feed's
# retry takes wonder0 down the checked way): nothing was taken down, and nothing is broken that a
# restart of the stack could mend -- a later wake tries again. Answered as that (DRIVER_BUSY_RC,
# WAKE_BUSY), never as a link_up failure, so two of them are not "the same failure twice" to the
# app and ask for no restart. The stack is as asleep as before the wake: the mark goes back, so
# no guard revives a daemon onto a vif outside its IBSS. $1 = entry, $2 = when the wake began.
wake_busy() {
    date +%s > "$STATE/stack-sleeping"
    say "WAKE_BUSY $LINK_UP_ERR"
    note_wake_failure "$2" "$1" "$LINK_UP_ERR"
}

# A wake that only a reload of the drivers can answer (no wonder wiphy under a loaded driver, or
# an `up` refused the way only a rebind mends): the restart the app asks for (BOOT_REBIND), under
# its rules -- refused with nothing changed without a stack of this boot, after this boot's one
# restart, or under the crash guard (rebind_allowed); the guard armed around the load, as nobody
# watches this one either; rebind-done once its stop went through. It used to run a plain `boot`:
# a full swap at every wake that met it, uncounted and unguarded. $1 = why.
wake_rebind() {
    BOOT_REBIND=1
    REBIND_REASON="wake: $1"
    cmd_boot boot "$BOOT_NAME"
}

# A start on 5745 the driver refused because of the station's links (`stage=concurrency`, with
# `OPAIRSHARECOEXTOPO: refused freq=5745 reason=channels|personas conns=[ <mode>:<freq>:<mac> ...]
# ...`): until the driver's link handling (fixes/0012) is in, a Wi-Fi multi-link connection with a
# 5 GHz link beside 149 and a 6 GHz link both active refuses the wake. Said as that, by mode and
# frequency only (never the MAC), and marked `coex-refused`: nothing a restart of the stack could
# mend, so the app asks for none. $1 = the attempt's kernel lines.
coex_refusal_words() {
    printf '%s\n' "$1" | grep 'OPAIRSHARECOEXTOPO: refused' | tail -n 1 | awk '
        {
            r = ""; c = ""; five = 0; six = 0
            if (match($0, /reason=[^ ]*/)) r = substr($0, RSTART + 7, RLENGTH - 7)
            s = $0; sub(/.*conns=\[/, "", s); sub(/\].*/, "", s)
            n = split(s, w, " ")
            for (i = 1; i <= n; i++) {
                if (split(w[i], p, ":") < 2) continue
                f = p[2] + 0
                c = c (c == "" ? "" : ",") p[1] ":" f
                if (f >= 5000 && f < 5925 && f != 5745) five = 1
                if (f >= 5935 && f <= 7115) six = 1
            }
            if (five && six) what = "Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop\047s channel"
            else what = "the Wi-Fi connection\047s links conflict with AirDrop\047s channel"
            printf "coex-refused: %s (reason=%s conns=%s)", what, r, c
        }'
}

# Lightweight interface-only resume invoked by `awdld` before it re-opens AF_PACKET/TUN.
cmd_wake_iface() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    mkdir -p "$STATE"
    if stop_failure_refuses wake-iface; then stop_failed_answer; return "$DRIVER_STOP_RC"; fi
    if ! find_wonder_phy >/dev/null 2>&1; then
        say 'WAKE_IFACE_SKIPPED driver not loaded'
        return 1
    fi
    cs_now _wk_c0
    _wk_u0=$_wk_c0
    rm -f "$STATE/stack-sleeping"
    FAST_WAKE=1
    LINK_UP_MAX_TRIES=2
    link_up
    _wk_rc=$?
    if [ "$_wk_rc" != 0 ]; then
        FAST_WAKE=
        LINK_UP_MAX_TRIES=
        if [ "$_wk_rc" = "$DRIVER_STOP_RC" ]; then
            # Marked like a failed stop (start_failure_retained): not a wake failure, and answered
            # as a failed stop is.
            say "WAKE_IFACE_REFUSED $LINK_UP_ERR"
            stop_failed_answer
            return "$DRIVER_STOP_RC"
        fi
        klog_hold
        if [ "$_wk_rc" = "$DRIVER_BUSY_RC" ]; then
            wake_busy wake-iface "$_wk_u0"
            klog_drop
            return "$DRIVER_BUSY_RC"
        fi
        _wk_why=$(wake_failure_reason "$_wk_u0" "$LINK_UP_ERR")
        say_fw_before "$_wk_u0" "$_wk_why"
        say "WAKE_IFACE_FAILED link_up ($_wk_why)"
        note_wake_failure "$_wk_u0" wake-iface "$_wk_why"
        klog_drop
        return 1
    fi
    FAST_WAKE=
    LINK_UP_MAX_TRIES=
    clear_wake_failure
    cs_now _wk_c1
    say "STACK_WAKE_IFACE ok ms=$(( (_wk_c1 - _wk_c0) * 10 )) $LINK_UP_TIMES"
}

# Post-wake housekeeping invoked by `awdld` after it re-opens `awdltun0` (or on awake route repair).
cmd_post_wake() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    # awdld runs this before it answers the app's wake, so its time is the wake's too: said per stage.
    cs_now _pw_c0
    ensure_tun_route
    cs_now _pw_c1
    # awdld runs this: its pid is our parent's, and its affinity was set when it started.
    TUNE_DAEMON_PID=$PPID tune_tcp
    cs_now _pw_c2
    # Here, not in wake-iface: awdld waits for that one's answer before it reopens its socket.
    _pw_sta=$(sta_link_words)
    note_sta_links "$_pw_sta"
    cs_now _pw_c3
    # boot_receipt 与 start_guard 放后台异步执行，避免阻塞 awdld 向 App 返回 wake ok（省 ~300ms）。
    (
        DAEMON_PID=$(ctl_daemon 2>/dev/null || true)
        DAEMON_TUN=$(tun_dev >/dev/null 2>&1 && echo up || echo absent)
        boot_receipt 0
        if listening; then
            start_guard || true
        fi
    ) >/dev/null 2>&1 &
    say "STACK_POST_WAKE ok $_pw_sta ms=$(( (_pw_c3 - _pw_c0) * 10 )) route_ms=$(( (_pw_c1 - _pw_c0) * 10 )) tcp_ms=$(( (_pw_c2 - _pw_c1) * 10 )) sta_ms=$(( (_pw_c3 - _pw_c2) * 10 ))"
}

# Ensure Android's IPv6 policy rule (pref 100 -> table 1087) and route for
# `awdltun0` are intact. Android netd / VPN / network transitions can silently
# flush custom `ip -6 rule` entries while `awdld` stays alive, leaving multicast
# receive working while every TCP/UDP unicast probe (`PortProbe` / `/Discover`)
# fails immediately with ENETUNREACH.
ensure_tun_route() {
    _tun=$(tun_dev) || return 0
    _uid=$(app_uid)
    [ -n "$_tun" ] && [ -n "$_uid" ] || return 0
    ip -6 route replace fe80::/64 dev "$_tun" table 1087 2>/dev/null || true
    if ! ip -6 rule show 2>/dev/null | grep -q "uidrange ${_uid}-${_uid} lookup 1087"; then
        ip -6 rule add to fe80::/64 uidrange "${_uid}-${_uid}" lookup 1087 pref 100 2>/dev/null \
            && say "ROUTE_REPAIRED tun=$_tun uid=$_uid table=1087" || true
    fi
}

cmd_wake() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    mkdir -p "$STATE"
    if stop_failure_refuses wake; then stop_failed_answer; return "$DRIVER_STOP_RC"; fi
    BOOT_NAME=${2:-}
    if [ -n "$BOOT_NAME" ]; then
        printf '%s' "$BOOT_NAME" > "$STATE/boot-name"
    elif [ -f "$STATE/boot-name" ]; then
        BOOT_NAME=$(cat "$STATE/boot-name" 2>/dev/null) || BOOT_NAME=
    fi
    if ! find_wonder_phy >/dev/null 2>&1; then
        if loaded opairshare_wonder_provider || our_wonder_loaded; then
            say 'WAKE_REBIND wonder phy absent while driver loaded; delegating to cmd_boot'
            wake_rebind 'wonder phy absent while the driver is loaded'
            return $?
        fi
        say 'WAKE_SKIPPED driver not loaded'
        return 2
    fi
    # Up means joined too: a daemon over a vif outside its IBSS is rebuilt below, not kept.
    if [ ! -e "$STATE/stack-sleeping" ] && [ -e "$PCI/$AWDL_IF" ] && \
       grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null && \
       ctl_daemon >/dev/null 2>&1 && tun_dev >/dev/null 2>&1; then
        ensure_tun_route
        clear_wake_failure
        say 'WAKE_ALREADY_UP'
        return 0
    fi
    cs_now _wk_c0
    _wk_u0=$_wk_c0
    # If a dormant `awdld` is still alive while waking via fallback `su`, stop it so
    # `start_daemon` launches a fresh active instance attached to the new `wonder0`.
    if [ -e "$STATE/stack-sleeping" ] || [ ! -e "$PCI/$AWDL_IF" ] \
        || ! grep -q '^1$' "$PCI/$AWDL_IF/carrier" 2>/dev/null; then
        stop_daemon || true
    fi
    rm -f "$STATE/stack-sleeping"
    FAST_WAKE=1
    LINK_UP_MAX_TRIES=2
    link_up
    _wk_rc=$?
    if [ "$_wk_rc" != 0 ]; then
        FAST_WAKE=
        LINK_UP_MAX_TRIES=
        if [ "$_wk_rc" = "$DRIVER_STOP_RC" ]; then
            # Marked like a failed stop (start_failure_retained): not a wake failure, answered as a
            # failed stop is, and no rebind -- the unload would wait on what the driver holds.
            say "WAKE_REFUSED $LINK_UP_ERR"
            stop_failed_answer
            return "$DRIVER_STOP_RC"
        fi
        if [ "$_wk_rc" = "$DRIVER_BUSY_RC" ]; then
            klog_hold
            wake_busy wake "$_wk_u0"
            klog_drop
            return "$DRIVER_BUSY_RC"
        fi
        case "$LINK_UP_ERR" in
            *'Operation not supported'*|*'Invalid argument'*)
                say "WAKE_REBIND link_up refused ($LINK_UP_ERR); delegating to cmd_boot"
                wake_rebind "link_up refused ($LINK_UP_ERR)"
                return $?
                ;;
        esac
        klog_hold
        _wk_why=$(wake_failure_reason "$_wk_u0" "${LINK_UP_ERR:-unknown}")
        say_fw_before "$_wk_u0" "$_wk_why"
        say "WAKE_FAILED link_up ($_wk_why)"
        note_wake_failure "$_wk_u0" wake "$_wk_why"
        klog_drop
        return 1
    fi
    FAST_WAKE=
    LINK_UP_MAX_TRIES=
    DAEMON_PID=
    DAEMON_TUN=absent
    cs_now _wk_cd
    start_daemon "$BOOT_NAME" || { say 'WAKE_FAILED start_daemon'; return 1; }
    cs_now _wk_cd1
    ensure_tun_route
    clear_wake_failure
    boot_receipt 0
    if listening; then
        start_guard || true
    fi
    cs_now _wk_cs
    _wk_sta=$(sta_link_words)
    note_sta_links "$_wk_sta"
    cs_now _wk_c1
    say "STACK_AWAKE pid=$DAEMON_PID tun=$DAEMON_TUN $_wk_sta ms=$(( (_wk_c1 - _wk_c0) * 10 )) $LINK_UP_TIMES daemon_ms=$(( (_wk_cd1 - _wk_cd) * 10 )) sta_ms=$(( (_wk_c1 - _wk_cs) * 10 ))"
}

# `tune_tcp` after the link rather than inside `link_up`: `link` is the entry
# point that runs with a daemon already up, and it is the one path that never
# passes through `start_daemon` -- so it is also the one path where the qdisc
# would otherwise never be attached.
cmd_link() {
    stop_failure_refuses link && return "$DRIVER_STOP_RC"
    link_up && tune_tcp
}

# Conservative 5G scan-blindness detector, forensic snapshot, and self-healing cold reload.
# Runs only while the patched qca_cld3_peach_v2 driver is loaded, AWDL is sleeping
# (wonder0/opairsharerx0 absent), Wi-Fi is enabled, and wlan0 is not already on 5G/6G.
# Requires two consecutive scans (cached dump + fresh active scan) both showing
# >=5 2.4G APs and 0 5G APs while 5G channels are enabled on the active wiphy,
# and enforces a 2-hour cooldown to avoid repeated Wi-Fi resets in 2.4G-only environments.
cmd_heal_5g() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    say 'STACK_SCRIPT_BEGIN'
    stop_failure_refuses heal-5g && return "$DRIVER_STOP_RC"
    [ -e /sys/module/qca_cld3_peach_v2/parameters/passthru_sta_coexist ] || return 0
    [ ! -e "$PCI/$AWDL_IF" ] || return 0
    [ ! -e "$PCI/opairsharerx0" ] || return 0
    ip link show dev wlan0 2>/dev/null | grep -q 'UP' || return 0
    settings get global wifi_on 2>/dev/null | grep -q '^[12]$' || return 0

    _cur_freq=$(iw dev wlan0 link 2>/dev/null | sta_highest_freq)
    [ "${_cur_freq:-0}" -ge 5000 ] && return 0

    _now=$(date +%s)
    _ts_file=/data/local/tmp/opairdrop-5g-heal.ts
    _last=$(cat "$_ts_file" 2>/dev/null || echo 0)
    case "$_last" in
        ''|*[!0-9]*) _last=0 ;;
    esac
    if [ "$((_now - _last))" -lt 7200 ]; then
        return 0
    fi

    _phy=$(iw dev wlan0 info 2>/dev/null | awk '/wiphy/{print "phy"$2; exit}')
    [ -n "$_phy" ] || return 0
    _en5=$(iw phy "$_phy" info 2>/dev/null | awk '/MHz \[/{f=int($2); if(f>=5180 && f<=5825 && $0 !~ /disabled/) c++} END{print c+0}')
    [ "${_en5:-0}" -ge 5 ] || return 0

    # Pass 1: cached scan dump (zero radio cost).
    set -- $(iw dev wlan0 scan dump 2>/dev/null | awk '/freq:/{f=int($2); if(f>0 && f<3000) c2++; else if(f>=5000 && f<6000) c5++} END{printf "%d %d\n", c2+0, c5+0}')
    _c2_1=${1:-0}
    _c5_1=${2:-0}
    [ "$_c5_1" -eq 0 ] && [ "$_c2_1" -ge 5 ] || return 0

    # Pass 2: fresh active scan to rule out stale cache.
    set -- $(iw dev wlan0 scan 2>/dev/null | awk '/freq:/{f=int($2); if(f>0 && f<3000) c2++; else if(f>=5000 && f<6000) c5++} END{printf "%d %d\n", c2+0, c5+0}')
    _c2_2=${1:-0}
    _c5_2=${2:-0}
    [ "$_c5_2" -eq 0 ] && [ "$_c2_2" -ge 5 ] || return 0

    # Capture forensic snapshot BEFORE reloading driver/firmware.
    _log=/data/local/tmp/opairdrop-5g-blind.log
    [ -f "$_log" ] && mv -f "$_log" "${_log}.prev" 2>/dev/null || true
    {
        echo "=== OPAirDrop 5G Blindness Forensic Snapshot ==="
        echo "time=$(date '+%Y-%m-%d %H:%M:%S %z') epoch=$_now"
        echo "phy=$_phy en5=$_en5 cur_freq=${_cur_freq:-0} pass1=2g:${_c2_1}/5g:${_c5_1} pass2=2g:${_c2_2}/5g:${_c5_2}"
        echo "--- iw reg get ---"
        iw reg get 2>/dev/null || true
        echo "--- iw dev ---"
        iw dev 2>/dev/null || true
        echo "--- iw dev wlan0 link ---"
        iw dev wlan0 link 2>/dev/null || true
        echo "--- qca_cld3_peach_v2 parameters ---"
        for _p in /sys/module/qca_cld3_peach_v2/parameters/*passthru* /sys/module/qca_cld3_peach_v2/parameters/*opairshare*; do
            [ -e "$_p" ] && printf "%s = %s\n" "$(basename "$_p")" "$(cat "$_p" 2>/dev/null | tr '\n' ' ')"
        done
        echo "--- dmesg (filtered tail 300) ---"
        dmesg 2>/dev/null | grep -iE 'peach_v2|OPAIRSHARE|cnss|wlan|WMI|HTT|REGULATORY|p2p|roam|imps|wow|suspend|ch_avoid' | tail -n 300 || true
    } > "$_log" 2>&1 || true

    echo "$_now" > "$_ts_file" 2>/dev/null || true
    say "HEAL_5G_BEGIN phy=$_phy en5=$_en5 freq=${_cur_freq:-0} pass1=${_c2_1}/${_c5_1} pass2=${_c2_2}/${_c5_2}"

    stop_guard || true
    stop_daemon || true
    wifi_settle_before
    svc wifi disable
    wifi_wait 0 || true
    restore_drivers || say "HEAL_5G_RESTORE_WARN rc=$?"
    svc wifi disable
    wifi_wait 0 || true
    if load_stack; then
        resume_hal || true
        mkdir -p "$STATE"
        date +%s > "$STATE/stack-sleeping"
        svc wifi enable
        wifi_stack_set 1
        wifi_wait 1 || true
        say "HEAL_5G_DONE patched_reloaded=1"
    else
        _rc=$?
        say "HEAL_5G_LOAD_FAILED rc=$_rc; falling back to stock drivers"
        restore_drivers || true
        svc wifi enable
        wifi_stack_set 1
        wifi_wait 1 || true
        return "$_rc"
    fi
}

# `survey`: how this phone's Wi-Fi stack looks to the driver packs, for diagnostics and
# for the report an unsupported SM8850 phone sends, so that a pack can be built and
# checked for it without the phone (docs/DRIVER-PACKS.md). Read-only: no lock, no module
# loaded or unloaded, Wi-Fi untouched. Root, to read the factory modules and kallsyms.
#
#   SURVEY 1
#   SURVEY wifi pci=17cb:110e loaded_qca=qca_cld3_peach_v2 stock_qca=... driver_version=5.2.1.144V
#          vermagic=... factory_wonder=yes|no wonder_hook=exported|missing|unknown
#   SURVEY pack <id> tier=named|compat|other-kernel|other-platform kernel=<glob>
#          driver_version=<v|-> verdict=ok|fail|noverdict|error|not-unpacked
#   PACK_ABI <id> MODCHECK ...    every mismatched and missing symbol (`modcheck --list`)
#   ABIDUMP ...                   the factory's CRC for every symbol a bundled pack imports
#   SURVEY end
cmd_survey() {
    [ "$(id -u)" = 0 ] || die 'must run as root'
    PACK=
    say 'SURVEY 1'
    _sv_pci=
    for _pdev in "$SYS_PCI"/*; do
        [ -r "$_pdev/vendor" ] && [ -r "$_pdev/device" ] || continue
        _pv=$(cat "$_pdev/vendor" 2>/dev/null)
        _pd=$(cat "$_pdev/device" 2>/dev/null)
        _pc=$(cat "$_pdev/class" 2>/dev/null)
        # Network-class endpoints only; root ports stay visible with Wi-Fi off.
        case "$_pc" in 0x02*) _sv_pci="${_sv_pci:+$_sv_pci,}${_pv#0x}:${_pd#0x}" ;; esac
    done
    # shellcheck disable=SC2086  # one directory per word
    _sv_stock=$(for _d in $STOCK_KO_DIRS; do ls "$_d"/qca_cld3*.ko 2>/dev/null; done \
        | sed 's|.*/||' | sort -u | tr '\n' ',' | sed 's/,$//')
    _sv_ko=$(find_stock_ko qca_cld3_peach_v2.ko 2>/dev/null || true)
    factory_driver_version
    _sv_vm=
    [ -n "$_sv_ko" ] && _sv_vm=$(grep -ao 'vermagic=[^ ]*' "$_sv_ko" 2>/dev/null | head -n 1 | sed 's/^vermagic=//')
    _sv_fw=no
    [ -n "$(find_stock_ko wonder.ko 2>/dev/null)" ] && _sv_fw=yes
    _sv_hook=unknown
    if head -n 1 "$PROC_KALLSYMS" >/dev/null 2>&1; then
        _sv_hook=missing
        grep -qw cnss_set_vendor_wonder_priv_data "$PROC_KALLSYMS" 2>/dev/null && _sv_hook=exported
    fi
    _sv_lq=$(loaded_qca_variant)
    _sv_ours=no
    our_qca_loaded && _sv_ours=yes
    say "SURVEY wifi pci=${_sv_pci:-none} loaded_qca=${_sv_lq:-none} ours=$_sv_ours stock_qca=${_sv_stock:-none} driver_version=${FACTORY_DRV_VER:-unknown} vermagic=${_sv_vm:-unknown} factory_wonder=$_sv_fw wonder_hook=$_sv_hook"
    for _env in "$BASE"/pack-*.env; do
        [ -f "$_env" ] || continue
        _id=$(basename "$_env" .env); _id=${_id#pack-}
        if pack_matches "$_env"; then
            _tier=compat
            pack_names_model "$_env" && _tier=named
        elif pack_platform_matches "$_env"; then
            _tier=other-kernel
        else
            _tier=other-platform
        fi
        _sv_meta=$( PACK_DRIVER_VERSION=; . "$_env"; printf '%s %s' "${PACK_KERNEL:-*}" "${PACK_DRIVER_VERSION:--}" )
        _sv_out=$(pack_modcheck "$_env" --list 2>/dev/null)
        case $? in
            0) _v=ok ;;
            1) _v=fail ;;
            3) _v=noverdict ;;
            *) case "$_sv_out" in *'MODCHECK error missing '*) _v=not-unpacked ;; *) _v=error ;; esac ;;
        esac
        say "SURVEY pack $_id tier=$_tier kernel=${_sv_meta% *} driver_version=${_sv_meta##* } verdict=$_v"
        [ "$_v" = not-unpacked ] || printf '%s\n' "$_sv_out" \
            | while IFS= read -r _l; do [ -n "$_l" ] && say "PACK_ABI $_id $_l"; done
    done
    if [ -x "$BASE/awdld" ] && [ -s "$BASE/pack-symbols.txt" ]; then
        # shellcheck disable=SC2046  # one argument per word; no path here has spaces
        "$BASE/awdld" abidump --loaded "$PROC_MODULES" --kallsyms "$PROC_KALLSYMS" \
            $(modcheck_ref_args) --names "$BASE/pack-symbols.txt" 2>/dev/null \
            || say "ABIDUMP error rc=$?"
    else
        say 'ABIDUMP missing no awdld or pack-symbols.txt'
    fi
    say 'SURVEY end'
}

# 会动驱动栈的入口都包在 `locked` 里（见文件开头「驱动栈互斥锁」）。换驱动的入口最多等
# 30 秒，等的多半是一次唤醒或休眠；休眠/唤醒只等 3 秒，撞上的若是装/卸驱动，它跑完自然
# 会把链路摆好，等下去没有意义。只读的 status，以及自己是循环的 guard/watch 不加锁。
# A test sources this file for its functions (AWDL_STACK_LIB=1) and stops here.
[ "${AWDL_STACK_LIB:-}" = 1 ] && return 0

case "${1:-status}" in
    start) locked 30 cmd_start ;;
    # The arguments are passed on: `cmd_boot` reads `$2` as the name the app wants
    # announced, and a call with no arguments leaves the function's `$2` empty --
    # which is how `boot 'Air'` used to start a daemon called `OPAirDrop`.
    boot) locked 30 cmd_boot "$@" ;;
    stop) locked 30 cmd_stop ;;
    sleep) locked 3 cmd_sleep ;;
    sleep-iface) locked 3 cmd_sleep_iface ;;
    wake) locked 3 cmd_wake "$@" ;;
    wake-iface) locked 3 cmd_wake_iface ;;
    daemon-refresh) locked 3 cmd_daemon_refresh ;;
    post-wake) cmd_post_wake ;;
    link) locked 3 cmd_link ;;
    heal-5g) locked 30 cmd_heal_5g ;;
    share) cmd_share ;;
    exclusive) cmd_exclusive ;;
    status) cmd_status ;;
    survey) cmd_survey ;;
    # Takes the stack lock itself, only around each change (cmd_country).
    country) cmd_country "$@" ;;
    crash-hold) cmd_crash_hold "$@" ;;
    guard) cmd_guard ;;
    watch) cmd_watch ;;
    *)
        echo 'Usage: awdl-stack.sh start|boot|stop|sleep|wake|link|heal-5g|share|exclusive|status|survey|country|guard|watch'
        exit 2
        ;;
esac
