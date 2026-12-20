#!/usr/bin/env python3
"""The phone's Wi-Fi country across AWDL sessions (fixes/0007). Default: fixes/0007; --old:
1.0.7.1 / fixes/0001-0006, where wlan_hdd_wondertap_init() sets the country wonder cached from
`wonder-ven feed` ("CN" unless the script passes one) and wlan_hdd_wondertap_deinit() sets the
same one again; only the init's own failure path restores the country it read.

Modelled: hdd_reg_set_country() (a user country; hdd_country_change_update_sta() disconnects
a STA link whose channel the new country disables, wlan_hdd_regulatory.c), the init's country
stage and its failure unwind (mem_malloc_failed), the deinit, the SSR force cleanup (no
deinit), a framework or user country change at any time (`cmd wifi force-country-code`).
Countries (only what matters here; the 6 GHz rules come from the firmware regdb, the host
regdb is built without 6 GHz): US allows 5745 at 80 MHz and has 6 GHz; CN allows 5745 at 80
MHz, no 6 GHz; JP no 5745, 6 GHz; "00" (world) 5745 not enabled (not a country of its own:
the requested one is kept after the session, as before; --no-world-rule drops that).
Checks: (C1) a session only runs on a country that allows its channel; (C2) when no session
is up, the country is the phone's own (the one the framework set last), never one a session
imposed; (C3) a session never changes a country that already allows 5745, so a 6 GHz STA on a
US phone stays connected."""
import itertools
import sys

OLD = "--old" in sys.argv
WORLD_RULE = not OLD and "--no-world-rule" not in sys.argv   # no restore of "00" (fixes/0007)
REAL = {"US": True, "CN": True, "JP": True, "00": False}
ALLOWS_5745 = {"US": True, "CN": True, "JP": False, "00": False}
SIX_GHZ = {"US": True, "CN": False, "JP": True, "00": False}
REQUESTED = "CN"                                  # wonder-ven feed default


class Fail(Exception):
    pass


def fresh(cc):
    return dict(cur=cc, want=cc, up=False, saved=None, setcc=None, changed=False, ambig=False,
                changes=0)


def set_cur(s, cc):                               # an effective change: a firmware channel list
    if s["cur"] != cc:
        s["changes"] += 1
    s["cur"] = cc


def framework(s, cc):
    # Known limit: during a session that imposed a country, the framework setting that very
    # country cannot be told from the session's own by value; the end of the session then
    # restores the earlier one. Counted, not failed.
    if not OLD and s["changed"] and cc == s["setcc"]:
        s["ambig"] = True
    s["cur"] = cc
    s["want"] = cc


def enter(s):                                     # the init's country stage
    curr = s["cur"]
    if OLD:
        s["saved"] = curr                         # restored by the failure path only
        set_cur(s, REQUESTED)
        return
    if s["changed"] and curr != s["setcc"]:
        s["changed"] = False                      # changed by someone else since: theirs
    if ALLOWS_5745[curr]:
        return
    if WORLD_RULE and not s["changed"] and not REAL[curr]:
        set_cur(s, REQUESTED)                     # kept after the session, as before
        return
    if not s["changed"]:
        s["saved"] = curr
    set_cur(s, REQUESTED)
    s["setcc"] = REQUESTED
    s["changed"] = True


def leave(s, failure):
    if OLD:
        set_cur(s, s["saved"] if failure else REQUESTED)
        return
    if not s["changed"]:
        return
    s["changed"] = False
    if s["cur"] == s["setcc"]:                    # otherwise someone changed it: left alone
        set_cur(s, s["saved"])


def wake(s, fail):
    if s["up"]:
        return
    before = s["cur"]
    enter(s)
    if not ALLOWS_5745[s["cur"]]:
        raise Fail("C1: session started on %s, which does not allow 5745" % s["cur"])
    if ALLOWS_5745[before] and s["cur"] != before:
        raise Fail("C3: the session changed %s to %s although %s allows 5745%s" %
                   (before, s["cur"], before,
                    " (its 6 GHz STA is disconnected)" if SIX_GHZ[before] and
                    not SIX_GHZ[s["cur"]] else ""))
    if fail:
        leave(s, True)
    else:
        s["up"] = True


def sleep(s):
    if s["up"]:
        leave(s, False)
        s["up"] = False


def ssr(s):
    s["up"] = False                               # force cleanup, no deinit


def check_idle(s):
    if not REAL[s["want"]] and s["cur"] in (s["want"], REQUESTED):
        return                                    # no country of its own: CN may stay
    if not s["up"] and not s["changed"] and not s["ambig"] and s["cur"] != s["want"]:
        raise Fail("C2: no session is up and the country is %s, the phone's is %s" %
                   (s["cur"], s["want"]))


EVENTS = [("wake", lambda s: wake(s, False)), ("wake_fail", lambda s: wake(s, True)),
          ("sleep", sleep), ("ssr", ssr)] + \
         [("set_%s" % c, (lambda c: lambda s: framework(s, c))(c)) for c in ALLOWS_5745]


def world_cycles():
    """(C4) A phone with no country of its own ("00": Wi-Fi never on, the framework never set
    one) changes country at most once over many sleep/wake cycles; each change is a firmware
    channel-list update the wake waits for (hdd_reg_wait_for_country_change, up to 4.5 s)."""
    s = fresh("00")
    for _ in range(4):
        wake(s, False)
        sleep(s)
    if s["changes"] > 1:
        raise Fail("C4: a phone in the world domain changed country %d times over 4 sleep/wake "
                   "cycles" % s["changes"])
    return s["changes"]


def main():
    try:
        w = world_cycles()
    except Fail as e:
        print("FAIL (%s): %s" % ("old" if OLD else "fixes/0007", e))
        return 1
    n = ambig = 0
    for start in ALLOWS_5745:
        for seq in itertools.product(EVENTS, repeat=5):
            s = fresh(start)
            path = []
            try:
                for name, fn in seq + (("sleep", sleep),):
                    fn(s)
                    path.append(name)
                    check_idle(s)
                # a session that ended by SSR is given back at the end of the next one
                wake(s, False)
                sleep(s)
                check_idle(s)
            except Fail as e:
                print("FAIL (%s, phone country %s) after %s: %s" % (
                    "old" if OLD else "fixes/0007", start, " -> ".join(path) or "(start)", e))
                return 1
            n += 1
            ambig += s["ambig"]
    print("%s: %d sequences (5 events, 4 starting countries), all checks pass; %d with the "
          "framework setting the session's own country during it (not checked); world domain: "
          "%d change(s) over 4 sleep/wake cycles" % ("old" if OLD else "fixes/0007", n, ambig, w))
    return 0


if __name__ == "__main__":
    sys.exit(main())
