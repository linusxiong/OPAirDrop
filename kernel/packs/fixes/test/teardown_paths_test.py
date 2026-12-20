#!/usr/bin/env python3
"""After a WonderTap stop whose bridge drain timed out: every order of the ways the kernel,
the stack and the user can reach the retained adapters, with the real call sequences
(qcacld-3.0 / cfg80211 6.12 as built for canoe), including the vdev sync (DSC) and
adapter->delete_in_progress. Modes: --current (fixes/0001-0003 as loaded on 2026-12-17),
default = fixes/0004 (refusal in the wrapper, retained adapters keep their vdev across a
close, deinit early returns reported, unrecoverable state).

Paths modelled (function by function, see fixes/README.md):
  nl80211 DEL_INTERFACE: nl80211_del_interface -> dev_close (NETDEV_GOING_DOWN -> cfg80211_leave;
    ndo_stop = hdd_stop -> osif_vdev_sync_trans_start -> hdd_stop_no_trans -> hdd_stop_adapter
    (PASSTHRU: hdd_stop_station_adapter -> hdd_vdev_destroy; MONITOR: hdd_stop_mon_adapter ->
    vdev destroy) -> hdd_deinit_adapter -> clear DEVICE_IFACE_OPENED -> idle timer if nothing
    open; NETDEV_DOWN) -> cfg80211_remove_virtual_intf -> rdev_del_virtual_intf ->
    wlan_hdd_del_virtual_intf (delete_in_progress = true; osif_vdev_sync_trans_start_wait;
    osif_vdev_sync_unregister; wait_for_ops; __wlan_hdd_del_virtual_intf; trans_stop;
    osif_vdev_sync_destroy).
  ip link set wonder0 down/up: wonder_stop -> wondertap_deinit -> wlan_hdd_wondertap_deinit;
    wonder_start -> wondertap_init -> wlan_hdd_wondertap_init (refused while retained).
  opairshare_teardown_retry: rtnl_lock -> wlan_hdd_wondertap_deinit(saved params).
  SSR (hdd_wlan_shutdown) and rmmod qca_cld3 (__hdd_soc_remove): wlan_hdd_wondertap_unregister_ops
    (force): aux pre-stop, opairshare_pas_mgmt_abandon, dev_close, hdd_stop_adapter,
    hdd_deinit_adapter, sync unregister/destroy (NULL tolerated: QDF_BUG is a no-op in this
    build), __wlan_hdd_destroy_wondertap_intf -> hdd_close_adapter; then rmmod closes every
    other adapter (unregister_netdevice).
  rmmod wonder: component unbind -> wondertap_unregister_ops (pointer) + ieee80211_unregister_hw
    (wonder_stop only for an interface that is up).
  Wi-Fi off: wlan0 down; __hdd_psoc_idle_shutdown runs hdd_wlan_stop_modules only when no hdd
    interface is open (firmware off: completions of frames it held never come).
Checks: no unregister with the aux ETH_P_ALL tap (BUG_ON ptype_all) or the flow dev_hold (RTNL
stall); the retained adapter never freed while g_wt_ctx points at it (use after free); a
retained adapter's vdev never destroyed while frames are with the firmware; the retry never
fails silently; and from every reachable state, the late completions followed by one retry
end clean (context freed, adapters gone or deletable) -- or, only where that is impossible,
the driver says `unrecoverable`."""
import sys

MODE = "c3" if "--current" in sys.argv else "c4" if "--c4" in sys.argv else "new"
# drop one part of 0004 to show each is needed; --lenient: a destroyed retained vdev is noted, not fatal
F1 = MODE != "c3" and "--no-f1" not in sys.argv   # refusal in the wrapper
F2 = MODE != "c3" and "--no-f2" not in sys.argv   # close keeps a retained adapter's vdev
F3 = MODE != "c3" and "--no-f3" not in sys.argv   # deinit early returns reported, sync kept
F4 = MODE == "new" and "--no-f4" not in sys.argv   # a first stop that cannot start is retained
LENIENT = "--lenient" in sys.argv


class Fail(Exception):
    pass


def fresh():
    ad = lambda: dict(reg=True, up=True, opened=True, vdev=True, sync="reg", dip=False, freed=False)
    return dict(wt=ad(), aux=ad(), tap=True, flow=True, ctx=True, state="ok", reason="",
                pending=2, fw=True, wonder0=True, wonder=True, unloaded=False)


def err(s, why):
    raise Fail(why)


def holds(s, a):
    return s["ctx"] and s["state"] in ("retained", "unrec") and a in ("wt", "aux")


def hdd_stop_adapter(s, a):
    if s[a]["vdev"]:
        if a == "wt" and holds(s, a) and s["pending"] > 0 and not LENIENT:
            err(s, "retained wondertap0 vdev destroyed while frames are with the firmware")
        s[a]["vdev"] = False
        if a == "wt":
            s["pending"] = 0                    # the firmware flushes the vdev's frames


def hdd_stop(s, a):                             # ndo_stop
    ad = s[a]
    if ad["sync"] != "reg":
        return "EAGAIN"
    if not ad["opened"]:
        return "ENODEV"
    if F2 and holds(s, a):
        return 0                                # 0004: queues stopped, vdev kept, still open
    hdd_stop_adapter(s, a)
    ad["opened"] = False
    return 0


def dev_close(s, a):
    if s[a]["reg"] and s[a]["up"]:
        hdd_stop(s, a)                          # its result is ignored by the kernel
        s[a]["up"] = False


def unregister(s, a):                           # hdd_close_adapter -> unregister_netdevice
    if a == "aux" and s["tap"]:
        err(s, "BUG_ON(ptype_all): opairsharerx0 unregistered with the aux tap")
    if a == "wt" and s["flow"]:
        err(s, "RTNL stall: wondertap0 unregistered with the flow dev_hold")
    s[a]["reg"] = False
    s[a]["freed"] = True
    s[a]["sync"] = "gone"


def nl80211_del(s, a):
    ad = s[a]
    if not ad["reg"]:
        return "ENODEV"
    dev_close(s, a)
    if F1 and holds(s, a):
        return "EBUSY"                          # 0004: refused before anything else
    ad["dip"] = True
    if ad["sync"] != "reg":
        return "EAGAIN"
    ad["sync"] = "unreg"
    if holds(s, a):                             # the inner check (0002), reached only without F1
        ad["sync"] = "gone"                     # the wrapper destroys it after our -EBUSY
        return "EBUSY"
    hdd_stop_adapter(s, a)
    ad["opened"] = False
    if a == "wt" and s["ctx"]:
        unregister(s, a)
        err(s, "use after free: wondertap0 freed while g_wt_ctx points at it")
    unregister(s, a)
    return 0


def stop_intf(s):
    if s["pending"] > 0:
        s["tap"] = False                        # 0001: aux route detached
        s["flow"] = False                       # 0002: flow bind force-forgotten
        return "ETIMEDOUT"
    s["tap"] = False                            # opairshare_aux_stop
    dev_close(s, "wt")
    hdd_stop_adapter(s, "wt")
    s["wt"]["opened"] = False
    return 0


def retain_unstarted(s, reason):
    """0004 (final): a first stop that could not start is retained like a drain timeout; the
    aux route is detached (netdev level, under RTNL); the flow bind stays (releasing it needs
    the bridge paused, i.e. WMI without the vdev transition) -- every delete is refused, so
    only the retry's stop or the force cleanup can meet it, and both release it first."""
    s["tap"] = False
    s["state"], s["reason"] = "retained", reason


def deinit(s, why=None):
    """why: None, or what makes this call fail before the stop: 'busy' (a psoc transition
    such as Wi-Fi off/on or recovery: osif_vdev_sync_trans_start_wait -EBUSY/-EINVAL),
    'notready' (wlan_hdd_validate_context fails)"""
    if not s["ctx"]:
        return "ENOENT"
    wt = s["wt"]
    if wt["freed"]:
        err(s, "use after free: deinit on a freed wondertap0")
    first = s["state"] == "ok"
    if wt["sync"] != "reg" or why == "busy":
        gone = wt["sync"] != "reg"
        if first:
            if F4:
                retain_unstarted(s, "vdev_sync_gone" if gone else "vdev_sync_busy")
            else:
                return "silent"                 # logged, but state ok and nothing torn down
        if F3:
            if gone:
                s["state"], s["reason"] = "unrec", "sync_gone"
                return "ENOLINK"
            return "EAGAIN"
        return None                             # silent return
    if not s["fw"] or why == "notready":
        if first:
            if F4:
                retain_unstarted(s, "driver_not_ready")
                return "EAGAIN"
            wt["sync"] = "gone"                 # stock destroy_sync path, context left
            return "silent"
        if F3:
            return "EAGAIN"                     # sync kept: retry later
        wt["sync"] = "gone"                     # stock destroy_sync path
        return None
    rc = stop_intf(s)
    if rc:
        if s["state"] != "unrec":
            s["state"], s["reason"] = "retained", "drain"
        return "EBUSY"
    s["state"], s["reason"] = "ok", ""
    s["tap"] = False
    s["flow"] = False
    s["ctx"] = False                            # g_wt_ctx goes with the adapter
    unregister(s, "wt")
    return 0


def force_cleanup(s):                           # wlan_hdd_wondertap_unregister_ops(force)
    if not s["ctx"]:
        return
    if s["wt"]["freed"]:
        err(s, "use after free: force cleanup on a freed wondertap0")
    s["tap"] = False
    s["flow"] = False
    s["pending"] = 0                            # abandoned
    s["state"] = "ok"
    dev_close(s, "wt")
    hdd_stop_adapter(s, "wt")
    s["wt"]["opened"] = False
    s["ctx"] = False
    unregister(s, "wt")


def script_after_stop(s):
    """awdl-stack.sh link_teardown after `ip link set wonder0 down`: opairshare_wondertap_retained
    0 -> the stop counts as done: wonder0 and opairsharerx0 are deleted; else rc 26, nothing"""
    if s["ctx"] and s["state"] in ("retained", "unrec"):
        return
    if s["aux"]["reg"]:
        nl80211_del(s, "aux")


def ev(s, e):
    if e in ("down", "down_busy", "down_notready"):
        if s["wonder0"] and s["wonder"]:
            deinit(s, {"down": None, "down_busy": "busy", "down_notready": "notready"}[e])
            s["wonder0"] = False                # wonder marks itself down whatever happened
    elif e == "script":
        script_after_stop(s)
    elif e == "del_wt":
        nl80211_del(s, "wt")
    elif e == "del_aux":
        nl80211_del(s, "aux")
    elif e == "up_w0":
        if s["wonder"] and not s["wonder0"]:
            if s["ctx"] and s["state"] in ("retained", "unrec"):
                pass                            # 0003: init refused (-EBUSY)
            elif s["ctx"]:
                err(s, "init allocated a new context over one a stop left behind (state ok)")
            else:
                s["fresh"] = True               # a new context: outside this model
    elif e in ("late1", "late2"):
        if s["pending"] > 0 and s["wt"]["vdev"] and s["fw"]:
            s["pending"] -= 1
    elif e == "retry":
        if s["ctx"] and s["state"] in ("retained", "unrec"):
            rc = deinit(s)
            if rc is None:
                err(s, "retry failed silently")
    elif e == "ssr":
        force_cleanup(s)
        s["fw"] = True
    elif e == "rmmod_wonder":
        if s["wonder0"]:
            deinit(s)
        s["wonder0"] = False
        s["wonder"] = False
    elif e == "wifi_off":
        if not any(s[a]["reg"] and s[a]["opened"] for a in ("wt", "aux")):
            s["fw"] = False                     # idle shutdown: firmware off
            for a in ("wt", "aux"):
                s[a]["vdev"] = False
    elif e == "wifi_on":
        s["fw"] = True
    elif e == "rmmod_qca":
        force_cleanup(s)
        for a in ("wt", "aux"):
            if s[a]["reg"]:
                unregister(s, a)
        s["unloaded"] = True


EVENTS = ["script", "del_wt", "del_aux", "up_w0", "late1", "late2", "retry", "ssr", "rmmod_wonder",
          "wifi_off", "wifi_on", "rmmod_qca"]


def copy(s):
    return {k: (dict(v) if isinstance(v, dict) else v) for k, v in s.items() if k != "log"}


def key(s):
    return tuple(sorted((k, tuple(sorted(v.items())) if isinstance(v, dict) else v) for k, v in s.items()))


def recover(s):
    """the late completions, then one retry; then the script's own delete of opairsharerx0"""
    s = copy(s)
    for _ in range(3):
        ev(s, "late1")
    if s["ctx"] and s["state"] in ("retained", "unrec"):
        rc = deinit(s)
        if rc is None:
            err(s, "retry failed silently")
    if s["ctx"] and s["state"] == "ok" and not s["wonder0"]:
        raise Fail("the stop never ran but nothing says so (state ok, context and adapters left)")
    if s["ctx"]:
        if MODE != "c3" and s["state"] == "unrec" and s["reason"]:
            return "unrecoverable(%s)" % s["reason"]
        raise Fail("not recoverable after all completions and a retry, and not reported (state=%s)" % s["state"])
    if s["aux"]["reg"]:
        rc = nl80211_del(s, "aux")
        if rc:
            raise Fail("opairsharerx0 cannot be deleted after the recovery (%s)" % rc)
    return "clean"


def main():
    seen = set()
    stats = {"states": 0, "clean": 0, "unrecoverable": 0}
    stack = []
    for first in ("down", "down_busy", "down_notready"):
        for pend in (0, 2):
            s0 = fresh()
            s0["pending"] = pend
            try:
                ev(s0, first)
            except Fail as f:
                return "FAIL (%s): %s\n  path: %s" % (MODE, f, first)
            stack.append((s0, frozenset(), ["pending=%d" % pend, first]))
    while stack:
        s, used, path = stack.pop()
        k = (key(s), used)
        if k in seen:
            continue
        seen.add(k)
        stats["states"] += 1
        if not s["unloaded"] and not s.get("fresh"):
            try:
                r = recover(s)
            except Fail as f:
                return "FAIL (%s): %s\n  path: %s" % (MODE, f, " ".join(path))
            stats["clean" if r == "clean" else "unrecoverable"] += 1
            if MODE != "c3" and r != "clean" and "ssr" not in path and "wifi_off" not in path:
                return "FAIL (%s): %s without SSR/Wi-Fi off\n  path: %s" % (MODE, r, " ".join(path))
        if s["unloaded"] or s.get("fresh"):
            continue
        for e in EVENTS:
            if e in used:
                continue
            n = copy(s)
            try:
                ev(n, e)
            except Fail as f:
                return "FAIL (%s): %s\n  path: %s" % (MODE, f, " ".join(path + [e]))
            stack.append((n, used | {e}, path + [e]))
    return "ok (%s): %d reachable states; after the completions and one retry: %d clean, %d unrecoverable (reported)" % (
        MODE, stats["states"], stats["clean"], stats["unrecoverable"])


print(main())


def device_sequence():
    """the order run on the phone on 2026-12-17 00:42 (hold 1 = one frame with the firmware)"""
    s = fresh()
    s["pending"] = 1
    out = []
    MODE_ = MODE
    for e in ["down", "del_wt", "del_aux", "up_w0", "late1", "retry"]:
        try:
            ev(s, e)
            out.append("%s:ok" % e)
        except Fail as f:
            out.append("%s:FAIL %s" % (e, f))
            break
    return "device order (%s%s): %s" % (MODE_, ", lenient" if LENIENT else "", " ".join(out))


if "--device" in sys.argv:
    print(device_sequence())


def first_stop_cases():
    """a first stop that cannot start (Wi-Fi off/on or recovery racing it), then what the
    script and the user do next"""
    out = []
    for first in ("down_busy", "down_notready"):
        for then in (["script"], ["up_w0"], ["wifi_off", "wifi_on", "retry", "late1", "late2", "retry", "script"]):
            s = fresh()
            s["pending"] = 1
            steps = [first] + then
            res = "ok"
            for e in steps:
                try:
                    ev(s, e)
                except Fail as f:
                    res = "FAIL at %s: %s" % (e, f)
                    break
            if res == "ok":
                res = "ok, state=%s reason=%s ctx=%s" % (s["state"], s["reason"] or "-", s["ctx"])
            out.append("  %s: %s" % (" ".join(steps), res))
    return "first stop that cannot start (%s):\n%s" % (MODE, "\n".join(out))


if "--first" in sys.argv:
    print(first_stop_cases())
