package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.send.SendSession;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「Wi-Fi 国家码」：可选地把整部手机的 Wi-Fi 国家码改成另一个国家的（例如 US），好让国行机型
 * 在海外用上 6 GHz。默认「跟随系统」，什么都不动。
 *
 * <p>改的是 Wi-Fi 框架自己的覆盖（{@code cmd wifi force-country-code}，见 {@code awdl-stack.sh}
 * 的 {@code country}），不发驱动私有命令；它只活到下次重启，所以每次开机后、每次换装或恢复驱动
 * 之后都再设一遍（幂等）。脚本把读回的结果写进 {@code files/country-state}：框架和驱动各自的
 * 国家码、驱动放开了几个 6 GHz 信道、5745 MHz（隔空投送的信道）在这个国家码下能不能用。
 * 选回「跟随系统」时清掉一次，之后再也不碰。
 *
 * <p>传输中、驱动栈正在装/卸/睡/醒时不改（{@link #refusal}）。
 */
public final class WifiCountry {

    private static final String TAG = "OPAirDrop";
    private static final String PREFERENCES = "opairdrop";
    /** 用户选的国家码；空串 = 跟随系统。 */
    static final String KEY_CODE = "wifi.country";
    /** 第一次开启时的确认已经看过并同意。 */
    static final String KEY_CONFIRMED = "wifi.country.confirmed";
    /** 「跟随系统」后还欠一次清除（上次是我们设的）。 */
    static final String KEY_CLEAR_OWED = "wifi.country.clear_owed";
    static final String STATE_FILE = "country-state";
    /** Why the last apply did not run the script (no root, su denied); empty after one that did. */
    static final String KEY_LAST_PROBLEM = "wifi.country.last_problem";
    /** 界面上给的预设。 */
    public static final String PRESET = "US";

    private static final AtomicBoolean APPLYING = new AtomicBoolean(false);

    private WifiCountry() {}

    // ------------------------------------------------------------------ pure

    /** 两个字母 A–Z，转成大写；别的（含 {@code 00}、三个字母、数字）为 null。 */
    public static String normalize(String input) {
        if (input == null) {
            return null;
        }
        String code = input.trim().toUpperCase(Locale.ROOT);
        return code.matches("[A-Z]{2}") ? code : null;
    }

    /** 现在不能改的原因；能改时为 null。 */
    static String refusal(boolean transferBusy, boolean stackBusy) {
        if (transferBusy) {
            return L10n.tr("正在传文件，传完再改", "正在傳檔案，傳完再改", "A transfer is running; try again after it",
                    "転送中です。完了後に変更してください", "전송 중입니다. 완료 후 변경하세요");
        }
        if (stackBusy) {
            return L10n.tr("驱动正在装卸或休眠唤醒，稍后再试", "驅動正在安裝/卸載或休眠喚醒，稍後再試",
                    "The driver is being installed, removed, put to sleep or woken; try again shortly",
                    "ドライバの導入・削除・スリープ・起動中です。少し待ってから再試行してください",
                    "드라이버 설치·제거·절전·깨우기 중입니다. 잠시 후 다시 시도하세요");
        }
        return null;
    }

    /** One {@code country ...} line of the script, parsed. */
    public static final class Status {
        public final String effective;
        public final String framework;
        public final String driver;
        /** {@code ours} when this boot's code is the one the app set, else {@code system}. */
        public final String source;
        public final String ours;
        /** 6 GHz channels (5935–7115 MHz) the driver lists, has enabled, and of those no-IR. */
        public final int sixGhzListed;
        public final int sixGhz;
        public final int sixGhzNoIr;
        /** 5745 MHz under this code: {@code ok}, {@code noir}, {@code disabled} or {@code ?}. */
        public final String awdl5745;
        public final String step;
        public final String boot;
        /**
         * The station's 6 GHz link when the script looked: {@code active}, {@code inactive}
         * (associated, kept disabled by the driver while AirDrop's link is up) or {@code none}.
         */
        public final String sta6;

        private Status(java.util.Map<String, String> f) {
            effective = f.getOrDefault("effective", "?");
            framework = f.getOrDefault("framework", "?");
            driver = f.getOrDefault("driver", "?");
            source = f.getOrDefault("source", "system");
            ours = f.getOrDefault("ours", "-");
            sixGhzListed = number(f.get("six_ghz_listed"));
            sixGhz = number(f.get("six_ghz"));
            sixGhzNoIr = number(f.get("six_ghz_noir"));
            awdl5745 = f.getOrDefault("awdl_5745", "?");
            step = f.getOrDefault("step", "");
            boot = f.getOrDefault("boot", "");
            sta6 = f.getOrDefault("sta6", "none");
        }

        /**
         * The status this run of the script printed ({@code COUNTRY country ...}, its last), or
         * null. The same line the script publishes as {@code files/country-state}, but of this
         * attempt for certain.
         */
        static Status fromLines(java.util.List<String> lines) {
            if (lines == null) {
                return null;
            }
            for (int i = lines.size() - 1; i >= 0; i--) {
                String l = lines.get(i);
                if (l != null && l.startsWith("COUNTRY country ")) {
                    return parse(l.substring("COUNTRY ".length()));
                }
            }
            return null;
        }

        /** Null for anything that is not such a line. */
        public static Status parse(String line) {
            if (line == null) {
                return null;
            }
            String l = line.trim();
            if (!l.startsWith("country ")) {
                return null;
            }
            java.util.Map<String, String> f = new java.util.HashMap<>();
            for (String word : l.substring(8).split("\\s+")) {
                int eq = word.indexOf('=');
                if (eq > 0) {
                    f.put(word.substring(0, eq), word.substring(eq + 1));
                }
            }
            return f.containsKey("effective") ? new Status(f) : null;
        }

        /**
         * This boot's, and the code the app wants is in effect all the way down: the framework and
         * the driver have it, and AirDrop's 5745 MHz is not disabled under it. A code the framework
         * took while Wi-Fi was off ({@code framework-only}) does not hold: it was never checked
         * against 5745, and the next apply (when Wi-Fi comes on) does that check.
         */
        boolean holds(String want, String currentBoot) {
            return want != null && want.equals(ours) && want.equals(framework) && want.equals(driver)
                    && !"disabled".equals(awdl5745)
                    && !boot.isEmpty() && boot.equalsIgnoreCase(currentBoot);
        }

        /**
         * One sentence for the page and the diagnostics: what the code is, where it came from,
         * and what 6 GHz is like under it -- and plainly when the driver gives no 6 GHz channel.
         * {@code want} is the app's choice, empty for "follow the system".
         */
        public String sentence(String want) {
            switch (step) {
                case "framework-refused":
                case "clear-refused":
                    return L10n.tr(
                            "系统拒绝修改国家码（Wi-Fi 框架不接受 force-country-code）",
                            "系統拒絕修改國家碼（Wi-Fi 框架不接受 force-country-code）",
                            "The system refused to change the country code (Wi-Fi framework rejected force-country-code)",
                            "システムが国コードの変更を拒否しました（Wi-Fi フレームワークが force-country-code を拒否）",
                            "시스템이 국가 코드 변경을 거부했습니다(Wi-Fi 프레임워크가 force-country-code 거부)");
                case "refused-awdl-channel":
                    return L10n.tr(
                            "该国家码下隔空投送使用的 149 信道（5745 MHz）不可用，已撤销",
                            "該國家碼下 AirDrop 使用的 149 頻道（5745 MHz）不可用，已撤銷",
                            "AirDrop's channel 149 (5745 MHz) is not allowed under that code; undone",
                            "その国コードでは AirDrop のチャンネル 149（5745 MHz）が使えないため取り消しました",
                            "해당 국가 코드에서는 AirDrop 채널 149(5745 MHz)를 쓸 수 없어 취소했습니다");
                default:
                    break;
            }
            boolean mine = "ours".equals(source);
            String who = mine
                    ? L10n.tr("本应用设置", "本應用程式設定", "set by this app", "このアプリで設定", "이 앱에서 설정")
                    : L10n.tr("系统", "系統", "system", "システム", "시스템");
            boolean wanted = want != null && !want.isEmpty();
            if (wanted && !want.equals(driver)) {
                if (want.equals(framework)) {
                    return L10n.fmt(
                            "系统已改为 %s，驱动仍是 %s（打开 Wi-Fi 后生效）",
                            "系統已改為 %s，驅動仍是 %s（開啟 Wi-Fi 後生效）",
                            "The system has %s; the driver still has %s (takes effect once Wi-Fi is on)",
                            "システムは %s ですが、ドライバはまだ %s です（Wi-Fi をオンにすると有効）",
                            "시스템은 %s, 드라이버는 아직 %s입니다(Wi-Fi를 켜면 적용)",
                            want, driver);
                }
                return L10n.fmt(
                        "国家码还不是 %s（现在是 %s，%s）",
                        "國家碼還不是 %s（目前是 %s，%s）",
                        "The country code is not %s yet (it is %s, %s)",
                        "国コードはまだ %s ではありません（現在 %s・%s）",
                        "국가 코드가 아직 %s가 아닙니다(현재 %s, %s)",
                        want, effective, who);
            }
            String code = effective;
            if (sixGhz > 0) {
                return L10n.fmt(
                        "国家码 %s（%s），6 GHz 可用 %d 个信道",
                        "國家碼 %s（%s），6 GHz 可用 %d 個頻道",
                        "Country %s (%s); %d 6 GHz channels usable",
                        "国コード %s（%s）・6 GHz チャンネル %d 個が使用可能",
                        "국가 코드 %s(%s), 6GHz 채널 %d개 사용 가능",
                        code, who, sixGhz);
            }
            if (!wanted) {
                return L10n.fmt(
                        "国家码 %s（%s），6 GHz 不可用",
                        "國家碼 %s（%s），6 GHz 不可用",
                        "Country %s (%s); no 6 GHz channel",
                        "国コード %s（%s）・6 GHz は使用不可",
                        "국가 코드 %s(%s), 6GHz 사용 불가",
                        code, who);
            }
            if (sixGhzListed == 0) {
                return L10n.fmt(
                        "国家码已是 %s，但驱动没有提供任何 6 GHz 信道（受固件或板级数据限制）",
                        "國家碼已是 %s，但驅動沒有提供任何 6 GHz 頻道（受韌體或板級資料限制）",
                        "Country is %s, but the driver exposes no 6 GHz channel (limited by firmware or board data)",
                        "国コードは %s ですが、ドライバに 6 GHz チャンネルがありません（ファームウェアまたはボードデータの制限）",
                        "국가 코드는 %s이지만 드라이버에 6GHz 채널이 없습니다(펌웨어 또는 보드 데이터 제한)",
                        code);
            }
            return L10n.fmt(
                    "国家码已是 %s，但驱动把 %d 个 6 GHz 信道全部禁用（受固件或板级数据限制）",
                    "國家碼已是 %s，但驅動把 %d 個 6 GHz 頻道全部停用（受韌體或板級資料限制）",
                    "Country is %s, but the driver keeps all %d 6 GHz channels disabled (limited by firmware or board data)",
                    "国コードは %s ですが、ドライバが 6 GHz の %d チャンネルをすべて無効にしています（ファームウェアまたはボードデータの制限）",
                    "국가 코드는 %s이지만 드라이버가 6GHz 채널 %d개를 모두 비활성화했습니다(펌웨어 또는 보드 데이터 제한)",
                    code, sixGhzListed);
        }
    }

    /** The script's answer when the code disables AirDrop's 5745 MHz; it has undone the code. */
    static final int REFUSED_AWDL_CHANNEL_RC = 31;

    /**
     * What the stored choice becomes after an apply answered {@code code}. A code that disables
     * AirDrop's channel was undone by the script, so the choice goes back to following the system:
     * kept, every later re-apply would set it again.
     */
    static String choiceAfter(String want, int code) {
        return code == REFUSED_AWDL_CHANNEL_RC ? "" : want;
    }

    /**
     * The diagnostics' "Wi-Fi 国家码" line. The exported bundle ({@code forReport} false) has the
     * codes; an automatic report only whether this app set one, the 6 GHz channels and 5745's
     * state, never a code.
     */
    public static String diagnosticsLine(String want, Status st, boolean forReport) {
        boolean ours = !want.isEmpty() || (st != null && "ours".equals(st.source));
        if (forReport) {
            if (st == null) {
                return "set_by_app=" + (ours ? "yes" : "no") + " status=none-this-boot";
            }
            return "set_by_app=" + (ours ? "yes" : "no") + " six_ghz=" + st.sixGhz + "/" + st.sixGhzListed
                    + " (no-IR " + st.sixGhzNoIr + ") awdl_5745=" + st.awdl5745 + " step=" + st.step;
        }
        String setting = want.isEmpty() ? "follow-system" : want;
        if (st == null) {
            return "setting=" + setting + " status=none-this-boot";
        }
        return "setting=" + setting + " effective=" + st.effective + " framework=" + st.framework
                + " driver=" + st.driver + " source=" + st.source + " six_ghz=" + st.sixGhz + "/"
                + st.sixGhzListed + " (no-IR " + st.sixGhzNoIr + ") awdl_5745=" + st.awdl5745
                + " step=" + st.step + " boot=" + st.boot;
    }

    private static int number(String word) {
        if (word == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(word));
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ settings

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    /** The code the person chose; empty for "follow the system". */
    public static String chosen(Context context) {
        String c = normalize(prefs(context).getString(KEY_CODE, ""));
        return c == null ? "" : c;
    }

    public static boolean confirmed(Context context) {
        return prefs(context).getBoolean(KEY_CONFIRMED, false);
    }

    public static void setConfirmed(Context context) {
        prefs(context).edit().putBoolean(KEY_CONFIRMED, true).apply();
    }

    /**
     * The status of this boot, or null: one from an earlier boot says nothing about now (the
     * framework forgets its override at a reboot), so it is never shown as the current result.
     */
    public static Status readCurrent(Context context) {
        return current(read(context), StackState.currentBoot());
    }

    /** {@code s} if it is of {@code boot}, else null. */
    static Status current(Status s, String boot) {
        if (s == null || s.boot.isEmpty() || boot == null || boot.isEmpty()) {
            return null;
        }
        return s.boot.equalsIgnoreCase(boot) ? s : null;
    }

    /** Why the last apply could not run (root denied, su missing), or empty. */
    public static String lastProblem(Context context) {
        return prefs(context).getString(KEY_LAST_PROBLEM, "");
    }

    /**
     * Whether this choice is something to run at all. Following the system when this app never
     * set a code (no stored code, no clear owed) touches nothing: the framework's override may be
     * someone else's.
     */
    static boolean touchesPhone(String c, String before, boolean clearOwed) {
        return !c.isEmpty() || !before.isEmpty() || clearOwed;
    }

    /** The last line the script published, of any boot, or null. */
    public static Status read(Context context) {
        File f = new File(context.getFilesDir(), STATE_FILE);
        if (!f.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1024];
            int n = in.read(buf);
            return n <= 0 ? null : Status.parse(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** The outcome of one apply: the script's code, and the status it published. */
    public static final class Outcome {
        public final int code;
        /** Why nothing was run (busy, a transfer), or empty. */
        public final String refused;
        public final Status status;

        Outcome(int code, String refused, Status status) {
            this.code = code;
            this.refused = refused == null ? "" : refused;
            this.status = status;
        }
    }

    /**
     * Stores {@code code} (empty = follow the system) and applies it now. Blocking (su): never on
     * the main thread. A choice the script refused for a busy stack lock (rc 23) stays stored and
     * is applied again shortly ({@link #retryWhileBusy}); one refused by the app's own gate, by
     * {@link #reapplySoon} at the next trigger.
     */
    public static Outcome choose(Context context, String code) {
        Context app = context.getApplicationContext();
        String c = code == null || code.isEmpty() ? "" : normalize(code);
        if (c == null) {
            return new Outcome(2, L10n.tr("国家码是两个英文字母，例如 US", "國家碼是兩個英文字母，例如 US",
                    "A country code is two letters, e.g. US", "国コードは 2 文字の英字です（例: US）",
                    "국가 코드는 영문자 두 개입니다(예: US)"), read(app));
        }
        String before = chosen(app);
        boolean owed = prefs(app).getBoolean(KEY_CLEAR_OWED, false);
        SharedPreferences.Editor edit = prefs(app).edit().putString(KEY_CODE, c);
        if (c.isEmpty() && !before.isEmpty()) {
            edit.putBoolean(KEY_CLEAR_OWED, true);
        }
        edit.apply();
        if (!touchesPhone(c, before, owed)) {
            return new Outcome(0, "", readCurrent(app));
        }
        return apply(app, c);
    }

    /**
     * Runs {@code country set <c>} or (empty) {@code country clear} if nothing forbids it now.
     * {@code tell}: say a refusal of the code in a toast (a re-apply in the background; the page
     * says it itself).
     */
    static Outcome apply(Context app, String c) {
        return apply(app, c, false);
    }

    static Outcome apply(Context app, String c, boolean tell) {
        String no = refusal(SendSession.busy() || Listener.transferring(), DriverSetup.busy());
        if (no != null) {
            return new Outcome(-1, no, readCurrent(app));
        }
        if (!APPLYING.compareAndSet(false, true)) {
            return new Outcome(-1, refusal(false, true), readCurrent(app));
        }
        String what = c.isEmpty() ? "clear" : "set " + c;
        try {
            DriverSetup.Result r = DriverSetup.country(app, what);
            // This attempt's own status line; the published file says the same on a phone.
            Status mine = Status.fromLines(r.lines());
            if (r.stackBusy()) {
                // The script ran, and another stack operation held its lock (rc 23): nothing was
                // changed -- or, at `undo-pending`, a code that disables 5745 was set and could not
                // be undone yet. An answer of the script either way, not root's refusal; the same
                // apply runs again shortly (retryWhileBusy), and that one undoes what is owed.
                prefs(app).edit().putString(KEY_LAST_PROBLEM, "").apply();
                Log.i(TAG, "country| " + what + " rc=23: the stack is busy"
                        + (mine != null && "undo-pending".equals(mine.step) ? ", the undo is owed" : "")
                        + "; trying again shortly");
                retryWhileBusy(app);
                return new Outcome(r.code(), refusal(false, true), mine != null ? mine : readCurrent(app));
            }
            if (!r.problem().isEmpty()) {
                // The script did not run (no root, su denied): whatever status there is, it is
                // not this attempt's.
                prefs(app).edit().putString(KEY_LAST_PROBLEM, r.problem()).apply();
                Log.w(TAG, "country| " + what + " did not run: " + r.problem());
                return new Outcome(r.code(), r.problem(), null);
            }
            BUSY_TRIES.set(0);
            prefs(app).edit().putString(KEY_LAST_PROBLEM, "").apply();
            Status s = mine != null ? mine : readCurrent(app);
            if (c.isEmpty() && r.code() == 0) {
                prefs(app).edit().putBoolean(KEY_CLEAR_OWED, false).apply();
            }
            if (!c.isEmpty() && choiceAfter(c, r.code()).isEmpty()) {
                // Undone by the script: follow the system again, and say why.
                prefs(app).edit().putString(KEY_CODE, "").putBoolean(KEY_CLEAR_OWED, false).apply();
                Log.w(TAG, "country| " + c + " disables AirDrop's channel; back to the system's code");
                if (tell && s != null) {
                    toast(app, s.sentence(c));
                }
            }
            // 30 (the framework refused) keeps the choice: nothing was changed on the phone, and
            // the page says the refusal from the status.
            Log.i(TAG, "country| " + what + " rc=" + r.code());
            return new Outcome(r.code(), null, s);
        } finally {
            APPLYING.set(false);
        }
    }

    /** Applies in a row that met the stack lock (rc 23), or the app's gate on a retry; any other answer resets it. */
    private static final java.util.concurrent.atomic.AtomicInteger BUSY_TRIES =
            new java.util.concurrent.atomic.AtomicInteger();
    /** One busy retry waits at a time. */
    private static final AtomicBoolean BUSY_RETRY = new AtomicBoolean(false);
    /** Busy retries before the next trigger (an app start, Wi-Fi on, a driver operation) has to do it. */
    static final int BUSY_TRIES_MAX = 6;
    /** The first busy retry's wait; each later one waits twice as long, up to ten times this. Tests shorten it. */
    static volatile long busyRetryUnitMs = 3_000L;

    /** The wait before busy retry {@code n} (1-based): 3, 6, 12, 24, 30, 30 s -- about as long as a driver swap takes, twice. */
    static long busyRetryDelayMs(int n, long unit) {
        return Math.min(10 * unit, unit << Math.min(Math.max(n, 1) - 1, 4));
    }

    /**
     * After the stack lock refused an apply: the same re-apply again, a little later, while the
     * tries last. Without it a choice refused for a busy moment -- and, at {@code undo-pending}, a
     * code left set that disables AirDrop's 5745 -- waited for the next app start or Wi-Fi on.
     */
    private static void retryWhileBusy(Context app) {
        int n = BUSY_TRIES.incrementAndGet();
        if (n > BUSY_TRIES_MAX) {
            BUSY_TRIES.set(0);
            Log.w(TAG, "country| the stack stayed busy through " + BUSY_TRIES_MAX
                    + " tries; the next app start, Wi-Fi on or driver operation applies it");
            return;
        }
        if (!BUSY_RETRY.compareAndSet(false, true)) {
            return;
        }
        long wait = busyRetryDelayMs(n, busyRetryUnitMs);
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException stop) {
                BUSY_RETRY.set(false);
                Thread.currentThread().interrupt();
                return;
            }
            BUSY_RETRY.set(false);
            reapplyNow(app, "the stack was busy, try " + n, true, true);
        });
    }

    private static void toast(Context app, String text) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show());
    }

    /**
     * Wi-Fi coming on is when the framework pushes a code it took while Wi-Fi was off to the
     * driver; the re-apply then checks it against 5745 (and undoes it if it disables it). Once,
     * from {@link com.oshare.airdrop.App#onCreate}; nothing happens while following the system.
     */
    public static void install(Context context) {
        Context app = context.getApplicationContext();
        android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, android.content.Intent intent) {
                int st = intent == null ? -1 : intent.getIntExtra(
                        android.net.wifi.WifiManager.EXTRA_WIFI_STATE, -1);
                if (st == android.net.wifi.WifiManager.WIFI_STATE_ENABLED && !chosen(app).isEmpty()) {
                    reapplySoon(app, "wifi on");
                }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(
                android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION);
        try {
            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } catch (RuntimeException fallback) {
            app.registerReceiver(receiver, filter);
        }
    }

    /**
     * After a boot, an app start, and every driver swap, restore or restart: put the chosen code
     * back if this boot does not have it yet (the framework forgets it at a reboot). "Follow the
     * system" does nothing, except the one clear it may still owe. In the background, waiting up
     * to a minute for a transfer or a stack operation to finish.
     */
    public static void reapplySoon(Context context, String why) {
        reapplySoon(context, why, false);
    }

    /**
     * {@code force}: set it again even when the last status says this boot has it -- after a
     * driver swap, restore or restart, which that status predates. Setting it again is harmless:
     * the framework takes the same code and pushes it to the driver once more.
     */
    /**
     * What a re-apply does (after an app start, a boot, a rebind, a stop, Wi-Fi on): null for
     * nothing, empty for the one clear still owed, else the code to set. Following the system
     * with nothing owed never touches the phone -- which is also where a code the script undid
     * (rc 31) leaves the choice. {@code current} is this boot's status or null; {@code force}
     * sets it again even when that status holds (after a driver swap the status predates).
     */
    static String reapplyAction(String want, boolean clearOwed, Status current, String boot, boolean force) {
        if (want.isEmpty()) {
            return clearOwed ? "" : null;
        }
        if (!force && current != null && current.holds(want, boot)) {
            return null;
        }
        return want;
    }

    public static void reapplySoon(Context context, String why, boolean force) {
        Context app = context.getApplicationContext();
        if (reapplyAction(chosen(app), prefs(app).getBoolean(KEY_CLEAR_OWED, false), null, "", true) == null) {
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> reapplyNow(app, why, force, false));
    }

    /**
     * The re-apply itself, on the calling (background) thread: up to a minute for a transfer or
     * the app's own driver operation to end, then whatever {@link #reapplyAction} says now.
     * {@code afterBusy}: a retry after the stack lock refused; the app's gate still closed then
     * counts as one more busy try instead of ending it.
     */
    private static void reapplyNow(Context app, String why, boolean force, boolean afterBusy) {
        try {
            for (int i = 0; i < 30; i++) {
                if (refusal(SendSession.busy() || Listener.transferring(), DriverSetup.busy()) == null) {
                    break;
                }
                Thread.sleep(2_000L);
            }
            String now = reapplyAction(chosen(app), prefs(app).getBoolean(KEY_CLEAR_OWED, false),
                    readCurrent(app), StackState.currentBoot(), force);
            if (now == null) {
                BUSY_TRIES.set(0);
                return;
            }
            Log.i(TAG, "country| re-applying " + (now.isEmpty() ? "clear" : now) + " (" + why + ")");
            Outcome o = apply(app, now, true);
            if (afterBusy && o.code == -1) {
                retryWhileBusy(app);
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (Throwable failed) {
            Log.w(TAG, "country| re-apply failed: " + failed);
        }
    }
}
