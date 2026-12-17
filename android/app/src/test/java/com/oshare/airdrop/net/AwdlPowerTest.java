package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
