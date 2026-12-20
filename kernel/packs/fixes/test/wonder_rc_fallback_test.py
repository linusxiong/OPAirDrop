#!/usr/bin/env python3
"""wonder's mac80211 registration against a factory mac80211 with or without a rate control
algorithm (fixes/0006). Default: fixes/0006; --old: wonder as shipped (1.0.7.1), which never
sets HAS_RATE_CONTROL and has no set_rts_threshold op.

Modelled from the 6.12 sources the packs build against (kernel_platform/common/net/mac80211):
  ieee80211_register_hw() -> ieee80211_txq_setup_flows() -> ieee80211_init_rate_ctrl_alg():
    HAS_RATE_CONTROL set: WARN_ON(!ops->set_rts_threshold) -> -EINVAL, else 0 (rate.c 988-991);
    otherwise rate_control_alloc(NULL) needs the default algorithm (ieee80211_default_rc_algo,
    CONFIG_MAC80211_RC_DEFAULT) to be registered: none -> "Failed to select rate control
    algorithm", -ENOENT (rate.c 993-998); the unwind (fail_rate) runs before wiphy_register(),
    so ieee80211_free_hw() and a fresh ieee80211_alloc_hw_nm() start clean (main.c).
  tx: with HAS_RATE_CONTROL, ieee80211_tx_h_rate_ctrl and _calculate_duration are skipped
    (tx.c 1840, 1855, 3551, 3899); rate_control_tx_status() returns at !ref (rate.c 78);
    sta_prepare_rate_control() allocates nothing (sta_info.c 477); A-MSDU stays capped at
    agg.max_rc_amsdu_len = IEEE80211_MAX_MPDU_LEN_HT_BA (sta_info.c 528) since no algorithm
    raises it.
Factory mac80211 builds: with minstrel_ht (e.g. PLZ110_16.0.10.500) and without any algorithm
(PLZ110_16.0.5.701 and 34 more of the stored builds; see fixes/README.md, 0006).
Also rate_control=driver (0006): the same HAS_RATE_CONTROL registration on a build that has
minstrel_ht, so the fallback can be tested on such a phone.
Checks: wonder registers on both; where minstrel_ht exists the registration is unchanged
(no HAS_RATE_CONTROL, rate control by mac80211); a probe that fails leaves nothing registered."""
import sys

OLD = "--old" in sys.argv
ENOENT, EINVAL = -2, -22


def register_hw(flags, ops, mac80211):
    """Returns (rc, registered)."""
    if "HAS_RATE_CONTROL" in flags:
        if "set_rts_threshold" not in ops:
            return EINVAL, False                         # WARN_ON, before wiphy_register
        return 0, True
    if not mac80211["algorithms"]:
        return ENOENT, False                             # fail_rate: nothing registered
    return 0, True


def wonder_probe(mac80211, forced=False):
    ops = {"tx", "start", "stop", "config", "add_interface"}
    if not OLD:
        ops.add("set_rts_threshold")
    attempts = []
    flags = {"NO_AUTO_VIF", "SUPPORT_FAST_XMIT", "TX_AMSDU"}
    if forced and not OLD:                               # insmod wonder.ko rate_control=driver
        flags = flags | {"HAS_RATE_CONTROL"}
    rc, ok = register_hw(flags, ops, mac80211)
    attempts.append((sorted(flags), rc))
    if not ok and rc == ENOENT and not OLD and not forced:
        flags = flags | {"HAS_RATE_CONTROL"}             # fresh hw, driver owns rate control
        rc, ok = register_hw(flags, ops, mac80211)
        attempts.append((sorted(flags), rc))
    return ok, flags, attempts


def main():
    roms = {"PLZ110_16.0.10.500 (minstrel_ht)": dict(algorithms={"minstrel_ht"}),
            "PLZ110_16.0.5.701 (no algorithm)": dict(algorithms=set())}
    bad = 0
    for name, mac in roms.items():
        ok, flags, attempts = wonder_probe(mac)
        line = "%s: %s; attempts %s" % (name, "registered" if ok else "NOT registered",
                                        ", ".join("rc=%d" % rc for _, rc in attempts))
        if not ok:
            bad += 1
            line += "  <-- FAIL: wonder cannot register (\"Failed to select rate control algorithm\")"
        if mac["algorithms"] and "HAS_RATE_CONTROL" in flags:
            bad += 1
            line += "  <-- FAIL: registration changed on a build that has minstrel_ht"
        print(line)
    # rate_control=driver on a build that has minstrel_ht: the fallback path, testable on the
    # maintainer's phone before it ships to the 35 builds that need it
    ok, flags, attempts = wonder_probe(roms["PLZ110_16.0.10.500 (minstrel_ht)"], forced=True)
    line = "PLZ110_16.0.10.500 with rate_control=driver: %s, HAS_RATE_CONTROL=%s; attempts %s" % (
        "registered" if ok else "NOT registered", "HAS_RATE_CONTROL" in flags,
        ", ".join("rc=%d" % rc for _, rc in attempts))
    if not ok or "HAS_RATE_CONTROL" not in flags:
        bad += 1
        line += "  <-- FAIL: the fallback path cannot be exercised on a phone with minstrel_ht"
    print(line)
    print("%s: %s" % ("old" if OLD else "fixes/0006", "FAIL" if bad else "all checks pass"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
