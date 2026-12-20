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
                "BOOT_RESULT stack failed boot=4f1c rc=27 stage=driver-busy"));
        assertEquals("rc=27, postponed, the stop found frames still out; nothing unloaded, the link comes back with the next wake: "
                + "BOOT_RESULT stack failed boot=4f1c rc=27 stage=driver-busy", restart);
        String detail = AwdlPower.Policy.pausedReportDetail(
                "link_up: RTNETLINK answers: Operation already in progress", first, restart);
        assertTrue(detail, detail.startsWith("last failure: link_up: RTNETLINK answers: Operation already in progress\n"
                + "stack restart: rc=27, postponed, the stop found frames still out"));
        assertTrue(detail, detail.contains("--- first failure (awdl-stack.sh wake-fail-first) ---\nboot=4f1c\n"));
        assertTrue(detail, detail.contains("rc=-16 active=0 used=1"));
        assertEquals("rc=25, refused by the script: REBIND_SKIPPED crash guard: autoload stopped (x)",
                AwdlPower.Policy.restartOutcome(25, false, lines("REBIND_SKIPPED crash guard: autoload stopped (x)")));
        assertEquals("rc=0, link up", AwdlPower.Policy.restartOutcome(0, true, null));
        String none = AwdlPower.Policy.pausedReportDetail(null, "", null);
        assertEquals("last failure: not at link_up\nstack restart: not tried\n"
                + "--- first failure (awdl-stack.sh wake-fail-first) ---\nnone kept\n", none);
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
