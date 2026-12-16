package com.oshare.airdrop.crash;

import com.oshare.airdrop.AppExecutors;
import com.oshare.airdrop.BuildConfig;
import com.oshare.airdrop.Diagnostics;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.hook.Lsp;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.Os;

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
 *       以及几处「不该走到这里」的异常兜底。</li>
 * </ul>
 *
 * <p># 不发什么
 *
 * <p>没有会话、没有启动/页面统计、没有性能采样、没有设备或用户标识。服务端那一侧：GlitchTip
 * 的 {@code /store/} 不管事件里写了什么，都会拿连接的来源 IP 填 {@code user.ip_address}（项目的
 * 「scrub IP addresses」默认开，存的是抹掉末段的地址）——这一条客户端关不掉，所以 README 里如实写了。
 * 随事件附带的日志只取
 * 驱动、射频、开机这几个子系统前缀的行（{@link #SAFE_PREFIXES}），收发文件、对端名字所在的
 * 那些行从不进环形缓冲；留下的行再过一遍 {@link Scrub}。设置页可以整个关掉，关掉之后连本地
 * 待发的也一并删除。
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
    private static final AtomicInteger NONFATAL_BUDGET = new AtomicInteger(MAX_NONFATAL_PER_PROCESS);
    private static final AtomicBoolean FLUSHING = new AtomicBoolean();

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

    /** {@link Log} 每写一行就递一份过来；不在白名单前缀里的行在这里就丢掉，不进内存。 */
    public static void breadcrumb(String level, String tag, String message) {
        if (app == null || message == null || !safe(message)) {
            return;
        }
        CrashEvent.Breadcrumb crumb = new CrashEvent.Breadcrumb(
                System.currentTimeMillis(), sentryLevel(level), tag, message);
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
        Thread thread = Thread.currentThread();
        AppExecutors.io().execute(() -> {
            CrashEvent event = CrashEvent.fromThrowable(error, thread.getName(), false,
                    "caught", System.currentTimeMillis(), env(crumbs, null));
            event.tag("fault", key);
            if (what != null && !what.isEmpty()) {
                event.extraText("what", what, 1024);
            }
            queue(event);
            flush();
        });
    }

    /** 没有异常可带的严重故障。{@code detail} 是附加文本（如脚本输出尾巴），会脱敏、截尾。 */
    public static void severe(String key, String message, String detail, String... fingerprint) {
        if (!admit(key)) {
            return;
        }
        List<CrashEvent.Breadcrumb> crumbs = snapshotRing();
        AppExecutors.io().execute(() -> {
            CrashEvent event = CrashEvent.message(key, message, System.currentTimeMillis(),
                    env(crumbs, null));
            event.tag("fault", key);
            if (detail != null && !detail.isEmpty()) {
                event.extraText("detail", detail, 8 * 1024);
            }
            String[] fp = new String[fingerprint.length + 1];
            fp[0] = key;
            System.arraycopy(fingerprint, 0, fp, 1, fingerprint.length);
            event.fingerprint(fp);
            queue(event);
            flush();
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
            if (rc == 21) {
                // Not a bug, but the census the driver packs need: which systems (KMI
                // generation, ROM build) people run that no bundled pack serves yet.
                severe("driver-unsupported", "no driver for this system: " + state.detail(),
                        "receipt: " + state.line(),
                        state.unsupportedKind());
                return;
            }
            if ("preflight".equals(stage) || "precondition".equals(stage)
                    || rc == 20 || rc == 22 || rc == 24) {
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
        } else if (code > 0 && (state == null || !state.present() || state.stale())) {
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
            if (scanFaultFiles(enabled(app))) {
                flush();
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
            scanExitReasons(on);
            scanFaultFiles(on);
            if (!on) {
                clearPending();
                return;
            }
            flush();
        } catch (Throwable failed) {
            android.util.Log.w(TAG, "crash-report| startup scan failed", failed);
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
        CrashEvent.Env env = env(fileCrumbs(ts), version);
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
        return event;
    }

    /**
     * {@code awdl-stack.sh} 看护循环留下的故障单：第一段是 {@code key=value} 头，{@code ---} 之后
     * 是 {@code awdld.log} 的尾巴。读完就删，关着上报也删。返回是否排进了新事件。
     */
    private static synchronized boolean scanFaultFiles(boolean on) {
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
            CrashEvent event = CrashEvent.message(key, title, ts, env(fileCrumbs(ts), null))
                    .tag("fault", key)
                    .extraText("fault_header", head, 1024)
                    .extraText("awdld_log", body, 8 * 1024)
                    .fingerprint(key);
            queue(event);
            queued = true;
        }
        p.edit().putStringSet(KEY_FAULTS_SEEN, stillThere).apply();
        return queued;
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

    /** 把待发目录里的事件逐条发掉。阻塞，跑在后台线程。 */
    private static void flush() {
        if (app == null || dsn == null || !enabled(app) || !FLUSHING.compareAndSet(false, true)) {
            return;
        }
        try {
            SharedPreferences p = prefs(app);
            long now = System.currentTimeMillis();
            if (now < p.getLong(KEY_RETRY_AT, 0L)) {
                return;
            }
            File[] files = pendingDir().listFiles((d, name) -> name.endsWith(".json"));
            if (files == null || files.length == 0) {
                return;
            }
            Arrays.sort(files, Comparator.comparingLong(File::lastModified));
            String client = "opairdrop-android/" + BuildConfig.VERSION_NAME;
            for (File f : files) {
                if (now - f.lastModified() > MAX_AGE_MS) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    continue;
                }
                if (!takeDailyBudget(p)) {
                    break;
                }
                String body;
                try (InputStream in = new FileInputStream(f)) {
                    body = new String(readCapped(in, 1024 * 1024), StandardCharsets.UTF_8);
                } catch (IOException unreadable) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    continue;
                }
                Sentry.Response r;
                try {
                    r = Sentry.post(dsn, body, client, TIMEOUT_MS);
                } catch (IOException offline) {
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
        } finally {
            FLUSHING.set(false);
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

    private static final long FILE_CRUMB_WINDOW_MS = 10L * 60_000L;

    /**
     * 上一个进程死前十分钟的白名单日志行，从诊断日志文件里捞（原生崩溃与 ANR 时内存里的
     * 环形缓冲已经随进程没了）。日志级别设成 off 时这里自然是空的。
     */
    private static List<CrashEvent.Breadcrumb> fileCrumbs(long deathMs) {
        List<CrashEvent.Breadcrumb> out = new ArrayList<>();
        if (app == null) {
            return out;
        }
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(deathMs));
        File file = new File(Diagnostics.logDir(app), "airdrop-" + day + ".log");
        if (!file.isFile()) {
            return out;
        }
        String text;
        try (FileInputStream in = new FileInputStream(file)) {
            long skip = Math.max(0L, file.length() - 512 * 1024);
            long skipped = 0;
            while (skipped < skip) {
                long n = in.skip(skip - skipped);
                if (n <= 0) {
                    break;
                }
                skipped += n;
            }
            text = new String(readCapped(in, 512 * 1024), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return out;
        }
        SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        for (String line : text.split("\n")) {
            // HH:mm:ss.SSS L/TAG: message
            if (line.length() < 16 || line.charAt(2) != ':' || line.charAt(12) != ' ') {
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
            long t;
            try {
                Date parsed = stamp.parse(day + " " + line.substring(0, 12));
                t = parsed != null ? parsed.getTime() : 0L;
            } catch (ParseException bad) {
                continue;
            }
            if (t < deathMs - FILE_CRUMB_WINDOW_MS || t > deathMs + 1_000L) {
                continue;
            }
            String level = letterLevel(line.charAt(13));
            String tag = line.substring(15, colon);
            out.add(new CrashEvent.Breadcrumb(t, level, tag, message));
        }
        return out;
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
