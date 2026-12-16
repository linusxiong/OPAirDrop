package com.oshare.airdrop.crash;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一台还没有合用驱动包的 SM8850 手机，把维护者适配它要的东西自己报上来（GlitchTip），
 * 免得再找机主要截图。
 *
 * <p># 什么时候报
 *
 * <ul>
 *   <li>{@link #KIND_NO_PACK}：随包没有哪个包对得上这台机器的平台与内核——启动时 App 自己的
 *       候选检查就是空的（还没人按安装），或者脚本预检 {@code rc=22}；</li>
 *   <li>{@link #KIND_MISMATCH}：有候选，但没有一个通过 {@code awdld modcheck}（预检 {@code rc=21}）。</li>
 * </ul>
 * 只报 SM8850 / canoe（{@link #inScope}）；别的芯片本来就不是这个分支的事，不报。没 root、
 * 另一个驱动操作在跑、要求重启这些情况不走到这里（见 {@code CrashReporter.driverResult}）。
 *
 * <p># 报什么
 *
 * <p>基本字段不要 root：机型、ROM 版本号、Android 版本、{@code uname -r}、SoC 与平台名、随包的包和
 * 本机候选。root 已经授权过（{@link RootSurvey} 只在那时被调用，绝不为了上报弹授权框）时再加
 * {@code awdl-stack.sh survey} 的结果：Wi-Fi 的 PCI id、已加载的原厂 qca 模块与它的 qcacld 版本、
 * vermagic、原厂 {@code wonder.ko} 在不在、cnss2 导不导出 {@code cnss_set_vendor_wonder_priv_data}、
 * 每个包的比对结论（所有对不上与缺失的符号），以及接口表（{@code awdld abidump}：随包模块导入的
 * 每个符号在原厂模块里的 CRC，或 absent）。有了这张表，新编的包可以拿 {@code tools/abi-check.py}
 * 离线对这台机器验一遍。表不能截断（截掉一截就验不了），所以按 {@link #CHUNK} 切成几个附加字段。
 * 没有 root 时只发基本字段，并写明 {@code abi_table=missing}。
 *
 * <p>不发：序列号、IMEI、MAC、SSID、账号、设备名、对端名、文件名，也不带运行日志与面包屑，
 * 不补 {@code CrashReporter} 给别的事件补的现场。所有文本先过 {@link Scrub}。
 *
 * <p># 限流
 *
 * <p>同一个（ROM 版本号 + App 版本 + 随包的包集合）最多一条基本报告、一条完整报告，记在本地；
 * 先发了基本的，之后有了 root 还会补一条完整的。只有服务器收下才记为已发，发送失败下次再来。
 * 每天的总上限照旧（{@code CrashReporter} 的 transport 里扣）。
 *
 * <p>纯 Java，单测用假的 {@link Store}、{@link Transport}、{@link RootSurvey} 覆盖。
 */
public final class DeviceReport {

    public static final String KIND_NO_PACK = "no-pack";
    public static final String KIND_MISMATCH = "mismatch";

    /**
     * 一个附加字段放多少字符。整个事件 gzip 后才十几 KB，可 GlitchTip/Sentry 对单个字段的
     * 字符串有长度修剪，8 KB 在已知的上限以内；表大约 19 KB（665 个符号），切成 3 段。
     */
    static final int CHUNK = 8 * 1024;

    /** 结果，单测与日志用。 */
    public enum Outcome { OFF, OUT_OF_SCOPE, DUPLICATE, SENT_BASIC, SENT_FULL, FAILED }

    /** 不要 root 就能拿到的那些。 */
    public static final class Facts {
        public String manufacturer = "";
        public String brand = "";
        public String model = "";
        public String device = "";
        /** {@code ro.build.display.id}。 */
        public String build = "";
        public String android = "";
        public int sdk;
        /** {@code uname -r}。 */
        public String kernel = "";
        /** {@code Build.SOC_MODEL}。 */
        public String soc = "";
        /** {@code ro.board.platform}。 */
        public String board = "";
        public String appId = "";
        public String appVersion = "";
        public String appBuild = "";
        public String environment = "release";
        /** 随包的全部包 id。 */
        public List<String> packs = new ArrayList<>();
        /** 本机候选与档位，如 {@code op15-kmi6:compat op15-kmi6a17:compat}；没有为空串。 */
        public String candidates = "";
    }

    /** 本地记账：哪一档（{@code basic.<key>} / {@code full.<key>}）已经发出去了。 */
    public interface Store {
        /** 记下的值；没记过为 {@code null}。 */
        String get(String key);

        void put(String key, String value);
    }

    /** 发一条事件；只有服务器收下才返回 {@code true}。 */
    public interface Transport {
        boolean send(String eventJson);
    }

    /** 以 root 跑 {@code awdl-stack.sh survey}；跑不了返回 {@code null}。只在 root 已授权时调用。 */
    public interface RootSurvey {
        String run();
    }

    /**
     * The keys whose survey already ran in this process and gave no table (no awdld, a
     * failed abidump): not asked again until the next start, since every ask is a {@code su}.
     */
    private static final java.util.Set<String> SURVEY_GAVE_NO_TABLE = new java.util.HashSet<>();

    private DeviceReport() {}

    /**
     * 哪种装驱动的结果要报，报成哪一种：预检 {@code rc=21}（有候选，接口都对不上或无法确认）是
     * {@link #KIND_MISMATCH}，{@code rc=22}（没有合用的包）是 {@link #KIND_NO_PACK}；其余为
     * {@code null}。没 root、驱动操作在跑这类（{@code problem} 非空）与要求重启的
     * （{@code precondition}）都不报。
     */
    public static String kindForFailure(String problem, int rc, String stage) {
        if (problem != null && !problem.isEmpty()) {
            return null;
        }
        if ("precondition".equals(stage)) {
            return null;
        }
        return rc == 21 ? KIND_MISMATCH : rc == 22 ? KIND_NO_PACK : null;
    }

    /** 只管 SM8850 / canoe。 */
    public static boolean inScope(Facts f) {
        String soc = f.soc == null ? "" : f.soc.trim().toUpperCase(Locale.US);
        String board = f.board == null ? "" : f.board.trim().toLowerCase(Locale.US);
        return soc.startsWith("SM8850") || "canoe".equals(board);
    }

    private static final Pattern KMI = Pattern.compile("-(android\\d+-\\d+)\\b");

    /** {@code uname -r} 里的 KMI 代数（{@code android16-6}）；认不出时 {@code unknown}。 */
    public static String kmi(String uname) {
        Matcher m = KMI.matcher(uname == null ? "" : uname);
        return m.find() ? m.group(1) : "unknown";
    }

    /** 记账的键：ROM 版本号 + App 版本 + 随包的包集合，取摘要免得键太长。 */
    static String dedupKey(Facts f) {
        List<String> packs = new ArrayList<>(f.packs);
        Collections.sort(packs);
        String raw = f.build + "|" + f.appVersion + "(" + f.appBuild + ")|" + String.join(",", packs);
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format(Locale.US, "%02x", d[i] & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /** 上一条基本报告是哪一种（{@link #KIND_NO_PACK} 等）；没发过为 {@code null}。 */
    public static String basicKind(Facts f, Store store) {
        return store.get("basic." + dedupKey(f));
    }

    /**
     * 该报就报。{@code enabled} 是设置里的「崩溃报告」开关：关着时什么都不采、不发。
     * {@code rootGranted} 只说 root 此前是否已经授权过；是才调用 {@code survey}。
     * 阻塞（{@code survey} 与发送都可能要几秒），在后台线程调用。
     */
    public static synchronized Outcome maybeSend(boolean enabled, Facts f, String kind, String receipt,
            boolean rootGranted, RootSurvey survey, Store store, Transport transport, long nowMs) {
        if (!enabled) {
            return Outcome.OFF;
        }
        if (!inScope(f)) {
            return Outcome.OUT_OF_SCOPE;
        }
        String key = dedupKey(f);
        if (store.get("full." + key) != null) {
            return Outcome.DUPLICATE;
        }
        boolean basicSent = store.get("basic." + key) != null;
        String surveyText = null;
        if (rootGranted && survey != null && !(basicSent && SURVEY_GAVE_NO_TABLE.contains(key))) {
            surveyText = survey.run();
        }
        String table = abiTable(surveyText);
        if (surveyText != null && table.isEmpty()) {
            SURVEY_GAVE_NO_TABLE.add(key);
        }
        boolean full = !table.isEmpty();
        if (!full && basicSent) {
            return Outcome.DUPLICATE;
        }
        CrashEvent event = build(f, kind, receipt, surveyText, table, nowMs);
        if (!transport.send(event.toJson())) {
            return Outcome.FAILED;
        }
        store.put((full ? "full." : "basic.") + key, kind);
        return full ? Outcome.SENT_FULL : Outcome.SENT_BASIC;
    }

    /** 单测之间清掉进程内的记忆。 */
    static synchronized void resetForTest() {
        SURVEY_GAVE_NO_TABLE.clear();
    }

    /** {@code survey} 输出里的接口表：从 {@code ABIDUMP 1 } 那行到 {@code ABIDUMP end} 那行（含）。 */
    static String abiTable(String survey) {
        if (survey == null) {
            return "";
        }
        int start = survey.startsWith("ABIDUMP 1 ") ? 0 : survey.indexOf("\nABIDUMP 1 ");
        if (start < 0) {
            return "";
        }
        if (start > 0) {
            start++;
        }
        int end = survey.indexOf("\nABIDUMP end ", start);
        if (end < 0) {
            // A table without its end line is a cut one; send what there is, the checker
            // refuses it by its missing checksum instead of guessing.
            return survey.substring(start);
        }
        int eol = survey.indexOf('\n', end + 1);
        return survey.substring(start, eol < 0 ? survey.length() : eol + 1);
    }

    /** {@code survey} 去掉接口表之后的部分：设备的 Wi-Fi 情况与每个包的比对结论。 */
    static String surveyWithoutTable(String survey, String table) {
        if (survey == null) {
            return "";
        }
        if (table.isEmpty()) {
            return survey;
        }
        int at = survey.indexOf(table);
        return at < 0 ? survey : survey.substring(0, at) + survey.substring(at + table.length());
    }

    static CrashEvent build(Facts f, String kind, String receipt, String survey, String table, long nowMs) {
        CrashEvent.Env env = new CrashEvent.Env();
        env.appId = f.appId;
        env.appVersion = f.appVersion;
        env.dist = f.appBuild;
        env.release = f.appId + "@" + f.appVersion;
        env.environment = f.environment;
        env.osVersion = f.android;
        env.osBuild = f.build;
        env.kernel = f.kernel;
        env.manufacturer = f.manufacturer;
        env.brand = f.brand;
        env.model = f.model;
        env.device = f.device;
        String kmi = kmi(f.kernel);
        boolean full = !table.isEmpty();
        CrashEvent e = CrashEvent.message("device-unsupported",
                        "unsupported SM8850 phone: " + f.model + " " + kmi + " " + kind, nowMs, env)
                .level("warning");
        e.tag("fault", "device-unsupported")
                .tag("unsupported", kind)
                .tag("report", full ? "full" : "basic")
                .tag("abi_table", full ? "present" : "missing")
                .tag("model", f.model)
                .tag("kmi", kmi)
                .tag("rom", f.build)
                .tag("kernel", f.kernel)
                .tag("soc", f.soc)
                .tag("board", f.board);
        e.extraText("device", "manufacturer=" + f.manufacturer + " brand=" + f.brand
                + " model=" + f.model + " device=" + f.device + "\nbuild=" + f.build
                + " android=" + f.android + " sdk=" + f.sdk + "\nkernel=" + f.kernel
                + "\nsoc=" + f.soc + " board=" + f.board
                + "\npacks=" + String.join(",", f.packs)
                + "\ncandidates=" + (f.candidates.isEmpty() ? "none" : f.candidates), 4096);
        if (receipt != null && !receipt.isEmpty()) {
            e.extraText("receipt", receipt, 2048);
        }
        String rest = surveyWithoutTable(survey, table).trim();
        if (!rest.isEmpty()) {
            e.extraChunks("survey", rest + "\n", CHUNK);
        }
        if (full) {
            e.extraChunks("abi_table", table, CHUNK);
        } else {
            e.extraText("abi_table", survey == null ? "missing (no root)" : "missing (survey had no table)", 128);
        }
        e.fingerprint("device-unsupported", f.model, kmi, kind);
        return e;
    }
}
