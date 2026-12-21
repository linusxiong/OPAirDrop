package com.oshare.airdrop.net;

import com.oshare.airdrop.StackState;
import com.oshare.airdrop.crash.CrashReporter;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.App;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.send.SendSession;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AWDL 链路按需休眠 / 秒级唤醒状态机（方案 A + B 省电核心）。
 *
 * <p># 为什么必须管这两把内核唤醒锁
 *
 * <p>只要 {@code wonder0} 与 {@code opairsharerx0} 存在，高通驱动会持续持有
 * {@code wlan_passthrough}（含 PCIe runtime PM 锁）与 {@code monitor_mode_wakelock}
 * 两把内核永久唤醒锁，导致息屏后手机无法进入深度休眠（实测离开 34 分钟持锁 33.7 分钟）。
 *
 * <p># 激活谓词（与 iOS 原生 AirDrop 一致）
 *
 * <pre>
 *   needAwake = (screenOn && ReceiveService.listening(app))
 *            || SendSession.active()
 *            || Listener.busy()
 * </pre>
 *
 * <ul>
 *   <li>任一条件为真（亮屏且 AirDrop 接收开 / 发送面板打开 / 有活跃收发传输）：立即取消休眠并
 *       调用 {@code awdl-stack.sh wake} 秒级恢复链路（不卸载内核模块、不断 Wi-Fi，约 0.5–1.2 s）。</li>
 *   <li>全部条件为假（例如息屏无活跃传输，或 10 分钟接收到期且未开发送页）：经 {@link #SLEEP_DELAY_MS}
 *       防抖后调用 {@code awdl-stack.sh sleep}，仅停 {@code awdld} 并拆 {@code wonder0}/{@code opairsharerx0}，
 *       立刻释放两把内核锁，恢复正常深度休眠。</li>
 * </ul>
 *
 * <p># 空闲让路 Wi-Fi（{@link IdleHold}）
 *
 * <p>手机自己的 Wi-Fi 连在 149 以外的 5 GHz 上时，AWDL 醒着就是 MCC 分时，网速掉到原来的一半以下。
 * 开关 {@code power.idle_yield}（默认开）打开、BLE 敲门扫描在工作时：AWDL 醒着 60 秒没有 AirDrop
 * 请求，就睡下并在 2 分钟内不理会敲门（hold）。传输、待答的 {@code /Ask}、亮屏时开着的发送页永远
 * 不受影响；亮屏、解锁、回到应用、开接收、开关发送页都立即解除 hold。
 */
public final class AwdlPower {

    private static final String TAG = "OPAirDrop";

    /**
     * 关闭接收 / 关发送面板后延迟多久挂起 AWDL：
     * {@code Responder.stop()} 跨 0 / 120 / 240 ms 连发 3 份 {@code TTL=0} 撤回包，
     * 500 ms 足以让撤回包与 TCP RST 送达，无需再叠加二次等待。
     */
    private static final long SLEEP_DELAY_MS = 500L;
    /** 接收开启期间息屏的防抖延迟：doSleep 内还会等 350 ms 送出 TTL=0 撤回包，合计 ~650 ms。 */
    private static final long SCREEN_OFF_SLEEP_DELAY_MS = 300L;
    /** BLE 待机窗口到期后快速挂起 AWDL。 */
    private static final long BLE_IDLE_SLEEP_DELAY_MS = 300L;
    /** doSleep 主动停播 mDNS 后给 TTL=0 撤回包穿过对端 ch149 时隙的缓冲（ms）。 */
    private static final long GOODBYE_FLUSH_MS = 350L;
    /** 方案 C：收到附近 Apple AirDrop BLE 敲门广播后保持 AWDL 清醒的窗口（45 秒，新敲门/传输自动续期）。 */
    private static final long BLE_WAKE_WINDOW_MS = 45_000L;
    /** 传输结束后的短冷却窗口（15 秒）：允许对方连续发第二波文件，之后快速休眠省电。 */
    private static final long POST_TRANSFER_COOLDOWN_MS = 15_000L;
    /** 手动刚打开接收开关时给 12 秒热身窗口，随后若周围无人发文件则进入 BLE 硬件监听待机。 */
    private static final long MANUAL_WARM_WINDOW_MS = 12_000L;
    /** 亮屏/解锁且接收开关开启时给 8 秒预热唤醒窗口，提前拉起 AWDL 实现解锁即秒显，超时无活动自动睡回省电态。 */
    private static final long SCREEN_ON_WARM_WINDOW_MS = 8_000L;
    /** 关闭发送面板时给 BLE 硬件扫描 5 秒交接窗口，避免刚关面板就先睡掉 AWDL（导致对端 iPhone 掉线）再被对端 BLE 敲醒闪回。 */
    private static final long POST_SEND_HANDOFF_MS = 5_000L;
    /** 休眠态亮屏/解锁且未连 5G 时，最多每 10 分钟做一次保守的 5G 失明检查（已连 5G 或关 Wi-Fi 零开销）。 */
    private static final long HEAL_5G_CHECK_INTERVAL_MS = 10 * 60_000L;
    private static volatile long lastHeal5gCheckMs;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "opairdrop-power");
        thread.setDaemon(true);
        return thread;
    });

    /** 电源状态机：用单一受锁枚举替代多布尔标志，消除主线程与 worker 线程之间的状态竞争。 */
    enum State {
        AWAKE,
        SLEEPING_OUT,
        SLEEPING,
        WAKING
    }

    private static final Object STATE_LOCK = new Object();
    private static volatile Context appContext;
    private static volatile boolean installed;
    private static volatile boolean screenOn = true;
    private static volatile State state = State.AWAKE;
    private static volatile long lastRepairAt;
    private static volatile long bleWakeUntil;
    private static volatile Runnable pendingSleep;
    private static volatile Runnable pendingBleExpire;
    /** 连续唤醒失败次数与下一次允许自动重试的时刻（elapsedRealtime），都在 {@link #STATE_LOCK} 下改。 */
    private static volatile Runnable pendingWakeRetry;
    /** 这一串唤醒失败（{@link WakeRun}），只在 {@link #STATE_LOCK} 下读写。 */
    private static final WakeRun RUN = new WakeRun();
    /** 栈锁忙（rc=23）时隔多久再试一次唤醒；那不是链路的失败，不计数。 */
    private static final long LOCK_BUSY_RETRY_MS = 5_000L;
    /** 脚本给这一串失败里第一次留下的内核日志（awdl-stack.sh {@code note_wake_failure}）。 */
    static final String WAKE_FAIL_FILE = "wake-fail-first";

    private static final String PREFERENCES = "opairdrop";
    /** 功能页「空闲让路 Wi-Fi」开关（默认开）。 */
    private static final String KEY_IDLE_YIELD = "power.idle_yield";
    /** 自动安装在哪次开机、哪个安装包版本上「确定装不上」：{@code <boot>|<versionCode>}。 */
    private static final String KEY_AUTO_INSTALL_GAVE_UP = "power.auto_install_gave_up";
    /** 其余（可能是偶发的）失败之后，两次自动安装至少隔这么久。 */
    private static final long AUTO_INSTALL_RETRY_GAP_MS = 10 * 60_000L;
    /** 空闲让路的状态，受 {@link #STATE_LOCK} 保护。 */
    private static final IdleHold HOLD = new IdleHold();
    /** 截止时刻复查的那一拍；只在主线程上读写。 */
    private static Runnable pendingIdleTick;
    private static long idleTickDueAt;
    private static volatile Runnable pendingHoldEnd;
    private static final AtomicBoolean STA_PROBING = new AtomicBoolean(false);
    /** 最近一次 STA 结论（见 {@link StaBand.Verdict}）；null 表示还没读过。 */
    private static volatile StaBand.Verdict staVerdict;
    /** 上一次写进日志的 STA 结论，结论变了才再写一行。 */
    private static volatile String staLogged;
    /** 一次 hold 里被按下的敲门只记一行日志（敲门每 3 秒一次）。 */
    private static volatile boolean holdKnockLogged;
    /** 首页「接收文件」一行：hold 开始/结束、链路睡下/醒来时重画。 */
    private static final CopyOnWriteArrayList<Runnable> HOLD_WATCHERS = new CopyOnWriteArrayList<>();

    private AwdlPower() {}

    /** 在 {@link App#onCreate} 注册一次屏幕亮灭广播，并初始化当前亮屏状态。 */
    public static void install(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (installed) {
            return;
        }
        synchronized (AwdlPower.class) {
            if (installed) {
                return;
            }
            PowerManager pm = app.getSystemService(PowerManager.class);
            screenOn = pm == null || pm.isInteractive();
            // ColorOS 17 的 Oplus 广播策略会以 `reason: oplus skip sp` 丢弃后台应用的
            // ACTION_SCREEN_OFF / ACTION_SCREEN_ON 广播；DisplayListener 走 DisplayManagerService
            // Binder 直连，不受 BroadcastQueue 过滤影响，作为主信号源。
            DisplayManager dm = app.getSystemService(DisplayManager.class);
            if (dm != null) {
                Display initial = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (initial != null) {
                    screenOn = initial.getState() == Display.STATE_ON;
                }
                dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                    @Override
                    public void onDisplayAdded(int displayId) {}

                    @Override
                    public void onDisplayRemoved(int displayId) {}

                    @Override
                    public void onDisplayChanged(int displayId) {
                        if (displayId != Display.DEFAULT_DISPLAY) {
                            return;
                        }
                        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                        int state = d == null ? Display.STATE_UNKNOWN : d.getState();
                        onScreenChange(app, state == Display.STATE_ON, "display state=" + state);
                    }
                }, MAIN);
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        onScreenChange(app, false, action);
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        onScreenChange(app, true, action);
                    } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                        onUserUnlocked(app);
                    } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        int btState = intent.getIntExtra(
                                BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                        BleWakeScanner.onBluetoothStateChanged(app, btState);
                        if (btState == BluetoothAdapter.STATE_ON && ReceiveService.running()) {
                            Listener.of(app).retryAnnouncing();
                        }
                    }
                }
            };
            try {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } catch (RuntimeException fallback) {
                app.registerReceiver(receiver, filter);
            }
            installed = true;
            boolean linkUp = StackKeeper.link();
            boolean driverReady = driverReadyThisBoot(app);
            State initial = Policy.initialState(linkUp, driverReady);
            synchronized (STATE_LOCK) {
                state = initial;
                if (initial == State.AWAKE && linkUp) {
                    HOLD.awake(SystemClock.elapsedRealtime());
                }
            }
            Log.i(TAG, "power| installed screenOn=" + screenOn
                    + " link=" + linkUp + " driverReady=" + driverReady + " state=" + initial);
            if (initial == State.AWAKE && driverReady) {
                // 进程冷启（例如被划卡重建）时若底层隧道仍在线且亮屏开着接收，先给一段 BLE 交接窗口，
                // 避免重启后 300 ms 就误睡发 mDNS TTL=0 把附近正在看隔空投送的 iPhone 闪掉。
                if (screenOn && ReceiveService.listening(app)) {
                    BleWakeScanner.boost(app);
                    extendBleWindow(app, POST_SEND_HANDOFF_MS);
                }
                MAIN.post(() -> evaluate(app));
            }
        }
    }

    private static void onScreenChange(Context app, boolean on, String source) {
        if (screenOn == on) {
            return;
        }
        screenOn = on;
        Log.i(TAG, "power| screen " + (on ? "ON" : "OFF") + " (" + source + ")");
        if (on) {
            noteIntent("screen on");
        }
        if (on && ReceiveService.listening(app)) {
            BleWakeScanner.boost(app);
            extendBleWindow(app, SCREEN_ON_WARM_WINDOW_MS);
        }
        evaluate(app, on);
        if (on) {
            maybeCheck5gHealth(app);
        }
    }

    private static void onUserUnlocked(Context app) {
        if (!screenOn) {
            onScreenChange(app, true, Intent.ACTION_USER_PRESENT);
            return;
        }
        noteIntent("unlock");
        if (ReceiveService.listening(app)) {
            Log.i(TAG, "power| user unlocked — warming AWDL for "
                    + (SCREEN_ON_WARM_WINDOW_MS / 1000L) + "s");
            BleWakeScanner.boost(app);
            extendBleWindow(app, SCREEN_ON_WARM_WINDOW_MS);
            evaluate(app, true);
        }
        maybeCheck5gHealth(app);
    }

    /**
     * 仅在 AWDL 休眠中、Wi-Fi 已开启且当前未连接 5G/6G（断连或卡在 2.4G）时触发保守的 5G 扫描自检。
     * 正常连着 5G Wi-Fi 或关闭 Wi-Fi 时直接在 Java 层返回，零 su 进程、零耗电。
     */
    private static void maybeCheck5gHealth(Context app) {
        if (state != State.SLEEPING || DriverSetup.busy() || !driverReadyThisBoot(app)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long prev = lastHeal5gCheckMs;
        if (prev != 0 && now - prev < HEAL_5G_CHECK_INTERVAL_MS) {
            return;
        }
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null || !wm.isWifiEnabled()) {
                return;
            }
            @SuppressWarnings("deprecation")
            WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getFrequency() >= 5000) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        lastHeal5gCheckMs = now;
        WORKER.execute(() -> {
            if (state != State.SLEEPING || DriverSetup.busy() || needAwake(app)) {
                return;
            }
            DriverSetup.Result result = DriverSetup.heal5g(app);
            if (result != null) {
                String tail = tailOutput(result);
                if (tail.contains("HEAL_5G_")) {
                    Log.i(TAG, "power| 5g-heal:" + tail);
                }
            }
        });
    }

    public static boolean sleeping() {
        return state == State.SLEEPING;
    }

    public static boolean waking() {
        return state == State.WAKING;
    }

    /** 正在休眠途中（已撤广播、正在拆网卡）。{@link StackKeeper} 这时不能再把广播补起来。 */
    public static boolean sleepingOut() {
        return state == State.SLEEPING_OUT;
    }

    public static boolean screenOn() {
        return screenOn;
    }

    /** 功能页完成驱动安装/建链后同步状态：此时链路刚起，处于清醒态。 */
    public static void onBooted() {
        cancelSleep();
        synchronized (STATE_LOCK) {
            state = State.AWAKE;
            HOLD.awake(SystemClock.elapsedRealtime());
        }
        clearWakeBackoff("driver booted");
    }

    // ---- 空闲让路 Wi-Fi ----------------------------------------------------------------

    /** 功能页开关：冲突 5G 下空闲 60 秒是否让 AWDL 睡下并 hold 2 分钟（默认开）。 */
    public static boolean idleYieldEnabled(Context context) {
        if (context == null) {
            return false;
        }
        return context.getApplicationContext()
                .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_IDLE_YIELD, true);
    }

    public static void setIdleYieldEnabled(Context context, boolean on) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        appContext = app;
        app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IDLE_YIELD, on)
                .apply();
        Log.i(TAG, "power| idle yield switch=" + on);
        if (on) {
            // 刚打开开关不能在一秒内就把链路睡掉：当作一次请求，60 秒从现在算。
            noteIntent("idle yield switched on");
        } else {
            boolean was;
            synchronized (STATE_LOCK) {
                was = HOLD.holding(SystemClock.elapsedRealtime());
                HOLD.release();
            }
            cancelHoldEnd();
            if (was) {
                refreshSurfaces(app);
            }
        }
        evaluate(app);
    }

    /**
     * 一次 AirDrop 请求或用户动作（见 {@link IdleHold}）：60 秒重新起算，hold 立即解除。
     * 任何线程都可以调。
     */
    public static void noteIntent(String why) {
        long now = SystemClock.elapsedRealtime();
        boolean wasHolding;
        synchronized (STATE_LOCK) {
            wasHolding = HOLD.holding(now);
            HOLD.intent(now);
        }
        Context app = appContext;
        if (!wasHolding || app == null) {
            return;
        }
        cancelHoldEnd();
        holdKnockLogged = false;
        Log.i(TAG, "power| idle hold released (" + why + ")");
        MAIN.post(() -> {
            refreshSurfaces(app);
            evaluate(app);
        });
    }

    /** 此刻是否因「空闲让路」而对附近设备不可见（链路已睡下且 hold 生效）。给首页与磁贴。 */
    public static boolean idleHidden(Context context) {
        if (context == null || state != State.SLEEPING || !BleWakeScanner.active()) {
            return false;
        }
        return heldUntil() > SystemClock.elapsedRealtime()
                && idleYieldEnabled(context)
                && ReceiveService.listening(context);
    }

    /** 诊断用的一句话：off / holding Ns / cap in Ns / armed。 */
    public static String idleHoldLine() {
        long now = SystemClock.elapsedRealtime();
        long until;
        long deadline;
        long awakeAt;
        synchronized (STATE_LOCK) {
            until = HOLD.heldUntil();
            deadline = HOLD.deadline();
            awakeAt = HOLD.awakeAt();
        }
        Context app = appContext;
        if (app != null && !idleYieldEnabled(app)) {
            return "off";
        }
        if (until > now) {
            return "holding " + ((until - now + 999L) / 1000L) + "s";
        }
        if (awakeAt > 0L) {
            return "cap in " + Math.max(0L, (deadline - now + 999L) / 1000L) + "s";
        }
        return "armed";
    }

    public static void addHoldWatcher(Runnable watcher) {
        if (watcher != null && !HOLD_WATCHERS.contains(watcher)) {
            HOLD_WATCHERS.add(watcher);
        }
    }

    public static void removeHoldWatcher(Runnable watcher) {
        if (watcher != null) {
            HOLD_WATCHERS.remove(watcher);
        }
    }

    private static long heldUntil() {
        synchronized (STATE_LOCK) {
            return HOLD.heldUntil();
        }
    }

    /** 磁贴与首页那一行。不能在 {@link #STATE_LOCK} 里调。 */
    private static void refreshSurfaces(Context app) {
        AirdropTile.refresh(app);
        for (Runnable watcher : HOLD_WATCHERS) {
            try {
                watcher.run();
            } catch (RuntimeException ignored) {
                // 一个页面的重画失败不该影响电源状态机。
            }
        }
    }

    /**
     * 判定入口（{@link #evaluate} 里先于 {@link #needAwake} 跑）：AWDL 醒着、链路在、60 秒没有请求、
     * 入站已安静、只剩被动理由（敲门窗口或空等的连接）撑着时，确定 STA 是否分时；结论在
     * {@link #onStaVerdict} 里落定，hold 也在那里、同一把锁里定下。
     *
     * <p>STA 的结论按代价从低到高取：系统（一次 binder，不要 root）说不在 5 GHz 就到此为止；系统报的
     * 指纹（MLO 链路，或单链路时的频率）与上次 root 读数时一样、且没过期（读到频率时 5 分钟，没读出
     * 来时 60 秒，见 {@link StaBand#reuseMs}），复用上次的结论；否则在
     * 射频线程上跑一次 {@code su iw}。结论被 hold 锁存，{@link #needAwake} 只看 hold 与时钟。
     */
    private static void maybeYieldToWifi(Context app, boolean bleScanActive) {
        // 没有 BLE 敲门扫描就没有「有人来找」的回路：那种模式下保持原来的常醒，不让路。
        if (!bleScanActive || !screenOn || !idleYieldEnabled(app)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean due;
        synchronized (STATE_LOCK) {
            if (state != State.AWAKE) {
                return;
            }
            // 截止时刻还没到就不必去枚举网卡（evaluate 很频繁）。
            if (HOLD.awakeAt() != 0L && now < HOLD.deadline()) {
                return;
            }
            if (!StackKeeper.link()) {
                return;
            }
            HOLD.awakeIfUnknown(now);
            due = HOLD.capDue(state, true, now, Listener.handshaking(), Listener.lastInboundAt());
        }
        if (!due || !holdEligible(app, bleScanActive, now)) {
            return;
        }
        // 先问系统（不要 root）：Wi-Fi 没开、没连上、不在 5 GHz，就没有分时可言，不跑 su。
        FrameworkSta fw = readFrameworkSta(app);
        if (!fw.mayTimeShare) {
            // 这个结论不进复用：下一拍照样先问系统（免费），不会走到 root。
            noteStaVerdict(new StaBand.Verdict(fw.fingerprint, now, fw.mhz, 0, false, 0L), "framework");
            return;
        }
        // 系统报的频率/链路没变、上次 root 读数还不旧：直接用上次的结论。
        StaBand.Verdict last = staVerdict;
        if (last != null && last.usable(fw.fingerprint, now)) {
            if (last.timeShares) {
                MAIN.post(() -> onStaVerdict(app, last));
            }
            return;
        }
        if (!STA_PROBING.compareAndSet(false, true)) {
            return;
        }
        try {
            RadioSession.probeSta(app, (mhz, width) -> MAIN.post(() -> {
                STA_PROBING.set(false);
                StaBand.Verdict read = StaBand.Verdict.fromRoot(fw.fingerprint,
                        SystemClock.elapsedRealtime(), mhz, width);
                onStaVerdict(app, read);
            }));
        } catch (RuntimeException failed) {
            STA_PROBING.set(false);
            Log.w(TAG, "power| idle hold: STA probe could not start: " + failed);
        }
    }

    /** 系统（不要 root）看到的 STA：够不够格让 root 去读，以及用来判断「变没变」的指纹。 */
    private static final class FrameworkSta {
        final boolean mayTimeShare;
        final String fingerprint;
        final int mhz;

        FrameworkSta(boolean mayTimeShare, String fingerprint, int mhz) {
            this.mayTimeShare = mayTimeShare;
            this.fingerprint = fingerprint;
            this.mhz = mhz;
        }
    }

    /**
     * 一次 binder 调用读系统的 Wi-Fi 状态。频率与 MLO 链路的频段/信道/状态不受位置权限脱敏
     * （SSID/BSSID/MAC 才会）。读不出来时宁可让 root 去读，也不当成「不分时」。
     */
    private static FrameworkSta readFrameworkSta(Context app) {
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) {
                return new FrameworkSta(true, "no-wifi-manager", 0);
            }
            if (!wm.isWifiEnabled()) {
                return new FrameworkSta(false, "wifi-off", 0);
            }
            @SuppressWarnings("deprecation")
            WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getSupplicantState() != android.net.wifi.SupplicantState.COMPLETED) {
                return new FrameworkSta(false, "not-associated", 0);
            }
            int mhz = info.getFrequency();
            boolean mlo5g = false;
            java.util.List<android.net.wifi.MloLink> links = info.getAssociatedMloLinks();
            String[] parts = new String[links == null ? 0 : links.size()];
            for (int i = 0; i < parts.length; i++) {
                android.net.wifi.MloLink link = links.get(i);
                parts[i] = link.getBand() + "/" + link.getChannel() + "/" + link.getState();
                if (link.getBand() == android.net.wifi.ScanResult.WIFI_BAND_5_GHZ) {
                    mlo5g = true;
                }
            }
            return new FrameworkSta(StaBand.mayTimeShare(true, true, mhz, mlo5g),
                    StaBand.fingerprint(mhz, parts), mhz);
        } catch (Throwable failed) {
            return new FrameworkSta(true, "unreadable", 0);
        }
    }

    /** 记下 STA 结论；结论（频率 + 是否分时）变了才写一行日志。 */
    private static void noteStaVerdict(StaBand.Verdict verdict, String source) {
        staVerdict = verdict;
        String key = verdict.mhz + "/" + verdict.widthMhz + "/" + verdict.timeShares;
        if (!key.equals(staLogged)) {
            staLogged = key;
            String sta = verdict.widthMhz > 0
                    ? (verdict.mhz + " MHz/" + verdict.widthMhz + " MHz") : (verdict.mhz + " MHz");
            Log.i(TAG, "power| idle hold: STA " + sta + (verdict.timeShares
                    ? " time-shares the radio with AWDL on ch149" : " does not time-share with AWDL")
                    + " (" + source + ")");
        }
    }

    private static boolean holdEligible(Context app, boolean bleScanActive, long now) {
        return Policy.holdEligible(
                SendSession.busy() || Listener.transferring(),
                Listener.busy(),
                HotspotState.active(app),
                SendSession.active(),
                screenOn,
                ReceiveService.listening(app),
                bleScanActive,
                now,
                bleWakeUntil);
    }

    /**
     * 有了 STA 结论（主线程）：分时就在锁里复核一遍并定下 hold；不分时就什么都不做，结论被缓存，
     * 系统报的 Wi-Fi 状态不变时，过期前（{@link StaBand#reuseMs}）不再用 root 读。
     *
     * <p>只看 {@link StaBand#timeShares}：同在 149 上的窄频宽不分时，藏手机换不来网速。
     */
    private static void onStaVerdict(Context app, StaBand.Verdict verdict) {
        long now = SystemClock.elapsedRealtime();
        noteStaVerdict(verdict, "iw");
        String sta = verdict.widthMhz > 0
                ? (verdict.mhz + " MHz/" + verdict.widthMhz + " MHz") : (verdict.mhz + " MHz");
        if (!verdict.timeShares) {
            armIdleTick(app);
            return;
        }
        boolean bleScanActive = BleWakeScanner.active();
        if (!bleScanActive || !screenOn || !idleYieldEnabled(app)
                || !holdEligible(app, bleScanActive, now)) {
            armIdleTick(app);
            return;
        }
        boolean entered;
        long until = 0L;
        synchronized (STATE_LOCK) {
            entered = HOLD.capDue(state, StackKeeper.link(), now,
                    Listener.handshaking(), Listener.lastInboundAt());
            if (entered) {
                HOLD.hold(now);
                until = HOLD.heldUntil();
            }
        }
        if (!entered) {
            armIdleTick(app);
            return;
        }
        holdKnockLogged = false;
        Log.i(TAG, "power| idle hold: no AirDrop request for " + (IdleHold.IDLE_MS / 1000L)
                + "s while Wi-Fi (STA " + sta + ") time-shares the radio -> sleeping AWDL, knocks held for "
                + (IdleHold.HOLD_MS / 1000L) + "s");
        scheduleHoldEnd(app, until);
        evaluate(app);
        refreshSurfaces(app);
    }

    /**
     * 定下 hold 之后、真正拆链路之前若有新的入站活动（新握手或新字节），撤销这次 hold：
     * 那可能正是一次点按发送的 {@code /Ask}。推迟总量受 {@link IdleHold#MAX_POSTPONE_MS} 限制。
     */
    private static boolean revokeHoldIfInbound(Context app, String where) {
        boolean revoked;
        synchronized (STATE_LOCK) {
            revoked = HOLD.revokeIfInbound(SystemClock.elapsedRealtime(),
                    Listener.handshaking(), Listener.lastInboundAt());
        }
        if (revoked) {
            onHoldRevoked(app, where);
        }
        return revoked;
    }

    private static void onHoldRevoked(Context app, String where) {
        cancelHoldEnd();
        Log.i(TAG, "power| idle hold revoked: inbound connection activity after the decision (" + where + ")");
        MAIN.post(() -> {
            refreshSurfaces(app);
            armIdleTick(app);
        });
    }

    /** 在这次 hold 到期时（{@code until}，elapsedRealtime）重新裁决一次。 */
    private static void scheduleHoldEnd(Context app, long until) {
        cancelHoldEnd();
        Runnable[] holder = new Runnable[1];
        Runnable end = () -> {
            if (pendingHoldEnd == holder[0]) {
                pendingHoldEnd = null;
            }
            // 这一拍只属于定下它的那次 hold：那次已被请求解除、或之后又定了新的，就不说「结束」。
            if (heldUntil() != until) {
                return;
            }
            holdKnockLogged = false;
            Log.i(TAG, "power| idle hold ended; BLE knocks wake AWDL again");
            refreshSurfaces(app);
            evaluate(app);
        };
        holder[0] = end;
        pendingHoldEnd = end;
        MAIN.postDelayed(end, Math.max(0L, until - SystemClock.elapsedRealtime()) + 250L);
    }

    private static void cancelHoldEnd() {
        Runnable old = pendingHoldEnd;
        if (old != null) {
            MAIN.removeCallbacks(old);
            pendingHoldEnd = null;
        }
    }

    /**
     * 排下一次截止时刻复查（主线程）。只在规则可能生效时排：开关开、亮屏、BLE 扫描在工作、
     * 链路醒着；否则撤掉。已经排了更早的一拍就不动它。
     */
    private static void armIdleTick(Context app) {
        if (Looper.myLooper() != MAIN.getLooper()) {
            MAIN.post(() -> armIdleTick(app));
            return;
        }
        boolean applies = screenOn && state == State.AWAKE && BleWakeScanner.active()
                && idleYieldEnabled(app);
        if (!applies) {
            cancelIdleTick();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long delay;
        synchronized (STATE_LOCK) {
            delay = HOLD.tickDelay(now, Listener.handshaking(), Listener.lastInboundAt());
        }
        long due = now + delay;
        Runnable old = pendingIdleTick;
        if (old != null && idleTickDueAt <= due) {
            return;
        }
        if (old != null) {
            MAIN.removeCallbacks(old);
        }
        Runnable[] holder = new Runnable[1];
        Runnable tick = () -> {
            if (pendingIdleTick == holder[0]) {
                pendingIdleTick = null;
            }
            evaluate(app);
        };
        holder[0] = tick;
        pendingIdleTick = tick;
        idleTickDueAt = due;
        MAIN.postDelayed(tick, delay);
    }

    private static void cancelIdleTick() {
        Runnable old = pendingIdleTick;
        if (old != null) {
            MAIN.removeCallbacks(old);
            pendingIdleTick = null;
        }
    }

    // ------------------------------------------------------------------------------------

    /** 无参重载：给不持 Context 的静态状态位（{@link SendSession}）调用。 */
    public static void evaluate() {
        Context app = appContext;
        if (app != null) {
            evaluate(app);
        }
    }

    /** 发送页到了人眼前：这是人明确要用隔空投送，因连续唤醒失败而暂停的自动唤醒就此恢复。 */
    public static void onSendOpened() {
        noteIntent("send page opened");
        clearWakeBackoff("send page opened");
        Context app = appContext;
        if (app != null) {
            maybeAutoInstall(app, "send page opened");
        }
        evaluate();
    }

    private static final java.util.concurrent.atomic.AtomicBoolean AUTO_INSTALLING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile long autoInstallStartedAt;

    /** 自动安装（或功能页手动安装）正在进行：首页据此显示进度。 */
    public static boolean installing() {
        return AUTO_INSTALLING.get() || DriverSetup.running();
    }

    /** 本轮自动安装已进行的秒数；没有自动安装在跑时为 -1。 */
    public static long autoInstallSeconds() {
        long at = autoInstallStartedAt;
        if (!AUTO_INSTALLING.get() || at == 0L) {
            return -1L;
        }
        return (android.os.SystemClock.elapsedRealtime() - at) / 1000L;
    }

    /**
     * App 回到前台时调用：接收是开着的、但本次开机驱动还没装（例如重启后或覆盖安装后
     * 进程重建，开关早已是「开」，不会再有「打开接收」这个动作），就直接装上。
     * 返回 {@code true} 表示这次真的开始了安装，调用方可以给一句提示。
     */
    public static boolean onForeground(Context context) {
        if (context == null || !ReceiveService.listening(context)) {
            return false;
        }
        Context app = context.getApplicationContext();
        // 人回到了应用里：这是一次「要用隔空投送」的动作，空闲让路的 hold 就此解除。不另开唤醒
        // 窗口——还在敲门的那台设备 3 秒内就会把链路叫醒。
        noteIntent("app foreground");
        boolean installing = maybeAutoInstall(app, "app foreground, receive on");
        evaluate(app);
        return installing;
    }
    /**
     * The user explicitly wants AirDrop now (receive switched on, or the send page opened),
     * but the driver was never installed this boot. Install it instead of only trying to
     * wake a stack that does not exist: the wake answers {@code WAKE_SKIPPED driver not
     * loaded}, backs off, and the switch silently does nothing until someone finds the
     * install button on the feature page (reported 2026-12-14 on a fresh OnePlus 15T).
     *
     * <p>Only explicit user actions call this. Screen-on and BLE wakes never install,
     * because an install briefly drops Wi-Fi. A manual uninstall on the feature page is
     * respected and is not undone here.
     */
    private static boolean maybeAutoInstall(Context app, String why) {
        if (driverReadyThisBoot(app)) {
            // Up now (a manual install, or the boot module): a give-up mark from earlier in
            // this boot no longer says anything.
            clearAutoInstallGaveUp(app);
            return false;
        }
        if (DriverSetup.busy() || BootDriver.uninstalled(app)) {
            return false;
        }
        if (autoInstallGaveUp(app, why)) {
            return false;
        }
        if (!AUTO_INSTALLING.compareAndSet(false, true)) {
            return false;
        }
        autoInstallStartedAt = android.os.SystemClock.elapsedRealtime();
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                String name = BootDriverJob.readPeerName(app);
                Log.i(TAG, "power| driver not installed this boot; auto-installing (" + why + ")");
                DriverSetup.Result result = DriverSetup.boot(app, name);
                Log.i(TAG, "power| auto-install finished code=" + result.code()
                        + " subtitle=" + result.subtitle());
                if (result.code() != 0) {
                    noteAutoInstallFailure(app, result.state());
                }
                if (result.code() == 0 && result.state().up()) {
                    onBooted();
                    Peers.nudgeAwake();
                    StackKeeper.nudge();
                    if (ReceiveService.running()) {
                        Listener.of(app).rebindAnnouncing();
                    }
                    AirdropTile.refresh(app);
                    MAIN.post(() -> evaluate(app));
                }
            } catch (Throwable failed) {
                Log.w(TAG, "power| auto-install error", failed);
                CrashReporter.caught("awdl-auto-install", "power| auto-install error", failed);
            } finally {
                AUTO_INSTALLING.set(false);
                autoInstallStartedAt = 0L;
                AirdropTile.refresh(app);
            }
        });
        return true;
    }

    private static volatile long lastAutoInstallFailedAt;
    private static volatile String gaveUpLogged = "";

    /**
     * 自动安装要不要先停手。
     *
     * <p>预检没过（系统版本不对、内核不对）或内核拒绝加载我们的模块，是这台手机、这个安装包上的
     * 定局：再试结果一样，而换驱动那一步每试一次都要把原厂 Wi-Fi 驱动卸下又装回，Wi-Fi 断一下。
     * 2026-12-16 一台 PLZ110_16.0.5.701 的 15T 在 36 分钟里被自动重试了 13 次。所以这种失败记下
     * 「开机 + 安装包版本」，同一次开机、同一个版本不再自动装；重启或更新 App（可能带了新驱动）
     * 后再试。别的失败可能是偶发的，只限制两次之间至少隔 10 分钟。功能页的「安装」是人点的，
     * 不经过这里。
     */
    private static boolean autoInstallGaveUp(Context app, String why) {
        String mark = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_AUTO_INSTALL_GAVE_UP, "");
        String here = autoInstallMark();
        if (!here.isEmpty() && here.equals(mark)) {
            if (!here.equals(gaveUpLogged)) {
                gaveUpLogged = here;
                Log.i(TAG, "power| auto-install skipped (" + why + "): it failed for good this boot;"
                        + " reboot, update the app or press Install to try again");
            }
            return true;
        }
        long failedAt = lastAutoInstallFailedAt;
        return failedAt != 0L
                && SystemClock.elapsedRealtime() - failedAt < AUTO_INSTALL_RETRY_GAP_MS;
    }

    private static void clearAutoInstallGaveUp(Context app) {
        SharedPreferences prefs = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        if (prefs.contains(KEY_AUTO_INSTALL_GAVE_UP)) {
            prefs.edit().remove(KEY_AUTO_INSTALL_GAVE_UP).apply();
        }
    }

    private static void noteAutoInstallFailure(Context app, StackState.State state) {
        lastAutoInstallFailedAt = SystemClock.elapsedRealtime();
        if (state == null || !state.present() || state.stale() || !state.failed()) {
            return;
        }
        String stage = state.stage();
        if (!Policy.failedForGood(stage, state.rc(), state.kernelRefusal(), state.driverStopRetryPossible())) {
            return;
        }
        String here = autoInstallMark();
        if (here.isEmpty()) {
            return;
        }
        app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_AUTO_INSTALL_GAVE_UP, here)
                .apply();
        Log.i(TAG, "power| auto-install stops for this boot: " + stage + " rc=" + state.rc());
    }

    /** 当前开机与安装包版本；读不到开机号时为空（那就不做「本次开机不再试」的判断）。 */
    private static String autoInstallMark() {
        String boot = StackState.currentBoot();
        return boot.isEmpty() ? "" : boot + "|" + com.oshare.airdrop.BuildConfig.VERSION_CODE;
    }

    /**
     * 当发送页在 {@code awdltun0} 上遇到 {@code ENETUNREACH}（典型原因：Android {@code netd}
     * 刷新策略路由把 {@code pref 100 -> table 1087} 冲掉）时触发一次幂等修复。10 秒防抖。
     */
    public static void repairLink(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        State cur = state;
        if (cur == State.WAKING || cur == State.SLEEPING_OUT
                || DriverSetup.busy() || !driverReadyThisBoot(app)) {
            return;
        }
        if (cur == State.SLEEPING || !StackKeeper.link()) {
            // 隧道本身不在，不是路由被冲掉：交给 evaluate 走正常唤醒（带失败退避），
            // 不在这里另起一路 wake——那一路可能转进整套换驱动，而且不受退避约束。
            MAIN.post(() -> evaluate(app));
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRepairAt < 10_000L) {
            return;
        }
        lastRepairAt = now;
        WORKER.execute(() -> {
            if (DriverSetup.busy() || !needAwake(app)) {
                return;
            }
            Log.i(TAG, "power| repairing AWDL IPv6 policy route via wake...");
            DriverSetup.Result result = DriverSetup.wake(app);
            if (result.code() == 0) {
                Log.i(TAG, "power| AWDL route repair completed");
                if (StackKeeper.link()) {
                    clearWakeBackoff("route repair: link up");
                }
                Peers.nudgeAwake();
            } else {
                Log.w(TAG, "power| route repair failed rc=" + result.code() + " "
                        + result.problem() + tailOutput(result));
            }
        });
    }

    /** 按最新状态重新裁决 AWDL 链路应醒还是应睡。幂等、线程安全。 */
    public static void evaluate(Context context) {
        evaluate(context, null);
    }

    private static void evaluate(Context context, Boolean explicitScreenOn) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (explicitScreenOn != null) {
            screenOn = explicitScreenOn;
        } else {
            PowerManager pm = app.getSystemService(PowerManager.class);
            if (pm != null) {
                boolean was = screenOn;
                screenOn = pm.isInteractive();
                if (!was && screenOn) {
                    // 某个定时器的 evaluate 先于显示回调看到了亮屏：之后的 onScreenChange(true) 会因
                    // 「状态没变」直接返回。亮屏这次请求不能因此丢掉，否则 hold 要拖到到期或解锁。
                    noteIntent("screen on");
                }
            }
        }
        try {
            decide(app);
        } finally {
            armIdleTick(app);
        }
    }

    private static void decide(Context app) {
        boolean bleScanActive = syncBleScanner(app);
        maybeYieldToWifi(app, bleScanActive);
        boolean need = needAwake(app, bleScanActive);
        if (need) {
            cancelSleep();
            boolean shouldWake = false;
            synchronized (STATE_LOCK) {
                if (state != State.WAKING && wantsWake(app)) {
                    state = State.WAKING;
                    shouldWake = true;
                }
            }
            if (shouldWake) {
                StackKeeper.nudge();
                AirdropTile.refresh(app);
                WORKER.execute(() -> doWake(app));
            }
            return;
        }
        State cur = state;
        if (cur == State.SLEEPING_OUT || !driverReadyThisBoot(app)) {
            return;
        }
        if (cur == State.SLEEPING) {
            if (!StackKeeper.link()) {
                maybeRefreshDaemonAsleep(app);
                return;
            }
            // 底层 awdltun0 实际在线（例如外部 boot 或看护进程拉起），与内存态 SLEEPING 失步：
            // 对齐回 AWAKE 后走正常休眠调度，避免 awdld 空转数小时持续触发 mgmt_txrx 内核唤醒。
            synchronized (STATE_LOCK) {
                if (state == State.SLEEPING) {
                    state = State.AWAKE;
                    HOLD.awake(SystemClock.elapsedRealtime());
                }
            }
            Log.i(TAG, "power| reconciled stale SLEEPING state with live awdltun0 -> scheduling sleep");
            // The link is up (the guard revived it, or an outside boot): a run of failed wakes
            // before this is over. Two failures with a working link between are not "in a row".
            clearWakeBackoff("link found up");
        }
        scheduleSleep(app);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean REFRESHING =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Asleep, with a daemon replacement due (DaemonRefresh): the script's daemon-refresh, on the
     * worker that runs every wake and sleep, so none overlaps it. It stops the daemon only if it is
     * not the packaged binary and the stack is asleep; awake by then, the next sleep does it.
     */
    private static void maybeRefreshDaemonAsleep(Context app) {
        if (!DaemonRefresh.refreshAsleepNow(DaemonRefresh.pending(app), state == State.SLEEPING,
                SendSession.busy() || Listener.transferring(), DriverSetup.busy())
                || !REFRESHING.compareAndSet(false, true)) {
            return;
        }
        WORKER.execute(() -> {
            try {
                synchronized (STATE_LOCK) {
                    if (state != State.SLEEPING) {
                        return;
                    }
                }
                DriverSetup.Result r = DriverSetup.daemonRefresh(app);
                if (DaemonRefresh.done(r.lines())) {
                    DaemonRefresh.clear(app);
                    Log.i(TAG, "power| daemon refresh done while asleep (rc=" + r.code() + ")");
                } else {
                    Log.i(TAG, "power| daemon refresh not done (rc=" + r.code() + "); the next sleep replaces it");
                }
            } finally {
                REFRESHING.set(false);
            }
        });
    }

    /** 发送传输结束时调用：保留 15 秒热身窗，避免刚发完 0.3s 就休眠导致连续发送被迫冷唤醒。 */
    public static void onSendTransferEnded() {
        noteIntent("send finished");
        Context app = appContext;
        if (app == null) {
            return;
        }
        onTransferEnded(app);
    }

    /** 发送面板关闭时：若亮屏且接收开着，给 BLE 扫描 5 秒交接窗口，无缝承接附近仍在发送的 iPhone，避免先睡再醒导致对端闪掉。 */
    public static void onSendClosed() {
        noteIntent("send page closed");
        Context app = appContext;
        if (app == null) {
            return;
        }
        if (screenOn && ReceiveService.listening(app)) {
            BleWakeScanner.boost(app);
            extendBleWindow(app, POST_SEND_HANDOFF_MS);
        }
        evaluate(app);
    }

    /**
     * 该不该发起一次唤醒（调用方持 {@link #STATE_LOCK}）。
     *
     * <p>休眠途中（SLEEPING_OUT）总要接着醒回来。其余情况都要求本次开机装过驱动：卸载后、或驱动
     * 起不来时状态可能停在 SLEEPING，那时每次敲门都去 wake 只会反复跑 su，甚至转进整套换驱动。
     * 链路已经在（例如 guard 刚重建好）时，wake 只是对一下账，不受失败退避限制。
     */
    private static boolean wantsWake(Context app) {
        if (state == State.SLEEPING_OUT) {
            return true;
        }
        boolean linkUp = StackKeeper.link();
        if (state != State.SLEEPING && linkUp) {
            return false;
        }
        StackState.State receipt = StackState.read(app.getFilesDir());
        if (!driverReady(receipt)) {
            return false;
        }
        RUN.followReceipt(receipt.driverStopFailed());
        return linkUp || RUN.wakeAllowed(android.os.SystemClock.elapsedRealtime());
    }

    /**
     * 记一次链路没起来的唤醒失败，按 {@link Policy#wakeBackoffMs} 定下一次自动重试。
     * {@code failure} 是这一次的样子（{@link Policy#wakeFailureSignature}），不是 link_up 的失败时为 null。
     */
    private static void afterCountedFailure(Context app, String failure) {
        int failures;
        long backoff;
        String restart;
        String keptFirst;
        WakeRun.Next next;
        synchronized (STATE_LOCK) {
            failures = RUN.failures;
            restart = RUN.restartOutcome;
            keptFirst = RUN.firstBeforeRestart;
            backoff = RUN.backoffMs();
            next = RUN.next();
        }
        if (next == WakeRun.Next.HOLD) {
            // The restart met a driver that could not stop: no retry, no "paused" report on top of
            // the script's driver-stop-failed one.
            Log.w(TAG, "power| the restart's stop failed; no automatic wake until the stop is finished (the page's"
                    + " Uninstall, on a driver that can retry it) or the phone restarts");
            CrashReporter.poll();
            refreshSurfaces(app);
            return;
        }
        if (next == WakeRun.Next.EVALUATE) {
            // The run was cleared while this wake (or its restart) was out: receive switched on,
            // the send page opened, or the link came up another way. That evaluate ran into WAKING
            // and could not start a wake; it is owed one now.
            Log.i(TAG, "power| the run of failures ended while the wake was out; evaluating again");
            MAIN.post(() -> evaluate(app));
            return;
        }
        if (next == WakeRun.Next.PAUSE) {
            Log.w(TAG, "power| wake failed " + failures + " times in a row; automatic wake paused"
                    + " until receive is switched on, the send page opens or the driver is reinstalled");
            // 到这一步本机对附近设备已经隐身，且不会自己恢复：这是要上报的那种故障。报告收集时内核
            // 日志的尾巴只剩最后几次；决定性的往往是第一次（报告 B 里第一次的 EBUSY），所以带上
            // 脚本给第一次留下的那几行，还有这一串里重启栈的结果。
            String now = readSmallFile(new java.io.File(app.getFilesDir(), WAKE_FAIL_FILE), 16 * 1024);
            java.util.List<CrashReporter.Extra> extras = Policy.pausedReportExtras(failure, keptFirst, now, restart);
            String title = Policy.pausedTitle(failures, failure);
            if (failure == null) {
                CrashReporter.severe("awdl-wake-paused", title, extras);
            } else {
                CrashReporter.severe("awdl-wake-paused", title, extras, failure);
            }
            return;
        }
        Log.i(TAG, "power| " + Policy.retryLine(failures, backoff));
        postWakeRetry(app, backoff + 100L);
    }

    /** Evaluates again after {@code delayMs}: the backoff's retry, or a short one after a busy lock. */
    private static void postWakeRetry(Context app, long delayMs) {
        synchronized (STATE_LOCK) {
            Runnable old = pendingWakeRetry;
            if (old != null) {
                MAIN.removeCallbacks(old);
            }
            Runnable[] holder = new Runnable[1];
            Runnable retry = () -> {
                int counted;
                synchronized (STATE_LOCK) {
                    if (pendingWakeRetry == holder[0]) {
                        pendingWakeRetry = null;
                    }
                    counted = RUN.failures;
                }
                if (counted > 0 && !needAwake(app)) {
                    // On-demand wake: the BLE window that asked has usually closed by now. Said, so
                    // that "next automatic try in 30s" is not followed by a silence.
                    Log.i(TAG, "power| " + Policy.retryDueLine(counted));
                }
                evaluate(app);
            };
            holder[0] = retry;
            pendingWakeRetry = retry;
            MAIN.postDelayed(retry, delayMs);
        }
    }

    private static void clearWakeBackoff(String why) {
        synchronized (STATE_LOCK) {
            Runnable old = pendingWakeRetry;
            if (old != null) {
                MAIN.removeCallbacks(old);
                pendingWakeRetry = null;
            }
            // The run of failures is over: its count, and what was learnt and tried in it. A
            // restart still in flight finds its run gone and changes nothing (WakeRun.generation).
            if (!RUN.clear()) {
                return;
            }
        }
        Log.i(TAG, "power| wake backoff cleared (" + why + ")");
        // 下一串失败从头记：第一次的内核日志由脚本在那一次重新写。
        Context app = appContext;
        if (app != null) {
            //noinspection ResultOfMethodCallIgnored
            new java.io.File(app.getFilesDir(), WAKE_FAIL_FILE).delete();
        }
    }

    /** 读一个小文本文件，最多 {@code max} 字节；不在或读不了时为空串。 */
    private static String readSmallFile(java.io.File file, int max) {
        if (!file.isFile()) {
            return "";
        }
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[max];
            int n = 0;
            int r;
            while (n < max && (r = in.read(buf, n, max - n)) > 0) {
                n += r;
            }
            return new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException unreadable) {
            return "";
        }
    }

    /**
     * 报告 B：驱动的 tap 有一次启动被拒（EBUSY）之后，之后每次启动都同样失败（EALREADY），
     * 只有重装驱动才好。连续两次唤醒在 link_up 以同样的原因失败时，重启一次驱动栈
     * （{@link DriverSetup#rebind}：先按自动拆链路的规矩停，再装）；一串失败里最多一次，
     * 传输中、驱动停不下来之后、崩溃守卫停了自动加载时都不做（{@link Policy#shouldRestart}），
     * 脚本那边还会在没有本次开机的驱动栈、或崩溃守卫在管的时候拒绝（rc=25，什么都不动）。
     * 重启把链路拉起来了就返回 true，调用方不用再记失败。
     */
    private static boolean restartStack(Context app, String failure, long gen) {
        String firstBefore = readSmallFile(new java.io.File(app.getFilesDir(), WAKE_FAIL_FILE), 16 * 1024);
        Log.w(TAG, "power| wake failed the same way twice (" + failure
                + "); restarting the driver stack once");
        DriverSetup.Result restart = null;
        String outcome;
        try {
            restart = DriverSetup.rebind(app, BootDriverJob.readPeerName(app),
                    "wake failed twice: " + failure);
            outcome = Policy.restartOutcome(restart.code(), restart.code() == 0 && StackKeeper.link(),
                    restart.lines());
        } catch (Throwable failed) {
            outcome = "threw " + failed.getClass().getSimpleName();
            Log.w(TAG, "power| stack restart failed", failed);
        }
        boolean up = restart != null && restart.code() == 0 && StackKeeper.link();
        int code = restart == null ? -1 : restart.code();
        synchronized (STATE_LOCK) {
            RUN.onRestartDone(gen, failure, code, up, outcome, firstBefore,
                    SystemClock.elapsedRealtime());
        }
        Log.i(TAG, "power| stack restart: " + outcome);
        if (!up) {
            return false;
        }
        onWakeSucceeded(app, "stack restart");
        return true;
    }

    /** 刚手动打开接收时给一小段热身窗口，避免刚点磁贴对方立即发送时多等一次 BLE 扫描。 */
    public static void onReceiveEnabled(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        noteIntent("receive switched on");
        clearWakeBackoff("receive switched on");
        BleWakeScanner.boost(app);
        extendBleWindow(app, MANUAL_WARM_WINDOW_MS);
        maybeAutoInstall(app, "receive switched on");
        evaluate(app);
    }

    /** 活跃传输结束时收敛剩余 BLE 唤醒窗口至 15 秒，允许连续传输同时避免传完后白醒 45 秒。 */
    public static void onTransferEnded(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        long now = android.os.SystemClock.elapsedRealtime();
        long cap = now + POST_TRANSFER_COOLDOWN_MS;
        synchronized (STATE_LOCK) {
            // 链路睡着（或正在睡）时不开窗：那是睡下之后才断掉的空闲连接（SO_TIMEOUT 可达 60 秒），
            // 开一个 15 秒窗口只会把刚睡下的 AWDL 白白叫醒。醒着、正在醒时照旧。
            if ((state == State.AWAKE || state == State.WAKING)
                    && (bleWakeUntil > cap || bleWakeUntil < now)) {
                bleWakeUntil = cap;
                Runnable old = pendingBleExpire;
                if (old != null) {
                    MAIN.removeCallbacks(old);
                }
                Runnable[] holder = new Runnable[1];
                Runnable expire = () -> {
                    synchronized (STATE_LOCK) {
                        if (pendingBleExpire == holder[0]) {
                            pendingBleExpire = null;
                        }
                    }
                    evaluate(app);
                };
                holder[0] = expire;
                pendingBleExpire = expire;
                MAIN.postDelayed(expire, POST_TRANSFER_COOLDOWN_MS + 250L);
            }
        }
        evaluate(app);
    }

    /** 方案 C：{@link BleWakeScanner} 硬件过滤命中附近 Apple AirDrop 敲门广播。 */
    public static void onBleKnock(Context context, int rssi) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        State current = state;
        long now = android.os.SystemClock.elapsedRealtime();
        long until = heldUntil();
        if (until > now && BleWakeScanner.active() && idleYieldEnabled(app)) {
            // 空闲让路的 hold：敲门不叫醒、也不续窗口。hold 结束后只有新的敲门才会叫醒链路。
            if (!holdKnockLogged) {
                holdKnockLogged = true;
                Log.i(TAG, "power| BLE knock held: AWDL yields to Wi-Fi for another "
                        + ((until - now + 999L) / 1000L) + "s");
            }
            return;
        }
        extendBleWindow(app, BLE_WAKE_WINDOW_MS);
        // 已清醒且链路在线，或正在唤醒中：纯续期窗口，避免每条敲门广播重复触发 evaluate/syncBleScanner。
        if ((current == State.AWAKE && StackKeeper.link()) || current == State.WAKING) {
            return;
        }
        boolean allowed;
        synchronized (STATE_LOCK) {
            allowed = RUN.wakeAllowed(android.os.SystemClock.elapsedRealtime());
        }
        if (!StackKeeper.link() && !allowed) {
            // 失败退避中：窗口照样续，到点的那次重试会读到它；这里不再每 3 秒刷一行日志。
            return;
        }
        Log.i(TAG, "power| BLE knock detected (rssi=" + rssi + "), waking AWDL for "
                + (BLE_WAKE_WINDOW_MS / 1000L) + "s");
        evaluate(app);
    }

    private static void extendBleWindow(Context app, long durationMs) {
        synchronized (STATE_LOCK) {
            long now = android.os.SystemClock.elapsedRealtime();
            long target = now + durationMs;
            if (target > bleWakeUntil) {
                bleWakeUntil = target;
            }
            Runnable old = pendingBleExpire;
            if (old != null) {
                MAIN.removeCallbacks(old);
            }
            long delay = Math.max(500L, bleWakeUntil - now + 250L);
            Runnable[] holder = new Runnable[1];
            Runnable expire = () -> {
                synchronized (STATE_LOCK) {
                    if (pendingBleExpire == holder[0]) {
                        pendingBleExpire = null;
                    }
                }
                evaluate(app);
            };
            holder[0] = expire;
            pendingBleExpire = expire;
            MAIN.postDelayed(expire, delay);
        }
    }

    /** 显式同步 BLE 硬件扫描开关（有副作用，仅由 {@link #evaluate} 统一调用）。 */
    private static boolean syncBleScanner(Context app) {
        boolean transferBusy = SendSession.busy() || Listener.transferring();
        // 「空闲让路」开着时只为真正的传输停扫描：一条答完 /Discover 后空等的连接能撑 60 秒，
        // 那期间若也停扫描，让路就判不了（它只在扫描器工作时生效），hold 结束后的敲门也听不见。
        // 开关关着时与原来一字不差。
        boolean busy = idleYieldEnabled(app) ? transferBusy : (transferBusy || Listener.busy());
        boolean receiveOn = ReceiveService.listening(app);
        boolean hotspotOn = HotspotState.active(app);
        boolean sendOpen = SendSession.active();
        boolean wantBleScan = screenOn && receiveOn && !hotspotOn && !busy && !sendOpen
                && BleWakeScanner.enabled(app);
        return BleWakeScanner.sync(app, wantBleScan);
    }

    /** 纯判断：当前是否需要 AWDL 保持清醒，无任何副作用。 */
    private static boolean needAwake(Context app) {
        return needAwake(app, BleWakeScanner.active());
    }

    private static boolean needAwake(Context app, boolean bleScanActive) {
        long now = android.os.SystemClock.elapsedRealtime();
        // hold 在定下时已经锁存了 STA 的读数：这里只看 hold 与时钟，不读 STA、不跑 su。
        boolean held = heldUntil() > now && idleYieldEnabled(app);
        return Policy.shouldKeepAwake(
                SendSession.busy() || Listener.transferring(),
                Listener.busy(),
                HotspotState.active(app),
                SendSession.active(),
                screenOn,
                ReceiveService.listening(app),
                bleScanActive,
                now,
                bleWakeUntil,
                held);
    }

    /** Pure policy logic for AWDL wake/sleep arbitration (unit-testable without Android Looper). */
    static final class Policy {
        /**
         * 同一台手机、同一个安装包上再试结果也一样的失败：预检拒绝（系统、内核、机型、冲突模块），
         * 卸原厂驱动被拒（rc=18），以及内核点名拒绝加载我们的模块。HAL 占着（rc=10）、wonder 没注册
         * 出 wiphy（rc=16，多半是内存碎片）这类可能是偶发的，不算，只按 10 分钟间隔限速。
         */
        static boolean failedForGood(String stage, int rc, String kernelRefusal) {
            return failedForGood(stage, rc, kernelRefusal, false);
        }

        /**
         * {@code stopRetryPossible}: a failed stop on a driver that can still finish it (the
         * receipt says "retry possible"). The script lifts that mark as soon as the driver reports
         * the stop finished -- by its retry, written by anyone -- so a later automatic install may
         * find the boot free; only a driver that cannot is refused until the restart.
         */
        static boolean failedForGood(String stage, int rc, String kernelRefusal, boolean stopRetryPossible) {
            if ("driver-stop".equals(stage)) {
                return !stopRetryPossible;
            }
            if ("preflight".equals(stage)) {
                return true;
            }
            if (!"driver-swap".equals(stage)) {
                return false;
            }
            return rc == 18 || (kernelRefusal != null && !kernelRefusal.isEmpty());
        }

        private Policy() {}

        /**
         * 唤醒连续失败后的自动重试间隔：第 1 次失败后等 30 秒，第 2 次后等 2 分钟，
         * 第 {@link #WAKE_PAUSE_AFTER} 次后暂停自动唤醒，等人手动开接收、打开发送页或重装驱动。
         *
         * <p>没有这一层时，失败后状态回到 SLEEPING，附近 iPhone 的 BLE 敲门（节流 3 秒）每次都会
         * 再试一遍；而 su 回退的 wake 遇到「驱动在、wonder phy 不在」会转进整套 cmd_boot，
         * 结果就是反复换驱动、反复断用户的 Wi-Fi。
         *
         * <p>放在 Policy 里而不是外层：外层类一初始化就要建主线程 Handler，JVM 单测里会直接失败。
         */
        private static final long[] WAKE_BACKOFF_MS = {30_000L, 120_000L};
        private static final int WAKE_PAUSE_AFTER = 3;

        /**
         * 连续失败 {@code failures} 次之后要等多久才自动重试：0 表示不用等，
         * -1 表示暂停自动唤醒（等人手动开接收、打开发送页或重装驱动）。
         */
        static long wakeBackoffMs(int failures) {
            if (failures <= 0) {
                return 0L;
            }
            if (failures >= WAKE_PAUSE_AFTER) {
                return -1L;
            }
            return WAKE_BACKOFF_MS[Math.min(failures, WAKE_BACKOFF_MS.length) - 1];
        }

        /** The two lines the script ends a link_up failure of a wake with (cmd_wake, cmd_wake_iface). */
        private static final String[] WAKE_LINK_FAILED = {"WAKE_FAILED link_up (", "WAKE_IFACE_FAILED link_up ("};

        /**
         * What a failed wake looked like, to tell "the same way twice": {@code link_up: <reason>},
         * the reason link_up gave in the script's last {@code WAKE_FAILED link_up (...)} line (the
         * su path) or {@code WAKE_IFACE_FAILED link_up (...)} (awdld's). Null when the wake did not
         * fail at link_up -- a timeout, a daemon that did not start, a driver not loaded.
         */
        static String wakeFailureSignature(java.util.List<String> lines) {
            if (lines == null) {
                return null;
            }
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                if (line == null) {
                    continue;
                }
                for (String head : WAKE_LINK_FAILED) {
                    int at = line.indexOf(head);
                    if (at < 0) {
                        continue;
                    }
                    String reason = line.substring(at + head.length()).trim();
                    if (reason.endsWith(")")) {
                        reason = reason.substring(0, reason.length() - 1).trim();
                    }
                    return reason.isEmpty() || "unknown".equals(reason) ? null : "link_up: " + reason;
                }
            }
            return null;
        }

        /**
         * One restart of the stack after this failure? Only when it failed at link_up exactly as
         * the one before it did, none has been tried in this run of failures, and the script did
         * not answer with a stop it could not make (26) or frames still out (27); never during a
         * transfer, after a stop the driver could not do, or while the crash guard has stopped the
         * autoload. A restart takes the driver down: whatever the crash guard or a failed stop is
         * protecting, a restart would undo.
         */
        static boolean shouldRestart(String failure, String previous, boolean triedThisRun, int code,
                                     boolean transferBusy, boolean stopFailed, boolean crashGuard) {
            // A start the driver refused for the station's links (the script's `coex-refused`:
            // a Wi-Fi multi-link connection with 5 GHz and 6 GHz both active) is the STA's state,
            // which reloading the drivers would not change. Nor is one refused while the station
            // reconnects right after the Wi-Fi driver came back -- a firmware restart
            // (`fw-restarted`) or a reload (`driver-reloaded`, ours included, where a restart of
            // the stack would only reload again): the next try works.
            return failure != null && failure.equals(previous) && !triedThisRun
                    && !failure.contains("coex-refused") && !wifiComingBack(failure)
                    && code != DriverSetup.DRIVER_STOP_RC && code != DriverSetup.DRIVER_BUSY_RC
                    && !transferBusy && !stopFailed && !crashGuard;
        }

        /** A wake refused while Wi-Fi reconnects after a firmware restart or a reload of the driver. */
        static boolean wifiComingBack(String failure) {
            return failure != null && (failure.contains("fw-restarted") || failure.contains("driver-reloaded"));
        }

        /**
         * The paused report's title. A run the driver refused for the station's links says so: that
         * is the station's state (a multi-link connection with 5 GHz and 6 GHz both active, until
         * the driver's link handling is in), not a stack that broke.
         */
        static String pausedTitle(int failures, String failure) {
            String title = "AWDL wake failed " + failures + " times in a row; automatic wake paused";
            if (failure != null && failure.contains("fw-restarted")) {
                return title + ": Wi-Fi was reconnecting after a firmware restart";
            }
            if (failure != null && failure.contains("driver-reloaded")) {
                return title + ": Wi-Fi was reconnecting after the driver was reloaded";
            }
            if (failure == null || !failure.contains("coex-refused")) {
                return title;
            }
            return failure.contains("multi-link (5 GHz + 6 GHz)")
                    ? title + ": Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel"
                    : title + ": the Wi-Fi connection's links conflict with AirDrop's channel";
        }

        /**
         * The log line after a counted failure that waits its backoff. What follows is said as it
         * is: the retry evaluates again, and wakes only if AirDrop is still wanted then -- with the
         * on-demand wake the BLE window that asked has usually closed -- and the count stays until
         * the link is next up (any route: a wake, the tunnel found up, a sleep from an up link) or
         * a person asks (receive on, the send page, an install).
         */
        static String retryLine(int failures, long backoffMs) {
            return "wake failure #" + failures + "; in " + (backoffMs / 1000L) + "s an automatic wake is tried again"
                    + " only if AirDrop is still wanted then; the count clears once the link is up";
        }

        /** The retry came due and nothing wants AirDrop now: no wake, and the count kept. */
        static String retryDueLine(int failures) {
            return "wake retry due, but nothing wants AirDrop now: no wake; " + failures
                    + (failures == 1 ? " failure stays" : " failures stay")
                    + " counted until the link is next up or a person asks";
        }

        /** One line for the restart's result: the log, and the report when wake is paused anyway. */
        static String restartOutcome(int code, boolean linkUp, java.util.List<String> lines) {
            if (code == 0 && linkUp) {
                return "rc=0, link up";
            }
            String why = "";
            if (lines != null) {
                for (int i = lines.size() - 1; i >= 0 && why.isEmpty(); i--) {
                    String line = lines.get(i);
                    if (line != null && (line.startsWith("REBIND_SKIPPED ") || line.startsWith("BOOT_RESULT ")
                            || line.startsWith("REBIND_POSTPONED ") || line.startsWith("DRIVER_STOP_FAILED")
                            || line.startsWith("DRIVER_BUSY "))) {
                        why = line;
                    }
                }
            }
            String what;
            switch (code) {
                case DriverSetup.AUTOLOAD_SKIPPED_RC:
                    what = "refused by the script";
                    break;
                case DriverSetup.DRIVER_BUSY_RC:
                    what = "postponed, the stop found frames still out; nothing unloaded, the stack sleeps and the next"
                            + " wake rebuilds the link";
                    break;
                case DriverSetup.DRIVER_STOP_RC:
                    what = "the driver could not stop; nothing unloaded";
                    break;
                default:
                    what = linkUp ? "link up" : "link still down";
            }
            return "rc=" + code + ", " + what + (why.isEmpty() ? "" : ": " + why);
        }

        /**
         * The "automatic wake paused" report's own extras, each on its own budget so that nothing
         * decisive is cut: the last failure and the restart's answer (short, first), the first
         * failure's slip head (who, why, when) and its kernel lines kept from the start (the first
         * lines are the point: report B's EBUSY), and the first failure after the restart only
         * when it is another slip. {@code keptBeforeRestart} is the slip as it was before the
         * restart, {@code fileNow} the slip file now; the same slip is never sent twice.
         */
        static java.util.List<CrashReporter.Extra> pausedReportExtras(String lastFailure,
                String keptBeforeRestart, String fileNow, String restart) {
            String first = keptBeforeRestart != null && !keptBeforeRestart.isEmpty() ? keptBeforeRestart : fileNow;
            String later = keptBeforeRestart != null && !keptBeforeRestart.isEmpty()
                    && fileNow != null && !fileNow.isEmpty() && !fileNow.equals(keptBeforeRestart) ? fileNow : null;
            java.util.List<CrashReporter.Extra> x = new java.util.ArrayList<>();
            x.add(new CrashReporter.Extra("wake_last_failure",
                    lastFailure == null ? "not at link_up" : lastFailure, 512, false));
            x.add(new CrashReporter.Extra("wake_restart", restart == null ? "not tried" : restart, 1024, false));
            String[] f = splitSlip(first);
            x.add(new CrashReporter.Extra("wake_first_failure", f[0].isEmpty() ? "none kept" : f[0], 512, true));
            if (!f[1].isEmpty()) {
                x.add(new CrashReporter.Extra("wake_first_kernel", f[1], 8 * 1024, true));
            }
            if (later != null) {
                String[] l = splitSlip(later);
                x.add(new CrashReporter.Extra("wake_after_restart", l[0], 512, true));
                if (!l[1].isEmpty()) {
                    x.add(new CrashReporter.Extra("wake_after_restart_kernel", l[1], 3 * 1024, true));
                }
            }
            return x;
        }

        /** A wake-fail-first slip as {head, kernel lines}: the script writes them around a {@code ---} line. */
        static String[] splitSlip(String slip) {
            if (slip == null || slip.isEmpty()) {
                return new String[] {"", ""};
            }
            int sep = slip.indexOf("\n---\n");
            if (sep < 0) {
                return new String[] {slip.trim(), ""};
            }
            return new String[] {slip.substring(0, sep).trim(), slip.substring(sep + 5)};
        }

        /** 链路没起来时，按失败退避判断此刻能不能再自动试一次唤醒。 */
        static boolean wakeAllowed(int failures, long nowElapsedMs, long retryAtMs) {
            long backoff = wakeBackoffMs(failures);
            if (backoff == 0L) {
                return true;
            }
            return backoff > 0L && nowElapsedMs >= retryAtMs;
        }

        /**
         * 进程冷启时根据真实隧道与驱动状态确定电源初始态：
         * 驱动已装但 {@code awdltun0} 不在，说明上一进程已将 AWDL 置入休眠态，初始化为 {@link State#SLEEPING}
         * 以避免内存态卡在 {@link State#AWAKE} 导致磁贴状态失真或热点误判；驱动未装时保持 {@link State#AWAKE}
         * 使磁贴按「链路缺失」提示前往功能页建链。
         */
        static State initialState(boolean linkUp, boolean driverReadyThisBoot) {
            return (!linkUp && driverReadyThisBoot) ? State.SLEEPING : State.AWAKE;
        }

        /**
         * AWDL 该不该醒着。
         *
         * <p>{@code transferBusy}：有发送在走，或有入站连接已经说出 {@code /Ask}（被问、在传、在搬）。
         * {@code connectionBusy}：有任何入站连接开着，包括只答过 {@code /Discover} 的空等连接。
         * {@code idleHeld}：「空闲让路 Wi-Fi」的 hold 生效中。它只在 BLE 敲门扫描工作时起作用
         * （没有扫描就没有人能把链路叫回来，那种模式保持原来的常醒），而且只压被动的理由：
         * 敲门窗口、无扫描时的亮屏常醒、空等的连接；传输与亮屏时开着的发送页永远不压。
         * {@code idleHeld == false} 时与原来的判据完全一致。
         */
        static boolean shouldKeepAwake(boolean transferBusy, boolean connectionBusy,
                boolean hotspotActive, boolean sendActive, boolean screenOn,
                boolean receiveListening, boolean bleScanActive,
                long nowElapsedMs, long bleWakeUntilMs, boolean idleHeld) {
            boolean hold = idleHeld && bleScanActive;
            if (transferBusy) {
                return true;
            }
            if (connectionBusy && !hold) {
                return true;
            }
            if (hotspotActive) {
                return false;
            }
            if (sendActive && screenOn) {
                return true;
            }
            if (screenOn && receiveListening) {
                if (bleScanActive) {
                    return !hold && nowElapsedMs < bleWakeUntilMs;
                }
                return true;
            }
            return false;
        }

        /**
         * 「空闲让路」能不能在此刻生效：BLE 扫描在工作、亮屏、接收开着，没有传输、热点、发送页，
         * 而且链路确实只被被动理由撑着（敲门窗口没过期，或有空等的连接）。被动理由都没了的时候
         * 链路本来就会照常睡下，不该再额外挂一个 hold 去挡后面的敲门。
         */
        static boolean holdEligible(boolean transferBusy, boolean connectionBusy,
                boolean hotspotActive, boolean sendActive, boolean screenOn,
                boolean receiveListening, boolean bleScanActive,
                long nowElapsedMs, long bleWakeUntilMs) {
            if (!bleScanActive || !screenOn || !receiveListening) {
                return false;
            }
            if (transferBusy || hotspotActive || sendActive) {
                return false;
            }
            return connectionBusy || nowElapsedMs < bleWakeUntilMs;
        }
    }

    /** 本次开机已装过自建驱动才值得 sleep/wake；未装驱动时绝不无端跑 su。 */
    private static boolean driverReadyThisBoot(Context app) {
        return driverReady(StackState.read(app.getFilesDir()));
    }

    private static boolean driverReady(StackState.State state) {
        return state.present() && !state.stale() && !state.failed();
    }

    private static void cancelSleep() {
        synchronized (STATE_LOCK) {
            Runnable old = pendingSleep;
            if (old != null) {
                MAIN.removeCallbacks(old);
                pendingSleep = null;
            }
        }
    }

    private static void scheduleSleep(Context app) {
        long delayMs;
        if (screenOn && ReceiveService.listening(app) && BleWakeScanner.active()) {
            delayMs = BLE_IDLE_SLEEP_DELAY_MS;
        } else if (!screenOn && ReceiveService.listening(app)) {
            delayMs = SCREEN_OFF_SLEEP_DELAY_MS;
        } else {
            delayMs = SLEEP_DELAY_MS;
        }
        synchronized (STATE_LOCK) {
            if (pendingSleep != null) {
                return;
            }
            Runnable[] holder = new Runnable[1];
            Runnable task = () -> {
                synchronized (STATE_LOCK) {
                    if (pendingSleep == holder[0]) {
                        pendingSleep = null;
                    }
                }
                // 空闲让路定下之后的 300 ms 里若来了新握手或新字节，撤销 hold、不睡（推迟有上限）。
                if (revokeHoldIfInbound(app, "sleep task")) {
                    return;
                }
                if (needAwake(app) || state == State.SLEEPING || state == State.SLEEPING_OUT
                        || !driverReadyThisBoot(app)) {
                    return;
                }
                WORKER.execute(() -> doSleep(app));
            };
            holder[0] = task;
            pendingSleep = task;
            MAIN.postDelayed(task, delayMs);
        }
    }

    private static void doSleep(Context app) {
        if (StackState.read(app.getFilesDir()).driverStopFailed()) {
            // The driver could not stop its link this boot: the script refuses every teardown
            // until a restart, so asking again on every idle tick would only fork su for a no.
            return;
        }
        boolean revoked;
        synchronized (STATE_LOCK) {
            // 拆链路前最后一次复核入站活动，与改成 SLEEPING_OUT 在同一把锁里。
            revoked = HOLD.revokeIfInbound(SystemClock.elapsedRealtime(),
                    Listener.handshaking(), Listener.lastInboundAt());
            if (!revoked) {
                if (needAwake(app) || state == State.SLEEPING || state == State.SLEEPING_OUT
                        || DriverSetup.busy()) {
                    return;
                }
                state = State.SLEEPING_OUT;
            }
        }
        if (revoked) {
            onHoldRevoked(app, "before teardown");
            return;
        }
        DriverSetup.Result result;
        boolean refreshing = false;
        try {
            Log.i(TAG, "power| suspending AWDL link (screenOn=" + screenOn
                    + " receive=" + ReceiveService.listening(app)
                    + " send=" + SendSession.active() + ")");
            if (ReceiveService.running() && Listener.of(app).pauseAnnouncing()) {
                // 仅在确实刚停掉活跃 Responder 并发出 TTL=0 撤回包时，留出 ~350 ms 穿过对端 ch149 时隙。
                try {
                    Thread.sleep(GOODBYE_FLUSH_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            // A daemon still running the previous build (DaemonRefresh): this sleep goes through su,
            // whose sleep stops it, and the next wake starts the packaged one.
            refreshing = DaemonRefresh.pending(app);
            if (refreshing) {
                Log.i(TAG, "power| sleeping through su: the daemon is replaced at this sleep (a new awdld was unpacked)");
            }
            result = refreshing ? DriverSetup.sleepSu(app) : DriverSetup.sleep(app);
        } catch (Throwable failed) {
            synchronized (STATE_LOCK) {
                if (state == State.SLEEPING_OUT) {
                    state = State.AWAKE;
                }
            }
            throw failed;
        }
        if (result.code() == 0) {
            boolean alreadyWaking = false;
            synchronized (STATE_LOCK) {
                HOLD.asleep();
                if (state == State.WAKING) {
                    alreadyWaking = true;
                } else {
                    state = State.SLEEPING;
                }
            }
            Log.i(TAG, "power| AWDL link sleeping (wakelocks released)");
            if (refreshing) {
                DaemonRefresh.clear(app);
                Log.i(TAG, "power| the previous build's daemon was stopped; the next wake starts the packaged one");
            }
            // It slept from an up link: whatever failed before that link came up is over.
            clearWakeBackoff("slept from an up link");
            if (alreadyWaking) {
                Log.i(TAG, "power| wake already queued during sleep, deferring to queued doWake");
                return;
            }
            // 休眠耗时约 0.5 s；若期间用户重新开了接收/亮屏/打开发送页，立即反手唤醒，绝不卡死在 sleeping。
            if (needAwake(app)) {
                boolean wakeInline = false;
                synchronized (STATE_LOCK) {
                    if (state == State.SLEEPING) {
                        state = State.WAKING;
                        wakeInline = true;
                    }
                }
                if (wakeInline) {
                    Log.i(TAG, "power| needAwake flipped true during sleep, waking immediately");
                    doWake(app);
                    return;
                }
            }
            refreshSurfaces(app);
        } else {
            synchronized (STATE_LOCK) {
                if (state == State.SLEEPING_OUT) {
                    state = State.AWAKE;
                }
            }
            Log.w(TAG, "power| sleep failed rc=" + result.code() + " " + result.problem()
                    + tailOutput(result));
        }
    }

    /**
     * 唤醒没走到底时把 WAKING 收回到链路的真实样子（调用方持 {@link #STATE_LOCK}）。
     * 链路在就是醒着，这一段清醒的起点没记过就从现在记；不在就是睡着。
     */
    private static void settleWakingLocked() {
        if (state != State.WAKING) {
            return;
        }
        if (StackKeeper.link()) {
            state = State.AWAKE;
            HOLD.awakeIfUnknown(SystemClock.elapsedRealtime());
        } else {
            state = State.SLEEPING;
            HOLD.asleep();
        }
    }

    private static void doWake(Context app) {
        if (!needAwake(app) || DriverSetup.busy()) {
            synchronized (STATE_LOCK) {
                settleWakingLocked();
            }
            return;
        }
        boolean upAlready;
        synchronized (STATE_LOCK) {
            upAlready = state == State.AWAKE && StackKeeper.link();
            if (upAlready) {
                HOLD.awakeIfUnknown(SystemClock.elapsedRealtime());
            } else {
                state = State.WAKING;
            }
        }
        if (upAlready) {
            // The link is up (its tunnel is there): a run of failed wakes before it is over, by
            // this route too -- the one where nothing needed waking.
            clearWakeBackoff("link found up");
            return;
        }
        DriverSetup.Result result = null;
        boolean completed = false;
        try {
            Log.i(TAG, "power| waking AWDL link...");
            // 与 DriverSetup.wake 并行提前预热 BLE 广播（不提前 bind awdltun0 mDNS，避免网卡未就绪报错）。
            if (ReceiveService.running()) {
                Listener.of(app).prewarmBle();
            }
            result = DriverSetup.wake(app);
            completed = true;
        } finally {
            if (!completed) {
                synchronized (STATE_LOCK) {
                    settleWakingLocked();
                }
            }
        }
        if (result.code() == 0 && StackKeeper.link()) {
            onWakeSucceeded(app, "wake ok");
        } else {
            Log.w(TAG, "power| wake failed rc=" + result.code()
                    + " tun=" + StackKeeper.link() + " " + result.problem()
                    + tailOutput(result));
            String failure = Policy.wakeFailureSignature(result.lines());
            WakeRun.Verdict verdict = null;
            long gen = 0L;
            if (!StackKeeper.link()) {
                boolean transfer = SendSession.busy() || Listener.transferring();
                boolean stopFailed = StackState.read(app.getFilesDir()).driverStopFailed();
                boolean crashGuard = !BootDriver.autoloadStopped(app).isEmpty();
                synchronized (STATE_LOCK) {
                    verdict = RUN.onFailure(failure, result.code(), SystemClock.elapsedRealtime(),
                            transfer, stopFailed, crashGuard);
                    gen = RUN.generation;
                }
            }
            // Still WAKING while the restart runs: nothing else starts a wake or a sleep meanwhile,
            // and the restart's boot does not run AwdlPower.onBooted/evaluate (DriverSetup.boot).
            if (verdict == WakeRun.Verdict.RESTART && restartStack(app, failure, gen)) {
                return;
            }
            synchronized (STATE_LOCK) {
                settleWakingLocked();
            }
            if (verdict == WakeRun.Verdict.IGNORE) {
                Log.i(TAG, "power| wake met a busy stack lock; not counted, trying again in "
                        + (LOCK_BUSY_RETRY_MS / 1000L) + "s");
                postWakeRetry(app, LOCK_BUSY_RETRY_MS);
            } else if (verdict == WakeRun.Verdict.STOP_FAILED) {
                // Not a wake that failed: the driver could not stop its link (a start it kept, or a
                // stop that failed earlier). The script marked the boot and wrote the receipt that
                // keeps every later wake off and has the feature page say what finishes it (the
                // page's Uninstall on a driver that can retry, else a restart); its slip
                // is this fault's one report, collected now rather than at the next app start.
                Log.w(TAG, "power| wake refused: the driver could not stop its link; no automatic wake until"
                        + " the stop is finished (the page's Uninstall, on a driver that can retry it) or the phone restarts");
                CrashReporter.poll();
                refreshSurfaces(app);
            } else if (verdict != null) {
                afterCountedFailure(app, failure);
            }
            AirdropTile.refresh(app);
        }
    }

    /** 链路起来了（唤醒成功，或重启驱动栈之后）：收尾、清掉失败计数、按需排休眠。 */
    private static void onWakeSucceeded(Context app, String why) {
        synchronized (STATE_LOCK) {
            state = State.AWAKE;
            HOLD.awake(SystemClock.elapsedRealtime());
        }
        clearWakeBackoff(why);
        Log.i(TAG, "power| AWDL link awake");
        if (ReceiveService.running()) {
            Listener.of(app).rebindAnnouncing();
        }
        Peers.nudgeAwake();
        StackKeeper.nudge();
        refreshSurfaces(app);
        // 唤醒耗时 1-2 s；若期间已息屏或关开关，补挂一次休眠裁决。
        if (!needAwake(app)) {
            scheduleSleep(app);
        }
        // 新的一段清醒：60 秒从现在算，排上截止时刻的复查。
        armIdleTick(app);
    }

    private static String tailOutput(DriverSetup.Result result) {
        java.util.List<String> lines = result.lines();
        if (lines == null || lines.isEmpty()) {
            return "";
        }
        int start = Math.max(0, lines.size() - 6);
        StringBuilder sb = new StringBuilder(" [");
        for (int i = start; i < lines.size(); i++) {
            if (i > start) {
                sb.append(" | ");
            }
            sb.append(lines.get(i));
        }
        sb.append(']');
        return sb.toString();
    }
}
