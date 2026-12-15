package com.oshare.airdrop.net;

/**
 * 「空闲让路 Wi-Fi」的纯状态与判据：不碰 Android、不读时钟，所有时刻由调用方传入
 * （{@code SystemClock.elapsedRealtime()}），所以能在 JVM 单测里整段跑。
 *
 * <p># 为什么要有它
 *
 * <p>手机自己的 Wi-Fi（STA）连在 149 以外的 5 GHz 信道上时，AWDL 醒着就意味着固件在一个 MAC 上
 * 分时跑两条信道（MCC）。一加 15T 实测（2026-12-14/15，AP 在 ch36，MLO 只开 5 GHz 链路）：
 * AWDL 睡着时 ~690 Mbps 下行 / ~270 上行，醒着时 100–390 / 50–210，局域网 ping 从 4.9/9 ms 涨到
 * 13/46–100 ms。旁边有 Mac/iPhone 在发 AirDrop BLE 广播时，每 3 秒一次敲门把 45 秒窗口续上，
 * 亮屏的整段时间 AWDL 都醒着。
 *
 * <p>规则（用户定的）：AWDL 醒着且 60 秒没有 AirDrop 请求，就让它睡，并在 {@link #HOLD_MS} 内
 * 不理会 BLE 敲门（这一段叫 hold，与传输结束后那 15 秒的「冷却」唤醒窗口是两回事）。
 *
 * <p># 「请求」是什么
 *
 * <p>{@link #intent}：入站 {@code /Ask}（到达与结束）、发送结束、发送页开/关、开接收、应用回前台、
 * 亮屏、解锁。{@code /Discover} 与 BLE 敲门都不算：一个开着的分享面板或 Finder 的 AirDrop 窗口
 * 会反复发它们，算进来就永远睡不了。敲门照样能把 AWDL 从普通 BLE 待机里叫醒（那一下记作
 * {@link #awake} 的起点），只是不挪 60 秒的截止时刻。
 *
 * <p># 为什么判据里有入站活动
 *
 * <p>{@code /Ask} 可能落在已经答过 {@code /Discover} 的同一条 keep-alive 连接上，而 Java 只在整份
 * {@code /Ask} 正文读完后才知道（summary 回调）；慢一点的对端握手可以到 12 秒。截止时刻一到就睡，
 * 会把一次正在路上的发送掐断，对面紧接着又被 hold 挡在外面。所以：握手进行中、或 3 秒内有入站
 * 字节，就往后推；一次连续的推迟（从第一次被挡住算起）不超过 {@link #MAX_POSTPONE_MS}，免得
 * 一条反复发 {@code /Discover} 的连接把链路一直撑着。
 */
final class IdleHold {

    /** 没有 AirDrop 请求多久就让路（用户定的数）。 */
    static final long IDLE_MS = 60_000L;
    /**
     * 让路之后不理会 BLE 敲门多久。固定值：逐轮加长只有在「没见过的发送方敲门可以提前结束 hold」
     * 一起上时才安全，而那条依赖 Apple BLE 地址在一次分享面板里保持不变，还没在真机上验证。
     */
    static final long HOLD_MS = 120_000L;
    /** 最后一个入站字节之后要安静多久才算空闲。 */
    static final long INBOUND_QUIET_MS = 3_000L;
    /** 入站活动最多能把让路往后推多久（从第一次推迟算起）。 */
    static final long MAX_POSTPONE_MS = 15_000L;
    /** 截止时刻之后的复查间隔：STA 不在冲突频段、或资格暂不满足时，不能每秒跑一次 evaluate。 */
    static final long TICK_MS = 15_000L;
    static final long MIN_TICK_MS = 1_000L;
    static final long TICK_SLACK_MS = 250L;

    private long lastIntentAt;
    /** 这一段清醒从何时开始；0 表示链路此刻不算醒着。 */
    private long awakeAt;
    /** hold 到何时为止；0 表示没有 hold。 */
    private long heldUntil;
    /** 当前 hold 是何时定下的；链路真正睡下之后清零（那之后撤销已无意义）。 */
    private long decidedAt;
    /**
     * 这一次推迟从何时开始：第一次因为入站活动没让成路的时刻。推迟上限从这里算，而不是从截止
     * 时刻算：第一次真正能让路的时机可能来得很晚（比如 STA 刚重连上冲突频段、开关刚打开），那时
     * 正在路上的握手或 {@code /Ask} 照样要有 {@link #MAX_POSTPONE_MS} 的余地。0 表示没在推迟。
     */
    private long blockedSince;

    /** 一次 AirDrop 请求或用户动作：60 秒重新起算，hold 立即解除。 */
    void intent(long now) {
        lastIntentAt = now;
        heldUntil = 0L;
        decidedAt = 0L;
        blockedSince = 0L;
    }

    /** 链路刚醒（唤醒成功、开机建链、对账发现链路其实在）。 */
    void awake(long now) {
        awakeAt = now;
        blockedSince = 0L;
    }

    /** 状态机说醒着、链路也在，但这一段的起点没记上（漏掉的入口）：从现在算。 */
    void awakeIfUnknown(long now) {
        if (awakeAt == 0L) {
            awakeAt = now;
        }
    }

    /** 链路不在了。hold（如果有）照常计时，只是不能再撤销。 */
    void asleep() {
        awakeAt = 0L;
        decidedAt = 0L;
        blockedSince = 0L;
    }

    /** 开关关掉：hold 立即解除，60 秒的起算点不动。 */
    void release() {
        heldUntil = 0L;
        decidedAt = 0L;
        blockedSince = 0L;
    }

    long deadline() {
        return Math.max(lastIntentAt, awakeAt) + IDLE_MS;
    }

    long heldUntil() {
        return heldUntil;
    }

    long awakeAt() {
        return awakeAt;
    }

    boolean holding(long now) {
        return now < heldUntil;
    }

    /**
     * 现在该不该让路（不含 STA 频段与「只剩被动理由」两项，那两项由调用方判）。
     *
     * <p>只在 {@link AwdlPower.State#AWAKE} 且链路在时成立：休眠途中、唤醒途中、已睡着时都不成立，
     * 所以不会拿一段已经结束的清醒去再判一次。
     *
     * <p>入站有动静时往后推，并记下这次推迟的起点；入站安静下来、能让路的那一刻清掉它。
     */
    boolean capDue(AwdlPower.State state, boolean linkUp, long now,
            int handshaking, long lastInboundAt) {
        if (state != AwdlPower.State.AWAKE || !linkUp || awakeAt == 0L || holding(now)) {
            return false;
        }
        if (now < deadline()) {
            return false;
        }
        if (!inboundBusy(now, handshaking, lastInboundAt)) {
            blockedSince = 0L;
            return true;
        }
        if (blockedSince == 0L) {
            blockedSince = now;
        }
        return now >= blockedSince + MAX_POSTPONE_MS;
    }

    /** 定下 hold。调用方在同一把锁里先确认过 {@link #capDue}。 */
    void hold(long now) {
        heldUntil = now + HOLD_MS;
        decidedAt = now;
    }

    /**
     * 睡下之前再看一眼：定下 hold 之后若有新的入站活动（新握手、或新字节），而推迟还没用完，
     * 就撤销这次 hold（返回 {@code true}），让对面那次可能正在路上的 {@code /Ask} 走完。
     */
    boolean revokeIfInbound(long now, int handshaking, long lastInboundAt) {
        if (decidedAt == 0L || !holding(now) || awakeAt == 0L) {
            return false;
        }
        // 推迟的起点：之前已经推过就从那次算，没推过就从这次决定算。
        long start = blockedSince != 0L ? blockedSince : decidedAt;
        if (now >= start + MAX_POSTPONE_MS) {
            return false;
        }
        if (handshaking > 0 || lastInboundAt > decidedAt) {
            heldUntil = 0L;
            decidedAt = 0L;
            blockedSince = start;
            return true;
        }
        return false;
    }

    /** 下一次复查离现在多久：截止前等到截止；被入站活动挡住时等它安静；其余一律 {@link #TICK_MS}。 */
    long tickDelay(long now, int handshaking, long lastInboundAt) {
        long deadline = deadline();
        if (now < deadline) {
            return Math.max(MIN_TICK_MS, deadline - now) + TICK_SLACK_MS;
        }
        long bound = (blockedSince != 0L ? blockedSince : now) + MAX_POSTPONE_MS;
        if (now < bound && inboundBusy(now, handshaking, lastInboundAt)) {
            long quietAt = handshaking > 0 ? now + MIN_TICK_MS : lastInboundAt + INBOUND_QUIET_MS;
            return Math.max(MIN_TICK_MS, Math.min(quietAt, bound) - now) + TICK_SLACK_MS;
        }
        return TICK_MS;
    }

    static boolean inboundBusy(long now, int handshaking, long lastInboundAt) {
        return handshaking > 0 || (lastInboundAt > 0L && now - lastInboundAt < INBOUND_QUIET_MS);
    }
}
