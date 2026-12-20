#!/usr/bin/env python3
"""The RX MAC filter session ("used" mark) across wakes, sleeps, failed starts, poisoned
sessions, vdev delete timeouts, late firmware replies and SSR, with the aux monitor state
that a session leaves (fixes/0005), a failed start whose own cleanup fails (fixes/0010) and
the NETDEV_UNREGISTER that unregister_netdevice_notifier() replays at the SSR (fixes/0008).
Default: fixes/0005-0010. --old: the code as shipped in 1.0.7.1 and as left by fixes/0001-0004
(wma_opairshare_awdl_rx_mac_filter.h and wlan_hdd_opairshare_aux_rx.h are identical in both).
--no-0010, --no-replay-check, --no-forget, --no-aux, --no-gone-rule, --no-failure-retire,
--no-start-retire drop one part.

Functions modelled, line by line (see fixes/README.md, 0005):
  opairshare_rx_filter_set(enable): -EALREADY while "used" (0005: unless its vdev is gone);
    set-submit; wait 2 s; outcome reply 1 / reply 0 / timeout / WMI send failure.
  opairshare_awdl_rx_filter_reply, opairshare_pas_rx_vdev_event (real delete response vs
    response timeout), opairshare_rx_filter_clear_locked (from opairshare_pas_mgmt_stop),
    opairshare_pas_mgmt_abandon (armed/active/pending only), opairshare_pas_rx_session_retire,
    0005's opairshare_pas_rx_session_forget.
  wlan_hdd_wondertap_init failure unwind: __wlan_hdd_start_wondertap_intf delete_pe_session /
    stop_adapter (aux stop, bridge stop, vdev destroy), rx_setup_abort, aux stop,
    __wlan_hdd_destroy_wondertap_intf (abandon); 0005: retire.
  wlan_hdd_wondertap_deinit (sleep): bridge stop (clear), aux stop, vdev destroy, destroy, retire.
  SSR force cleanup (wlan_hdd_wondertap_unregister_ops): route detached, abandon, host
    objects freed without firmware answers; the monitor netdev and our monitor flags stay;
    0005: forget. The script's next sleep deletes opairsharerx0 (cmd_sleep / cmd_sleep_iface);
    0005: hdd_close_adapter detaches and forgets the aux adapter.
  opairshare_aux_start: -EBUSY with an aux adapter pointer or with our monitor flags still
    owned (old); 0005 disposes of a leftover monitor / restores leftover flags first.
Firmware: vdevs, filters installed per vdev, an in-order event queue (assumption: the set's
reply is delivered before the delete response of the same vdev -- unverified on the chip).

  Failed start whose cleanup fails (aux_stop refuses): old: return with g_wt_ctx, adapter,
    monitor and sync left and the state ok; 0010: retained, init refused, the retry finishes.
  SSR: the force cleanup, then wlan_hdd_wondertap_unregister_ops() unregisters the notifier,
    which replays NETDEV_UNREGISTER for opairsharerx0 (still registered); 0008 ignores it
    (reg_state is NETREG_REGISTERED, not UNREGISTERING).
Checks: (S1) a set is never submitted while the firmware may still hold a filter of ours or a
reply to an older set is still on its way; (S2) a reply is never taken for a newer set's
reply; (U) the aux adapter is never used after it was freed; (L) from every reachable state,
once queued events are delivered and the firmware holds no vdev the host thinks deleted, the
next wake succeeds (after the retry the script runs for a retained teardown); (R) a new
context is never allocated over one a failed start left; (A) no second aux monitor while the
stale one is still registered. A firmware that may still hold a filter (delete timed out, no SSR)
legitimately keeps the start refused (quarantine); that case is counted, not failed."""
import sys
from collections import deque

OLD = "--old" in sys.argv
# drop one part of 0005 to show it is needed
R_FAIL = not OLD and "--no-failure-retire" not in sys.argv   # retire at the end of a failed init
R_GONE = not OLD and "--no-gone-rule" not in sys.argv        # retire on a real delete, faults or not
R_LAZY = not OLD and "--no-start-retire" not in sys.argv     # retire a gone mark at the next set
R_FORGET = not OLD and "--no-forget" not in sys.argv         # forget the session on SSR
R_AUX = not OLD and "--no-aux" not in sys.argv               # leftover monitor/flags, close hook
R_INIT = not OLD and "--no-0010" not in sys.argv             # fixes/0010: failed start retained
# fixes/0008's netdev notifier (absent in --old): act only on a real unregistration, not on the
# NETDEV_UNREGISTER unregister_netdevice_notifier() replays at the SSR for opairsharerx0
NOTIFIER = not OLD
R_REPLAY = NOTIFIER and "--no-replay-check" not in sys.argv
DEPTH = 7
for a in sys.argv:
    if a.startswith("--depth="):
        DEPTH = int(a.split("=")[1])


class Fail(Exception):
    pass


FILT = ("used", "armed", "pending", "active", "fault", "clear_sub", "del_ack", "gone",
        "id", "reply", "error", "tag")


def fresh():
    s = dict(used=False, armed=False, pending=False, active=False, fault=False,
             clear_sub=False, del_ack=False, gone=False, id=None, reply=-1, error=0, tag=0,
             gen=0,
             bridge=False, chfault=False,
             fw_vdevs=frozenset(), fw_filt=frozenset(), queue=(), host_vdevs=frozenset(),
             up=None, aux_ptr=None, mon=False, flags=False, uaf=False,
             left=None, init_retained=False)
    return s


def key(s):
    return tuple(sorted(s.items()))


def reset_session(s):                       # 0005 opairshare_rx_filter_session_reset_locked
    s.update(used=False, armed=False, pending=False, active=False, fault=False,
             clear_sub=False, del_ack=False, gone=False, id=None, reply=-1, error=0)
    s["gen"] += 1


# ---- firmware event hooks -------------------------------------------------------------
def reply_hook(s, vid, tag, status):         # opairshare_awdl_rx_filter_reply (rearm=1)
    owned = s["used"] and (OLD or not s["gone"]) and vid == s["id"]
    if owned and s["pending"] and not s["fault"] and not s["clear_sub"]:
        if tag != s["tag"]:
            raise Fail("S2: a reply to an older set was taken as the reply of the current one")
        s["reply"] = status
        s["pending"] = False
    elif owned:
        s.update(reply=-2, error=-2, fault=True, active=False, pending=False)
        s["chfault"] = True


def vdev_hook(s, vid, deleted):              # opairshare_pas_rx_vdev_event
    owned = s["used"] and (OLD or not s["gone"]) and vid == s["id"]
    if not owned:
        return
    if not OLD and deleted:
        s["gone"] = True
    if (deleted and s["clear_sub"] and not s["armed"] and not s["pending"] and
            not s["active"] and not s["fault"] and not s["error"] and s["reply"] == 1):
        s["del_ack"] = True
    else:
        s.update(fault=True, error=-3 if deleted else -4, active=False)
        s["chfault"] = True


def deliver_all(s):
    q = list(s["queue"])
    s["queue"] = ()
    for ev in q:
        _, vid, tag, st = ev
        if vid in s["fw_vdevs"]:
            reply_hook(s, vid, tag, st)


# ---- driver functions -----------------------------------------------------------------
def clear_locked(s, vid):                    # opairshare_rx_filter_clear_locked
    if not s["armed"] or vid != s["id"]:
        return
    s["fw_filt"] = s["fw_filt"] - {vid}      # processed in order, before any later command
    s.update(clear_sub=True, active=False, armed=False, pending=False)


def mgmt_stop(s, vid):                       # opairshare_pas_mgmt_stop (drain succeeds)
    if s["bridge"]:
        clear_locked(s, vid)
        s["bridge"] = False
        s["chfault"] = False


def abandon(s):                              # opairshare_pas_mgmt_abandon
    s["bridge"] = False
    s["chfault"] = False
    s.update(active=False, armed=False, pending=False)


def retire(s, vid):                          # opairshare_pas_rx_session_retire
    if not s["used"]:
        return 0
    if OLD:
        drained = not s["bridge"] and not s["chfault"]
        if (vid != s["id"] or not drained or not s["del_ack"] or not s["clear_sub"] or
                s["armed"] or s["pending"] or s["active"] or s["fault"] or s["error"] or
                s["reply"] != 1):
            s.update(fault=True, error=-5)
            return -5
        s.update(used=False, clear_sub=False, del_ack=False, id=None, reply=-1)
        s["gen"] += 1
        return 0
    if R_GONE and s["gone"] and not s["armed"] and not s["pending"]:
        reset_session(s)
        return 0
    if not R_GONE and s["del_ack"] and vid == s["id"] and not s["fault"] and not s["error"]:
        reset_session(s)
        return 0
    if vid == s["id"]:
        s.update(fault=True, error=-5)
        return -5
    return -114


def forget(s):                               # 0005 opairshare_pas_rx_session_forget
    if R_FORGET and s["used"]:
        reset_session(s)


def vdev_destroy(s, vid, real):
    s["host_vdevs"] = s["host_vdevs"] - {vid}
    if real:
        deliver_all(s)                       # hdd_vdev_destroy waits for the response
        s["fw_vdevs"] = s["fw_vdevs"] - {vid}
        s["fw_filt"] = s["fw_filt"] - {vid}  # the filter is a vdev attribute
        vdev_hook(s, vid, True)
    else:
        vdev_hook(s, vid, False)             # response timer: synthesized, firmware keeps it


def aux_stop(s):                             # opairshare_aux_stop
    if s["aux_ptr"] == "freed":
        s["uaf"] = True
        raise Fail("U: opairshare_aux_stop used the aux adapter after it was freed")
    if s["aux_ptr"] == "live":
        s["aux_ptr"] = None
        s["mon"] = False
    s["flags"] = False                       # restore_flags (value check passes)


def aux_start(s):                            # opairshare_aux_start
    if s["aux_ptr"] is None and s["mon"]:
        raise Fail("A: a second aux monitor is created while the stale opairsharerx0 is still "
                   "registered (the notifier forgot it on the replayed NETDEV_UNREGISTER)")
    if s["aux_ptr"] is not None:
        if not R_AUX:
            return "EBUSY"
        aux_stop(s)                          # 0005: leftover monitor stopped first
    elif s["flags"] and R_AUX:
        s["flags"] = False                   # 0005: leftover flags restored first
    s["mon"] = True
    s["aux_ptr"] = "live"
    if s["flags"]:                           # opairshare_aux_set_flags: owned -> -EBUSY
        aux_stop(s)                          # the fail path of aux_start
        return "EBUSY"
    s["flags"] = True
    return None


def rx_filter_set(s, vid, outcome):          # opairshare_rx_filter_set("1")
    if s["used"]:
        if not R_LAZY or not (s["gone"] and not s["armed"] and not s["pending"]):
            return "EALREADY"
        reset_session(s)
    if not OLD:
        s.update(fault=False, error=0, clear_sub=False, del_ack=False, gone=False, reply=-1)
    if s["fw_filt"] or s["queue"]:
        raise Fail("S1: a set was submitted while the firmware may still hold a filter "
                   "or owes a reply to an older set")
    s["tag"] += 1
    s.update(used=True, armed=True, pending=True, id=vid)
    if outcome == "sendfail":
        rc, resume = "EIO", True
    else:
        if outcome in ("ok", "late", "never"):
            s["fw_filt"] = s["fw_filt"] | {vid}
        if outcome == "ok":
            reply_hook(s, vid, s["tag"], 1)
        elif outcome == "reject":
            reply_hook(s, vid, s["tag"], 0)
        elif outcome == "late":
            s["queue"] = s["queue"] + (("reply", vid, s["tag"], 1),)
        if outcome in ("late", "never"):
            rc, resume = "ETIMEDOUT", False
        else:
            r = s["reply"]
            rc = None if r == 1 else ("ECANCELED" if r == 0 else "EPROTO")
            resume = r in (0, 1)
    if s["fault"]:
        rc, resume = rc or "EPROTO", False
    s["error"] = 0 if rc is None else -1
    s["active"] = rc is None
    s["fault"] = not resume
    if resume and rc:
        s["armed"] = False
        s["pending"] = False
    return rc


def rx_auto_start(s, vid, outcome):
    if s["chfault"]:
        return "EIO"
    if s["armed"]:                           # opairshare_pas_rx_fixed_channel shortcut
        return "EIO"
    rc = rx_filter_set(s, vid, outcome)
    if rc:
        s["chfault"] = True
    return rc


def new_vdev(s):
    for v in (2, 3, 4):
        if v not in s["host_vdevs"]:
            return v
    raise Fail("model: out of vdev ids")


def teardown(s, vid, real, aux_started):     # common tail of the unwind and of deinit
    if aux_started:
        aux_stop(s)
    mgmt_stop(s, vid)
    vdev_destroy(s, vid, real)


def wake(s, mode, real):
    """ip link set wonder0 up -> wonder_start -> wlan_hdd_wondertap_init. Returns errno or None."""
    if s["up"] is not None:
        return "skip"
    if s["init_retained"]:                   # 0003 refusal, now also for a failed start (0010)
        return "EBUSY"
    if s["left"] is not None:
        raise Fail("R: init allocated a new context over the one a failed start left "
                   "(its adapter, aux monitor and vdev sync are lost)")
    if mode == "busy_early":                 # e.g. hdd_is_connection_in_progress
        return "EBUSY"
    vid = new_vdev(s)
    s["host_vdevs"] = s["host_vdevs"] | {vid}
    s["fw_vdevs"] = s["fw_vdevs"] | {vid}
    s["bridge"] = True                       # opairshare_pas_mgmt_start (channel reset)
    s["chfault"] = False
    rc = aux_start(s)
    aux_started = rc is None
    if rc is None:
        rc = rx_auto_start(s, vid, mode if mode in ("late", "never", "reject", "sendfail") else "ok")
    if rc is None and mode != "wonder_post":
        s["up"] = vid
        return None
    if rc is None:                           # qca init ok, wonder_rx_setup fails -> deinit
        s["up"] = vid
        sleep(s, real, script=False)
        return "EBUSY"
    # __wlan_hdd_start_wondertap_intf unwind, then the init's start_wondertap_intf_failed
    if mode == "cleanup_fail":               # the aux monitor will not stop (sync busy ...)
        mgmt_stop(s, vid)
        vdev_destroy(s, vid, real)           # the unwind ignores aux_stop's result
        # the init's own cleanup: setup_abort ok, aux_stop fails -> cleanup < 0, return
        s["left"] = vid
        if R_INIT:
            s["init_retained"] = True
        return rc
    teardown(s, vid, real, aux_started)
    mgmt_stop(s, vid)                        # opairshare_pas_rx_setup_abort
    aux_stop(s)
    abandon(s)                               # __wlan_hdd_destroy_wondertap_intf
    if R_FAIL:
        retire(s, vid)
    return rc


def retry(s):                                # opairshare_teardown_retry
    if not s["init_retained"]:
        return "skip"
    vid = s["left"]                          # fixes/0010 opairshare_init_cleanup_finish
    aux_stop(s)
    abandon(s)
    retire(s, vid)
    s["left"] = None
    s["init_retained"] = False


def sleep(s, real, script=True):
    vid = s["up"]
    if vid is not None:
        teardown(s, vid, real, True)
        abandon(s)
        retire(s, vid)
        s["up"] = None
    if script and s["mon"]:                  # iw dev opairsharerx0 del (cmd_sleep)
        s["mon"] = False
        if s["aux_ptr"] == "live":
            s["aux_ptr"] = None if R_AUX else "freed"  # 0005: hdd_close_adapter hook


def ssr(s):
    vid = s["up"]
    s["fw_vdevs"] = frozenset()
    s["fw_filt"] = frozenset()
    s["queue"] = ()
    if vid is not None:                      # force cleanup: no firmware answers
        abandon(s)
        s["host_vdevs"] = s["host_vdevs"] - {vid}
        s["up"] = None
    s["host_vdevs"] = frozenset(v for v in s["host_vdevs"] if v in s["fw_vdevs"])
    if s["left"] is not None:                # the force cleanup frees a retained failed start too
        abandon(s)
        s["left"] = None
        s["init_retained"] = False
        if s["aux_ptr"] == "live":           # its monitor netdev stays, like any other
            pass
    forget(s)
    # wlan_hdd_wondertap_unregister_ops() then unregisters the notifier, which replays
    # NETDEV_UNREGISTER for opairsharerx0 (still registered)
    if NOTIFIER and not R_REPLAY and s["mon"] and s["aux_ptr"] == "live":
        s["aux_ptr"] = None


def poison(s):                               # vdev response timeout on the session vdev
    if s["up"] is None:
        return "skip"
    vdev_hook(s, s["up"], False)


def dup_reply(s):
    if s["up"] is None:
        return "skip"
    reply_hook(s, s["up"], s["tag"], 1)


def deliver(s):
    if not s["queue"]:
        return "skip"
    _, vid, tag, st = s["queue"][0]
    s["queue"] = s["queue"][1:]
    if vid in s["fw_vdevs"]:
        reply_hook(s, vid, tag, st)


EVENTS = []
for m in ("ok", "busy_early", "late", "never", "reject", "sendfail", "wonder_post",
          "cleanup_fail"):
    for real in ((True,) if m in ("ok", "busy_early") else (True, False)):
        EVENTS.append(("wake:%s:%s" % (m, "real" if real else "deltimeout"),
                       lambda s, m=m, real=real: wake(s, m, real)))
for real in (True, False):
    EVENTS.append(("sleep:%s" % ("real" if real else "deltimeout"),
                   lambda s, real=real: sleep(s, real)))
EVENTS += [("poison", poison), ("dup_reply", dup_reply), ("ssr", ssr), ("deliver", deliver),
           ("retry", retry)]


def apply(s, ev):
    t = dict(s)
    r = ev[1](t)
    return t, r


def liveness(s, path):
    t = dict(s)
    if t["up"] is not None:
        sleep(t, True)
    if t["init_retained"]:
        retry(t)                             # the script retries a retained teardown
    deliver_all(t)
    zombies = t["fw_vdevs"] - t["host_vdevs"]
    if zombies:
        return "quarantine"
    rc = wake(t, "ok", True)
    if rc is not None:
        raise Fail("L: the next wake fails with %s although the firmware holds nothing "
                   "(used=%s fault=%s gone=%s aux=%s flags=%s)" %
                   (rc, s["used"], s["fault"], s["gone"], s["aux_ptr"], s["flags"]))
    return "ok"


def main():
    start = fresh()
    seen = {key(start): ()}
    frontier = deque([(start, ())])
    states = quarantined = 0
    report_b = None
    while frontier:
        s, path = frontier.popleft()
        states += 1
        try:
            if liveness(s, path) == "quarantine":
                quarantined += 1
        except Fail as e:
            print("FAIL after %s: %s" % (" -> ".join(path) or "(start)", e))
            print("report B chains (%s):" % ("old" if OLD else "fixes/0005-0010"))
            show_report_b()
            return 1
        if len(path) >= DEPTH:
            continue
        for ev in EVENTS:
            try:
                t, r = apply(s, ev)
            except Fail as e:
                print("FAIL at %s: %s" % (" -> ".join(path + (ev[0],)), e))
                return 1
            if r == "skip":
                continue
            p = path + ("%s=%s" % (ev[0], r or "0"),)
            k = key(t)
            if k not in seen:
                seen[k] = p
                frontier.append((t, p))
    print("%s: %d states (depth %d), %d quarantined (firmware may still hold the vdev), "
          "all checks pass" % ("old" if OLD else "fixes/0005-0010", states, DEPTH, quarantined))
    print("report B chains (%s):" % ("old" if OLD else "fixes/0005-0010"))
    show_report_b()
    return 0


def show_report_b():
    """Chains that end like report B (2026-12-20): one wake refused with -EBUSY, every later
    wake -EALREADY with active=0 used=1. The first -EBUSY's own log is not in the evidence."""
    chains = (
        ("poisoned session, then a transient -EBUSY before the RX stage",
         ("ok", "poison", "sleep", "busy_early", "ok", "ok")),
        ("SSR while up, monitor netdev kept, no sleep in between",
         ("ok", "ssr", "ok", "ok", "ok")),
        ("SSR while up, then the script's sleep deletes opairsharerx0",
         ("ok", "ssr", "sleep", "ok", "ok")),
    )
    for title, seq in chains:
        s = fresh()
        out = []
        for step in seq:
            try:
                if step == "sleep":
                    r = sleep(s, True)
                elif step == "ssr":
                    r = ssr(s)
                elif step == "poison":
                    r = poison(s)
                elif s["up"] is not None:
                    sleep(s, True)
                    r = wake(s, step, True)
                else:
                    r = wake(s, step, True)
            except Fail as e:
                out.append("%s=FAIL(%s)" % (step, str(e).split(":")[0]))
                break
            out.append("%s=%s" % ({"ok": "wake", "busy_early": "wake*"}.get(step, step), r or "0"))
        print("  %-62s %s" % (title + ":", " -> ".join(out)))


if __name__ == "__main__":
    sys.exit(main())
