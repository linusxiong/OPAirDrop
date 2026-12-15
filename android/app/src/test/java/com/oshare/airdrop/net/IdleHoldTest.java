package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** 纯 JVM：「空闲让路 Wi-Fi」的判据、hold、入站活动推迟与复查间隔。时刻单位毫秒。 */
public class IdleHoldTest {

    private static final AwdlPower.State AWAKE = AwdlPower.State.AWAKE;
    private static final long S = 1_000L;
    /** 测试时钟的起点：elapsedRealtime 从不为 0，0 在 IdleHold 里表示「没有」。 */
    private static final long T = 1_000_000L;

    /** 起点之后第 {@code sec} 秒。 */
    private static long at(double sec) {
        return T + Math.round(sec * S);
    }

    /** 在第 0 秒醒来的一段清醒。 */
    private static IdleHold awake() {
        IdleHold h = new IdleHold();
        h.awake(at(0));
        return h;
    }

    @Test
    public void capOnlyInAwakeStateWithLinkUp() {
        IdleHold h = awake();
        long t = at(61);
        assertTrue(h.capDue(AWAKE, true, t, 0, 0));
        assertFalse(h.capDue(AWAKE, false, t, 0, 0));
        assertFalse(h.capDue(AwdlPower.State.SLEEPING_OUT, true, t, 0, 0));
        assertFalse(h.capDue(AwdlPower.State.WAKING, true, t, 0, 0));
        assertFalse(h.capDue(AwdlPower.State.SLEEPING, true, t, 0, 0));
        assertFalse(h.capDue(AwdlPower.State.SLEEPING, false, t, 0, 0));
    }

    @Test
    public void deadlineCountsFromLaterOfIntentAndWake() {
        IdleHold h = new IdleHold();
        h.intent(at(1));
        h.awake(at(5));
        assertEquals(at(65), h.deadline());
        assertFalse(h.capDue(AWAKE, true, at(65) - 1, 0, 0));
        assertTrue(h.capDue(AWAKE, true, at(65), 0, 0));
        h.intent(at(70));
        assertEquals(at(130), h.deadline());
        assertFalse(h.capDue(AWAKE, true, at(100), 0, 0));
    }

    @Test
    public void neverCapsWithoutAKnownAwakeEpisode() {
        IdleHold h = new IdleHold();
        h.intent(at(0));
        // awakeAt 从没记过（链路不醒着）：哪怕状态机说 AWAKE 也不判。
        assertFalse(h.capDue(AWAKE, true, at(600), 0, 0));
        h.awakeIfUnknown(at(600));
        assertFalse(h.capDue(AWAKE, true, at(659), 0, 0));
        assertTrue(h.capDue(AWAKE, true, at(660), 0, 0));
        // awakeIfUnknown 不覆盖已经记下的起点。
        h.awakeIfUnknown(at(1200));
        assertEquals(at(660), h.deadline());
    }

    @Test
    public void noSecondCapOnTheSameEpisode() {
        IdleHold h = awake();
        h.hold(at(60));
        // hold 期间任何状态都不再判第二次。
        for (AwdlPower.State st : AwdlPower.State.values()) {
            assertFalse(h.capDue(st, true, at(61), 0, 0));
        }
        // 睡下、hold 到期之后，没有新的清醒段就不判（旧的那段已经结束）。
        h.asleep();
        assertFalse(h.capDue(AWAKE, true, at(200), 0, 0));
        // 敲门把链路叫醒：60 秒从醒来那一刻算。
        h.awake(at(200));
        assertFalse(h.capDue(AWAKE, true, at(259), 0, 0));
        assertTrue(h.capDue(AWAKE, true, at(260), 0, 0));
    }

    @Test
    public void holdLastsTwoMinutesAndIsFixed() {
        assertEquals(120 * S, IdleHold.HOLD_MS);
        IdleHold h = awake();
        h.hold(at(60));
        assertEquals(at(180), h.heldUntil());
        assertTrue(h.holding(at(179)));
        assertFalse(h.holding(at(180)));
        h.asleep();
        h.awake(at(181));
        h.hold(at(241));
        // 不逐轮加长。
        assertEquals(at(361), h.heldUntil());
    }

    @Test
    public void intentDuringHoldReleasesAndRestartsTheClock() {
        IdleHold h = awake();
        h.hold(at(60));
        // 还没拆链路（链路仍醒着）时亮屏了：hold 解除，下一次让路在 60 秒后。
        h.intent(at(61));
        assertFalse(h.holding(at(61)));
        assertEquals(0L, h.heldUntil());
        assertFalse(h.capDue(AWAKE, true, at(120), 0, 0));
        assertTrue(h.capDue(AWAKE, true, at(121), 0, 0));
    }

    @Test
    public void releaseKeepsTheClock() {
        IdleHold h = awake();
        h.hold(at(60));
        h.release();
        assertFalse(h.holding(at(61)));
        // 关开关不是一次请求：60 秒的起点不动，重新打开后立即可判。
        assertTrue(h.capDue(AWAKE, true, at(61), 0, 0));
    }

    @Test
    public void handshakeInProgressBlocksTheCap() {
        IdleHold h = awake();
        assertFalse(h.capDue(AWAKE, true, at(61), 1, 0));
        assertTrue(h.capDue(AWAKE, true, at(61), 0, 0));
    }

    @Test
    public void inboundByteJustBeforeDeadlineDelaysByThreeSeconds() {
        IdleHold h = awake();
        long lastByte = at(59);
        assertFalse(h.capDue(AWAKE, true, at(60), 0, lastByte));
        assertFalse(h.capDue(AWAKE, true, at(62) - 1, 0, lastByte));
        assertTrue(h.capDue(AWAKE, true, at(62), 0, lastByte));
    }

    @Test
    public void postponementIsBoundedFromTheFirstBlock() {
        IdleHold h = awake();
        // 60 s 起一条连接不停地来字节、一直有握手：从第一次被挡住算 15 秒，到点照判不误。
        assertFalse(h.capDue(AWAKE, true, at(60), 1, at(60)));
        long bound = at(60) + IdleHold.MAX_POSTPONE_MS;
        assertFalse(h.capDue(AWAKE, true, bound - 1, 1, bound - 2));
        assertTrue(h.capDue(AWAKE, true, bound, 1, bound - 1));
    }

    @Test
    public void lateFirstOpportunityStillGetsTheGrace() {
        IdleHold h = awake();
        // 截止时刻早过了（比如 STA 刚连上冲突频段、开关刚打开），第一次能让路时正好在握手：
        // 照样给满 15 秒，而不是因为「离截止已超过 15 秒」就直接掐断。
        assertFalse(h.capDue(AWAKE, true, at(200), 1, at(200)));
        assertFalse(h.capDue(AWAKE, true, at(214.9), 1, at(214.9)));
        assertTrue(h.capDue(AWAKE, true, at(215), 1, at(215)));
    }

    @Test
    public void aQuietMomentEndsTheBlock() {
        IdleHold h = awake();
        assertFalse(h.capDue(AWAKE, true, at(60), 1, at(60)));
        // 安静下来、能让路的那一刻清掉推迟起点（那次 STA 读数说不分时，没让成）。
        assertTrue(h.capDue(AWAKE, true, at(64), 0, at(60)));
        // 后来又有动静：重新给 15 秒。
        assertFalse(h.capDue(AWAKE, true, at(100), 1, at(100)));
        assertFalse(h.capDue(AWAKE, true, at(114.9), 1, at(114.9)));
        assertTrue(h.capDue(AWAKE, true, at(115), 1, at(115)));
    }

    @Test
    public void inboundAfterDecisionRevokesWithinTheBound() {
        IdleHold h = awake();
        h.hold(at(60));
        // 决定之前的字节不算。
        assertFalse(h.revokeIfInbound(at(60.2), 0, at(59)));
        assertTrue(h.holding(at(60.2)));
        // 决定之后来了字节：撤销，hold 解除。
        assertTrue(h.revokeIfInbound(at(60.3), 0, at(60.1)));
        assertFalse(h.holding(at(60.3)));
        // 撤销后重新判定（3 秒安静之后）。
        assertFalse(h.capDue(AWAKE, true, at(62), 0, at(60.1)));
        assertTrue(h.capDue(AWAKE, true, at(63.1), 0, at(60.1)));
        h.hold(at(63.1));
        // 决定之后开始了一次握手：同样撤销。
        assertTrue(h.revokeIfInbound(at(63.3), 1, at(60.1)));
    }

    @Test
    public void noRevokeBeyondTheBoundOrAfterSleep() {
        IdleHold h = awake();
        // 60 s 起被挡，75 s 到上限强行让路：之后的动静不再撤销。
        assertFalse(h.capDue(AWAKE, true, at(60), 1, at(60)));
        long bound = at(60) + IdleHold.MAX_POSTPONE_MS;
        assertTrue(h.capDue(AWAKE, true, bound, 1, bound));
        h.hold(bound);
        assertFalse(h.revokeIfInbound(bound + 100, 1, bound + 50));
        assertTrue(h.holding(bound + 100));

        IdleHold g = awake();
        g.hold(at(60));
        g.asleep();
        // 链路已经拆了：撤销没有意义，hold 照常计时。
        assertFalse(g.revokeIfInbound(at(61), 1, at(61)));
        assertTrue(g.holding(at(61)));
    }

    @Test
    public void tickWaitsForDeadlineThenNeverRunsFasterThanFifteenSeconds() {
        IdleHold h = awake();
        assertEquals(60 * S + IdleHold.TICK_SLACK_MS, h.tickDelay(at(0), 0, 0));
        assertEquals(10 * S + IdleHold.TICK_SLACK_MS, h.tickDelay(at(50), 0, 0));
        // 截止前的最后一刻也至少等 1 秒。
        assertEquals(IdleHold.MIN_TICK_MS + IdleHold.TICK_SLACK_MS, h.tickDelay(at(60) - 10, 0, 0));
        // 截止之后（STA 不冲突、资格暂不满足）：一律 15 秒，不再每秒跑一次。
        for (long sec = 60; sec < 600; sec += 7) {
            assertEquals(IdleHold.TICK_MS, h.tickDelay(at(sec), 0, 0));
        }
    }

    @Test
    public void revokeAlsoWorksWhenTheFirstOpportunityIsLate() {
        IdleHold h = awake();
        // 截止时刻 3 分钟后才第一次能让路（之前 STA 不分时）：决定之后来的 /Ask 字节照样撤销。
        assertTrue(h.capDue(AWAKE, true, at(240), 0, 0));
        h.hold(at(240));
        assertTrue(h.revokeIfInbound(at(240.3), 0, at(240.1)));
        assertFalse(h.holding(at(240.3)));
        // 撤销后的推迟从这次决定算：255 s 之前继续等安静，到 255 s 照判。
        assertFalse(h.capDue(AWAKE, true, at(242), 0, at(241)));
        assertTrue(h.capDue(AWAKE, true, at(255), 1, at(255)));
    }

    @Test
    public void tickFollowsTheInboundGraceUpToTheBound() {
        IdleHold h = awake();
        // 61 s 时最后一个字节在 60.5 s：等到 63.5 s 安静。
        assertEquals(2_500 + IdleHold.TICK_SLACK_MS, h.tickDelay(at(61), 0, at(60.5)));
        // 握手进行中：每秒看一眼。
        assertEquals(IdleHold.MIN_TICK_MS + IdleHold.TICK_SLACK_MS, h.tickDelay(at(61), 1, 0));
        // 安静点超过上限：只等到上限（上限从第一次被挡住算）。
        assertFalse(h.capDue(AWAKE, true, at(60), 1, at(60)));
        long bound = at(60) + IdleHold.MAX_POSTPONE_MS;
        assertEquals(1_000 + IdleHold.TICK_SLACK_MS, h.tickDelay(bound - 1_000, 0, bound - 500));
        // 上限之后不再被入站活动挡。
        assertEquals(IdleHold.TICK_MS, h.tickDelay(bound, 1, bound));
    }

    @Test
    public void timeSharesIgnoresWidthAndNeverMatchesChannel149() {
        // 空闲让路只认分时：149 上任何频宽都是同信道，不分时。
        assertFalse(StaBand.timeShares(5745));
        assertTrue(StaBand.timeShares(5180));
        assertTrue(StaBand.timeShares(5260));   // DFS
        assertTrue(StaBand.timeShares(5765));   // ch153，主信道不是 149
        assertFalse(StaBand.timeShares(2437));
        assertFalse(StaBand.timeShares(5955));  // 6 GHz：未实测，暂不藏手机
        assertFalse(StaBand.timeShares(0));
        assertFalse(StaBand.timeShares(-1));
        // 大文件独占在 149 窄频宽时照旧断网，但那不是分时。
        assertTrue(StaBand.conflicting5g(5745, 20));
        assertTrue(StaBand.conflicting5g(5745, 40));
        assertFalse(StaBand.timeShares(5745));
    }

    @Test
    public void frameworkPrecheckSkipsRootWhenItCannotTimeShare() {
        assertFalse(StaBand.mayTimeShare(false, false, 0, false));   // Wi-Fi 关
        assertFalse(StaBand.mayTimeShare(true, false, 5180, false)); // 没连上
        assertFalse(StaBand.mayTimeShare(true, true, 2437, false));  // 2.4 GHz
        assertFalse(StaBand.mayTimeShare(true, true, 5745, false));  // 单链路 149
        assertFalse(StaBand.mayTimeShare(true, true, 6115, false));  // 6 GHz（暂按不分时）
        assertTrue(StaBand.mayTimeShare(true, true, 5180, false));
        // MLO 有一条 5 GHz 链路、或系统读不出频率：说不准，交给 root。
        assertTrue(StaBand.mayTimeShare(true, true, 2437, true));
        assertTrue(StaBand.mayTimeShare(true, true, 0, false));
        assertTrue(StaBand.mayTimeShare(true, true, -1, false));
    }

    @Test
    public void verdictIsReusedOnlyWhileTheFrameworkFingerprintIsUnchanged() {
        String fp = StaBand.fingerprint(5180, new String[]{"2/36/3"});
        StaBand.Verdict v = StaBand.Verdict.fromRoot(fp, at(0), 5180, 0);
        assertTrue(v.timeShares);
        assertTrue(v.usable(fp, at(1)));
        assertTrue(v.usable(fp, at(299)));
        assertFalse(v.usable(fp, at(300)));                      // 5 分钟到了：重读
        assertFalse(v.usable(StaBand.fingerprint(5745, new String[]{"2/149/3"}), at(10))); // 链路变了
        assertFalse(v.usable(fp, at(0) - 1));                    // 时钟倒退：不信
        assertFalse(new StaBand.Verdict(null, at(0), 0, 0, false, StaBand.REUSE_MS).usable(null, at(1)));
    }

    @Test
    public void failedRootReadingIsTrustedForOneMinuteOnly() {
        // su 超时或 iw 说没关联（读到 0），而系统说可能在 5 GHz：只信 60 秒，不让规则停掉 5 分钟。
        String fp = StaBand.fingerprint(5180, new String[0]);
        StaBand.Verdict failed = StaBand.Verdict.fromRoot(fp, at(0), 0, 0);
        assertFalse(failed.timeShares);
        assertEquals(StaBand.FAILED_REUSE_MS, failed.lifetimeMs);
        assertEquals(60 * S, StaBand.FAILED_REUSE_MS);
        assertTrue(failed.usable(fp, at(59)));
        assertFalse(failed.usable(fp, at(60)));
        // 读到了频率（不管分不分时）：照旧 5 分钟。
        assertEquals(StaBand.REUSE_MS, StaBand.Verdict.fromRoot(fp, at(0), 5745, 80).lifetimeMs);
        assertEquals(StaBand.REUSE_MS, StaBand.Verdict.fromRoot(fp, at(0), 5180, 0).lifetimeMs);
    }

    @Test
    public void mloFingerprintIgnoresTheFrameworkFrequency() {
        String[] links = {"2/36/3", "8/37/2"};
        // 多链路时 getFrequency() 可能跟着最强链路跳：只要链路不变，指纹就不变。
        assertEquals(StaBand.fingerprint(5180, links), StaBand.fingerprint(6135, links));
        // 链路顺序不算变化。
        assertEquals(StaBand.fingerprint(5180, links),
                StaBand.fingerprint(5180, new String[]{"8/37/2", "2/36/3"}));
        // 链路状态变了才算。
        assertFalse(StaBand.fingerprint(5180, links)
                .equals(StaBand.fingerprint(5180, new String[]{"2/36/2", "8/37/3"})));
        // 单链路（没有 MLO 链路）：照旧按频率。
        assertFalse(StaBand.fingerprint(5180, new String[0])
                .equals(StaBand.fingerprint(5200, new String[0])));
        assertEquals(StaBand.fingerprint(5180, null), StaBand.fingerprint(5180, new String[0]));
        // 调用方的数组不被改动。
        String[] order = {"8/37/2", "2/36/3"};
        StaBand.fingerprint(0, order);
        assertEquals("8/37/2", order[0]);
    }

    @Test
    public void staBandSharedPredicate() {
        // 一加 15T 的 MLO 关联：iw link 只给出频率，频宽未知。
        assertTrue(StaBand.conflicting5g(5180, 0));
        assertTrue(StaBand.conflicting5g(5180, 160));
        assertTrue(StaBand.conflicting5g(5260, 80));   // DFS
        assertTrue(StaBand.conflicting5g(5765, 80));   // ch153，主信道不是 149
        assertTrue(StaBand.conflicting5g(5745, 40));   // 149 但窄频宽
        assertFalse(StaBand.conflicting5g(5745, 80));
        assertFalse(StaBand.conflicting5g(5745, 0));
        assertFalse(StaBand.conflicting5g(2437, 20));
        assertFalse(StaBand.conflicting5g(5955, 160)); // 6 GHz：未实测，暂不藏手机
        assertFalse(StaBand.conflicting5g(6115, 320));
        assertFalse(StaBand.conflicting5g(0, 0));
        assertFalse(StaBand.conflicting5g(-1, 0));
    }

    /**
     * 亮屏开着接收、旁边一台设备每 3 秒发一次 AirDrop BLE 广播、从不发文件，持续 10 分钟。
     * 用真的判据（{@link IdleHold#capDue}、{@link AwdlPower.Policy}）一秒一步地驱动：
     * 改动前链路 600 秒全醒；改动后每段 60 秒、每次 hold 120 秒。
     */
    @Test
    public void persistentAdvertiserDutyCycle() {
        List<long[]> awake = simulate(true);
        assertEquals(4, awake.size());
        assertEquals(0L, awake.get(0)[0]);
        assertEquals(60L, awake.get(0)[1]);
        assertEquals(180L, awake.get(1)[0]);
        assertEquals(240L, awake.get(1)[1]);
        assertEquals(360L, awake.get(2)[0]);
        assertEquals(540L, awake.get(3)[0]);
        long total = 0;
        for (long[] span : awake) {
            total += span[1] - span[0];
        }
        assertEquals(240L, total);

        List<long[]> today = simulate(false);
        assertEquals(1, today.size());
        assertEquals(600L, today.get(0)[1] - today.get(0)[0]);
    }

    /** 返回清醒区间（秒，左闭右开）。 */
    private static List<long[]> simulate(boolean yield) {
        IdleHold h = new IdleHold();
        h.intent(at(0));          // 亮屏
        h.awake(at(0));
        boolean linkAwake = true;
        long bleUntil = at(8);    // 亮屏热身窗
        List<long[]> spans = new ArrayList<>();
        long spanStart = 0;
        for (long sec = 0; sec < 600; sec++) {
            long now = at(sec);
            if (sec % 3 == 0 && !(yield && h.holding(now))) {
                bleUntil = Math.max(bleUntil, now + 45 * S);
            }
            boolean held = yield && h.holding(now);
            boolean need = AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true,
                    true, now, bleUntil, held);
            if (!linkAwake && need) {
                linkAwake = true;
                h.awake(now);
                spanStart = sec;
            }
            if (yield && linkAwake
                    && h.capDue(AWAKE, true, now, 0, 0)
                    && AwdlPower.Policy.holdEligible(false, false, false, false, true, true, true,
                            now, bleUntil)) {
                h.hold(now);
                held = true;
                need = AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, true,
                        true, now, bleUntil, held);
            }
            if (linkAwake && !need) {
                linkAwake = false;
                h.asleep();
                spans.add(new long[]{spanStart, sec});
            }
        }
        if (linkAwake) {
            spans.add(new long[]{spanStart, 600});
        }
        return spans;
    }
}
