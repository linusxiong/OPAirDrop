package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.StackState;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「Wi-Fi 国家码」：只读。隔空投送只在 149 信道（5745 MHz）上跑，这个信道能不能用由手机 Wi-Fi 的
 * 国家码决定，所以本应用读它、说它；设国家码（和打开 6 GHz）不是本应用的事，是手机 Wi-Fi 配置的
 * 事，也不是驱动的事。
 *
 * <p>脚本的 {@code country status} 把读回的结果写进 {@code files/country-state}：框架和驱动各自的
 * 国家码、驱动列出和放开的 6 GHz 信道、5745 MHz 在这个国家码下的状态。功能页那一行在 5745
 * 不能用时直说：那时隔空投送无法工作。
 *
 * <p>本应用的测试版能自己设国家码。这一版第一次启动时，测试版存下的选择清一次——只清本应用在本次
 * 开机设的（{@code country clear}），然后忘掉（{@link #forgetTestBuildChoice}）。
 */
public final class WifiCountry {

    private static final String TAG = "OPAirDrop";
    private static final String PREFERENCES = "opairdrop";
    /** A test build's stored choice, its confirmation, its owed clear and its last problem. */
    static final String[] TEST_BUILD_KEYS = {
            "wifi.country", "wifi.country.confirmed", "wifi.country.clear_owed", "wifi.country.last_problem"};
    static final String STATE_FILE = "country-state";
    /** How old the status may be before the page asks the script again. */
    static final long STATUS_MAX_AGE_S = 60;

    private static final AtomicBoolean REFRESHING = new AtomicBoolean(false);
    /** Why the last read through su gave no status (root refused, no answer), or empty. */
    private static volatile String unreadable = "";

    private WifiCountry() {}

    // ------------------------------------------------------------------ pure

    /** One {@code country ...} line of the script, parsed. */
    public static final class Status {
        public final String effective;
        public final String framework;
        public final String driver;
        /** {@code ours} when this boot's code is one a test build of this app set, else {@code system}. */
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
        /** When the script read it, epoch seconds; 0 when the line does not say. */
        public final long at;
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
            at = number(f.get("at"));
            sta6 = f.getOrDefault("sta6", "none");
        }

        /**
         * The status this run of the script printed ({@code COUNTRY country ...}, its last), or
         * null. The same line the script publishes as {@code files/country-state}, but of this
         * run for certain.
         */
        static Status fromLines(java.util.List<String> lines) {
            return parse(statusLine(lines));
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

        /** Whether AirDrop can run under this code: 5745 MHz neither disabled nor passive-only. */
        public boolean airdropChannelUsable() {
            return "ok".equals(awdl5745);
        }

        /**
         * The page's read-only line: the code in effect, and whether AirDrop's channel 149
         * (5745 MHz) is usable under it -- said plainly when it is not, since AirDrop cannot work
         * then. However the code was set -- the phone's Wi-Fi configuration -- this app does not change it.
         */
        public String sentence() {
            switch (awdl5745) {
                case "disabled":
                    return L10n.fmt(
                            "国家码 %s：隔空投送使用的 149 信道（5745 MHz）在这个国家码下被禁用，隔空投送无法工作",
                            "國家碼 %s：AirDrop 使用的 149 頻道（5745 MHz）在這個國家碼下被停用，AirDrop 無法運作",
                            "Country %s: AirDrop's channel 149 (5745 MHz) is disabled under this code, so AirDrop cannot work",
                            "国コード %s：この国コードでは AirDrop が使うチャンネル 149（5745 MHz）が無効なため、AirDrop は動作できません",
                            "국가 코드 %s: 이 국가 코드에서는 AirDrop이 쓰는 채널 149(5745 MHz)가 비활성화되어 AirDrop이 작동할 수 없습니다",
                            effective);
                case "noir":
                    return L10n.fmt(
                            "国家码 %s：隔空投送使用的 149 信道（5745 MHz）在这个国家码下只允许被动接收（no-IR），隔空投送无法工作",
                            "國家碼 %s：AirDrop 使用的 149 頻道（5745 MHz）在這個國家碼下只允許被動接收（no-IR），AirDrop 無法運作",
                            "Country %s: AirDrop's channel 149 (5745 MHz) is passive-only (no-IR) under this code, so AirDrop cannot work",
                            "国コード %s：この国コードでは AirDrop が使うチャンネル 149（5745 MHz）が受信のみ（no-IR）のため、AirDrop は動作できません",
                            "국가 코드 %s: 이 국가 코드에서는 AirDrop이 쓰는 채널 149(5745 MHz)가 수신 전용(no-IR)이라 AirDrop이 작동할 수 없습니다",
                            effective);
                case "ok":
                    return L10n.fmt(
                            "国家码 %s：隔空投送使用的 149 信道（5745 MHz）可用",
                            "國家碼 %s：AirDrop 使用的 149 頻道（5745 MHz）可用",
                            "Country %s: AirDrop's channel 149 (5745 MHz) is usable",
                            "国コード %s：AirDrop が使うチャンネル 149（5745 MHz）は使用可能",
                            "국가 코드 %s: AirDrop이 쓰는 채널 149(5745 MHz) 사용 가능",
                            effective);
                default:
                    return L10n.fmt(
                            "国家码 %s（隔空投送的 149 信道是否可用未知）",
                            "國家碼 %s（AirDrop 的 149 頻道是否可用未知）",
                            "Country %s (whether AirDrop's channel 149 is usable is unknown)",
                            "国コード %s（AirDrop のチャンネル 149 が使えるかは不明）",
                            "국가 코드 %s(AirDrop 채널 149 사용 가능 여부 알 수 없음)",
                            effective);
            }
        }
    }

    /**
     * The diagnostics' "Wi-Fi 国家码" line. The exported bundle ({@code forReport} false) has the
     * codes; an automatic report never a code -- where the phone is -- only 5745's state, the
     * 6 GHz channels and whether the code is a test build's.
     */
    public static String diagnosticsLine(Status st, boolean forReport) {
        if (st == null) {
            return "status=none-this-boot";
        }
        String six = " six_ghz=" + st.sixGhz + "/" + st.sixGhzListed + " (no-IR " + st.sixGhzNoIr + ")";
        if (forReport) {
            return "source=" + st.source + six + " awdl_5745=" + st.awdl5745 + " step=" + st.step;
        }
        return "effective=" + st.effective + " framework=" + st.framework + " driver=" + st.driver
                + " source=" + st.source + six + " awdl_5745=" + st.awdl5745 + " step=" + st.step
                + " boot=" + st.boot;
    }

    /** The last {@code COUNTRY country ...} line of a run, without its {@code COUNTRY }, or null. */
    static String statusLine(java.util.List<String> lines) {
        if (lines == null) {
            return null;
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            String l = lines.get(i);
            if (l != null && l.startsWith("COUNTRY country ")) {
                return l.substring("COUNTRY ".length()).trim();
            }
        }
        return null;
    }

    private static int number(String word) {
        if (word == null) {
            return 0;
        }
        try {
            return (int) Math.max(0, Math.min(Integer.MAX_VALUE, Long.parseLong(word)));
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    /** Whether {@code s} needs reading again at {@code nowS}: none of this boot, or older than a minute. */
    static boolean stale(Status s, long nowS) {
        return s == null || s.at <= 0 || nowS - s.at > STATUS_MAX_AGE_S;
    }

    // ------------------------------------------------------------------ the phone

    /**
     * The status of this boot, or null: one from an earlier boot says nothing about now, so it is
     * never shown as the current one.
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

    /**
     * The status this run printed, kept as {@code files/country-state}: the script publishes the
     * same line there, but a publish it could not make (the app's directory not reachable for it)
     * must not leave the page with the previous one.
     */
    static void keep(Context app, DriverSetup.Result r) {
        String line = r == null ? null : statusLine(r.lines());
        if (Status.parse(line) == null) {
            return;
        }
        File dir = app.getFilesDir();
        File tmp = new File(dir, STATE_FILE + ".app");
        try {
            java.nio.file.Files.write(tmp.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.move(tmp.toPath(), new File(dir, STATE_FILE).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException unwritable) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /**
     * Whether the page may read the status through su now: only once the app knows root is
     * granted (RootInfo's probe, which the home page runs once and caches). Opening the page
     * must not raise the root manager's prompt on a phone where root was never granted.
     */
    static boolean mayReadThroughSu(boolean rootChecked, boolean rootGranted) {
        return rootChecked && rootGranted;
    }

    /**
     * The page's line: the status of this boot when there is one; else why there is none -- root
     * not granted (or not known yet), or the read gave nothing -- and only while a read may still
     * come, "Reading…".
     */
    public static String pageLine(Status st, boolean rootChecked, boolean rootGranted, String unreadable) {
        if (st != null) {
            return st.sentence();
        }
        if (!rootChecked) {
            return L10n.tr("等 root 授权状态读到后再读国家码", "等 root 授權狀態讀到後再讀國家碼",
                    "The country code is read once root access is known", "root 権限の状態がわかってから国コードを読み取ります",
                    "root 권한 상태를 확인한 뒤 국가 코드를 읽습니다");
        }
        if (!rootGranted) {
            return L10n.tr("没有 root 授权，读不到国家码", "沒有 root 授權，讀不到國家碼",
                    "Without root access the country code cannot be read", "root 権限がないため国コードを読み取れません",
                    "root 권한이 없어 국가 코드를 읽을 수 없습니다");
        }
        if (unreadable != null && !unreadable.isEmpty()) {
            return L10n.fmt("读不到国家码：%s", "讀不到國家碼：%s", "Could not read the country code: %s",
                    "国コードを読み取れません：%s", "국가 코드를 읽을 수 없습니다: %s", unreadable);
        }
        return L10n.tr("正在读取…", "正在讀取…", "Reading…", "読み取り中…", "읽는 중…");
    }

    /** Why the last read gave no status, or empty: for the page's "could not read" line. */
    public static String unreadable() {
        return unreadable;
    }

    /** Why a run of {@code country status} gave no status line, or empty when it gave one. */
    static String whyUnread(DriverSetup.Result r) {
        if (r != null && Status.parse(statusLine(r.lines())) != null) {
            return "";
        }
        if (r == null) {
            return "no answer";
        }
        return r.problem().isEmpty() ? "no answer from the script (rc " + r.code() + ")" : r.problem();
    }

    /**
     * Reads the status again ({@code country status}, su) when this boot's is missing or older
     * than a minute, in the background, one at a time, and only when root is known to be granted
     * ({@link #mayReadThroughSu}); {@code done} runs after a read (on that thread). A read that
     * gives no status is said ({@link #unreadable}), so the page does not stay at "Reading…".
     */
    public static void refreshIfStale(Context context, Runnable done) {
        Context app = context.getApplicationContext();
        RootInfo.Snapshot root = RootInfo.get();
        if (!mayReadThroughSu(root.checked, root.granted)) {
            return;
        }
        if (!stale(readCurrent(app), System.currentTimeMillis() / 1000L) || !REFRESHING.compareAndSet(false, true)) {
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                DriverSetup.Result r = DriverSetup.country(app, "status");
                keep(app, r);
                unreadable = whyUnread(r);
                if (done != null) {
                    done.run();
                }
            } catch (Throwable failed) {
                unreadable = String.valueOf(failed);
                Log.w(TAG, "country| status not read: " + failed);
                if (done != null) {
                    done.run();
                }
            } finally {
                REFRESHING.set(false);
            }
        });
    }

    /**
     * A test build of this app could set a country code; this one does not. If that build left a
     * choice stored, it is cleared once -- {@code country clear} touches only a code this app set
     * in this boot (after a reboot the framework has forgotten it anyway) -- and the choice is
     * forgotten, whatever the answer. Off the main thread. True when there was one.
     */
    public static boolean forgetTestBuildChoice(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        boolean any = false;
        for (String key : TEST_BUILD_KEYS) {
            any |= prefs.contains(key);
        }
        if (!any) {
            return false;
        }
        boolean set = !prefs.getString(TEST_BUILD_KEYS[0], "").isEmpty() || prefs.getBoolean(TEST_BUILD_KEYS[2], false);
        if (set) {
            DriverSetup.Result r = DriverSetup.country(app, "clear");
            keep(app, r);
            Log.i(TAG, "country| a test build's choice: cleared once (rc=" + r.code() + "), forgotten");
        }
        SharedPreferences.Editor edit = prefs.edit();
        for (String key : TEST_BUILD_KEYS) {
            edit.remove(key);
        }
        edit.apply();
        return true;
    }
}
