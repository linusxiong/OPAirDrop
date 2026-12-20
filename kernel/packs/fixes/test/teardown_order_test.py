#!/usr/bin/env python3
"""Teardown orders after a stop whose bridge drain times out (fixes/0001 + fixes/0002),
modelled on the driver's paths; every order of: the failed stop, late completions,
nl80211 deletion of wondertap0 / opairsharerx0 / wonder0, retries, SSR (force cleanup).

Checks in every reachable state: no netdev deleted with a packet handler attached
(BUG_ON ptype_all), none deleted while a dev_hold is outstanding (RTNL stall), the
retained adapter never freed while the retry or SSR path can still reach it (use after
free); and at every end state where all completions arrived and a retry or SSR ran:
teardown ok, pending 0, flow bind and aux route gone.
An `up` (WonderTap init) while retained must be refused (fixes/0003); after a clean finish
it starts a fresh stack. --old models the code before fixes/0002/0003, --none before all.
Not covered: real firmware timing, the wonder module's own state across rmmod, rmmod
qca_cld3 while retained (assumed to take the SSR force-cleanup path), RTNL ordering inside
the kernel, and deletion paths other than nl80211 (none known for these netdevs).
The retry is the root-only write to opairshare_teardown_retry (modelled as retry events)."""
import itertools
import sys

MODE = "new"
if "--old" in sys.argv:
    MODE = "old"
if "--none" in sys.argv:
    MODE = "none"
P = 2  # frames still with the firmware at the first stop


def start():
    return dict(pending=P, flow=True, tap=True, wt=True, aux=True, wonder0=True,
                retained=False, stopped=False, ssr=False, err=None, retries=0)


def stop(s):
    """__wlan_hdd_stop_wondertap_intf via wlan_hdd_wondertap_deinit"""
    if s["pending"] > 0 and not s["ssr"]:
        if MODE != "none":
            s["tap"] = False                    # fixes/0001: aux route detached
        if MODE == "new":
            s["flow"] = False                   # fixes/0002: flow bind force-forgotten
        s["retained"] = True
        return
    s["tap"] = False
    s["flow"] = False
    s["wt"] = False                             # adapter destroyed
    s["aux"] = False                            # aux monitor stopped
    s["retained"] = False
    s["stopped"] = True


def delete(s, dev):
    if MODE == "new" and s["retained"] and dev in ("wt", "aux"):
        return                                  # -EBUSY
    if not s[dev]:
        return
    if dev == "aux" and s["tap"]:
        s["err"] = "BUG_ON(ptype_all): opairsharerx0 deleted with the aux tap"
    if dev == "wt" and s["flow"]:
        s["err"] = "stall: wondertap0 deleted while the flow bind holds it (RTNL)"
    if dev == "wt" and s["retained"]:
        s["wt_freed_while_retained"] = True
    s[dev] = False


EVENTS = ["stop", "late", "late2", "del_wt", "del_aux", "del_wonder0", "retry", "retry2", "ssr", "up"]


def apply(s, e):
    s = dict(s)
    if s.get("restarted"):
        return s                                # a fresh stack: outside this model's scope
    if e == "stop":
        stop(s)
    elif e in ("late", "late2"):
        if s["pending"] > 0:
            s["pending"] -= 1
    elif e == "del_wt":
        delete(s, "wt")
    elif e == "del_aux":
        delete(s, "aux")
    elif e == "del_wonder0":
        s["wonder0"] = False                    # wonder's own netdev: no tap, no hold
    elif e in ("retry", "retry2"):
        if s["retained"]:
            if s.get("wt_freed_while_retained"):
                s["err"] = "use after free: retry on a freed retained adapter"
            else:
                s["retries"] += 1
                stop(s)
    elif e == "up":
        # `ip link set wonder0 up` -> WonderTap init (fixes/0003: refused while retained)
        if s["retained"]:
            if MODE != "new":
                s["err"] = "init allocated a new context over the retained one (lost adapter/frames)"
        elif not s["wt"]:
            s["wt"] = s["aux"] = s["tap"] = s["flow"] = True    # a fresh, normal stack
            s["pending"] = 0
            s["stopped"] = False
            s["restarted"] = True
    elif e == "ssr":
        if s.get("wt_freed_while_retained") and s["retained"]:
            s["err"] = "use after free: SSR cleanup on a freed retained adapter"
        s["ssr"] = True
        s["pending"] = 0                        # firmware gone: abandoned
        s["flow"] = False
        s["tap"] = False
        s["wt"] = False
        s["aux"] = False
        s["retained"] = False
        s["stopped"] = True
    return s


def run():
    n = 0
    for order in itertools.permutations(EVENTS):
        if order[0] != "stop":
            continue                            # the first event is the failed stop
        s = start()
        for e in order:
            s = apply(s, e)
            if s["err"]:
                return f"FAIL ({MODE}): {s['err']}\n  order: {' '.join(order)}"
        n += 1
        if s.get("restarted"):
            continue                            # a new stack came up after a clean finish
        if s["pending"] == 0 and (s["retries"] or s["ssr"] or s["stopped"]):
            if s["retained"] or s["flow"] or s["tap"]:
                return f"FAIL ({MODE}): end state not clean {s}\n  order: {' '.join(order)}"
    return f"ok ({MODE}): {n} orders, no BUG, no stall, no use after free, clean end states"


print(run())
