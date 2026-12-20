package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AwdlPowerTest {

    // 参数顺序：transferBusy, connectionBusy, hotspot, sendActive, screenOn, receive, bleScan,
    // now, bleWakeUntil, idleHeld。idleHeld=false 时与改动前的判据一致（busy 拆成两项）。

    @Test
    public void onlyRepeatableFailuresStopAutoInstallForTheBoot() {
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("preflight", 21, ""));
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("preflight", 24, ""));
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("driver-swap", 18, ""));
        // A driver that could not stop: every script command refuses until a restart.
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("driver-stop", 26, ""));
        // Unless it can still finish the stop: the script lifts the mark once it says so.
        org.junit.Assert.assertFalse(AwdlPower.Policy.failedForGood("driver-stop", 26, "", true));
        org.junit.Assert.assertTrue(com.oshare.airdrop.StackState.parse("stack failed boot=b rc=26 stage=driver-stop"
                + " detail=the driver's stop failed: opairshare_wondertap_retained=1 (retry possible)", "b")
                .driverStopRetryPossible());
        org.junit.Assert.assertFalse(com.oshare.airdrop.StackState.parse("stack failed boot=b rc=26 stage=driver-stop"
                + " detail=the driver's stop failed: WonderTap stop failed -110", "b").driverStopRetryPossible());
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("driver-swap", 12,
                "unknown symbol cnss_set_vendor_wonder_priv_data in qca_cld3_peach_v2"));
        // The HAL holding the driver, or wonder without a wiphy: may pass on the next try.
        org.junit.Assert.assertFalse(AwdlPower.Policy.failedForGood("driver-swap", 10, ""));
        org.junit.Assert.assertFalse(AwdlPower.Policy.failedForGood("driver-swap", 16, ""));
        org.junit.Assert.assertFalse(AwdlPower.Policy.failedForGood("driver-swap", 12, ""));
        org.junit.Assert.assertFalse(AwdlPower.Policy.failedForGood("wifi", 4, ""));
        // Report A: no rate control algorithm for wonder. The script says it as the kernel's
        // refusal, so the autoload does not try again (and blink Wi-Fi) every 10 minutes.
        org.junit.Assert.assertTrue(AwdlPower.Policy.failedForGood("driver-swap", 16,
                "wonder_probe: mac80211 has no rate control algorithm for it"
                        + " (Failed to select rate control algorithm, Ret: -2)"));
    }

    @Test
    public void activeTransferAlwaysStaysAwakeEvenWithHotspotOrScreenOff() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(true, true, true, false, false, false, true, 1000, 0, false));
    }

    @Test
    public void hotspotForcesSleepWhenIdle() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, true, true, true, true, false, 1000, 5000, false));
    }

    @Test
    public void sendSheetKeepsAwakeWhenNoHotspot() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, false, true, 1000, 0, false));
    }

    @Test
    public void sendSheetSleepsWhenScreenOff() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, false, false, false, 1000, 0, false));
    }

    @Test
    public void screenOnReceiveWithoutBleScanStaysAwake() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, false, 1000, 0, false));
    }

    @Test
    public void screenOnReceiveWithBleScanRespectsWakeWindow() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, true, 1000, 2000, false));
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, true, 2000, 2000, false));
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, true, 3000, 2000, false));
    }

    @Test
    public void screenOffIdleSleeps() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, false, true, false, 1000, 5000, false));
    }

    @Test
    public void anyOpenConnectionKeepsAwakeWithoutHold() {
        // 拆开之前的 busy 就是「有连接开着」：一条只答过 /Discover 的连接照旧让 AWDL 醒着。
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, true, false, false, false, false, false, 1000, 0, false));
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, true, true, false, true, true, true, 1000, 0, false));
    }

    @Test
    public void holdSuppressesKnockWindowAndIdleConnection() {
        // 敲门窗口还开着、还有一条空等的连接，hold 生效时两者都不再撑着链路。
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, true, 1000, 50_000, true));
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, true, false, false, true, true, true, 1000, 50_000, true));
    }

    @Test
    public void holdNeverInterruptsTransferOrSendPage() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(true, true, false, false, true, true, true, 1000, 0, true));
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, true, true, 1000, 0, true));
    }

    @Test
    public void holdHasNoEffectWithoutBleScanner() {
        // 没有敲门扫描就没有人能把链路叫回来：保持原来的亮屏常醒，连接也照旧撑着。
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true, false, 1000, 0, true));
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, true, false, false, false, false, false, 1000, 0, true));
    }

    @Test
    public void holdEligibleOnlyWhenPassiveReasonsAloneKeepTheLinkUp() {
        // 敲门窗口开着 / 只有空等连接：可以让路。
        assertTrue(AwdlPower.Policy.holdEligible(false, false, false, false, true, true, true, 1000, 5000));
        assertTrue(AwdlPower.Policy.holdEligible(false, true, false, false, true, true, true, 9000, 5000));
        // 被动理由都没了：链路本来就会照常睡，不另挂 hold。
        assertFalse(AwdlPower.Policy.holdEligible(false, false, false, false, true, true, true, 9000, 5000));
        // 传输、热点、发送页、息屏、接收关、没有扫描器：都不让路。
        assertFalse(AwdlPower.Policy.holdEligible(true, true, false, false, true, true, true, 1000, 5000));
        assertFalse(AwdlPower.Policy.holdEligible(false, false, true, false, true, true, true, 1000, 5000));
        assertFalse(AwdlPower.Policy.holdEligible(false, false, false, true, true, true, true, 1000, 5000));
        assertFalse(AwdlPower.Policy.holdEligible(false, false, false, false, false, true, true, 1000, 5000));
        assertFalse(AwdlPower.Policy.holdEligible(false, false, false, false, true, false, true, 1000, 5000));
        assertFalse(AwdlPower.Policy.holdEligible(false, false, false, false, true, true, false, 1000, 5000));
    }

    @Test
    public void wakeBackoffGrowsThenPauses() {
        assertEquals(0L, AwdlPower.Policy.wakeBackoffMs(0));
        assertEquals(30_000L, AwdlPower.Policy.wakeBackoffMs(1));
        assertEquals(120_000L, AwdlPower.Policy.wakeBackoffMs(2));
        assertEquals(-1L, AwdlPower.Policy.wakeBackoffMs(3));
        assertEquals(-1L, AwdlPower.Policy.wakeBackoffMs(7));
    }

    @Test
    public void initialStateSyncsWithLinkAndDriverReadiness() {
        // 驱动已装且隧道不在（进程冷启前已休眠）→ 直接对齐 SLEEPING，避免卡在 AWAKE。
        assertEquals(AwdlPower.State.SLEEPING, AwdlPower.Policy.initialState(false, true));
        // 隧道在线 → AWAKE（后续由 evaluate 决定是否休眠）。
        assertEquals(AwdlPower.State.AWAKE, AwdlPower.Policy.initialState(true, true));
        // 本次开机尚未装驱动 → 保持 AWAKE，使磁贴按链路缺失引导去功能页建链而非误显绿灯。
        assertEquals(AwdlPower.State.AWAKE, AwdlPower.Policy.initialState(false, false));
    }

    // ------------------------------------------------------------------ report B: wakes that keep failing

    private static java.util.List<String> lines(String... l) {
        return java.util.Arrays.asList(l);
    }

    @Test
    public void aWakeFailureIsNamedByWhatLinkUpSaid() {
        // The su path (cmd_wake) after awdld's wake-iface had failed, as in report B.
        assertEquals("link_up: RTNETLINK answers: Operation already in progress",
                AwdlPower.Policy.wakeFailureSignature(lines(
                        "STACK_SCRIPT_BEGIN",
                        "link up refused (RTNETLINK answers: Device or resource busy); retry 1 in 3s",
                        "link up failed after 2 tries: RTNETLINK answers: Operation already in progress",
                        "WAKE_FAILED link_up (RTNETLINK answers: Operation already in progress)")));
        assertEquals("link_up: wonder-ven feed failed",
                AwdlPower.Policy.wakeFailureSignature(lines("WAKE_IFACE_FAILED link_up (wonder-ven feed failed)")));
        // Not link_up's: no restart is ever asked for these.
        assertNull(AwdlPower.Policy.wakeFailureSignature(lines("WAKE_FAILED start_daemon")));
        assertNull(AwdlPower.Policy.wakeFailureSignature(lines("CTL_POWER timeout wake 12")));
        assertNull(AwdlPower.Policy.wakeFailureSignature(lines("WAKE_SKIPPED driver not loaded")));
        assertNull(AwdlPower.Policy.wakeFailureSignature(lines("WAKE_FAILED link_up (unknown)")));
        assertNull(AwdlPower.Policy.wakeFailureSignature(null));
    }

    @Test
    /** The rule alone; "once per run", across the restart's own answer, is WakeRunTest's. */
    public void theRestartRuleAsksForTwoSameFailuresAndNothingForbidding() {
        String ealready = "link_up: RTNETLINK answers: Operation already in progress";
        String ebusy = "link_up: RTNETLINK answers: Device or resource busy";
        // First failure: nothing to compare with.
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, null, false, 1, false, false, false));
        // The same way twice: once.
        assertTrue(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 1, false, false, false));
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, true, 1, false, false, false));
        // A start refused for the station's links: the STA's state, which no reload changes.
        String coex = "link_up: RTNETLINK answers: Operation not permitted; stage=concurrency rc=-1; coex-refused: Wi-Fi"
                + " multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel (reason=channels conns=sta:5180,sta:6455)";
        assertFalse(AwdlPower.Policy.shouldRestart(coex, coex, false, 1, false, false, false));
        // Nor one refused while Wi-Fi reconnects right after a firmware restart: the next try works.
        String fw = "link_up: RTNETLINK answers: Device or resource busy; stage=sta-connection-in-progress rc=-114;"
                + " fw-restarted: Wi-Fi restarted, reconnecting";
        assertFalse(AwdlPower.Policy.shouldRestart(fw, fw, false, 1, false, false, false));
        String reloaded = "link_up: RTNETLINK answers: Device or resource busy; stage=sta-connection-in-progress rc=-114;"
                + " driver-reloaded: the Wi-Fi driver was reloaded, reconnecting";
        assertFalse(AwdlPower.Policy.shouldRestart(reloaded, reloaded, false, 1, false, false, false));
        assertEquals("AWDL wake failed 3 times in a row; automatic wake paused: Wi-Fi was reconnecting after a firmware"
                + " restart", AwdlPower.Policy.pausedTitle(3, fw));
        assertEquals("AWDL wake failed 4 times in a row; automatic wake paused: Wi-Fi multi-link (5 GHz + 6 GHz)"
                + " conflicts with AirDrop's channel", AwdlPower.Policy.pausedTitle(4, coex));
        assertEquals("AWDL wake failed 4 times in a row; automatic wake paused",
                AwdlPower.Policy.pausedTitle(4, "link_up: RTNETLINK answers: Device or resource busy"));
        // Two different failures are not a pattern.
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ebusy, false, 1, false, false, false));
        assertFalse(AwdlPower.Policy.shouldRestart(null, null, false, 1, false, false, false));
        // A stop the driver could not make, or frames still out: the restart's stop would be refused.
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 26, false, false, false));
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 27, false, false, false));
        // Never during a transfer, after a failed stop, or under the crash guard.
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 1, true, false, false));
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 1, false, true, false));
        assertFalse(AwdlPower.Policy.shouldRestart(ealready, ealready, false, 1, false, false, true));
    }

    @Test
    public void thePausedReportCarriesTheFirstFailureAndTheRestart() {
        String first = "boot=4f1c\nentry=wake-iface\nreason=RTNETLINK answers: Operation already in progress\n"
                + "at=1766150216\n---\n[ 9201.1][T5] OPAIRSHARERXAUTO: start vdev=2 rc=-16 active=0 used=1\n";
        String restart = AwdlPower.Policy.restartOutcome(27, false, lines(
                "DRIVER_BUSY frames still with the firmware (opairshare_bridge_pending=3); the stop was not attempted",
                "REBIND_POSTPONED frames still with the firmware; nothing was unloaded; the stack sleeps until the next wake"));
        assertEquals("rc=27, postponed, the stop found frames still out; nothing unloaded, the stack sleeps and the next"
                + " wake rebuilds the link: REBIND_POSTPONED frames still with the firmware; nothing was unloaded;"
                + " the stack sleeps until the next wake", restart);
        assertEquals("rc=25, refused by the script: REBIND_SKIPPED crash guard: autoload stopped (x)",
                AwdlPower.Policy.restartOutcome(25, false, lines("REBIND_SKIPPED crash guard: autoload stopped (x)")));
        assertEquals("rc=0, link up", AwdlPower.Policy.restartOutcome(0, true, null));
    }

    /** Each part on its own budget, the kernel lines kept from the start, and one slip never twice. */
    @Test
    public void thePausedReportKeepsEachPartAndNeverRepeatsASlip() {
        StringBuilder kernel = new StringBuilder();
        kernel.append("[ 9201.100000][T5] OPAIRSHARERXAUTO: start vdev=2 rc=-16 active=0 used=1\n");
        for (int i = 0; i < 300; i++) {
            kernel.append("[ 9202.").append(i).append("][T5] OPAIRSHARECOEX: mode=7 pcl_channels=1 line ").append(i).append('\n');
        }
        String first = "boot=4f1c\nentry=wake-iface\nreason=RTNETLINK answers: Device or resource busy\n"
                + "at=1766150216\n---\n" + kernel;
        String last = "link_up: RTNETLINK answers: Operation already in progress";
        java.util.List<com.oshare.airdrop.crash.CrashReporter.Extra> x =
                AwdlPower.Policy.pausedReportExtras(last, first, first, "rc=1, link still down");
        assertEquals("[wake_last_failure, wake_restart, wake_first_failure, wake_first_kernel]",
                names(x).toString());
        // Through a real event: the decisive lines survive, the budget holds.
        com.oshare.airdrop.crash.CrashEvent ev = com.oshare.airdrop.crash.CrashEvent.message("k", "m", 0L,
                new com.oshare.airdrop.crash.CrashEvent.Env());
        for (com.oshare.airdrop.crash.CrashReporter.Extra e : x) {
            e.applyTo(ev);
        }
        String json = ev.toJson();
        assertTrue(json, json.contains("Operation already in progress"));
        assertTrue(json, json.contains("rc=1, link still down"));
        assertTrue(json, json.contains("reason=RTNETLINK answers: Device or resource busy"));
        assertTrue(json, json.contains("rc=-16 active=0 used=1"));
        assertFalse(json, json.contains("line 299"));
        assertTrue(json, json.length() < 16 * 1024);
        // A restart that cleared nothing: the file is the same slip, sent once.
        assertEquals(0L, names(AwdlPower.Policy.pausedReportExtras(last, first, first, "r")).stream()
                .filter(n -> n.startsWith("wake_after")).count());
        // A slip written after the restart is sent too, on its own budget.
        String after = "boot=4f1c\nentry=wake\nreason=x\nat=2\n---\n[ 9300.0][T5] OPAIRSHAREINIT: stage=rx_auto rc=-114\n";
        assertEquals("[wake_last_failure, wake_restart, wake_first_failure, wake_first_kernel, wake_after_restart,"
                + " wake_after_restart_kernel]", names(AwdlPower.Policy.pausedReportExtras(last, first, after, "r")).toString());
        // No restart, no slip: said, not empty.
        x = AwdlPower.Policy.pausedReportExtras(null, null, "", null);
        assertEquals("[wake_last_failure, wake_restart, wake_first_failure]", names(x).toString());
    }

    private static java.util.List<String> names(java.util.List<com.oshare.airdrop.crash.CrashReporter.Extra> x) {
        java.util.List<String> n = new java.util.ArrayList<>();
        for (com.oshare.airdrop.crash.CrashReporter.Extra e : x) {
            n.add(e.name());
        }
        return n;
    }

    @Test
    public void wakeAllowedRespectsRetryTimeAndPause() {
        assertTrue(AwdlPower.Policy.wakeAllowed(0, 1_000L, 0L));
        assertFalse(AwdlPower.Policy.wakeAllowed(1, 10_000L, 31_000L));
        assertTrue(AwdlPower.Policy.wakeAllowed(1, 31_000L, 31_000L));
        assertFalse(AwdlPower.Policy.wakeAllowed(2, 100_000L, 121_000L));
        // 暂停后不看时间，只等人手动操作清零。
        assertFalse(AwdlPower.Policy.wakeAllowed(3, Long.MAX_VALUE, 0L));
    }
}
