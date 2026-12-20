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
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 「6 GHz 频段」：可选地让我们的 qca 在加载时注册 6 GHz 频段。默认关，什么都不传，由系统的 Wi-Fi
 * 配置（OPLUS 的 ini 里 {@code BandCapability=3}：2.4 + 5 GHz）决定，和以前完全一样。
 *
 * <p>打开时，脚本给 qca 的 insmod 加 {@code passthru_band_capability=7}（2.4 + 5 + 6 GHz），前提是
 * 这个驱动包的 qca 有这个参数（见 {@code awdl-stack.sh} 的 {@code band_choice}）。只在加载时生效，
 * 所以改了要把驱动卸下再装上（{@link #reload}，和功能页上人点卸载、安装是同一条路）。选择写在
 * {@code files/wifi-band-6ghz}；脚本每次能读到 App 的文件时把它抄进自己的 state 和开机模块的
 * state，开机自动加载（首次解锁前）读的是那一份。
 *
 * <p>状态（{@link #sentence}）建立在国家码的状态上：那里已经数着驱动列出、放开了多少个 6 GHz 信道；
 * 加载时脚本另写一行 {@code files/band-state}，说这次传了没有、为什么、驱动最后用的是什么。
 */
public final class SixGhz {

    private static final String TAG = "OPAirDrop";
    private static final String PREFERENCES = "opairdrop";
    static final String KEY_ON = "wifi.band6";
    static final String KEY_CONFIRMED = "wifi.band6.confirmed";
    /** The file the script reads (awdl-stack.sh BAND_FILE). */
    public static final String CHOICE_FILE = "wifi-band-6ghz";
    /** The line the script publishes after each load (BAND_STATE_FILE). */
    static final String STATE_FILE = "band-state";

    private SixGhz() {}

    // ------------------------------------------------------------------ the choice

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ON, false);
    }

    public static boolean confirmed(Context context) {
        return prefs(context).getBoolean(KEY_CONFIRMED, false);
    }

    public static void setConfirmed(Context context) {
        prefs(context).edit().putBoolean(KEY_CONFIRMED, true).apply();
    }

    /** Stores the choice and writes the file the script reads. Takes effect at the next driver load. */
    public static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ON, on).apply();
        publish(context);
    }

    /**
     * Writes {@code files/wifi-band-6ghz} from the stored choice (at every change, and once per app
     * start, so that the file and the setting cannot drift). {@code on} or {@code off}.
     */
    public static void publish(Context context) {
        Context app = context.getApplicationContext();
        File f = new File(app.getFilesDir(), CHOICE_FILE);
        File tmp = new File(app.getFilesDir(), CHOICE_FILE + ".new");
        String line = (enabled(app) ? "on" : "off") + "\n";
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "band| could not write " + f + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ what the last load took

    /** {@code files/band-state}, one line: {@code band choice=on passed=7 why=on param=7 final=7 six_ghz=on boot=4f1c}. */
    public static final class Loaded {
        public final String choice;
        /** The bitmap passed at the load, or {@code none}. */
        public final String passed;
        /** {@code off}, {@code no-param} (this qca has no such option) or {@code on}. */
        public final String why;
        /** What the loaded qca's parameter reads ({@code absent} on an older module). */
        public final String param;
        /**
         * Whether that pack's qca has the option at all ({@code yes}/{@code no}), asked at every
         * load whatever the choice; {@code ?} on a line written before the script said it.
         */
        public final String option;
        public final String boot;

        private Loaded(java.util.Map<String, String> f) {
            choice = f.getOrDefault("choice", "off");
            passed = f.getOrDefault("passed", "none");
            why = f.getOrDefault("why", "off");
            param = f.getOrDefault("param", "absent");
            option = f.getOrDefault("option", "?");
            boot = f.getOrDefault("boot", "");
        }

        /** Null for anything that is not such a line. */
        public static Loaded parse(String line) {
            if (line == null || !line.trim().startsWith("band ")) {
                return null;
            }
            java.util.Map<String, String> f = new java.util.HashMap<>();
            for (String word : line.trim().substring(5).split("\\s+")) {
                int eq = word.indexOf('=');
                if (eq > 0) {
                    f.put(word.substring(0, eq), word.substring(eq + 1));
                }
            }
            return f.containsKey("passed") ? new Loaded(f) : null;
        }

        boolean passed() {
            return !"none".equals(passed);
        }
    }

    /** This boot's band-state, or null (none yet, or an earlier boot's). */
    public static Loaded readLoaded(Context context) {
        Loaded l = readLastLoaded(context);
        String boot = StackState.currentBoot();
        return l != null && !boot.isEmpty() && boot.equalsIgnoreCase(l.boot) ? l : null;
    }

    /** The last band-state written, of any boot, or null. */
    static Loaded readLastLoaded(Context context) {
        File f = new File(context.getApplicationContext().getFilesDir(), STATE_FILE);
        if (!f.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            return n <= 0 ? null : Loaded.parse(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Whether the page offers the setting: only when the qca of the pack last loaded has the
     * option (band-state's {@code option=yes}, of any boot -- the pack does not change with a
     * reboot, and the next load says it again). With a module that lacks it, or before any load
     * said, there is no row at all rather than a row answered "this driver build has no such
     * option".
     */
    public static boolean offered(Context context) {
        return offered(readLastLoaded(context));
    }

    static boolean offered(Loaded last) {
        return last != null && "yes".equals(last.option);
    }

    // ------------------------------------------------------------------ the status

    /**
     * The first failed wake of this boot, when the driver refused it for the station's links: the
     * reason the script kept in {@code files/wake-fail-first} (note_wake_failure keeps the first
     * failure of a boot and drops it once a wake works), if it is marked {@code coex-refused}.
     * Null otherwise -- also when an earlier failure of another kind holds the slip.
     */
    public static String readWakeRefusal(Context context) {
        File f = new File(context.getApplicationContext().getFilesDir(), AwdlPower.WAKE_FAIL_FILE);
        if (!f.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1024];
            int n = in.read(buf);
            return n <= 0 ? null : wakeRefusal(new String(buf, 0, n, StandardCharsets.UTF_8), StackState.currentBoot());
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** The refusal said to the person: the 5 + 6 GHz multi-link case by name, any other by its links. */
    static String conflictWords(String refusal) {
        if (refusal != null && refusal.contains("multi-link (5 GHz + 6 GHz)")) {
            return L10n.tr(
                    "Wi-Fi 多链路（5 GHz + 6 GHz）和隔空投送的信道冲突：两条链路都在用时隔空投送唤醒不了",
                    "Wi-Fi 多鏈路（5 GHz + 6 GHz）與 AirDrop 的頻道衝突：兩條鏈路都在用時 AirDrop 無法喚醒",
                    "Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel: AirDrop cannot wake while both links are active",
                    "Wi-Fi のマルチリンク（5 GHz + 6 GHz）が AirDrop のチャンネルと競合します。両方のリンクが使用中の間は AirDrop を起動できません",
                    "Wi-Fi 멀티링크(5GHz + 6GHz)가 AirDrop 채널과 충돌합니다. 두 링크가 모두 활성인 동안에는 AirDrop을 깨울 수 없습니다");
        }
        return L10n.tr(
                "Wi-Fi 连接的链路和隔空投送的信道冲突，隔空投送这次没有唤醒",
                "Wi-Fi 連線的鏈路與 AirDrop 的頻道衝突，AirDrop 這次沒有喚醒",
                "the Wi-Fi connection's links conflict with AirDrop's channel; AirDrop did not wake",
                "Wi-Fi 接続のリンクが AirDrop のチャンネルと競合し、AirDrop は起動しませんでした",
                "Wi-Fi 연결의 링크가 AirDrop 채널과 충돌하여 AirDrop이 깨어나지 않았습니다");
    }

    /** The head of a wake-fail-first slip of {@code boot}, if its reason is a coex refusal; else null. */
    static String wakeRefusal(String slip, String boot) {
        String slipBoot = null;
        String reason = null;
        for (String line : slip.split("\n")) {
            if (line.startsWith("---")) {
                break;
            }
            if (line.startsWith("boot=")) {
                slipBoot = line.substring(5).trim();
            } else if (line.startsWith("reason=")) {
                reason = line.substring(7).trim();
            }
        }
        if (reason == null || !reason.contains("coex-refused") || boot == null || boot.isEmpty()
                || !boot.equalsIgnoreCase(slipBoot)) {
            return null;
        }
        return reason;
    }

    /** Which of the page's sentences the setting is in. */
    enum Shape {
        /** Off: nothing passed, the system's Wi-Fi configuration decides. */
        OFF,
        /** Off, but the driver loaded before the change has 6 GHz on until the next load. */
        OFF_NEXT_LOAD,
        /** On, and the driver loaded with it gives N usable channels. */
        USABLE,
        /** On, but this driver build has no such option (nothing could be passed). */
        NO_OPTION,
        /** On, and the driver loaded before the change: it applies at the next load. */
        NEXT_LOAD,
        /** On, but the driver lists no 6 GHz band: no option in this build, or the firmware reports none. */
        NO_BAND,
        /** On, the band is there, and every channel of it is disabled under the current country. */
        ALL_DISABLED,
        /** On; no status of this boot yet (the driver has not loaded since). */
        UNKNOWN,
        /**
         * On, and AirDrop's last wake was refused for the station's links: a Wi-Fi multi-link
         * connection with a 5 GHz (not 149) and a 6 GHz link both active (the script's
         * {@code coex-refused}, until the driver's link handling is in).
         */
        LINK_CONFLICT
    }

    static Shape shape(boolean on, WifiCountry.Status country, Loaded loaded) {
        return shape(on, country, loaded, null);
    }

    /** {@code wakeRefusal}: this boot's failed wake, when the driver refused it for the station's links. */
    static Shape shape(boolean on, WifiCountry.Status country, Loaded loaded, String wakeRefusal) {
        if (wakeRefusal != null) {
            // Said whatever the switch says: a phone whose ini has 6 GHz joins such a network too.
            return Shape.LINK_CONFLICT;
        }
        if (!on) {
            return loaded != null && loaded.passed() ? Shape.OFF_NEXT_LOAD : Shape.OFF;
        }
        if (loaded != null && !loaded.passed()) {
            return "no-param".equals(loaded.why) ? Shape.NO_OPTION : Shape.NEXT_LOAD;
        }
        if (country == null) {
            return Shape.UNKNOWN;
        }
        if (country.sixGhzListed == 0) {
            return Shape.NO_BAND;
        }
        return country.sixGhz > 0 ? Shape.USABLE : Shape.ALL_DISABLED;
    }

    /** The band is there and the country disables all of it: the page points at the country setting. */
    public static boolean pointsAtCountry(boolean on, WifiCountry.Status country, Loaded loaded) {
        return shape(on, country, loaded) == Shape.ALL_DISABLED;
    }

    /** The row's sentence: what the setting does now, said as it is. */
    public static String sentence(boolean on, WifiCountry.Status country, Loaded loaded) {
        return sentence(on, country, loaded, null);
    }

    public static String sentence(boolean on, WifiCountry.Status country, Loaded loaded, String wakeRefusal) {
        switch (shape(on, country, loaded, wakeRefusal)) {
            case LINK_CONFLICT:
                return (on ? L10n.tr("开，但 ", "開，但 ", "On, but ", "オンですが、", "켜짐이지만 ")
                        : L10n.tr("关，但 ", "關，但 ", "Off, but ", "オフですが、", "꺼짐이지만 "))
                        + conflictWords(wakeRefusal);
            case OFF:
                return L10n.tr(
                        "关：不改动，由系统的 Wi-Fi 配置决定",
                        "關：不改動，由系統的 Wi-Fi 設定決定",
                        "Off: nothing is changed; the system's Wi-Fi configuration decides",
                        "オフ：変更せず、システムの Wi-Fi 設定に従います",
                        "꺼짐: 변경하지 않으며 시스템 Wi-Fi 구성을 따릅니다");
            case OFF_NEXT_LOAD:
                return L10n.tr(
                        "关：下次装驱动时生效（现在的驱动是打开时装的，6 GHz 仍在）",
                        "關：下次安裝驅動時生效（目前的驅動是開啟時安裝的，6 GHz 仍在）",
                        "Off: takes effect the next time the driver is installed (the current one was loaded with 6 GHz on)",
                        "オフ：次にドライバをインストールしたときに有効になります（現在のドライバは 6 GHz オンで読み込まれています）",
                        "꺼짐: 다음에 드라이버를 설치할 때 적용됩니다(현재 드라이버는 6GHz 켜짐으로 로드됨)");
            case USABLE:
                if ("inactive".equals(country.sta6)) {
                    return L10n.fmt(
                            "开：6 GHz 可用 %d 个信道；Wi-Fi 的 6 GHz 链路已连接，但隔空投送醒着时没有在用",
                            "開：6 GHz 可用 %d 個頻道；Wi-Fi 的 6 GHz 鏈路已連線，但 AirDrop 醒著時沒有在用",
                            "On: %d 6 GHz channels usable; Wi-Fi's 6 GHz link is connected but unused while AirDrop is awake",
                            "オン：6 GHz のチャンネル %d 個が使用可能。Wi-Fi の 6 GHz リンクは接続済みですが、AirDrop の起動中は使われていません",
                            "켜짐: 6GHz 채널 %d개 사용 가능. Wi-Fi 6GHz 링크는 연결되어 있지만 AirDrop이 깨어 있는 동안에는 사용되지 않습니다",
                            country.sixGhz);
                }
                return L10n.fmt(
                        "开：6 GHz 可用 %d 个信道",
                        "開：6 GHz 可用 %d 個頻道",
                        "On: %d 6 GHz channels usable",
                        "オン：6 GHz のチャンネル %d 個が使用可能",
                        "켜짐: 6GHz 채널 %d개 사용 가능",
                        country.sixGhz);
            case NO_OPTION:
                return L10n.tr(
                        "开，但这个驱动版本没有这个选项，没能打开 6 GHz",
                        "開，但這個驅動版本沒有這個選項，未能開啟 6 GHz",
                        "On, but this driver build has no such option; 6 GHz could not be turned on",
                        "オンですが、このドライバのビルドにはこのオプションがなく、6 GHz を有効にできませんでした",
                        "켜짐이지만 이 드라이버 빌드에는 이 옵션이 없어 6GHz를 켤 수 없었습니다");
            case NEXT_LOAD:
                return L10n.tr(
                        "开：下次装驱动时生效（现在的驱动是改之前装的）",
                        "開：下次安裝驅動時生效（目前的驅動是更改前安裝的）",
                        "On: takes effect the next time the driver is installed (the current one was loaded before the change)",
                        "オン：次にドライバをインストールしたときに有効になります（現在のドライバは変更前に読み込まれたもの）",
                        "켜짐: 다음에 드라이버를 설치할 때 적용됩니다(현재 드라이버는 변경 전에 로드됨)");
            case NO_BAND:
                return L10n.tr(
                        "开，但驱动没有 6 GHz 频段（这个驱动版本没有这个选项，或固件报告没有）",
                        "開，但驅動沒有 6 GHz 頻段（這個驅動版本沒有這個選項，或韌體回報沒有）",
                        "On, but the driver has no 6 GHz band (this driver build lacks the option, or the firmware reports none)",
                        "オンですが、ドライバに 6 GHz 帯がありません（このビルドにオプションがないか、ファームウェアが報告していません）",
                        "켜짐이지만 드라이버에 6GHz 대역이 없습니다(이 빌드에 옵션이 없거나 펌웨어가 보고하지 않음)");
            case ALL_DISABLED:
                return L10n.fmt(
                        "开，6 GHz 频段在，但国家码 %s 下所有信道都被禁用（见上面的「Wi-Fi 国家码」）",
                        "開，6 GHz 頻段在，但國家碼 %s 下所有頻道都被停用（見上方的「Wi-Fi 國家碼」）",
                        "On, and the band is there, but every channel is disabled under country %s (see the Wi-Fi country code setting)",
                        "オンで 6 GHz 帯はありますが、国コード %s ではすべてのチャンネルが無効です（「Wi-Fi 国コード」を参照）",
                        "켜짐이며 6GHz 대역은 있지만 국가 코드 %s에서 모든 채널이 비활성화되어 있습니다('Wi-Fi 국가 코드' 참고)",
                        country.effective);
            default:
                return L10n.tr(
                        "开：驱动装上之后才知道状态",
                        "開：驅動安裝之後才知道狀態",
                        "On: the status is known once the driver is installed",
                        "オン：ドライバをインストールすると状態がわかります",
                        "켜짐: 드라이버를 설치하면 상태를 알 수 있습니다");
        }
    }

    /**
     * The diagnostics' "6 GHz 频段" line. An automatic report ({@code forReport}) carries only on/off
     * and the channel count; the exported bundle also what was passed and why, and the country.
     */
    public static String diagnosticsLine(boolean on, WifiCountry.Status country, Loaded loaded, boolean forReport) {
        return diagnosticsLine(on, country, loaded, null, forReport);
    }

    public static String diagnosticsLine(boolean on, WifiCountry.Status country, Loaded loaded, String wakeRefusal,
                                         boolean forReport) {
        String count = country == null ? "?" : String.valueOf(country.sixGhz);
        if (forReport) {
            return (on ? "on" : "off") + " six_ghz=" + count;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("setting=").append(on ? "on" : "off").append(" shape=")
                .append(shape(on, country, loaded, wakeRefusal).name().toLowerCase(java.util.Locale.ROOT));
        if (loaded != null) {
            sb.append(" passed=").append(loaded.passed).append(" why=").append(loaded.why)
                    .append(" param=").append(loaded.param);
        } else {
            sb.append(" load=none-this-boot");
        }
        if (country != null) {
            sb.append(" six_ghz=").append(country.sixGhz).append('/').append(country.sixGhzListed)
                    .append(" country=").append(country.effective).append(" sta6=").append(country.sta6);
        } else {
            sb.append(" six_ghz=?");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ the reload a change needs

    /** One step of the reload: the page's stop, or its install. */
    interface Step {
        DriverSetup.Result run();
    }

    /** What a reload did and the one sentence for it. */
    public static final class Reload {
        /** The stop's answer, or null when nothing ran (refused before it). */
        public final DriverSetup.Result stop;
        /** The install's answer, or null when it did not run (the stop did not go through). */
        public final DriverSetup.Result start;
        public final String said;
        public final boolean done;

        Reload(DriverSetup.Result stop, DriverSetup.Result start, String said, boolean done) {
            this.stop = stop;
            this.start = start;
            this.said = said;
            this.done = done;
        }
    }

    /**
     * The person's flow for a change, after they said yes: not during a transfer or another stack
     * operation (the country setting's rule), then the stop, then -- only when the stop went
     * through -- the install. A refused answer is said as what it is ({@link
     * DriverSetup.Result#subtitle}: busy lock, frames still out, a driver that could not stop, no
     * root), and the choice, already stored, applies at the next load. Blocking (su): never on the
     * main thread.
     */
    public static Reload reload(Context app, String name) {
        return reload(app, () -> DriverSetup.run("stop", app), () -> DriverSetup.boot(app, name));
    }

    static Reload reload(Context app, Step stop, Step start) {
        String no = WifiCountry.refusal(SendSession.busy() || Listener.transferring(), DriverSetup.busy());
        if (no != null) {
            return new Reload(null, null, no + " " + appliesLater(), false);
        }
        DriverSetup.Result s = stop.run();
        Log.i(TAG, "band| reload: stop rc=" + s.code() + (s.problem().isEmpty() ? "" : " problem=" + s.problem()));
        if (!s.problem().isEmpty() || s.code() != 0) {
            return new Reload(s, null, s.subtitle() + " " + appliesLater(), false);
        }
        DriverSetup.Result b = start.run();
        Log.i(TAG, "band| reload: install rc=" + b.code() + (b.problem().isEmpty() ? "" : " problem=" + b.problem()));
        if (!b.problem().isEmpty() || b.code() != 0 || !b.state().up()) {
            return new Reload(s, b, b.subtitle(), false);
        }
        return new Reload(s, b, L10n.tr("驱动已重新装好", "驅動已重新安裝", "The driver was reloaded",
                "ドライバを再読み込みしました", "드라이버를 다시 로드했습니다"), true);
    }

    private static String appliesLater() {
        return L10n.tr("（6 GHz 设置已保存，下次装驱动时生效）", "（6 GHz 設定已儲存，下次安裝驅動時生效）",
                "(the 6 GHz setting is saved and applies the next time the driver is installed)",
                "（6 GHz の設定は保存済みで、次にドライバをインストールしたときに有効になります）",
                "(6GHz 설정은 저장되었으며 다음 드라이버 설치 때 적용됩니다)");
    }
}
