package com.oshare.airdrop.net;

import android.content.Context;
import android.os.Build;

import com.oshare.airdrop.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 驱动包（driver pack）：一台手机该装哪一套内核模块。
 *
 * <p>每个包对应仓库里的 {@code kernel/packs/<id>/pack.json}，构建时由 {@code stageKernelAssets}
 * 生成两份描述：给 {@code awdl-stack.sh} 的 {@code assets/kernel/pack-<id>.env}，和给这里的
 * {@code assets/kernel/packs.tsv}（每包一行）。两边读的是同一份 JSON，挑包规则也相同：
 * 平台名（{@code ro.board.platform}）或 SoC 型号（{@code ro.soc.model}）命中其一、内核版本
 * 匹配包里的 glob，就是候选。机型（{@code ro.product.model}）只决定先后：写了本机机型的包
 * （{@link Tier#NAMED}）在前，其余（{@link Tier#COMPAT}，为别的机型编的）在后；两档里各自都是与
 * 原厂驱动同一 qcacld 版本的在前，其余按 id。兼容包要脚本预检时 {@code awdld modcheck} 明确说合用
 * 才装。开机自动加载只直接加载在本机型上实测过（{@code devices.verified}）的包，别的包（不论
 * 本机包还是兼容包）都要先在同一内核、同一系统版本上手动装成功过。详见 {@code docs/DRIVER-PACKS.md}。
 *
 * <p>新机型只需加一个包目录，不改这里的代码。
 */
public final class KernelPayload {
    private static final String TAG = "OPAirDrop";
    private static final String INDEX = "kernel/packs.tsv";

    private static volatile List<Pack> bundled;

    private KernelPayload() {}

    /** 包与本机机型的关系。 */
    public enum Tier {
        /** 包里写了本机机型：为这台机器编的。 */
        NAMED,
        /** 平台与内核对得上，却是为别的机型编的：要原厂模块逐个接口比对通过才装。 */
        COMPAT
    }

    /** {@code packs.tsv} 的一行。 */
    public static final class Pack {
        public final String id;
        public final List<String> boards;
        public final List<String> socModels;
        public final String kernelGlob;
        /**
         * {@code none}：原厂没有 wonder；{@code replace}：先卸原厂 wonder，退出时装回；
         * {@code auto}：有原厂 wonder 就按 replace 办，没有就不换，缺 cnss2 钩子时由包里的 provider 补上。
         */
        public final String factoryWonder;
        public final String qca;
        public final String wonder;
        public final String provider;
        public final String mac80211;
        public final String title;
        /** 为哪些机型（{@code ro.product.model}）编的；只决定先后，不拦人。 */
        public final List<String> models;
        /** 包里 qca 的 qcacld 版本（如 {@code 5.2.1.144V}）；可选，空表示没写。 */
        public final String driverVersion;
        /** 在哪些机型上实测过（{@code devices.verified}）；只对这个包、这个包的内核算数。 */
        public final List<String> verified;

        Pack(String id, List<String> boards, List<String> socModels, String kernelGlob,
                String factoryWonder, String qca, String wonder, String provider,
                String mac80211, String title) {
            this(id, boards, socModels, kernelGlob, factoryWonder, qca, wonder, provider,
                    mac80211, title, Collections.emptyList());
        }

        Pack(String id, List<String> boards, List<String> socModels, String kernelGlob,
                String factoryWonder, String qca, String wonder, String provider,
                String mac80211, String title, List<String> models) {
            this(id, boards, socModels, kernelGlob, factoryWonder, qca, wonder, provider,
                    mac80211, title, models, "", Collections.emptyList());
        }

        Pack(String id, List<String> boards, List<String> socModels, String kernelGlob,
                String factoryWonder, String qca, String wonder, String provider,
                String mac80211, String title, List<String> models, String driverVersion,
                List<String> verified) {
            this.id = id;
            this.boards = boards;
            this.socModels = socModels;
            this.kernelGlob = kernelGlob;
            this.factoryWonder = factoryWonder;
            this.qca = qca;
            this.wonder = wonder;
            this.provider = provider;
            this.mac80211 = mac80211;
            this.title = title;
            this.models = models;
            this.driverVersion = driverVersion == null ? "" : driverVersion;
            this.verified = verified == null ? Collections.<String>emptyList() : verified;
        }

        /** 本包要解到手机上的模块文件名。 */
        public Set<String> modules() {
            Set<String> out = new LinkedHashSet<>();
            for (String m : Arrays.asList(provider, qca, mac80211, wonder)) {
                if (!m.isEmpty()) {
                    out.add(m);
                }
            }
            return out;
        }

        /** 平台名（或 QTI soc_name）在 {@code boards} 里，或 SoC 型号以某个 {@code soc_model} 开头。 */
        public boolean platformMatches(String platform, String socName, String socModel) {
            String p = norm(platform);
            String sn = norm(socName);
            String sm = norm(socModel);
            for (String b : boards) {
                String nb = norm(b);
                if (!nb.isEmpty() && (nb.equals(p) || nb.equals(sn))) {
                    return true;
                }
            }
            for (String s : socModels) {
                String ns = norm(s);
                if (!ns.isEmpty() && sm.startsWith(ns)) {
                    return true;
                }
            }
            return false;
        }

        /** 内核版本是否匹配 {@code kernelGlob}；包里没写 glob 则不限。 */
        public boolean kernelMatches(String unameRelease) {
            if (kernelGlob.isEmpty()) {
                return true;
            }
            return unameRelease != null && globToRegex(kernelGlob).matcher(unameRelease.trim()).matches();
        }

        /**
         * 包是否写了这个机型（不分大小写，整串相等）。没写机型的包对谁都不算写了。
         * 15 和 15T 平台、芯片都一样，原厂 Wi-Fi 模块却不同：没写本机的包只能当兼容包试。
         */
        public boolean namesModel(String model) {
            String m = norm(model);
            if (m.isEmpty()) {
                return false;
            }
            for (String named : models) {
                if (norm(named).equals(m)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 这个机型是否在本包的 {@code devices.verified} 里：在真机上用这个包测过。只对本包算数
         * ——15T 在 {@code canoe} 里测过，不等于它在别的包（别的内核）上也测过。
         */
        public boolean verifiedFor(String model) {
            String m = norm(model);
            if (m.isEmpty()) {
                return false;
            }
            for (String v : verified) {
                if (norm(v).equals(m)) {
                    return true;
                }
            }
            return false;
        }

        /** 本包对这个机型是哪一档。 */
        public Tier tierFor(String model) {
            return namesModel(model) ? Tier.NAMED : Tier.COMPAT;
        }

        /** 包的 qcacld 版本是否就是 {@code version}（不分大小写）；任一方未知则否。 */
        boolean driverVersionIs(String version) {
            String v = norm(version);
            return !v.isEmpty() && norm(driverVersion).equals(v);
        }

        /** 给用户看的平台描述，例如 {@code SM8850 / canoe}。 */
        public String platformLabel() {
            List<String> parts = new ArrayList<>(socModels);
            parts.addAll(boards);
            return parts.isEmpty() ? id : String.join(" / ", parts);
        }
    }

    /** 解析 {@code packs.tsv}；空行与 {@code #} 开头的行忽略，列数不足的行丢弃。 */
    static List<Pack> parse(String tsv) {
        List<Pack> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String raw : tsv.split("\n")) {
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue;
            }
            String[] f = raw.split("\t", -1);
            if (f.length < 11 || f[0].isEmpty() || f[5].isEmpty() || f[6].isEmpty()) {
                continue;
            }
            out.add(new Pack(f[0], words(f[1]), words(f[2]), f[3].trim(),
                    f[4].trim().isEmpty() ? "none" : f[4].trim(), f[5].trim(), f[6].trim(),
                    f[7].trim(), f[8].trim(), f[10].trim(),
                    f.length > 11 ? words(f[11]) : Collections.emptyList(),
                    f.length > 12 ? f[12].trim() : "",
                    f.length > 13 ? words(f[13]) : Collections.emptyList()));
        }
        return out;
    }

    /** 第一个候选（见 {@link #candidates}）；没有则 {@code null}。 */
    static Pack select(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname) {
        List<Pack> all = candidates(packs, platform, socName, socModel, model, uname);
        return all.isEmpty() ? null : all.get(0);
    }

    /** 不知道机型时：所有候选都是兼容包。 */
    static Pack select(List<Pack> packs, String platform, String socName, String socModel, String uname) {
        return select(packs, platform, socName, socModel, "", uname);
    }

    /** 同下，不知道原厂驱动版本（App 读不到 /vendor_dlkm），兼容包按 id。 */
    static List<Pack> candidates(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname) {
        return candidates(packs, platform, socName, socModel, model, uname, "");
    }

    /**
     * 平台与内核都匹配的全部包，按脚本 {@code matching_packs} 的顺序分四组：写了本机机型、且
     * qcacld 版本与原厂驱动（{@code factoryDriverVersion}，未知时传空串）相同的；其余写了本机
     * 机型的；兼容包里版本相同的；其余兼容包。组内按 id。同一机型、同一 KMI 代数也可能有几个包（一加 15 的 16.0.10.601 与
     * ColorOS 17 在一个 cfg80211 CRC 上不同），哪个合用要由 {@code awdl-stack.sh} 预检时比对
     * 手机上已加载的原厂模块才知道，所以几个都要解到手机上。
     */
    static List<Pack> candidates(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname, String factoryDriverVersion) {
        List<Pack> namedSame = new ArrayList<>();
        List<Pack> named = new ArrayList<>();
        List<Pack> compatSame = new ArrayList<>();
        List<Pack> compat = new ArrayList<>();
        for (Pack p : sortedById(packs)) {
            if (!p.platformMatches(platform, socName, socModel) || !p.kernelMatches(uname)) {
                continue;
            }
            boolean same = p.driverVersionIs(factoryDriverVersion);
            if (p.namesModel(model)) {
                (same ? namedSame : named).add(p);
            } else {
                (same ? compatSame : compat).add(p);
            }
        }
        namedSame.addAll(named);
        namedSame.addAll(compatSame);
        namedSame.addAll(compat);
        return namedSame;
    }

    /** 平台匹配的包（不看内核与机型），用于区分“平台不支持”与“平台支持但内核没有包”。 */
    static List<Pack> platformCandidates(List<Pack> packs, String platform, String socName,
            String socModel) {
        List<Pack> out = new ArrayList<>();
        for (Pack p : sortedById(packs)) {
            if (p.platformMatches(platform, socName, socModel)) {
                out.add(p);
            }
        }
        return out;
    }

    private static List<Pack> sortedById(List<Pack> packs) {
        List<Pack> out = new ArrayList<>(packs);
        out.sort((a, b) -> a.id.compareTo(b.id));
        return out;
    }

    /** 本 APK 对这台机器的态度，首页「芯片」那一行据此说话。 */
    public enum Support {
        /** 没有哪个包是这个平台的：本版只适用于 SM8850。 */
        OTHER_PLATFORM,
        /** 平台对，这一代内核还没有包。 */
        NO_PACK_FOR_KERNEL,
        /** 有为本机机型编的包。 */
        SUPPORTED,
        /** 只有为别的机型编的包：可以试，安装前先和系统比对。 */
        COMPAT,
        /** 有候选包，但启动时以 root 比对过：没有一个和这个系统版本的原厂驱动接口对得上。 */
        MISMATCH
    }

    /** 同下，不知道比对结果。 */
    static Support support(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname) {
        return support(packs, platform, socName, socModel, model, uname, null);
    }

    /**
     * {@code fits}：启动时那次比对（{@link #rememberFit}）的结论，{@code false} 是候选全都对不上，
     * {@code null} 是没比对过。
     */
    static Support support(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname, Boolean fits) {
        if (platformCandidates(packs, platform, socName, socModel).isEmpty()) {
            return Support.OTHER_PLATFORM;
        }
        List<Pack> all = candidates(packs, platform, socName, socModel, model, uname);
        if (all.isEmpty()) {
            return Support.NO_PACK_FOR_KERNEL;
        }
        if (Boolean.FALSE.equals(fits)) {
            return Support.MISMATCH;
        }
        return all.get(0).namesModel(model) ? Support.SUPPORTED : Support.COMPAT;
    }

    /** 本机的 {@link Support}；不调用 {@code su}。 */
    public static Support supportForDevice(Context context) {
        return support(bundled(context), systemProperty("ro.board.platform"),
                systemProperty("ro.vendor.qti.soc_name"), Build.SOC_MODEL, Build.MODEL,
                System.getProperty("os.version", ""), rememberedFit(context));
    }

    private static final String FIT_PREFS = "driver_packs";
    private static final String KEY_FIT = "fit";

    /**
     * 比对结论对哪一种情形有效：ROM 版本号、App 版本与随包的包。换了任何一样都要重新比对
     * （与 {@code DeviceReport} 的记账键同样的三样）。
     */
    static String fitKey(String romBuild, int appVersionCode, List<Pack> packs) {
        List<String> ids = new ArrayList<>();
        for (Pack p : packs) {
            ids.add(p.id);
        }
        Collections.sort(ids);
        return romBuild + "|" + appVersionCode + "|" + String.join(",", ids);
    }

    private static String fitKey(Context context) {
        return fitKey(systemProperty("ro.build.display.id"), com.oshare.airdrop.BuildConfig.VERSION_CODE,
                bundled(context));
    }

    /** 记下启动时那次以 root 跑的比对（{@code awdl-stack.sh survey}）：有没有候选包对得上。 */
    public static void rememberFit(Context context, boolean fits) {
        context.getSharedPreferences(FIT_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_FIT, fitKey(context) + "\t" + (fits ? "fits" : "mismatch")).apply();
    }

    /** 当前情形下记过的比对结论；没比对过（或 ROM、App、包变了）为 {@code null}。 */
    public static Boolean rememberedFit(Context context) {
        String v = context.getSharedPreferences(FIT_PREFS, Context.MODE_PRIVATE).getString(KEY_FIT, "");
        int tab = v.lastIndexOf('\t');
        if (tab < 0 || !v.substring(0, tab).equals(fitKey(context))) {
            return null;
        }
        return "fits".equals(v.substring(tab + 1));
    }

    /** 首页「芯片」那一行：胶囊文字、副标题，以及胶囊该用的颜色档。 */
    public static final class ChipStatus {
        /** 胶囊颜色档：{@code ok} 绿、{@code warn} 橙、{@code bad} 红。 */
        public final String tone;
        public final String pill;
        public final String subtitle;

        ChipStatus(String tone, String pill, String subtitle) {
            this.tone = tone;
            this.pill = pill;
            this.subtitle = subtitle;
        }
    }

    /**
     * 五种情形各一句，五种语言（{@code L10n}）：不是 SM8850；是 SM8850 但这一代内核还没有包
     * （报出内核）；有本机机型的包；只有兼容包（可以试，装前先比对）；比对过、驱动和这个系统
     * 版本对不上。{@code soc} 是
     * {@link #socLabel()}，{@code uname} 是 {@code uname -r}。纯函数，单测直接覆盖。
     */
    public static ChipStatus chipStatus(Support support, String soc, String uname) {
        String shown = soc == null || soc.isEmpty()
                ? com.oshare.airdrop.L10n.tr("未知芯片", "未知晶片", "Unknown chip", "不明なチップ", "알 수 없는 칩")
                : soc;
        switch (support) {
            case SUPPORTED:
                return new ChipStatus("ok",
                        com.oshare.airdrop.L10n.tr("支持", "支援", "Supported", "対応", "지원"),
                        com.oshare.airdrop.L10n.fmt("%s · 随包驱动适用", "%s · 隨附驅動適用",
                                "%s · bundled driver fits", "%s · 同梱ドライバ対応",
                                "%s · 내장 드라이버 지원", shown));
            case COMPAT:
                return new ChipStatus("warn",
                        com.oshare.airdrop.L10n.tr("可尝试", "可嘗試", "Can try", "試用可", "시도 가능"),
                        com.oshare.airdrop.L10n.fmt(
                                "%s · 本机型未实测，安装前会先和系统逐项比对",
                                "%s · 本機型未實測，安裝前會先與系統逐項比對",
                                "%s · untested on this model; checked against the system before installing",
                                "%s · この機種は未検証。導入前にシステムと照合します",
                                "%s · 이 기종은 미검증, 설치 전에 시스템과 대조합니다", shown));
            case MISMATCH:
                return new ChipStatus("bad",
                        com.oshare.airdrop.L10n.tr("不适配", "不適配", "Doesn't fit", "不適合", "맞지 않음"),
                        com.oshare.airdrop.L10n.fmt(
                                "%s · 随包驱动和这个系统版本对不上，暂不支持",
                                "%s · 隨附驅動與此系統版本不相符，暫不支援",
                                "%s · the bundled drivers do not fit this system version yet",
                                "%s · 同梱ドライバがこのシステムバージョンに合いません（未対応）",
                                "%s · 내장 드라이버가 이 시스템 버전과 맞지 않습니다(미지원)", shown));
            case NO_PACK_FOR_KERNEL:
                return new ChipStatus("bad",
                        com.oshare.airdrop.L10n.tr("暂不支持", "暫不支援", "Not yet", "未対応", "아직 미지원"),
                        com.oshare.airdrop.L10n.fmt(
                                "%s · 内核 %s 暂未适配",
                                "%s · 核心 %s 尚未適配",
                                "%s · kernel %s is not supported yet",
                                "%s · カーネル %s は未対応です",
                                "%s · 커널 %s 은(는) 아직 지원되지 않습니다",
                                shown, kernelLabel(uname)));
            case OTHER_PLATFORM:
            default:
                return new ChipStatus("bad",
                        com.oshare.airdrop.L10n.tr("不支持", "不支援", "Unsupported", "非対応", "미지원"),
                        com.oshare.airdrop.L10n.fmt("%s · 本版只适用于 SM8850", "%s · 本版只適用於 SM8850",
                                "%s · this build is for SM8850 only", "%s · 本ビルドは SM8850 専用",
                                "%s · 이 빌드는 SM8850 전용", shown));
        }
    }

    /**
     * 内核的短写法，只留决定能不能装的部分：{@code 6.12.69-android16-6-g5fd…-4k} →
     * {@code 6.12-android16-6}。认不出时原样返回。
     */
    static String kernelLabel(String uname) {
        String u = uname == null ? "" : uname.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d+\\.\\d+)\\.\\d+-(android\\d+-\\d+)\\b.*").matcher(u);
        return m.matches() ? m.group(1) + "-" + m.group(2) : (u.isEmpty() ? "?" : u);
    }

    /**
     * 这个包是否已在这台机器的当前内核与系统版本上手动装成功过：脚本的 {@code record_install}
     * 写的 {@code files/manual-install}，一行 {@code pack=<id> kernel=<uname -r>
     * build=<ro.build.fingerprint>}。
     */
    static boolean installRecorded(String recordLine, String packId, String uname, String build) {
        if (recordLine == null || packId == null || packId.isEmpty()) {
            return false;
        }
        return recordLine.trim().equals(installLine(packId, uname, build));
    }

    /**
     * 开机自动加载能不能动手：某个候选包在本机型上实测过（{@link Pack#verifiedFor}），或者某个
     * 候选包已在当前内核与系统版本上手动装成功过（{@link #installRecorded}）。都没有时开机什么也
     * 不做，等人手动装一次——为本机型编了、却没实测过的包也一样。
     */
    static boolean autoloadAllowed(List<Pack> candidates, String model, String recordLine,
            String uname, String build) {
        for (Pack p : candidates) {
            if (p.verifiedFor(model) || installRecorded(recordLine, p.id, uname, build)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 开机自动加载可以加载的那几个包（{@link #autoloadAllowed} 的逐包版本），按候选顺序：开机模块的
     * payload 只放它们的模块。
     */
    static List<Pack> autoloadPacks(List<Pack> candidates, String model, String recordLine,
            String uname, String build) {
        List<Pack> out = new ArrayList<>();
        for (Pack p : candidates) {
            if (p.verifiedFor(model) || installRecorded(recordLine, p.id, uname, build)) {
                out.add(p);
            }
        }
        return out;
    }

    /** 本机的 {@link #autoloadPacks}；不调用 {@code su}。 */
    public static List<Pack> autoloadPacksForDevice(Context context) {
        return autoloadPacks(candidatesForDevice(context), Build.MODEL, installRecord(context),
                System.getProperty("os.version", ""), buildId());
    }

    /** 脚本 {@code record_install} 给 App 留的那一行（{@code files/manual-install}）；没有为空串。 */
    private static String installRecord(Context context) {
        java.io.File f = new java.io.File(context.getFilesDir(), "manual-install");
        if (!f.isFile()) {
            return "";
        }
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in).trim();
        } catch (IOException ignored) {
            return "";
        }
    }

    /** 候选里有没有在本机型上实测过的包（没有时开机自动加载要等一次手动安装）。 */
    static boolean anyVerified(List<Pack> candidates, String model) {
        for (Pack p : candidates) {
            if (p.verifiedFor(model)) {
                return true;
            }
        }
        return false;
    }

    /** 本机的 {@link #autoloadAllowed}；读 App 私有目录里脚本留的 {@code manual-install}，不调用 {@code su}。 */
    public static boolean autoloadAllowedForDevice(Context context) {
        return !autoloadPacksForDevice(context).isEmpty();
    }

    /** 与脚本 {@code install_line}、开机模块守卫同一写法。 */
    static String installLine(String packId, String uname, String build) {
        return "pack=" + packId + " kernel=" + (uname == null ? "" : uname.trim())
                + " build=" + (build == null ? "" : build.trim());
    }

    /** 本机的系统版本标识，与脚本相同：{@code ro.build.fingerprint}，取不到时 {@code ro.build.display.id}。 */
    public static String buildId() {
        String fp = systemProperty("ro.build.fingerprint").trim();
        return fp.isEmpty() ? systemProperty("ro.build.display.id").trim() : fp;
    }

    /**
     * 清单里的某个文件是否需要解包到本机：非 {@code .ko} 一律需要；{@code .ko} 只解本机所选包里的，
     * 免得每台机器都多占几十 MB 用不上的模块。没有匹配的包时一个模块都不解（脚本的预检会说明原因）。
     */
    static boolean wanted(String name, Pack pack) {
        return wantedByAny(name, pack == null ? Collections.<Pack>emptyList() : Collections.singletonList(pack));
    }

    /** 同上，按本机的全部候选包。 */
    static boolean wantedByAny(String name, List<Pack> packs) {
        if (name == null || !name.endsWith(".ko")) {
            return true;
        }
        for (Pack p : packs) {
            if (p.modules().contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** APK 里带的全部驱动包。 */
    public static List<Pack> bundled(Context context) {
        List<Pack> cached = bundled;
        if (cached != null) {
            return cached;
        }
        List<Pack> packs;
        try (InputStream in = context.getAssets().open(INDEX)) {
            packs = Collections.unmodifiableList(parse(readAll(in)));
        } catch (IOException e) {
            Log.w(TAG, "driver packs: cannot read " + INDEX + ": " + e);
            packs = Collections.emptyList();
        }
        bundled = packs;
        return packs;
    }

    /** 本机排第一的候选包；没有则 {@code null}。不调用 {@code su}。 */
    public static Pack forDevice(Context context) {
        return select(bundled(context), systemProperty("ro.board.platform"),
                systemProperty("ro.vendor.qti.soc_name"), Build.SOC_MODEL, Build.MODEL,
                System.getProperty("os.version", ""));
    }

    /** 本机的全部候选包（见 {@link #candidates}）；不调用 {@code su}。 */
    public static List<Pack> candidatesForDevice(Context context) {
        return candidates(bundled(context), systemProperty("ro.board.platform"),
                systemProperty("ro.vendor.qti.soc_name"), Build.SOC_MODEL, Build.MODEL,
                System.getProperty("os.version", ""));
    }

    /** 全部包的平台描述，用顿号连起来，给校验失败提示用。 */
    static String describePlatforms(List<Pack> packs) {
        List<String> parts = new ArrayList<>();
        for (Pack p : packs) {
            parts.add(p.platformLabel());
        }
        return parts.isEmpty() ? "-" : String.join(", ", parts);
    }

    /** 给定包的内核要求，给校验失败提示用。 */
    static String describeKernels(List<Pack> packs) {
        Set<String> parts = new LinkedHashSet<>();
        for (Pack p : packs) {
            parts.add(p.kernelGlob.isEmpty() ? "*" : p.kernelGlob);
        }
        return parts.isEmpty() ? "-" : String.join(", ", parts);
    }

    /** 只支持 {@code *} 与 {@code ?} 的 shell glob，与脚本里 {@code case} 的用法一致。 */
    static Pattern globToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        for (char c : glob.toCharArray()) {
            if (c == '*') {
                sb.append(".*");
            } else if (c == '?') {
                sb.append('.');
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.append('$').toString());
    }

    private static List<String> words(String s) {
        List<String> out = new ArrayList<>();
        for (String w : s.trim().split("\\s+")) {
            if (!w.isEmpty()) {
                out.add(w);
            }
        }
        return out;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /**
     * 给首页「环境」那行看的芯片名：SoC 型号加平台代号，例如 {@code SM8850 · canoe}。
     * 读不到的部分省掉；两样都读不到时返回空串。
     */
    public static String socLabel() {
        String model = Build.SOC_MODEL == null || Build.UNKNOWN.equals(Build.SOC_MODEL)
                ? "" : Build.SOC_MODEL.trim();
        String platform = systemProperty("ro.board.platform").trim();
        if (model.isEmpty()) {
            return platform;
        }
        return platform.isEmpty() || platform.equalsIgnoreCase(model) ? model : model + " · " + platform;
    }

    private static String systemProperty(String key) {
        try {
            // SystemProperties 是 @hide API，SDK 编不过，走反射拿（与 HangUp/Notices 相同）。
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return v == null ? "" : v.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "";
        }
    }
}
