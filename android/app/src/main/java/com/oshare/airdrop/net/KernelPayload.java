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
 * 平台名（{@code ro.board.platform}）或 SoC 型号（{@code ro.soc.model}）命中其一，内核版本
 * 匹配包里的 glob，包里写了机型（{@code ro.product.model}）时机型也要在列，取按 id 排序后的
 * 第一个。详见 {@code docs/DRIVER-PACKS.md}。
 *
 * <p>新机型只需加一个包目录，不改这里的代码。
 */
public final class KernelPayload {
    private static final String TAG = "OPAirDrop";
    private static final String INDEX = "kernel/packs.tsv";

    private static volatile List<Pack> bundled;

    private KernelPayload() {}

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
        /** 限定的机型（{@code ro.product.model}）；空表示不限。 */
        public final List<String> models;

        Pack(String id, List<String> boards, List<String> socModels, String kernelGlob,
                String factoryWonder, String qca, String wonder, String provider,
                String mac80211, String title) {
            this(id, boards, socModels, kernelGlob, factoryWonder, qca, wonder, provider,
                    mac80211, title, Collections.emptyList());
        }

        Pack(String id, List<String> boards, List<String> socModels, String kernelGlob,
                String factoryWonder, String qca, String wonder, String provider,
                String mac80211, String title, List<String> models) {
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
         * 机型是否在包的名单里（不分大小写）；包没写机型则不限。15 和 15T 平台、芯片都一样，
         * 原厂 Wi-Fi 模块却不同，为一台编的驱动不能拿去另一台试。
         */
        public boolean modelMatches(String model) {
            if (models.isEmpty()) {
                return true;
            }
            String m = norm(model);
            for (String allowed : models) {
                if (!m.isEmpty() && norm(allowed).equals(m)) {
                    return true;
                }
            }
            return false;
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
                    f.length > 11 ? words(f[11]) : Collections.emptyList()));
        }
        return out;
    }

    /** 第一个平台、机型与内核都匹配的包；没有则 {@code null}。 */
    static Pack select(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname) {
        for (Pack p : packs) {
            if (p.platformMatches(platform, socName, socModel) && p.modelMatches(model)
                    && p.kernelMatches(uname)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 平台、机型与内核都匹配的全部包，按 id 顺序。同一机型、同一 KMI 代数也可能有几个包
     * （一加 15 的 16.0.10.601 与 ColorOS 17 在一个 cfg80211 CRC 上不同），哪个合用要由
     * {@code awdl-stack.sh} 预检时比对手机上已加载的原厂模块才知道，所以几个都要解到手机上。
     */
    static List<Pack> candidates(List<Pack> packs, String platform, String socName, String socModel,
            String model, String uname) {
        List<Pack> out = new ArrayList<>();
        for (Pack p : packs) {
            if (p.platformMatches(platform, socName, socModel) && p.modelMatches(model)
                    && p.kernelMatches(uname)) {
                out.add(p);
            }
        }
        return out;
    }

    /** 不知道机型时：只有没限定机型的包能命中。 */
    static Pack select(List<Pack> packs, String platform, String socName, String socModel, String uname) {
        return select(packs, platform, socName, socModel, "", uname);
    }

    /** 平台与机型匹配的包（不看内核），用于区分“平台不支持”与“平台支持但内核不对”。 */
    static List<Pack> platformCandidates(List<Pack> packs, String platform, String socName,
            String socModel, String model) {
        List<Pack> out = new ArrayList<>();
        for (Pack p : packs) {
            if (p.platformMatches(platform, socName, socModel) && p.modelMatches(model)) {
                out.add(p);
            }
        }
        return out;
    }

    /** 不知道机型时：只有没限定机型的包算候选。 */
    static List<Pack> platformCandidates(List<Pack> packs, String platform, String socName, String socModel) {
        return platformCandidates(packs, platform, socName, socModel, "");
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

    /** 本机该用的包；没有则 {@code null}。不调用 {@code su}。 */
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
