package com.oshare.airdrop.crash;

import com.oshare.airdrop.AppExecutors;
import com.oshare.airdrop.BuildConfig;
import com.oshare.airdrop.DiagBundle;
import com.oshare.airdrop.DiagSanitizer;
import com.oshare.airdrop.Diagnostics;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.net.DriverSetup;
import com.oshare.airdrop.net.KernelPayload;
import com.oshare.airdrop.net.RootInfo;
import com.oshare.airdrop.net.Su;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.Os;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 崩溃与严重故障上报（GlitchTip）。
 *
 * <p># 发什么
 *
 * <ul>
 *   <li>Java 未捕获异常——在崩溃线程上写进 {@code files/crash-pending/}，下次启动再发；</li>
 *   <li>原生崩溃（含 Rust panic）与 ANR——进程死了没法自己说，下次启动从系统的
 *       {@link ApplicationExitInfo} 里读墓碑和线程转储；</li>
 *   <li>严重故障：驱动装不上、AWDL 连续唤醒失败被暂停、{@code awdld} 在链路还在时死掉
 *       （由 {@code awdl-stack.sh} 的看护循环在 {@code files/} 里留一张 {@code fault-*.txt}）、
 *       以及几处「不该走到这里」的异常兜底；</li>
 *   <li>还没有合用驱动包的 SM8850 手机的机型、系统版本与 Wi-Fi 驱动接口表（{@link DeviceReport}，
 *       有自己的去重与内容范围）。</li>
 * </ul>
 *
 * <p># 不发什么
 *
 * <p>没有会话、没有启动/页面统计、没有性能采样、没有设备或用户标识。服务端那一侧：GlitchTip
 * 的 {@code /store/} 不管事件里写了什么，都会拿连接的来源 IP 填 {@code user.ip_address}（项目的
 * 「scrub IP addresses」默认开，存的是抹掉末段的地址）——这一条客户端关不掉，所以 README 里如实写了。
 * 一条事件要够维护者看懂发生了什么：除了异常本身，还带
 * <ul>
 *   <li>{@code app_log}：出事前这个进程的运行日志，只取驱动、射频、开机、电源这些子系统的
 *       行（{@link #SAFE_PREFIXES}，最多 600 行、约 48 KB）；进程已经没了的（原生崩溃、ANR、
 *       awdld 故障单）从日志文件里取出事时刻之前半小时的同类行。收发文件、对端名字所在的那些行
 *       是自由文本，{@link Scrub} 的模式抹不干净，所以从不进缓冲、也从不上传；</li>
 *   <li>发送时再采一次的现场（{@link DiagBundle#reportContext}，与导出诊断包同一套探测）：
 *       设备快照、过滤后的内核日志、awdld / 看护日志尾巴、pstore、配置；</li>
 *   <li>面包屑：同一批子系统行里最近的 60 行，方便在 GlitchTip 里按时间看。</li>
 * </ul>
 * 每一段都先过 {@link Scrub}（{@link DiagSanitizer} 之上再抹掉用户文件路径、content URI、
 * 设备名与对端名）。设置页可以整个关掉，关掉之后连本地待发的也一并删除。
 *
 * <p># 限流
 *
 * <p>同一种严重故障 6 小时最多一条；每个进程最多 10 条非致命事件；每天最多发 30 条；
 * 待发目录最多存 10 条（崩溃循环时留最早的那几条，那才是第一现场）。
 */
public final class CrashReporter {

    private static final String TAG = "OPAirDrop";
    private static final String PREFS = "crash_report";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_EXIT_SEEN = "exit_seen_ms";
    private static final String KEY_DAY = "sent_day";
    private static final String KEY_DAY_COUNT = "sent_count";
    private static final String KEY_RETRY_AT = "retry_at_ms";
    private static final String KEY_LAST = "last.";
    private static final String KEY_FAULTS_SEEN = "faults_seen";

    private static final String PENDING_DIR = "crash-pending";
    /** {@code awdl-stack.sh} 的 {@code note_fault} 写进 {@code files/} 的文件名前缀。 */
    private static final String FAULT_PREFIX = "fault-";

    private static final int MAX_PENDING = 10;
    private static final int MAX_PER_DAY = 30;
    private static final int MAX_NONFATAL_PER_PROCESS = 10;
    private static final long PER_KEY_INTERVAL_MS = 6L * 3600_000L;
    private static final long MAX_AGE_MS = 7L * 86_400_000L;
    private static final long STARTUP_DELAY_MS = 8_000L;
    private static final int RING_SIZE = 160;
    private static final int CRUMBS_PER_EVENT = 60;
    /** This process's subsystem lines ({@link #SAFE_PREFIXES}), newest last: an event's {@code app_log}. */
    private static final int LOG_RING_SIZE = 600;
    private static final int APP_LOG_MAX = 48 * 1024;
    /** How far back a dead process's log is read from the file for `app_log`. */
    private static final long FILE_LOG_WINDOW_MS = 30L * 60_000L;
    private static final int TIMEOUT_MS = 15_000;

    /**
     * 能进环形缓冲、能随事件上传的日志前缀：都是驱动、射频、开机、电源这些子系统的状态行，
     * 内容是接口名、频点、返回码，不是文件名或人名。新加的子系统要上传，先确认它的日志里
     * 没有人写的文字，再加到这里。
     */
    private static final String[] SAFE_PREFIXES = {
            "power|", "power-ctl|", "boot-driver|", "boot-module|", "driver|", "uninstall|",
            "heal-5g|", "radio|", "hotspot|", "stack|", "tile|", "coex-arbiter|", "updater|",
            "crash-report|", "env|", "process started", "background running",
    };

    private static volatile Context app;
    private static volatile Sentry.Dsn dsn;
    private static final ArrayDeque<CrashEvent.Breadcrumb> RING = new ArrayDeque<>(RING_SIZE);
    private static final ArrayDeque<CrashEvent.Breadcrumb> LOG_RING = new ArrayDeque<>(LOG_RING_SIZE);
    private static final AtomicInteger NONFATAL_BUDGET = new AtomicInteger(MAX_NONFATAL_PER_PROCESS);
    private static final AtomicBoolean FLUSHING = new AtomicBoolean();
    /** A flush was asked for while one ran: the running one lists the directory again. */
    private static final AtomicBoolean FLUSH_AGAIN = new AtomicBoolean();
    /** Own lock for the fault-slip scan, so {@link #admit} (class lock) is never held up by its file reads. */
    private static final Object FAULT_LOCK = new Object();

    private CrashReporter() {}

    // ------------------------------------------------------------------ 接入

    /** 进程启动时调一次，越早越好（{@code App.onCreate} 第一行）。 */
    public static void install(Context context) {
        if (context == null || app != null) {
            return;
        }
        app = context.getApplicationContext();
        dsn = Sentry.Dsn.parse(BuildConfig.CRASH_DSN);
        Thread.setDefaultUncaughtExceptionHandler(
                new Fatal(Thread.getDefaultUncaughtExceptionHandler()));
        // 给系统留一句「这个进程是哪一版」：进程死后，ApplicationExitInfo 会原样带回来。
        // 没有它，升级后第一次启动读到的旧版原生崩溃会被记到新版头上。
        try {
            ActivityManager am = app.getSystemService(ActivityManager.class);
            if (am != null) {
                am.setProcessStateSummary((BuildConfig.VERSION_NAME + "|" + BuildConfig.VERSION_CODE)
                        .getBytes(StandardCharsets.UTF_8));
            }
        } catch (RuntimeException ignored) {
            // 只影响版本归属，不影响上报。
        }
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> AppExecutors.io().execute(CrashReporter::startupScan), STARTUP_DELAY_MS);
    }

    /** 设置页的开关。默认打开。 */
    public static boolean enabled(Context context) {
        Context c = context != null ? context : app;
        return c != null && prefs(c).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply();
        Log.i(TAG, "crash-report| " + (on ? "enabled" : "disabled"));
        if (!on) {
            AppExecutors.io().execute(CrashReporter::clearPending);
        }
    }

    // ------------------------------------------------------------------ 调用点用的三个口子

    /**
     * {@link Log} 每写一行就递一份过来；不在白名单前缀里的行在这里就丢掉，不进内存——
     * 收发文件、对端名字那些行是自由文本，发出前的模式脱敏抹不干净。白名单行进
     * {@link #LOG_RING}（事件的 {@code app_log}）与 {@link #RING}（面包屑）。
     */
    public static void breadcrumb(String level, String tag, String message) {
        if (app == null || message == null || !safe(message)) {
            return;
        }
        CrashEvent.Breadcrumb crumb = new CrashEvent.Breadcrumb(System.currentTimeMillis(),
                sentryLevel(level), tag, message.length() > 2000 ? message.substring(0, 2000) : message);
        synchronized (LOG_RING) {
            if (LOG_RING.size() >= LOG_RING_SIZE) {
                LOG_RING.removeFirst();
            }
            LOG_RING.addLast(crumb);
        }
        synchronized (RING) {
            if (RING.size() >= RING_SIZE) {
                RING.removeFirst();
            }
            RING.addLast(crumb);
        }
    }

    /**
     * 被兜住了、但本不该发生的异常。{@code key} 决定限流与归组，用稳定的短名字
     * （{@code "boot-driver"}、{@code "listener"}），别把变化的数据放进去。
     */
    public static void caught(String key, String what, Throwable error) {
        if (!admit(key)) {
            return;
        }
        List<CrashEvent.Breadcrumb> crumbs = snapshotRing();
        List<CrashEvent.Breadcrumb> lines = snapshotLogRing();
        Thread thread = Thread.currentThread();
        AppExecutors.io().execute(() -> {
            try {
                CrashEvent event = CrashEvent.fromThrowable(error, thread.getName(), false,
                        "caught", System.currentTimeMillis(), env(crumbs, null));
                event.tag("fault", key);
                event.extraText("app_log", formatLog(lines), APP_LOG_MAX);
                if (what != null && !what.isEmpty()) {
                    event.extraText("what", what, 1024);
                }
                queue(event);
                flush();
            } catch (Throwable failed) {
                // A reporter failure on a pool thread would reach Fatal and kill the process
                // over a fault that was already caught.
                android.util.Log.w(TAG, "crash-report| caught() failed", failed);
            }
        });
    }

    /** One extra of a severe report, with its own budget, trimmed from the end or (head) kept from the start. */
    public static final class Extra {
        final String name;
        final String text;
        final int max;
        final boolean head;

        public Extra(String name, String text, int max, boolean head) {
            this.name = name;
            this.text = text;
            this.max = max;
            this.head = head;
        }

        public String name() {
            return name;
        }

        /** Puts it on {@code event}, scrubbed and trimmed on its own budget. */
        public void applyTo(CrashEvent event) {
            if (head) {
                event.extraTextHead(name, text, max);
            } else {
                event.extraText(name, text, max);
            }
        }
    }

    /**
     * A severe fault whose parts each need their own room: every extra is scrubbed and trimmed
     * on its own budget, so a long one cannot push a short, decisive one out (one {@code detail}
     * keeps only its last 8 KB).
     */
    public static void severe(String key, String message, List<Extra> extras, String... fingerprint) {
        if (!admit(key)) {
            return;
        }
        List<CrashEvent.Breadcrumb> crumbs = snapshotRing();
        List<CrashEvent.Breadcrumb> lines = snapshotLogRing();
        AppExecutors.io().execute(() -> {
            try {
                CrashEvent event = CrashEvent.message(key, message, System.currentTimeMillis(),
                        env(crumbs, null));
                event.tag("fault", key);
                event.extraText("app_log", formatLog(lines), APP_LOG_MAX);
                for (Extra x : extras) {
                    x.applyTo(event);
                }
                String[] fp = new String[fingerprint.length + 1];
                fp[0] = key;
                System.arraycopy(fingerprint, 0, fp, 1, fingerprint.length);
                event.fingerprint(fp);
                queue(event);
                flush();
            } catch (Throwable failed) {
                android.util.Log.w(TAG, "crash-report| severe() failed", failed);
            }
        });
    }

    /** 没有异常可带的严重故障。{@code detail} 是附加文本（如脚本输出尾巴），会脱敏、截尾。 */
    public static void severe(String key, String message, String detail, String... fingerprint) {
        if (!admit(key)) {
            return;
        }
        List<CrashEvent.Breadcrumb> crumbs = snapshotRing();
        List<CrashEvent.Breadcrumb> lines = snapshotLogRing();
        AppExecutors.io().execute(() -> {
            try {
                CrashEvent event = CrashEvent.message(key, message, System.currentTimeMillis(),
                        env(crumbs, null));
                event.tag("fault", key);
                event.extraText("app_log", formatLog(lines), APP_LOG_MAX);
                if (detail != null && !detail.isEmpty()) {
                    event.extraText("detail", detail, 8 * 1024);
                }
                String[] fp = new String[fingerprint.length + 1];
                fp[0] = key;
                System.arraycopy(fingerprint, 0, fp, 1, fingerprint.length);
                event.fingerprint(fp);
                queue(event);
                flush();
            } catch (Throwable failed) {
                android.util.Log.w(TAG, "crash-report| severe() failed", failed);
            }
        });
    }

    /**
     * 装驱动的结果。只报「这台机器本该能装上却没装上」的那几类：
     * <ul>
     *   <li>回执 {@code stack failed} 且停在 {@code driver-swap} 或 {@code wifi}；</li>
     *   <li>回执 {@code stack partial}（驱动在、链路或守护进程没起来）；</li>
     *   <li>脚本非零退出却没写回执。</li>
     * </ul>
     * 不报：没 root / 授权失效 / 另一个驱动操作在跑（{@code problem} 非空）、机型或内核不支持
     * （{@code preflight}）、上次残留要求重启（{@code precondition}）——这些是环境，不是故障。
     * 其中 rc=21（有候选包但接口都对不上）与 rc=22（没有合用的包）交给 {@link DeviceReport}：
     * 它只管 SM8850，报的是适配要的东西，不是故障。
     */
    public static void driverResult(int code, String problem, StackState.State state,
                                    List<String> output) {
        if (app == null) {
            return;
        }
        if (problem != null && !problem.isEmpty()) {
            return;
        }
        String tail = output == null ? "" : String.join("\n",
                output.subList(Math.max(0, output.size() - 40), output.size()));
        if (state != null && !state.stale() && state.failed()) {
            String stage = state.stage();
            int rc = state.rc();
            String unsupported = DeviceReport.kindForFailure(problem, rc, stage);
            if (unsupported != null) {
                // Not a bug, but the census the driver packs need: an SM8850 phone that no
                // bundled pack serves, with what it takes to build one (DeviceReport).
                deviceReport(unsupported, "receipt: " + state.line());
                return;
            }
            if ("preflight".equals(stage) || "precondition".equals(stage)
                    || rc == 20 || rc == 22 || rc == 24) {
                return;
            }
            if (state.driverStopFailed() || "driver-busy".equals(stage)
                    || rc == DriverSetup.DRIVER_BUSY_RC) {
                // A stop the driver could not do is reported once, by the script's slip with
                // the driver's own lines (the caller polls the slips right after this); frames
                // still out is no fault, and a counter stuck for minutes has its own slip.
                return;
            }
            // The kernel's own reason (`unknown symbol X in Y`), when the script found one,
            // splits issues by cause instead of lumping every refused insmod together.
            String refusal = state.kernelRefusal();
            String[] fingerprint = refusal.isEmpty()
                    ? new String[] {stage, String.valueOf(rc)}
                    : new String[] {stage, String.valueOf(rc), refusal};
            severe("driver-failed", "driver bring-up failed: stage=" + stage + " rc=" + rc
                            + (state.detail().isEmpty() ? "" : " (" + state.detail() + ")"),
                    "receipt: " + state.line() + "\n---\n" + tail, fingerprint);
        } else if (code == 0 && state != null && !state.stale()
                && state.standing() == StackState.Standing.PARTIAL) {
            severe("driver-partial", "driver loaded but the AWDL link is incomplete: "
                            + "iface=" + state.iface() + " tunnel=" + (state.tunnelUp() ? "up" : "absent")
                            + " daemon=" + (state.daemonPid() > 0 ? "running" : "none"),
                    "receipt: " + state.line() + "\n---\n" + tail);
        } else if (code > 0 && code != DriverSetup.AUTOLOAD_SKIPPED_RC
                && (state == null || !state.present() || state.stale())) {
            severe("driver-no-receipt", "driver script exited rc=" + code + " without a receipt",
                    tail, String.valueOf(code));
        }
    }

    /** 让看护脚本留下的 {@code fault-*.txt} 尽早被读到（驱动操作之后调用）。 */
    public static void poll() {
        if (app == null) {
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                if (scanFaultFiles(enabled(app))) {
                    flush();
                }
            } catch (Throwable failed) {
                android.util.Log.w(TAG, "crash-report| poll() failed", failed);
            }
        });
    }

    // ------------------------------------------------------------------ 致命：未捕获异常

    private static final class Fatal implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler previous;

        Fatal(Thread.UncaughtExceptionHandler previous) {
            this.previous = previous;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable error) {
            try {
                // 本地日志也留一份：以前崩溃只在 logcat 里，导出的诊断包里找不到。
                Log.e(TAG, "FATAL uncaught exception in " + thread.getName() + ":\n"
                        + android.util.Log.getStackTraceString(error));
                Diagnostics.flush();
                if (enabled(app) && dsn != null) {
                    CrashEvent event = CrashEvent.fromThrowable(error, thread.getName(), true,
                            "UncaughtExceptionHandler", System.currentTimeMillis(),
                            env(snapshotRing(), null));
                    try {
                        event.extraText("app_log", formatLog(snapshotLogRing()), APP_LOG_MAX);
                    } catch (Throwable tooMuch) {
                        // An OutOfMemoryError crash has no room to format and scrub the log;
                        // the bare event is the part that must survive.
                    }
                    queue(event);
                }
            } catch (Throwable ignored) {
                // 上报自己出事不能挡住系统的崩溃处理。
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        }
    }

    // ------------------------------------------------------------------ 启动时：补报上次的死因

    private static void startupScan() {
        try {
            boolean on = enabled(app);
            if (!on) {
                scanExitReasons(false);
                scanFaultFiles(false);
                scanLastKmsg(false);
                clearPending();
                return;
            }
            // What is already queued first: a process that crashes again within seconds of
            // every start would otherwise never get past the scans below to send anything.
            flush();
            scanExitReasons(true);
            scanFaultFiles(true);
            scanLastKmsg(true);
            flush();
            // Before root is known the check waits for the probe the app runs anyway
            // (onRootKnown): a report sent now would be a basic one followed by a full one.
            if (RootInfo.get().checked) {
                deviceReportCheck();
            }
        } catch (Throwable failed) {
            android.util.Log.w(TAG, "crash-report| startup scan failed", failed);
        }
    }

    // ------------------------------------------------------------------ 没有合用驱动包的 SM8850 手机

    /**
     * {@link RootInfo} 的一轮探测结束时调用（授权与否都调）：探测是 App 自己本来就要跑的，
     * 这里只借它的结果，从不为了上报去探测或弹授权框。
     */
    public static void onRootKnown() {
        if (app == null) {
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                deviceReportCheck();
            } catch (Throwable failed) {
                android.util.Log.w(TAG, "crash-report| device report check failed", failed);
            }
        });
    }

    /**
     * 不按安装也知道的那一种：本机连一个候选包都没有（{@link DeviceReport#KIND_NO_PACK}）。
     * 此前只发过基本报告的（当时没有 root），有 root 之后补一条完整的，种类照旧。
     */
    private static void deviceReportCheck() {
        Context c = app;
        if (c == null) {
            return;
        }
        if (KernelPayload.candidatesForDevice(c).isEmpty()) {
            if (enabled(c)) {
                deviceReportNow(DeviceReport.KIND_NO_PACK, "");
            }
            return;
        }
        // Candidates, but do any fit? Asked once per ROM build + app version + pack set, with
        // root already granted and our driver out of the kernel; the answer also drives the
        // home page's chip row. Only a mismatch is sent, and only with the switch on.
        DeviceReport.Fit fit = DeviceReport.checkFitAtStart(enabled(c), deviceFacts(),
                RootInfo.get().granted, ourDriverLoaded(c), () -> DriverSetup.survey(c), deviceStore(),
                CrashReporter::sendNow, System.currentTimeMillis());
        if (fit != DeviceReport.Fit.UNKNOWN) {
            KernelPayload.rememberFit(c, fit == DeviceReport.Fit.FITS);
            Log.i(TAG, "crash-report| bundled drivers vs this system: " + fit);
        }
        if (!enabled(c)) {
            return;
        }
        String earlier = DeviceReport.basicKind(deviceFacts(), deviceStore());
        if (earlier != null && RootInfo.get().granted) {
            deviceReportNow(earlier, "");
        }
    }

    /** Whether our driver is in the kernel this boot, by the app's own receipt. */
    private static boolean ourDriverLoaded(Context c) {
        return driverInKernel(StackState.read(c.getFilesDir()),
                com.oshare.airdrop.net.BootDriver.uninstalled(c));
    }

    /**
     * The receipt of this boot says up, and no uninstall came after it. `stop` publishes no
     * receipt of its own, so after the driver page's uninstall the last one still says
     * "stack up" for the rest of the boot; the page itself goes by the uninstall flag, and so
     * does this. Without it, the startup fit check never ran in the boot after an uninstall
     * (found on the 15T).
     */
    static boolean driverInKernel(StackState.State receipt, boolean uninstalled) {
        return !uninstalled && receipt.present() && !receipt.stale() && !receipt.failed();
    }

    /** 在后台跑 {@link #deviceReportNow}。 */
    private static void deviceReport(String kind, String receipt) {
        if (app == null || !enabled(app)) {
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                deviceReportNow(kind, receipt);
            } catch (Throwable failed) {
                android.util.Log.w(TAG, "crash-report| device report failed", failed);
            }
        });
    }

    private static void deviceReportNow(String kind, String receipt) {
        Context c = app;
        if (c == null) {
            return;
        }
        DeviceReport.Outcome outcome = DeviceReport.maybeSend(enabled(c), deviceFacts(), kind, receipt,
                RootInfo.get().granted, () -> DriverSetup.survey(c), deviceStore(),
                CrashReporter::sendNow, System.currentTimeMillis());
        if (outcome != DeviceReport.Outcome.DUPLICATE && outcome != DeviceReport.Outcome.OUT_OF_SCOPE) {
            Log.i(TAG, "crash-report| device report " + kind + ": " + outcome);
        }
    }

    private static DeviceReport.Facts deviceFacts() {
        DeviceReport.Facts f = new DeviceReport.Facts();
        Context c = app;
        f.manufacturer = Build.MANUFACTURER;
        f.brand = Build.BRAND;
        f.model = Build.MODEL;
        f.device = Build.DEVICE;
        f.build = prop("ro.build.display.id");
        f.android = Build.VERSION.RELEASE;
        f.sdk = Build.VERSION.SDK_INT;
        f.kernel = uname();
        f.soc = Build.SOC_MODEL;
        f.board = prop("ro.board.platform");
        f.appId = c != null ? c.getPackageName() : "";
        f.appVersion = BuildConfig.VERSION_NAME;
        f.appBuild = String.valueOf(BuildConfig.VERSION_CODE);
        f.environment = BuildConfig.DEBUG ? "debug" : "release";
        if (c != null) {
            for (KernelPayload.Pack p : KernelPayload.bundled(c)) {
                f.packs.add(p.id);
            }
            List<String> tiers = new ArrayList<>();
            for (KernelPayload.Pack p : KernelPayload.candidatesForDevice(c)) {
                tiers.add(p.id + ":" + p.tierFor(Build.MODEL).name().toLowerCase(Locale.US));
            }
            f.candidates = String.join(" ", tiers);
        }
        return f;
    }

    private static final String KEY_DEVICE_REPORT = "device_report.";

    private static DeviceReport.Store deviceStore() {
        SharedPreferences p = prefs(app);
        return new DeviceReport.Store() {
            @Override
            public String get(String key) {
                return p.getString(KEY_DEVICE_REPORT + key, null);
            }

            @Override
            public void put(String key, String value) {
                p.edit().putString(KEY_DEVICE_REPORT + key, value).apply();
            }
        };
    }

    /**
     * 发一条事件，不进待发目录：{@link DeviceReport} 的内容下次随时能重采，失败了不记为已发、
     * 下次再来就是。每天的总上限、429 退避与离线判断与 {@link #flushOnce} 相同。
     */
    private static boolean sendNow(String body) {
        Context c = app;
        if (c == null || dsn == null || !enabled(c)) {
            return false;
        }
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        if (now < p.getLong(KEY_RETRY_AT, 0L) || !online()) {
            return false;
        }
        if (!takeDailyBudget(p)) {
            return false;
        }
        String client = "opairdrop-android/" + BuildConfig.VERSION_NAME;
        try {
            Sentry.Response r = Sentry.post(dsn, body, client, TIMEOUT_MS, true);
            if (r.code == 400 || r.code == 413 || r.code == 415) {
                r = Sentry.post(dsn, body, client, TIMEOUT_MS, false);
            }
            if (r.accepted()) {
                return true;
            }
            if (r.code == 429) {
                p.edit().putLong(KEY_RETRY_AT, now + Math.max(r.retryAfterMs, 60_000L)).apply();
            }
            if (!r.rejectedForGood()) {
                giveBackDailyBudget(p);
            }
            Log.i(TAG, "crash-report| device report not taken: http " + r.code);
            return false;
        } catch (IOException | RuntimeException offline) {
            giveBackDailyBudget(p);
            return false;
        }
    }

    private static void scanExitReasons(boolean on) {
        ActivityManager am = app.getSystemService(ActivityManager.class);
        if (am == null) {
            return;
        }
        List<ApplicationExitInfo> infos;
        try {
            infos = am.getHistoricalProcessExitReasons(null, 0, 16);
        } catch (RuntimeException unavailable) {
            return;
        }
        SharedPreferences p = prefs(app);
        long seen = p.getLong(KEY_EXIT_SEEN, -1L);
        long newest = Math.max(seen, 0L);
        for (ApplicationExitInfo info : infos) {
            newest = Math.max(newest, info.getTimestamp());
        }
        // 第一次启用时只立基线：那之前的死因不知道属于哪一版，也早过了能对上日志的时候。
        if (seen < 0L) {
            p.edit().putLong(KEY_EXIT_SEEN, Math.max(newest, System.currentTimeMillis())).apply();
            return;
        }
        for (ApplicationExitInfo info : infos) {
            long ts = info.getTimestamp();
            if (ts <= seen || !on) {
                continue;
            }
            CrashEvent event = fromExitInfo(info, ts);
            if (event != null) {
                queue(event);
            }
        }
        p.edit().putLong(KEY_EXIT_SEEN, newest).apply();
    }

    private static CrashEvent fromExitInfo(ApplicationExitInfo info, long ts) {
        int reason = info.getReason();
        if (reason != ApplicationExitInfo.REASON_CRASH_NATIVE
                && reason != ApplicationExitInfo.REASON_ANR
                && reason != ApplicationExitInfo.REASON_INITIALIZATION_FAILURE) {
            // REASON_CRASH（Java）已由 Fatal 在当场写好；其余（被杀、低内存、用户划掉、系统冻结）
            // 不是这个应用的故障。
            return null;
        }
        String[] version = versionOf(info.getProcessStateSummary());
        FileLog log = fileLog(ts);
        CrashEvent.Env env = env(log.crumbs, version);
        String description = info.getDescription();
        CrashEvent event = null;
        if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            try (InputStream in = info.getTraceInputStream()) {
                if (in != null) {
                    event = CrashEvent.fromTombstone(Tombstone.parse(in, 4 * 1024 * 1024),
                            description, ts, env);
                }
            } catch (IOException | RuntimeException unreadable) {
                Log.w(TAG, "crash-report| tombstone unreadable: " + unreadable);
            }
            if (event == null) {
                event = CrashEvent.message("native-crash", "native crash (no tombstone): "
                        + (description == null ? "" : description), ts, env)
                        .fingerprint("native-crash-no-tombstone");
            }
        } else if (reason == ApplicationExitInfo.REASON_ANR) {
            String trace = "";
            try (InputStream in = info.getTraceInputStream()) {
                if (in != null) {
                    trace = new String(readCapped(in, 2 * 1024 * 1024), StandardCharsets.UTF_8);
                }
            } catch (IOException | RuntimeException unreadable) {
                Log.w(TAG, "crash-report| ANR trace unreadable: " + unreadable);
            }
            event = CrashEvent.fromAnr(trace, description, ts, env);
        } else {
            event = CrashEvent.message("init-failure", "process failed to initialize: "
                    + (description == null ? "" : description), ts, env)
                    .fingerprint("init-failure");
        }
        event.tag("process_importance", String.valueOf(info.getImportance()));
        event.extraText("app_log", log.text, APP_LOG_MAX);
        return event;
    }

    /**
     * {@code awdl-stack.sh} 看护循环留下的故障单：第一段是 {@code key=value} 头，{@code ---} 之后
     * 是 {@code awdld.log} 的尾巴。读完就删，关着上报也删。返回是否排进了新事件。
     */
    private static boolean scanFaultFiles(boolean on) {
        synchronized (FAULT_LOCK) {
            return scanFaultFilesLocked(on);
        }
    }

    private static boolean scanFaultFilesLocked(boolean on) {
        File dir = app.getFilesDir();
        File[] faults = dir.listFiles((d, name) -> name.startsWith(FAULT_PREFIX) && name.endsWith(".txt"));
        if (faults == null || faults.length == 0) {
            return false;
        }
        Arrays.sort(faults, Comparator.comparingLong(File::lastModified));
        SharedPreferences p = prefs(app);
        // 故障单是 root 写的；万一删不掉（SELinux 标签不对），记下名字，别每次启动都再报一遍。
        Set<String> seen = new HashSet<>(p.getStringSet(KEY_FAULTS_SEEN, new HashSet<>()));
        Set<String> stillThere = new HashSet<>();
        boolean queued = false;
        for (File f : faults) {
            String name = f.getName();
            if (seen.contains(name)) {
                if (f.exists() && !f.delete()) {
                    stillThere.add(name);
                }
                continue;
            }
            String text;
            try (InputStream in = new FileInputStream(f)) {
                text = new String(readCapped(in, 32 * 1024), StandardCharsets.UTF_8);
            } catch (IOException unreadable) {
                text = "";
            }
            long ts = f.lastModified();
            if (!f.delete()) {
                stillThere.add(name);
            }
            if (!on || text.isEmpty()) {
                continue;
            }
            String kind = "unknown";
            String body = text;
            int sep = text.indexOf("\n---\n");
            String head = sep >= 0 ? text.substring(0, sep) : "";
            if (sep >= 0) {
                body = text.substring(sep + 5);
            }
            for (String line : head.split("\n")) {
                if (line.startsWith("kind=")) {
                    kind = line.substring(5).trim().replaceAll("[^A-Za-z0-9_.-]", "");
                }
            }
            String key = "fault." + kind;
            if (!admit(key)) {
                continue;
            }
            CrashEvent event;
            if (DRIVER_STOP_FAULT.equals(kind) || DRIVER_BUSY_FAULT.equals(kind)) {
                // Only the slip's own lines: no app log, no breadcrumbs, no collected context.
                event = DRIVER_STOP_FAULT.equals(kind)
                        ? driverStopEvent(head, body, ts, env(new ArrayList<>(), null))
                        : driverBusyEvent(head, body, ts, env(new ArrayList<>(), null));
            } else {
                FileLog log = fileLog(ts);
                event = faultEvent(kind, head, body, ts, env(log.crumbs, null), log.text);
            }
            queue(event);
            queued = true;
        }
        p.edit().putStringSet(KEY_FAULTS_SEEN, stillThere).apply();
        return queued;
    }

    /** The script's slip when the driver could not stop its link (awdl-stack.sh mark_stop_failed). */
    static final String DRIVER_STOP_FAULT = "driver-stop-failed";

    /** The script's slip when the bridge's pending count has not fallen for minutes (note_busy). */
    static final String DRIVER_BUSY_FAULT = "driver-busy";

    /**
     * Frames the bridge handed to the firmware have not come back across several stop tries
     * over minutes. Nothing was disabled; this is for the driver, with the counters and the
     * samples the script read, and nothing else.
     */
    static CrashEvent driverBusyEvent(String head, String body, long ts, CrashEvent.Env env) {
        String key = "fault." + DRIVER_BUSY_FAULT;
        return CrashEvent.message(key,
                        "Wi-Fi driver: frames with the firmware did not come back for minutes; stops postponed", ts, env)
                .level("warning")
                .tag("fault", key)
                .extraText("fault_header", head, 1024)
                .extraText("bridge", body, 2 * 1024)
                .extraText("context_collected", "not collected: this event carries only the driver's own counters", 128)
                .fingerprint(key);
    }

    /** A daemon slip: its head, the daemon's log, the app's log. */
    static CrashEvent faultEvent(String kind, String head, String body, long ts, CrashEvent.Env env,
                                 String appLog) {
        String key = "fault." + kind;
        String title;
        switch (kind) {
            case "awdld-revive":
                title = "awdld died while the AWDL link was up (guard restarted it)";
                break;
            case "awdld-gaveup":
                title = "awdld keeps dying; guard gave up restarting it";
                break;
            default:
                title = "stack fault: " + kind;
        }
        return CrashEvent.message(key, title, ts, env)
                .tag("fault", key)
                .extraText("fault_header", head, 1024)
                .extraText("awdld_log", body, 8 * 1024)
                .extraText("app_log", appLog, APP_LOG_MAX)
                .fingerprint(key);
    }

    /**
     * The driver could not stop its AWDL link, so the script deleted and unloaded nothing and
     * the person was told to restart. A driver failure, sent with the few kernel lines the
     * script matched (or the bridge counters when it never attempted the stop) and nothing
     * else: {@code context_collected} keeps {@link #withContext} from adding logs to it.
     */
    static CrashEvent driverStopEvent(String head, String body, long ts, CrashEvent.Env env) {
        String key = "fault." + DRIVER_STOP_FAULT;
        return CrashEvent.message(key,
                        "Wi-Fi driver could not stop the AWDL link; nothing unloaded, restart needed", ts, env)
                .level("error")
                .tag("fault", key)
                .extraText("fault_header", head, 1024)
                .extraText("dmesg_lines", body, 4 * 1024)
                .extraText("context_collected", "not collected: this event carries only the driver's own lines", 128)
                .fingerprint(key);
    }

    // ------------------------------------------------------------------ 待发队列

    private static File pendingDir() {
        File dir = new File(app.getFilesDir(), PENDING_DIR);
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static void queue(CrashEvent event) {
        if (app == null || dsn == null) {
            return;
        }
        File dir = pendingDir();
        String[] existing = dir.list((d, name) -> name.endsWith(".json"));
        if (existing != null && existing.length >= MAX_PENDING) {
            return;
        }
        File tmp = new File(dir, event.id + ".tmp");
        File target = new File(dir, event.id + ".json");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(event.toJson().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException failed) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(target);
    }

    private static void clearPending() {
        if (app == null) {
            return;
        }
        File[] files = pendingDir().listFiles();
        if (files != null) {
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /**
     * 把待发目录里的事件逐条发掉。阻塞，跑在后台线程。另一个 flush 正在跑时只做个记号，
     * 由正在跑的那个在结束前重新列一次目录——否则它列完目录之后排进来的事件，要等到下一个
     * 触发点（常驻进程里可能是几天后）。
     */
    private static void flush() {
        if (app == null || dsn == null || !enabled(app)) {
            return;
        }
        if (!FLUSHING.compareAndSet(false, true)) {
            FLUSH_AGAIN.set(true);
            return;
        }
        try {
            do {
                FLUSH_AGAIN.set(false);
                flushOnce();
            } while (FLUSH_AGAIN.get());
        } finally {
            FLUSHING.set(false);
        }
    }

    private static void flushOnce() {
        SharedPreferences p = prefs(app);
        long now = System.currentTimeMillis();
        if (now < p.getLong(KEY_RETRY_AT, 0L)) {
            return;
        }
        File[] files = pendingDir().listFiles((d, name) -> name.endsWith(".json"));
        if (files == null || files.length == 0) {
            return;
        }
        // Offline: keep everything pending, and do not pay for the root probe either.
        if (!online()) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        String client = "opairdrop-android/" + BuildConfig.VERSION_NAME;
        DiagBundle.ReportContext[] context = new DiagBundle.ReportContext[1];
        String[] survey = new String[1];
        for (File f : files) {
            if (now - f.lastModified() > MAX_AGE_MS) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                continue;
            }
            if (!takeDailyBudget(p)) {
                break;
            }
            String queued;
            try (InputStream in = new FileInputStream(f)) {
                queued = new String(readCapped(in, 1024 * 1024), StandardCharsets.UTF_8);
            } catch (IOException unreadable) {
                giveBackDailyBudget(p);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                continue;
            }
            String body = withContext(queued, context, survey);
            Sentry.Response r;
            try {
                r = Sentry.post(dsn, body, client, TIMEOUT_MS, true);
                // Something between here and GlitchTip refusing gzip, or the size: the event
                // itself still matters, so it goes once more as queued -- plain, no context.
                if (r.code == 400 || r.code == 413 || r.code == 415) {
                    Log.w(TAG, "crash-report| http " + r.code + "; retrying without context or gzip");
                    r = Sentry.post(dsn, queued, client, TIMEOUT_MS, false);
                }
            } catch (IOException | RuntimeException offline) {
                // RuntimeException too: HttpURLConnection throws SecurityException when a ROM
                // or firewall denies the app the network, and a bad DSN path throws from URI.
                Log.i(TAG, "crash-report| upload deferred: " + offline.getClass().getSimpleName());
                giveBackDailyBudget(p);
                break;
            }
            if (r.accepted()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                Log.i(TAG, "crash-report| sent " + f.getName());
            } else if (r.code == 429) {
                giveBackDailyBudget(p);
                p.edit().putLong(KEY_RETRY_AT, now + Math.max(r.retryAfterMs, 60_000L)).apply();
                break;
            } else if (r.rejectedForGood()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                Log.w(TAG, "crash-report| rejected http " + r.code + ", dropped " + f.getName());
            } else {
                giveBackDailyBudget(p);
                Log.i(TAG, "crash-report| server http " + r.code + ", will retry");
                break;
            }
        }
    }

    /** Whether the default network can reach the internet now. */
    private static boolean online() {
        try {
            android.net.ConnectivityManager cm = app.getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) {
                return true;
            }
            android.net.Network net = cm.getActiveNetwork();
            android.net.NetworkCapabilities caps = net == null ? null : cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException unknown) {
            // Cannot tell (no permission on some ROM): try, the post itself will say.
            return true;
        }
    }

    // ------------------------------------------------------------------ 限流

    /** 非致命事件的门：开关、DSN、每进程预算、同类 6 小时一条。 */
    private static boolean admit(String key) {
        Context c = app;
        if (c == null || dsn == null || !enabled(c)) {
            return false;
        }
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        synchronized (CrashReporter.class) {
            long last = p.getLong(KEY_LAST + key, 0L);
            if (now - last < PER_KEY_INTERVAL_MS && now >= last) {
                return false;
            }
            if (NONFATAL_BUDGET.decrementAndGet() < 0) {
                return false;
            }
            p.edit().putLong(KEY_LAST + key, now).apply();
        }
        return true;
    }

    private static synchronized boolean takeDailyBudget(SharedPreferences p) {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        int count = today.equals(p.getString(KEY_DAY, "")) ? p.getInt(KEY_DAY_COUNT, 0) : 0;
        if (count >= MAX_PER_DAY) {
            return false;
        }
        p.edit().putString(KEY_DAY, today).putInt(KEY_DAY_COUNT, count + 1).apply();
        return true;
    }

    private static synchronized void giveBackDailyBudget(SharedPreferences p) {
        int count = p.getInt(KEY_DAY_COUNT, 0);
        if (count > 0) {
            p.edit().putInt(KEY_DAY_COUNT, count - 1).apply();
        }
    }

    // ------------------------------------------------------------------ 事件的公共部分

    private static CrashEvent.Env env(List<CrashEvent.Breadcrumb> crumbs, String[] version) {
        CrashEvent.Env e = new CrashEvent.Env();
        Context c = app;
        String versionName = version != null ? version[0] : BuildConfig.VERSION_NAME;
        String versionCode = version != null ? version[1] : String.valueOf(BuildConfig.VERSION_CODE);
        e.appId = c != null ? c.getPackageName() : "";
        e.appVersion = versionName;
        e.dist = versionCode;
        e.release = e.appId + "@" + versionName;
        e.environment = BuildConfig.DEBUG ? "debug" : "release";
        e.osVersion = Build.VERSION.RELEASE;
        e.osBuild = prop("ro.build.display.id");
        e.kernel = uname();
        e.manufacturer = Build.MANUFACTURER;
        e.brand = Build.BRAND;
        e.model = Build.MODEL;
        e.device = Build.DEVICE;
        e.arch = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
        e.tags.put("sdk", String.valueOf(Build.VERSION.SDK_INT));
        e.tags.put("soc", Build.SOC_MODEL);
        e.tags.put("rom", e.osBuild);
        try {
            e.tags.put("lsposed", Lsp.framework() ? "active" : "inactive");
        } catch (RuntimeException ignored) {
            // 只是一个标签。
        }
        if (c != null) {
            try {
                StackState.State stack = StackState.read(c.getFilesDir());
                e.tags.put("stack", stack.stale() ? "stale" : stack.standing().name().toLowerCase(Locale.US));
            } catch (RuntimeException ignored) {
                // 同上。
            }
        }
        if (crumbs != null) {
            int from = Math.max(0, crumbs.size() - CRUMBS_PER_EVENT);
            for (int i = from; i < crumbs.size(); i++) {
                CrashEvent.Breadcrumb b = crumbs.get(i);
                e.breadcrumbs.add(new CrashEvent.Breadcrumb(b.timeMs, b.level, b.category,
                        Scrub.clip(b.message, 1024)));
            }
        }
        return e;
    }

    private static List<CrashEvent.Breadcrumb> snapshotRing() {
        synchronized (RING) {
            return new ArrayList<>(RING);
        }
    }

    private static List<CrashEvent.Breadcrumb> snapshotLogRing() {
        synchronized (LOG_RING) {
            return new ArrayList<>(LOG_RING);
        }
    }

    /** The ring as the log file writes it ({@code HH:mm:ss.SSS L/TAG: message}); raw, unscrubbed. */
    static String formatLog(List<CrashEvent.Breadcrumb> lines) {
        StringBuilder out = new StringBuilder(lines.size() * 96);
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        for (CrashEvent.Breadcrumb b : lines) {
            out.append(clock.format(new Date(b.timeMs))).append(' ')
                    .append(levelLetter(b.level)).append('/').append(b.category).append(": ")
                    .append(b.message).append('\n');
        }
        return out.toString();
    }

    /** What a dead process left in the log file: breadcrumbs, and every line as `app_log`. */
    private static final class FileLog {
        final List<CrashEvent.Breadcrumb> crumbs = new ArrayList<>();
        String text = "";
    }

    /**
     * 上一个进程死前半小时的日志，从诊断日志文件里捞（原生崩溃、ANR、故障单时，内存里的
     * 环形缓冲已经随进程没了）。和内存里一样只取白名单子系统的行（{@link #SAFE_PREFIXES}）：
     * 最近十分钟的做面包屑，半小时内的做 {@code app_log}。窗口跨过午夜时把前一天的文件也读上。
     * 日志级别设成 off 时这里自然是空的。
     */
    private static FileLog fileLog(long deathMs) {
        FileLog out = new FileLog();
        if (app == null) {
            return out;
        }
        SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String deathDay = dayFormat.format(new Date(deathMs));
        String startDay = dayFormat.format(new Date(deathMs - FILE_LOG_WINDOW_MS));
        StringBuilder kept = new StringBuilder();
        if (!startDay.equals(deathDay)) {
            readLogDay(startDay, deathMs, out, kept);
        }
        readLogDay(deathDay, deathMs, out, kept);
        out.text = kept.toString();
        return out;
    }

    private static void readLogDay(String day, long deathMs, FileLog out, StringBuilder kept) {
        File file = new File(Diagnostics.logDir(app), "airdrop-" + day + ".log");
        if (!file.isFile()) {
            return;
        }
        String text;
        try (FileInputStream in = new FileInputStream(file)) {
            long skip = Math.max(0L, file.length() - 1024 * 1024);
            long skipped = 0;
            while (skipped < skip) {
                long n = in.skip(skip - skipped);
                if (n <= 0) {
                    break;
                }
                skipped += n;
            }
            text = new String(readCapped(in, 1024 * 1024), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return;
        }
        SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        boolean keeping = false;
        for (String line : text.split("\n")) {
            // HH:mm:ss.SSS L/TAG: message; a line without a stamp (a stack trace) belongs to
            // the stamped line before it and goes wherever that one went.
            boolean stamped = line.length() >= 16 && line.charAt(2) == ':' && line.charAt(12) == ' ';
            if (!stamped) {
                if (keeping) {
                    kept.append(line).append('\n');
                }
                continue;
            }
            keeping = false;
            long t;
            try {
                Date parsed = stamp.parse(day + " " + line.substring(0, 12));
                t = parsed != null ? parsed.getTime() : 0L;
            } catch (ParseException bad) {
                continue;
            }
            if (t < deathMs - FILE_LOG_WINDOW_MS || t > deathMs + 1_000L) {
                continue;
            }
            int colon = line.indexOf(": ", 15);
            if (colon < 0) {
                continue;
            }
            String message = line.substring(colon + 2);
            if (!safe(message)) {
                continue;
            }
            keeping = true;
            kept.append(line).append('\n');
            if (t >= deathMs - FILE_CRUMB_WINDOW_MS) {
                out.crumbs.add(new CrashEvent.Breadcrumb(t, letterLevel(line.charAt(13)),
                        line.substring(15, colon), message));
            }
        }
    }

    private static final long FILE_CRUMB_WINDOW_MS = 10L * 60_000L;

    // ------------------------------------------------------------------ 发送时补的现场

    /**
     * 给待发事件补上发送这一刻的现场（{@link DiagBundle#reportContext}：设备快照、内核日志、
     * 守护日志、pstore、配置），每段先脱敏再截尾。一次 flush 只采一次（{@code holder}），
     * 已经补过的事件不再补。原生崩溃这类下次启动才发的事件，现场是「发送时」的，所以带上
     * {@code context_collected} 时间，看的人能分清。
     *
     * <p>驱动装不上的那几种（{@link #DRIVER_FAULTS}）再加上 {@code awdl-stack.sh survey}（不含接口
     * 表）：每个包的比对结论与原厂驱动版本。别的事件不加——为一次界面崩溃跑几秒 {@code su} 不值。
     */
    private static String withContext(String body, DiagBundle.ReportContext[] holder, String[] survey) {
        try {
            JSONObject event = new JSONObject(body);
            JSONObject extra = event.optJSONObject("extra");
            if (extra == null) {
                extra = new JSONObject();
                event.put("extra", extra);
            }
            if (extra.has("context_collected")) {
                return body;
            }
            if (holder[0] == null) {
                holder[0] = DiagBundle.reportContext(app);
            }
            DiagBundle.ReportContext c = holder[0];
            putTail(extra, "snapshot", c.snapshot, 12 * 1024);
            putTail(extra, "dmesg", c.dmesg, 32 * 1024);
            putTail(extra, "daemon_awdld_log", c.daemonLogs.get("awdld.log"), 24 * 1024);
            putTail(extra, "daemon_guard_log", c.daemonLogs.get("guard.log"), 12 * 1024);
            putTail(extra, "daemon_hans_log", c.daemonLogs.get("hans.log"), 4 * 1024);
            putTail(extra, "pstore", c.pstore, 16 * 1024);
            putTail(extra, "settings", c.settings, 4 * 1024);
            JSONObject tags = event.optJSONObject("tags");
            String fault = tags == null ? "" : tags.optString("fault", "");
            if (DRIVER_FAULTS.contains(fault) && c.rootOk) {
                if (survey[0] == null) {
                    survey[0] = DiagBundle.withoutAbiTable(DriverSetup.survey(app));
                }
                putTail(extra, "pack_survey", survey[0], 8 * 1024);
            }
            extra.put("context_collected", CrashEvent.iso(System.currentTimeMillis())
                    + (c.rootOk ? "" : " (no root: snapshot only)"));
            return event.toString();
        } catch (JSONException | RuntimeException failed) {
            // The event goes as it is: its own fields are the part that cannot be re-collected.
            Log.w(TAG, "crash-report| context not attached: " + failed);
            return body;
        }
    }

    /** The events about a driver that did not come up: the ones a pack survey helps explain. */
    private static final Set<String> DRIVER_FAULTS = new HashSet<>(Arrays.asList(
            "driver-failed", "driver-partial", "driver-no-receipt"));

    private static void putTail(JSONObject extra, String key, String text, int max) throws JSONException {
        if (text != null && !text.trim().isEmpty()) {
            extra.put(key, Scrub.tail(text, max));
        }
    }

    // ------------------------------------------------------------------ 启动时：上次是不是内核崩了

    private static final String KEY_KMSG_SEEN = "kmsg_seen";
    private static final String KMSG_MARK = "===OPAIRDROP_LAST_KMSG===";

    /**
     * 上次重启是不是内核崩溃，而且当时我们的驱动在跑。驱动出事最坏就是整机重启，可那时
     * 什么都来不及报；重启后 ColorOS 把上一次的内核日志存进
     * {@code /data/persist_log/backup/SYSTEM_LAST_KMSG.txt}（只在异常重启后改写；这台机器的
     * pstore 是空的），别的机型用 {@code /sys/fs/pstore/console-ramoops*}。文件比上次看到的新、
     * 里面有崩溃特征、且有 {@code OPAIRSHARE}（只有我们的驱动打这个前缀）时，报一条 fatal，
     * 附上崩溃点前后的内核日志。
     *
     * <p>基线是第一次运行的时刻，不是那时文件的时间：第一次运行时 root 可能还没授权、文件
     * 可能还不存在（从没异常重启过），而之后的第一次内核崩溃正是最该报的那一次。上报关着
     * 或 root 没授权时不跑 su。
     */
    private static void scanLastKmsg(boolean on) {
        SharedPreferences p = prefs(app);
        long seen = p.getLong(KEY_KMSG_SEEN, -1L);
        if (seen < 0L) {
            p.edit().putLong(KEY_KMSG_SEEN, System.currentTimeMillis() / 1000L).apply();
            return;
        }
        if (!on || !RootInfo.get().granted) {
            return;
        }
        Su.Result r = Su.sh("f=/data/persist_log/backup/SYSTEM_LAST_KMSG.txt; "
                + "[ -r \"$f\" ] || for p in /sys/fs/pstore/console-ramoops*; do [ -r \"$p\" ] && { f=$p; break; }; done; "
                + "[ -r \"$f\" ] || exit 0; "
                + "echo \"MTIME=$(stat -c %Y \"$f\")\"; echo '" + KMSG_MARK + "'; tail -c 262144 \"$f\"", 8_000L);
        if (!r.ok() || !r.output.startsWith("MTIME=")) {
            return;
        }
        int nl = r.output.indexOf('\n');
        long mtime;
        try {
            mtime = Long.parseLong(r.output.substring(6, nl > 0 ? nl : r.output.length()).trim());
        } catch (NumberFormatException bad) {
            return;
        }
        if (mtime <= seen) {
            return;
        }
        p.edit().putLong(KEY_KMSG_SEEN, mtime).apply();
        int mark = r.output.indexOf(KMSG_MARK);
        if (mark < 0) {
            return;
        }
        String kmsg = condenseKmsg(r.output.substring(mark + KMSG_MARK.length()));
        int at = panicAt(kmsg);
        if (at < 0 || !kmsg.contains("OPAIRSHARE") || !admit("kernel-panic")) {
            return;
        }
        // What led up to it (the WARNINGs our driver printed) and the oops itself through
        // `Kernel panic - not syncing`.
        // From a line start, so a MAC or address at the cut is never left half there for the
        // sanitizer to miss.
        int from = Math.max(0, at - 16 * 1024);
        if (from > 0) {
            int lineAt = kmsg.indexOf('\n', from);
            from = lineAt >= 0 && lineAt < at ? lineAt + 1 : at;
        }
        String excerpt = kmsg.substring(from, Math.min(kmsg.length(), at + 16 * 1024));
        String top = topFrame(kmsg.substring(at));
        CrashEvent event = CrashEvent.message("kernel-panic",
                        "kernel crashed and rebooted the phone while the OPAirDrop driver was loaded"
                                + (top.isEmpty() ? "" : " (" + top + ")"), mtime * 1000L, env(null, null))
                .level("fatal")
                .tag("fault", "kernel-panic")
                .tag("boot_reason_last", prop("sys.boot.reason.last"))
                .extraText("last_kmsg", excerpt, 36 * 1024)
                .fingerprint("kernel-panic", top.isEmpty() ? "unknown" : top);
        queue(event);
    }

    /**
     * The oops prints every loaded module -- 13 lines of ~1000 characters on a 15T, more than
     * the registers and the call trace together. One short line of it is enough (ours are
     * listed first when they are loaded); the rest would push the call trace out of the excerpt.
     */
    static String condenseKmsg(String kmsg) {
        StringBuilder out = new StringBuilder(kmsg.length());
        boolean inModules = false;
        int dropped = 0;
        for (String line : kmsg.split("\n", -1)) {
            if (line.contains("] Modules linked in:")) {
                inModules = true;
                out.append(line.length() > 240 ? line.substring(0, 240) + " …" : line).append('\n');
                continue;
            }
            if (inModules && line.length() > 400 && !line.contains("CPU:")) {
                dropped++;
                continue;
            }
            if (inModules) {
                inModules = false;
                if (dropped > 0) {
                    out.append("    (").append(dropped).append(" more lines of modules)\n");
                    dropped = 0;
                }
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /**
     * Where the crash that rebooted the phone starts in a kernel log, or -1. Anchored on the
     * last {@code Kernel panic - not syncing} (or the end): earlier WARNINGs and survivable
     * oopses are not it. The latest strong signature before that is the oops; an
     * {@code Unable to handle kernel} printed just before its {@code Internal error:} starts it.
     * A bare {@code BUG: } (also printed by non-fatal warnings) counts only when nothing else does.
     */
    static int panicAt(String kmsg) {
        int panic = kmsg.lastIndexOf("Kernel panic - not syncing");
        int limit = panic >= 0 ? panic : kmsg.length();
        int best = -1;
        for (String sign : new String[] {"Internal error:", "kernel BUG at", "Watchdog bark",
                "Unable to handle kernel"}) {
            int i = kmsg.lastIndexOf(sign, limit);
            if (i > best) {
                best = i;
            }
        }
        if (best >= 0 && kmsg.startsWith("Internal error:", best)) {
            int unable = kmsg.lastIndexOf("Unable to handle kernel", best);
            if (unable >= 0 && best - unable <= 4096) {
                best = unable;
            }
        }
        if (best < 0) {
            best = panic >= 0 ? panic : kmsg.lastIndexOf("BUG: ", limit);
        }
        if (best < 0) {
            return -1;
        }
        return Math.max(0, kmsg.lastIndexOf('\n', best) + 1);
    }

    /** The faulting function from the first {@code pc : func+0x...} after the crash start. */
    static String topFrame(String fromPanic) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\bpc : ([A-Za-z0-9_.$]+)\\+0x").matcher(fromPanic);
        return m.find() ? m.group(1) : "";
    }

    // ------------------------------------------------------------------ 小工具

    static boolean safe(String message) {
        for (String prefix : SAFE_PREFIXES) {
            if (message.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String sentryLevel(String level) {
        if (level == null) {
            return "info";
        }
        switch (level) {
            case "debug": return "debug";
            case "warn": return "warning";
            case "error": return "error";
            default: return "info";
        }
    }

    private static char levelLetter(String sentryLevel) {
        switch (sentryLevel == null ? "" : sentryLevel) {
            case "debug": return 'D';
            case "warning": return 'W';
            case "error": return 'E';
            default: return 'I';
        }
    }

    private static String letterLevel(char c) {
        switch (c) {
            case 'D': return "debug";
            case 'W': return "warning";
            case 'E': return "error";
            default: return "info";
        }
    }

    private static String[] versionOf(byte[] summary) {
        if (summary == null || summary.length == 0) {
            return null;
        }
        String s = new String(summary, StandardCharsets.UTF_8);
        int bar = s.indexOf('|');
        if (bar <= 0 || bar == s.length() - 1) {
            return null;
        }
        return new String[]{s.substring(0, bar), s.substring(bar + 1)};
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static byte[] readCapped(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while (out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String uname() {
        try {
            return Os.uname().release;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String prop(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, "");
            return v instanceof String ? ((String) v).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
