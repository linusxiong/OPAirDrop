package com.oshare.airdrop.net;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.BuildConfig;
import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.crash.CrashReporter;
import com.oshare.airdrop.SettingsScreen;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.ui.SettingsFile;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「开机自动加载驱动」严格硬件/内核校验与零挂载点 Root 模块管理器。
 *
 * <p># 为什么采用零挂载点标准模块（{@code service.sh}）而非覆盖 {@code /vendor_dlkm}
 *
 * <p>实测 SM8750 设备上 {@code vendor.modprobe} 在 {@code on early-init} 阶段即加载原厂
 * {@code mac80211.ko} 与 {@code qca_cld3_peach_v2.ko}，远早于 {@code /data} 解密及
 * {@code post-fs-data}（Magisk / KernelSU / APatch 及 Meta 模块挂载阶段）。因此覆盖
 * {@code /vendor_dlkm} 既无法抢在首次加载前生效，还会引入额外挂载点并干扰手动「卸载」恢复原厂驱动。
 *
 * <p>改为在 {@code /data/adb/modules/opairdrop_boot/} 下部署仅含 {@code module.prop}、
 * {@code service.sh} 与 {@code payload/} 的无分区标准模块：
 * <ul>
 *   <li>零系统分区修改、零 OverlayFS / Magic Mount 挂载痕迹，对隐藏检测完全透明；</li>
 *   <li>原生通吃 Magisk / KernelSU / KernelSU Next / SukiSU Ultra / APatch，不依赖特定 Meta 模块；</li>
 *   <li>{@code payload/} 位于未加密的 {@code /data/adb}，开机 {@code late_start} 阶段（解锁前）即可完成加载；</li>
 *   <li>开启前与每次开机前均做三重严格校验（处理器 + 内核版本 + Wi-Fi 芯片），OTA 换内核自动禁用防断网；</li>
 *   <li>无持久化 Root 管理器时自动降级为 {@link BootDriverJob} 解锁后静默加载。</li>
 * </ul>
 */
public final class BootModuleManager {
    private static final String TAG = "OPAirDrop";
    /** SM8850 分支用自己的模块目录，不与上游原版的 opairdrop_boot 互相覆盖。 */
    public static final String MODULE_ID = "opairdrop_sm8850_boot";
    public static final String MODULE_DIR = "/data/adb/modules/" + MODULE_ID;
    private static final String PAYLOAD_DIR = MODULE_DIR + "/payload";
    private static final AtomicBoolean ADOPT_IN_FLIGHT = new AtomicBoolean(false);
    private static final CopyOnWriteArrayList<Runnable> RECEIPT_LISTENERS = new CopyOnWriteArrayList<>();

    private BootModuleManager() {}

    /** 注册开机模块接管完成后的状态监听（例如 MainActivity 刷新「内核驱动」状态）。 */
    public static void addReceiptListener(Runnable listener) {
        if (listener != null) {
            RECEIPT_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeReceiptListener(Runnable listener) {
        if (listener != null) {
            RECEIPT_LISTENERS.remove(listener);
        }
    }

    static void notifyReceiptListeners() {
        for (Runnable r : RECEIPT_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    static boolean tryBeginAdopt() {
        if (ADOPT_IN_FLIGHT.compareAndSet(false, true)) {
            notifyReceiptListeners();
            return true;
        }
        return false;
    }

    static void endAdopt() {
        ADOPT_IN_FLIGHT.set(false);
    }

    /** 开机模块快速接管（补拉 awdld 与同步回执）是否正在进行中。 */
    public static boolean isAdopting() {
        return ADOPT_IN_FLIGHT.get();
    }

    /** 开机自动加载的执行通道。 */
    public enum Mode {
        /** 持久化 Root 管理器模块（/data/adb/modules/opairdrop_boot/service.sh）。 */
        MODULE,
        /** 无标准模块管理器时的应用广播兜底（BootReceiver + BootDriverJob）。 */
        JOB_FALLBACK,
        /** 无有效 Root 权限，无法启用。 */
        NO_ROOT
    }

    /** 环境与硬件三重校验快照。 */
    public static final class CheckResult {
        public final boolean rootGranted;
        public final Mode mode;
        public final String rootManagerHint;
        public final String platform;
        public final String socModel;
        public final String kernelRelease;
        public final String wifiChipDetail;
        public final boolean platformOk;
        public final boolean kernelOk;
        public final boolean wifiChipOk;
        /** 匹配到的驱动包 id（见 {@link KernelPayload}）；未匹配为空串。 */
        public final String packId;
        /**
         * 候选里没有在本机型上实测过的包（{@code devices.verified}）：开机自动加载要等某个包在
         * 当前内核与系统版本上手动装成功过一次才会动手（见 {@link #packGuard}）。
         */
        public final boolean needsManualInstall;
        /** 本 APK 带的驱动包支持的平台，给失败提示用。 */
        final String wantedPlatforms;
        /** 平台匹配的驱动包要求的内核版本，给失败提示用。 */
        final String wantedKernels;

        public CheckResult(boolean rootGranted, Mode mode, String rootManagerHint,
                           String platform, String socModel, String kernelRelease,
                           String wifiChipDetail, boolean platformOk, boolean kernelOk,
                           boolean wifiChipOk) {
            this(rootGranted, mode, rootManagerHint, platform, socModel, kernelRelease,
                    wifiChipDetail, platformOk, kernelOk, wifiChipOk, "", "-", "-", false);
        }

        CheckResult(boolean rootGranted, Mode mode, String rootManagerHint,
                    String platform, String socModel, String kernelRelease,
                    String wifiChipDetail, boolean platformOk, boolean kernelOk,
                    boolean wifiChipOk, String packId, String wantedPlatforms,
                    String wantedKernels, boolean needsManualInstall) {
            this.rootGranted = rootGranted;
            this.mode = mode;
            this.rootManagerHint = rootManagerHint;
            this.platform = platform;
            this.socModel = socModel;
            this.kernelRelease = kernelRelease;
            this.wifiChipDetail = wifiChipDetail;
            this.platformOk = platformOk;
            this.kernelOk = kernelOk;
            this.wifiChipOk = wifiChipOk;
            this.packId = packId;
            this.wantedPlatforms = wantedPlatforms;
            this.wantedKernels = wantedKernels;
            this.needsManualInstall = needsManualInstall;
        }

        public boolean eligible() {
            return rootGranted && platformOk && kernelOk && wifiChipOk;
        }

        /** 面向用户的多行校验失败说明。 */
        public String failureMessage() {
            if (!rootGranted) {
                return L10n.tr(
                        "未检测到有效的 Root 授权，请先在 Root 管理器中授予本应用权限。",
                        "未偵測到有效的 Root 授權，請先在 Root 管理器中授予本應用權限。",
                        "No valid Root permission detected. Grant Root access in your manager first.",
                        "有効な Root 権限が検出されません。先に Root マネージャで権限を付与してください。",
                        "유효한 Root 권한이 감지되지 않았습니다. 먼저 Root 관리자에서 권한을 허용해 주세요.");
            }
            List<String> reasons = new ArrayList<>();
            if (!platformOk) {
                String actual = !socModel.isEmpty() ? socModel : (platform.isEmpty() ? "unknown" : platform);
                reasons.add(L10n.fmt(
                        "• 处理器平台不匹配：需要 %s，当前为 %s",
                        "• 處理器平台不符：需要 %s，目前為 %s",
                        "• Unsupported SoC: requires %s, got %s",
                        "• 非対応 SoC：%s が必要です（現在：%s）",
                        "• 지원되지 않는 SoC: %s 필요(현재: %s)",
                        wantedPlatforms, actual));
            }
            if (!kernelOk) {
                String actual = kernelRelease.isEmpty() ? "unknown" : kernelRelease;
                reasons.add(L10n.fmt(
                        "• 内核版本不匹配：需要 %s，当前为 %s",
                        "• 核心版本不符：需要 %s，目前為 %s",
                        "• Unsupported kernel: requires %s, got %s",
                        "• 非対応カーネル：%s が必要です（現在：%s）",
                        "• 지원되지 않는 커널: %s 필요(현재: %s)",
                        wantedKernels, actual));
            }
            if (!wifiChipOk) {
                String actual = wifiChipDetail.isEmpty() ? "unknown" : wifiChipDetail;
                reasons.add(L10n.fmt(
                        "• Wi-Fi 芯片不匹配：需要 WCN7851 (peach_v2)，当前为 %s",
                        "• Wi-Fi 晶片不符：需要 WCN7851 (peach_v2)，目前為 %s",
                        "• Unsupported Wi-Fi chip: requires WCN7851 (peach_v2), got %s",
                        "• 非対応 Wi-Fi チップ：WCN7851 (peach_v2) が必要です（現在：%s）",
                        "• 지원되지 않는 Wi-Fi 칩: WCN7851 (peach_v2) 필요(현재: %s)",
                        actual));
            }
            StringBuilder sb = new StringBuilder();
            sb.append(L10n.tr(
                    "当前设备未通过开机自动加载安全校验，已阻止开启：\n\n",
                    "目前裝置未通過開機自動載入安全校驗，已阻止開啟：\n\n",
                    "This device did not pass the boot auto-load safety check:\n\n",
                    "このデバイスは起動時自動読込の安全チェックを通過できませんでした：\n\n",
                    "현재 기기가 부팅 자동 로드 안전 검사를 통과하지 못했습니다:\n\n"));
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(reasons.get(i));
            }
            return sb.toString();
        }
    }

    /** 开启/同步操作结果。 */
    public static final class ActionResult {
        public final boolean ok;
        public final Mode mode;
        public final String message;

        public ActionResult(boolean ok, Mode mode, String message) {
            this.ok = ok;
            this.mode = mode;
            this.message = message;
        }
    }

    /**
     * 校验 Wi-Fi 芯片是否为 WCN7851（Qualcomm PCI 0x17cb:0x110e，或 cnss-peach 平台设备 +
     * 原厂 qca_cld3_peach_v2.ko 存在）。
     */
    static boolean isSupportedWifiChip(boolean pciWcn7851, boolean cnssPeachNode, boolean stockPeachV2Ko) {
        if (pciWcn7851) {
            return true;
        }
        return cnssPeachNode && stockPeachV2Ko;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    /** 执行一次完整的硬件、内核与 Root 管理器探测。必须在后台线程调用。 */
    public static CheckResult checkEligibility(List<KernelPayload.Pack> packs) {
        Su.resetSuCache();
        String probeCmd =
                "if [ \"$(id -u)\" != \"0\" ]; then echo ROOT=0; exit 0; fi\n"
                + "echo ROOT=1\n"
                + "echo PLATFORM=$(getprop ro.board.platform)\n"
                + "echo SOC_NAME=$(getprop ro.vendor.qti.soc_name)\n"
                + "echo SOC_MODEL=$(getprop ro.soc.model)\n"
                + "echo UNAME=$(uname -r)\n"
                + "PCI_HIT=0\n"
                + "PCI_DESC=\n"
                + "for p in /sys/bus/pci/devices/*; do\n"
                + "  [ -f \"$p/vendor\" ] && [ -f \"$p/device\" ] || continue\n"
                + "  v=$(cat \"$p/vendor\" 2>/dev/null)\n"
                + "  d=$(cat \"$p/device\" 2>/dev/null)\n"
                + "  if [ \"$v\" = \"0x17cb\" ] && [ \"$d\" = \"0x110e\" ]; then\n"
                + "    PCI_HIT=1; PCI_DESC=\"WCN7851 ($v:$d)\"; break\n"
                + "  fi\n"
                + "done\n"
                + "echo PCI_WCN7851=$PCI_HIT\n"
                + "PEACH_NODE=0\n"
                + "ls -d /sys/bus/platform/devices/*cnss-peach* >/dev/null 2>&1 && PEACH_NODE=1\n"
                + "echo CNSS_PEACH=$PEACH_NODE\n"
                + "STOCK_KO=0\n"
                + "if [ -f /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko ] || [ -f /vendor/lib/modules/qca_cld3_peach_v2.ko ]; then STOCK_KO=1; fi\n"
                + "echo STOCK_PEACH_V2=$STOCK_KO\n"
                + "echo WIFI_DESC=${PCI_DESC:-cnss_peach=$PEACH_NODE,stock_ko=$STOCK_KO}\n"
                + "MGR=\n"
                + "if [ -d /data/adb/modules ]; then\n"
                + "  if [ -x /data/adb/apd ] || [ -d /data/adb/ap ]; then MGR=APatch\n"
                + "  elif [ -x /data/adb/ksud ] || [ -d /data/adb/ksu ]; then MGR=KernelSU\n"
                + "  elif command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then MGR=Magisk\n"
                + "  else MGR=ModuleMgr\n"
                + "  fi\n"
                + "fi\n"
                + "echo ROOT_MGR=$MGR\n";

        Su.Result res = Su.sh(probeCmd, 8_000L);
        if (!res.ok()) {
            return new CheckResult(false, Mode.NO_ROOT, "", "", "", "", "", false, false, false);
        }
        boolean root = false;
        String platform = "";
        String socName = "";
        String socModel = "";
        String uname = "";
        boolean pciWcn7851 = false;
        boolean cnssPeach = false;
        boolean stockPeachV2 = false;
        String wifiDesc = "";
        String rootMgr = "";
        for (String raw : res.output.split("\n")) {
            String line = raw.trim();
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = line.substring(0, eq);
            String v = line.substring(eq + 1).trim();
            switch (k) {
                case "ROOT":
                    root = "1".equals(v);
                    break;
                case "PLATFORM":
                    platform = v;
                    break;
                case "SOC_NAME":
                    socName = v;
                    break;
                case "SOC_MODEL":
                    socModel = v;
                    break;
                case "UNAME":
                    uname = v;
                    break;
                case "PCI_WCN7851":
                    pciWcn7851 = "1".equals(v);
                    break;
                case "CNSS_PEACH":
                    cnssPeach = "1".equals(v);
                    break;
                case "STOCK_PEACH_V2":
                    stockPeachV2 = "1".equals(v);
                    break;
                case "WIFI_DESC":
                    wifiDesc = v;
                    break;
                case "ROOT_MGR":
                    rootMgr = v;
                    break;
                default:
                    break;
            }
        }
        if (!root) {
            return new CheckResult(false, Mode.NO_ROOT, "", platform, socModel, uname, wifiDesc, false, false, false);
        }
        String model = android.os.Build.MODEL;
        List<KernelPayload.Pack> onPlatform =
                KernelPayload.platformCandidates(packs, platform, socName, socModel);
        List<KernelPayload.Pack> candidates =
                KernelPayload.candidates(packs, platform, socName, socModel, model, uname);
        KernelPayload.Pack pack = candidates.isEmpty() ? null : candidates.get(0);
        boolean platformOk = !onPlatform.isEmpty();
        boolean kernelOk = pack != null;
        boolean needsManualInstall = pack != null && !KernelPayload.anyVerified(candidates, model);
        boolean wifiOk = isSupportedWifiChip(pciWcn7851, cnssPeach, stockPeachV2);
        Mode mode = rootMgr.isEmpty() ? Mode.JOB_FALLBACK : Mode.MODULE;
        return new CheckResult(true, mode, rootMgr, platform, socModel, uname, wifiDesc, platformOk,
                kernelOk, wifiOk, pack == null ? "" : pack.id, KernelPayload.describePlatforms(packs),
                KernelPayload.describeKernels(onPlatform.isEmpty() ? packs : onPlatform), needsManualInstall);
    }

    /**
     * 开启「开机自动加载驱动」：先做硬件/内核校验，通过后根据是否具备持久化 Root 管理器部署模块或启用广播兜底。
     * 必须在后台线程调用。
     */
    public static ActionResult enableWithCheck(Context context) {
        Context app = context.getApplicationContext();
        List<KernelPayload.Pack> packs = KernelPayload.bundled(app);
        CheckResult check = checkEligibility(packs);
        if (check.eligible()) {
            // Turning it back on is the person's answer to a crash-guard stop: start counting again.
            clearCrashGuard(app);
        }
        Log.i(TAG, "boot-module| check root=" + check.rootGranted + " mode=" + check.mode
                + " pack=" + (check.packId.isEmpty() ? "-" : check.packId)
                + " mgr=" + check.rootManagerHint + " platform=" + check.platform
                + "/" + check.socModel + " uname=" + check.kernelRelease
                + " wifi=" + check.wifiChipDetail + " ok=" + check.eligible());
        if (!check.eligible()) {
            return new ActionResult(false, check.mode, check.failureMessage());
        }
        if (check.mode == Mode.MODULE) {
            String err = installOrSyncModule(app);
            if (err != null) {
                Log.w(TAG, "boot-module| install failed, falling back to job mode: " + err);
                BootDriver.setMode(app, BootDriver.MODE_JOB);
                BootDriver.setEnabled(app, true);
                return new ActionResult(true, Mode.JOB_FALLBACK, L10n.fmt(
                        "模块写入失败（%s），已自动切换为解锁后后台静默加载模式",
                        "模組寫入失敗（%s），已自動切換為解鎖後背景靜默載入模式",
                        "Module deploy failed (%s); fell back to post-unlock background boot",
                        "モジュール配置に失敗したため（%s）、ロック解除後の自動読込にフォールバックしました",
                        "모듈 배포 실패(%s)로 잠금 해제 후 자동 로드 모드로 전환되었습니다",
                        err));
            }
            BootDriver.setMode(app, BootDriver.MODE_MODULE);
            BootDriver.setEnabled(app, true);
            return new ActionResult(true, Mode.MODULE, L10n.tr(
                    "已部署零挂载开机模块，下次重启将自动校验并静默加载驱动",
                    "已部署零掛載開機模組，下次重啟將自動校驗並靜默載入驅動",
                    "Zero-mount boot module installed; driver will auto-verify and load on reboot",
                    "ゼロマウント起動モジュールを配置しました。次回再起動時に自動検証・読込されます",
                    "제로 마운트 부팅 모듈이 배포되었습니다. 다음 재부팅 시 자동 검증 및 로드됩니다")
                    + manualInstallNote(check));
        }
        // 无标准 /data/adb/modules 管理器（如临时 Root 或非标准 Root）：启用应用广播兜底并清理可能残留的旧模块。
        removeModule();
        BootDriver.setMode(app, BootDriver.MODE_JOB);
        BootDriver.setEnabled(app, true);
        return new ActionResult(true, Mode.JOB_FALLBACK, L10n.tr(
                "未检测到持久化 Root 模块管理器，已启用解锁后后台静默加载模式",
                "未偵測到持久化 Root 模組管理器，已啟用解鎖後背景靜默載入模式",
                "No persistent Root module manager found; enabled post-unlock background boot mode",
                "永続 Root モジュールマネージャが見つからないため、ロック解除後のバックグラウンド読込を有効にしました",
                "영구 Root 모듈 관리자가 없어 잠금 해제 후 백그라운드 로드 모드를 활성화했습니다")
                + manualInstallNote(check));
    }

    /** 候选包都没在本机型上实测过时补一句：开机自动加载要等手动装成功一次。 */
    static String manualInstallNote(CheckResult check) {
        if (!check.needsManualInstall) {
            return "";
        }
        return "\n" + manualInstallReason();
    }

    /**
     * 为什么开机没加载、要做什么（五种语言），开启时的提示与功能页那一行共用。1.0.7.1 及以前
     * 开机就会加载为本机型编的包；现在只有实测过的才会，升级上来的人要再手动装一次。
     */
    public static String manualInstallReason() {
        return L10n.tr(
                "本机型的驱动还没在真机上验证过：先在当前系统上手动安装成功一次，开机自动加载才会生效；系统更新后同样要先手动装一次。从 1.0.7.1 及更早版本升级上来的，也要再手动装一次",
                "本機型的驅動尚未在實機上驗證：先在目前系統上手動安裝成功一次，開機自動載入才會生效；系統更新後同樣要先手動安裝一次。從 1.0.7.1 及更早版本升級的，也要再手動安裝一次",
                "The driver for this model has not been tested on a real phone: boot auto-load starts working only after one successful manual install on the current system build, and again after each system update. If you upgraded from 1.0.7.1 or earlier, install manually once more",
                "この機種のドライバは実機で未検証です。現在のシステムで一度手動インストールに成功するまで、起動時自動読込は動作しません（システム更新後も同様）。1.0.7.1 以前から更新した場合も、もう一度手動でインストールしてください",
                "이 기종의 드라이버는 실기기에서 검증되지 않았습니다. 현재 시스템에서 수동 설치에 한 번 성공해야 부팅 자동 로드가 작동하며, 시스템 업데이트 후에도 마찬가지입니다. 1.0.7.1 이하에서 업그레이드했다면 한 번 더 수동 설치하세요");
    }

    /** 崩溃守卫的记账文件（{@code awdl-stack.sh} 的 "Crash guard"），模块与解锁后兜底两条路各一份。 */
    private static final String[] CRASH_GUARD_FILES = {
            "autoload-stopped", "autoload-strikes", "autoload-loading", "autoload-loading.ckpt", "autoload-skip"};

    /** 清掉崩溃守卫的记账：只在人重新打开开机自动加载时。必须在后台线程调用。 */
    static void clearCrashGuard(Context app) {
        StringBuilder cmd = new StringBuilder();
        String jobState = new File(DriverSetup.dir(app), "state").getAbsolutePath();
        for (String f : CRASH_GUARD_FILES) {
            cmd.append("rm -f ").append(quote(PAYLOAD_DIR + "/state/" + f)).append(' ')
                    .append(quote(jobState + "/" + f)).append('\n');
        }
        cmd.append("rm -f ").append(quote(new File(app.getFilesDir(), "autoload-stopped").getAbsolutePath()))
                .append("\ntrue\n");
        Su.sh(cmd.toString(), 5_000L);
        BootDriver.setAutoloadStopped(app, "");
    }

    /**
     * 崩溃守卫停掉了开机自动加载时的原因，没有为空串。开机模块那份在 {@code /data/adb} 下，要 root
     * 读（开启了模块模式就一定有 root）；解锁后兜底那份脚本另写了一份 App 自己能读的。
     */
    static String readAutoloadStopped(Context app) {
        File own = new File(app.getFilesDir(), "autoload-stopped");
        if (own.isFile()) {
            try {
                String text = new String(java.nio.file.Files.readAllBytes(own.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            } catch (IOException ignored) {
                // fall through to the module's copy
            }
        }
        if (!BootDriver.isModuleMode(app)) {
            return "";
        }
        Su.Result r = Su.sh("cat " + quote(PAYLOAD_DIR + "/state/autoload-stopped") + " 2>/dev/null; true", 5_000L);
        return r.ok() ? r.output.trim() : "";
    }

    /**
     * 启动时看一眼崩溃守卫：开机加载驱动后手机没撑过守卫的时间窗、而且到了门槛，脚本就停了开机
     * 自动加载。这里把开关也关掉（并移除开机模块），记下原因给功能页说明，等人确认后重新打开。
     */
    private static void handleCrashGuardStop(Context app) {
        String reason = readAutoloadStopped(app);
        if (reason.isEmpty()) {
            return;
        }
        Log.w(TAG, "boot-module| crash guard stopped boot auto-load: " + reason);
        disable(app);
        BootDriver.setAutoloadStopped(app, reason);
        notifyReceiptListeners();
    }

    /** 关闭「开机自动加载驱动」并清理模块目录。必须在后台线程调用。 */
    public static void disable(Context context) {
        Context app = context.getApplicationContext();
        BootDriver.setEnabled(app, false);
        BootDriver.setMode(app, BootDriver.MODE_JOB);
        removeModule();
    }

    /** 应用启动或覆盖升级（MY_PACKAGE_REPLACED）时，若开启了开机自启则同步模块载荷；老版本残留的 job 模式自动尝试升级为零挂载模块。 */
    public static void syncIfNeededAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!BootDriver.enabled(app)) {
            return;
        }
        if (!BootDriver.isModuleMode(app)) {
            com.oshare.airdrop.AppExecutors.io().execute(() -> {
                try {
                    // The job fallback writes its stop record where the app can read it: no su.
                    handleCrashGuardStop(app);
                    if (!BootDriver.enabled(app)
                            || BootDriver.moduleMigrateCheckedVersion(app) == BuildConfig.VERSION_CODE) {
                        return;
                    }
                    CheckResult check = checkEligibility(KernelPayload.bundled(app));
                    if (!check.rootGranted) {
                        return;
                    }
                    BootDriver.markModuleMigrateChecked(app, BuildConfig.VERSION_CODE);
                    if (!check.eligible() || check.mode != Mode.MODULE) {
                        Log.i(TAG, "boot-module| keep job mode after check (mode=" + check.mode
                                + ", ok=" + check.eligible() + ")");
                        return;
                    }
                    String err = installOrSyncModule(app);
                    if (err != null) {
                        Log.w(TAG, "boot-module| auto-migrate from job mode failed: " + err);
                        return;
                    }
                    BootDriver.setMode(app, BootDriver.MODE_MODULE);
                    Log.i(TAG, "boot-module| migrated legacy job mode to zero-mount module (v"
                            + BuildConfig.VERSION_NAME + ")");
                } catch (Throwable t) {
                    Log.w(TAG, "boot-module| auto-migrate error", t);
                    CrashReporter.caught("boot-module-migrate", "boot-module| auto-migrate error", t);
                }
            });
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                // Before any sync: a stopped autoload is turned off, not re-deployed.
                handleCrashGuardStop(app);
                if (!BootDriver.enabled(app) || !needsModuleSync(app)) {
                    return;
                }
                Log.i(TAG, "boot-module| APK updated or module missing, syncing payload");
                String err = installOrSyncModule(app);
                if (err != null) {
                    Log.w(TAG, "boot-module| sync failed: " + err);
                } else {
                    Log.i(TAG, "boot-module| sync completed (v" + BuildConfig.VERSION_NAME + ")");
                }
            } catch (Throwable t) {
                Log.w(TAG, "boot-module| sync error", t);
                CrashReporter.caught("boot-module-sync", "boot-module| sync error", t);
            }
        });
    }

    /**
     * 进程冷启（打开 App、下拉磁贴或分享呼起）时，兜底接管开机模块已装载的驱动，避免 ColorOS 拦截
     * {@code ACTION_BOOT_COMPLETED} 导致首页停留在「本次未装」或遗留未休眠接口。
     *
     * <p>模块 {@code service.sh} 在解锁前（FBE 加密期）已完成 4 颗驱动换装并休眠，此时回执为
     * {@code stack partial ... daemon=none}；本方法先同步模块回执与状态标记，再走
     * {@code awdl-stack.sh boot} 的 {@code ADOPTED_BOOT_MODULE_STATE} 快路径（不关 Wi-Fi、
     * 不卸装驱动，约 1.5s 补拉 {@code awdld} 并写 {@code stack up}），随即交由
     * {@link AwdlPower#evaluate} 立即按需休眠释放锁，并刷新首页与磁贴。
     */
    public static void adoptOrBringUpOnStartAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!BootDriver.enabled(app) || BootDriver.uninstalled(app)) {
            return;
        }
        StackState.State cur = StackState.read(app.getFilesDir());
        if (cur.up()) {
            return;
        }
        if (!tryBeginAdopt()) {
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            boolean shouldNotify = true;
            try {
                if (!BootDriver.enabled(app) || BootDriver.uninstalled(app) || DriverSetup.running()) {
                    return;
                }
                if (!BootDriver.isModuleMode(app)) {
                    // job 模式下若系统吞掉了开机广播，首次打开应用时补调度一次兜底加载。
                    if (StackState.read(app.getFilesDir()).stale()) {
                        Log.i(TAG, "boot-module| job mode stale receipt on cold start; scheduling BootDriverJob");
                        BootDriver.schedule(app);
                    }
                    return;
                }
                boolean synced = syncReceiptFromModule(app);
                Log.i(TAG, "boot-module| start-adopt receipt sync=" + synced);
                StackState.State afterSync = StackState.read(app.getFilesDir());
                if (!synced && !afterSync.up()) {
                    // 用户刚开机就提前解锁打开 App 时，service.sh 可能仍在后台执行换驱动（约 15–25s）。
                    // 保持 ADOPT_IN_FLIGHT=true（界面稳住「启动中」不闪「本次未装」），等它写完回执再接管。
                    boolean waited = waitForBootModuleIfRunning(app);
                    if (waited) {
                        synced = syncReceiptFromModule(app);
                        afterSync = StackState.read(app.getFilesDir());
                        Log.i(TAG, "boot-module| post-wait receipt sync=" + synced
                                + " standing=" + afterSync.standing());
                    }
                }
                if (afterSync.up()) {
                    BootDriver.setUninstalled(app, false);
                    AwdlPower.evaluate(app);
                    return;
                }
                if (!synced) {
                    return;
                }
                // 本次开机模块已换好 4 颗内核驱动（FBE 解锁前写的是 stack partial / daemon=none），
                // 走快速接管补拉 awdld 与 awdltun0（不触碰 Wi-Fi 与内核模块），完成后按需休眠。
                String name = readPeerName(app);
                Log.i(TAG, "boot-module| adopting pre-loaded boot drivers via fast boot");
                DriverSetup.Result result = DriverSetup.boot(app, name);
                Log.i(TAG, "boot-module| fast adopt finished code=" + result.code()
                        + " standing=" + result.state().standing());
                if (result.code() == 0 && result.state().up()) {
                    BootDriver.setUninstalled(app, false);
                    AwdlPower.evaluate(app);
                }
            } catch (Throwable t) {
                Log.w(TAG, "boot-module| start-adopt error", t);
            } finally {
                // 必须先清掉 ADOPT_IN_FLIGHT 再通知 UI 重画，确保 FeaturePage 读到 isAdopting()==false。
                endAdopt();
                if (shouldNotify) {
                    AirdropTile.refresh(app);
                    notifyReceiptListeners();
                }
            }
        });
    }

    /**
     * 若开机模块的 {@code service.sh} 当前仍在执行（尚未在 {@code boot.log} 写出结束行，
     * 或持有 {@code boot-running} 锁），轮询等待其完成（最多 30 秒），避免提前解锁进 App
     * 时误判为「本次未装」或与 {@code service.sh} 撞车重复装驱动。
     */
    static boolean waitForBootModuleIfRunning(Context app) {
        if (android.os.SystemClock.elapsedRealtime() > 90_000L) {
            return false;
        }
        String checkCmd =
                "MOD=" + quote(MODULE_DIR) + "\n"
                + "[ -f \"$MOD/service.sh\" ] && [ ! -e \"$MOD/disable\" ] || { echo BUSY=0; exit 0; }\n"
                + "if [ -f \"$MOD/payload/state/boot-running\" ]; then echo BUSY=1; exit 0; fi\n"
                + "if [ -f \"$MOD/boot.log\" ]; then\n"
                // Every way this service.sh ends: ` done`, ` already up`, ` payload missing` at the
                // end of a line; `guard mismatch …; disabling module`, `autoload pending …`,
                // `cmd wifi unavailable …`, `app uninstalled; …` and a failed or skipped
                // `boot rc=N` (rc=25 is the crash guard; no ` done` follows) anywhere.
                + "  if grep -qE ' (done|already up|payload missing)$| (guard mismatch|autoload pending|cmd wifi unavailable|app uninstalled)| boot rc=[1-9]' \"$MOD/boot.log\" 2>/dev/null; then\n"
                + "    echo BUSY=0; exit 0\n"
                + "  fi\n"
                + "  echo BUSY=1; exit 0\n"
                + "fi\n"
                + "echo BUSY=1\n";
        boolean waited = false;
        for (int i = 0; i < 30; i++) {
            if (StackState.read(app.getFilesDir()).up()) {
                return true;
            }
            Su.Result r = Su.sh(checkCmd, 3_000L);
            if (!r.ok() || !r.output.contains("BUSY=1")) {
                return waited;
            }
            if (!waited) {
                Log.i(TAG, "boot-module| service.sh still running; waiting for boot completion");
                waited = true;
            }
            try {
                Thread.sleep(1_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return waited;
            }
        }
        return waited;
    }

    private static String readPeerName(Context app) {
        try {
            SettingsScreen screen = SettingsScreen.open(SettingsFile.of(app).toPath());
            SettingsScreen.Setting setting = screen.setting("device.name");
            return setting == null ? "" : setting.value().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 检查开机模块是否已由 service.sh 成功拉起并同步回执与驱动状态标记到应用目录，避免解锁后重复拆装驱动。 */
    public static boolean syncReceiptFromModule(Context context) {
        Context app = context.getApplicationContext();
        String filesDir = app.getFilesDir().getAbsolutePath();
        String appStateDir = new File(DriverSetup.dir(app), "state").getAbsolutePath();
        String pkg = app.getPackageName();
        String cmd =
                "MOD=" + quote(MODULE_DIR) + "\n"
                + "MOD_STATE=\"$MOD/payload/state\"\n"
                + "APP_STATE=" + quote(appStateDir) + "\n"
                + "ST=\"$MOD_STATE/stack-state\"\n"
                + "FP=\"$MOD_STATE/stack-ko-sha\"\n"
                + "CUR_BOOT_FULL=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)\n"
                + "CUR_BOOT=$(printf '%s' \"$CUR_BOOT_FULL\" | cut -d- -f1)\n"
                + "if [ -n \"$CUR_BOOT_FULL\" ] && [ -f \"$MOD_STATE/stack-boot\" ] && [ \"$(cat \"$MOD_STATE/stack-boot\" 2>/dev/null)\" = \"$CUR_BOOT_FULL\" ]; then\n"
                + "  mkdir -p \"$APP_STATE\" && chmod 700 \"$APP_STATE\" 2>/dev/null || true\n"
                + "  rm -f \"$APP_STATE/wifi-stack\"\n"
                + "  for m in stack-boot mac-swapped qca-swapped provider-added stock-wonder-removed stock-mac-path stock-qca-path stock-wonder-path stack-ko-sha wifi-before wifi-stack pack-chosen stack-sleeping; do\n"
                + "    [ -f \"$MOD_STATE/$m\" ] && cp -f \"$MOD_STATE/$m\" \"$APP_STATE/$m\" 2>/dev/null || true\n"
                + "  done\n"
                + "fi\n"
                + "[ -f \"$ST\" ] || exit 1\n"
                + "LINE=$(cat \"$ST\" 2>/dev/null)\n"
                + "case \"$LINE\" in\n"
                + "  *\"boot=$CUR_BOOT\"*) ;;\n"
                + "  *) exit 2 ;;\n"
                + "esac\n"
                + "UID_APP=$(stat -c '%u:%g' " + quote(filesDir) + " 2>/dev/null)\n"
                + "cp -f \"$ST\" " + quote(filesDir + "/stack-state") + "\n"
                + "[ -f \"$FP\" ] && cp -f \"$FP\" " + quote(filesDir + "/stack-ko-sha") + " || true\n"
                + "if [ -n \"$UID_APP\" ]; then\n"
                + "  chown \"$UID_APP\" " + quote(filesDir + "/stack-state") + " " + quote(filesDir + "/stack-ko-sha") + " 2>/dev/null || true\n"
                + "fi\n"
                + "chmod 0644 " + quote(filesDir + "/stack-state") + " " + quote(filesDir + "/stack-ko-sha") + " 2>/dev/null || true\n"
                + "echo SYNCED=$pkg\n".replace("$pkg", pkg);
        Su.Result r = Su.sh(cmd, 5_000L);
        return r.ok() && r.output.contains("SYNCED=");
    }

    private static boolean needsModuleSync(Context app) {
        String checkCmd =
                "MOD=" + quote(MODULE_DIR) + "\n"
                + "[ -d \"$MOD\" ] && [ -f \"$MOD/service.sh\" ] && [ -f \"$MOD/payload/SHA256SUMS\" ] || { echo NEED=1; exit 0; }\n"
                + "VC=$(sed -n 's/^versionCode=//p' \"$MOD/module.prop\" 2>/dev/null | head -n 1)\n"
                + "if [ \"$VC\" != \"" + BuildConfig.VERSION_CODE + "\" ]; then echo NEED=1; exit 0; fi\n"
                + "if ! grep -q 'sleep rc=' \"$MOD/service.sh\" 2>/dev/null; then echo NEED=1; exit 0; fi\n"
                + "APP_SUM=" + quote(new File(DriverSetup.dir(app), "SHA256SUMS").getAbsolutePath()) + "\n"
                + "if [ -f \"$APP_SUM\" ] && ! cmp -s \"$APP_SUM\" \"$MOD/payload/SHA256SUMS\" 2>/dev/null; then echo NEED=1; exit 0; fi\n"
                + "echo NEED=0\n";
        Su.Result r = Su.sh(checkCmd, 5_000L);
        return !r.ok() || r.output.contains("NEED=1");
    }

    private static String installOrSyncModule(Context app) {
        File local = DriverSetup.dir(app);
        try {
            DriverSetup.unpack(app, local);
            // DriverSetup.unpack 只解包清单中列出的载荷文件，这里补落盘 SHA256SUMS 供模块指纹比对与增量同步使用。
            File manifestFile = new File(local, "SHA256SUMS");
            try (InputStream in = app.getAssets().open("kernel/SHA256SUMS");
                 FileOutputStream out = new FileOutputStream(manifestFile)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
        } catch (IOException e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        String moduleProp = buildModuleProp();
        String serviceSh = buildServiceScript(app.getPackageName(), KernelPayload.bundled(app));
        // Only the modules of the pack(s) the boot autoload may load: a candidate tested on
        // this model, or the one a manual install recorded. The app's own directory keeps
        // every candidate; the payload is not a second copy of all of them.
        java.util.Set<String> keep = new java.util.LinkedHashSet<>();
        for (KernelPayload.Pack p : KernelPayload.autoloadPacksForDevice(app)) {
            keep.addAll(p.modules());
        }
        Log.i(TAG, "boot-module| payload modules: " + (keep.isEmpty() ? "none (waiting for a manual install)" : keep));
        String cmd = moduleSyncScript(MODULE_DIR, PAYLOAD_DIR, local.getAbsolutePath(), moduleProp, serviceSh, keep);
        Su.Result r = Su.sh(cmd, 25_000L);
        if (!r.ok() || !r.output.contains("MODULE_OK")) {
            return r.output.isEmpty() ? ("exit=" + r.exit) : r.firstLine();
        }
        return null;
    }

    /**
     * The root shell that (re)deploys the boot module: module.prop and service.sh always; the
     * userspace files and every pack's env when the payload manifest changed; and the kernel
     * modules reconciled with {@code keep} every time -- anything else in the payload goes
     * (including the modules of a pack a newer APK no longer carries), and what is missing or
     * different is copied from {@code src}. The manual-install record comes along too.
     */
    static String moduleSyncScript(String mod, String pay, String src, String moduleProp, String serviceSh,
            java.util.Collection<String> keep) {
        StringBuilder keepWords = new StringBuilder();
        for (String k : keep) {
            keepWords.append(' ').append(shellWord(k));
        }
        return "set -e\n"
                + "MOD=" + quote(mod) + "\n"
                + "PAY=" + quote(pay) + "\n"
                + "SRC=" + quote(src) + "\n"
                + "KEEP='" + keepWords + " '\n"
                + "mkdir -p \"$PAY\"\n"
                + "rm -f \"$MOD/disable\" \"$MOD/remove\"\n"
                + "cat <<'OP_MODPROP_EOF' > \"$MOD/module.prop\"\n"
                + moduleProp + "\n"
                + "OP_MODPROP_EOF\n"
                + "cat <<'OP_SERVICESH_EOF' > \"$MOD/service.sh\"\n"
                + serviceSh + "\n"
                + "OP_SERVICESH_EOF\n"
                + "chmod 0644 \"$MOD/module.prop\"\n"
                + "chmod 0755 \"$MOD/service.sh\"\n"
                + "NEED_COPY=1\n"
                + "if [ -f \"$SRC/SHA256SUMS\" ] && [ -f \"$PAY/SHA256SUMS\" ] && cmp -s \"$SRC/SHA256SUMS\" \"$PAY/SHA256SUMS\" \\\n"
                + "    && [ -f \"$PAY/awdl-stack.sh\" ]; then\n"
                + "  NEED_COPY=0\n"
                + "fi\n"
                + "if [ \"$NEED_COPY\" = 1 ]; then\n"
                + "  rm -f \"$PAY\"/pack-*.env 2>/dev/null || true\n"
                + "  for f in awdl-stack.sh awdld wonder-ven SHA256SUMS packs.tsv pack-symbols.txt; do\n"
                + "    if [ -f \"$SRC/$f\" ]; then cp -f \"$SRC/$f\" \"$PAY/$f\"; fi\n"
                + "  done\n"
                + "  for f in \"$SRC\"/pack-*.env; do\n"
                + "    if [ -f \"$f\" ]; then cp -f \"$f\" \"$PAY/${f##*/}\"; fi\n"
                + "  done\n"
                + "  chmod 0755 \"$PAY/awdl-stack.sh\" \"$PAY/awdld\" \"$PAY/wonder-ven\" 2>/dev/null || true\n"
                + "  chmod 0644 \"$PAY/SHA256SUMS\" 2>/dev/null || true\n"
                + "fi\n"
                + "for f in \"$PAY\"/*.ko; do\n"
                + "  [ -f \"$f\" ] || continue\n"
                + "  case \"$KEEP\" in *\" ${f##*/} \"*) ;; *) rm -f \"$f\" ;; esac\n"
                + "done\n"
                + "for k in $KEEP; do\n"
                + "  [ -f \"$SRC/$k\" ] || continue\n"
                + "  if ! cmp -s \"$SRC/$k\" \"$PAY/$k\" 2>/dev/null; then cp -f \"$SRC/$k\" \"$PAY/$k\"; chmod 0644 \"$PAY/$k\"; fi\n"
                + "done\n"
                // 手动装成功过的记录（脚本 record_install 写在 App 的 state 里）：模块是后来才开的、
                // 或关掉又开（模块目录整个删过）时，从这里带过去。
                + "if [ -f \"$SRC/state/manual-install\" ]; then\n"
                + "  mkdir -p \"$PAY/state\" && cp -f \"$SRC/state/manual-install\" \"$PAY/state/manual-install\" || true\n"
                + "fi\n"
                // 6 GHz 频段的选择（SixGhz 写在 App 的 files 里，即 $SRC 的上一层）：开机自动加载在首次
                // 解锁前读不到 App 的文件，读的是这一份。没有文件就是关。
                + "if [ -f \"$SRC/../" + SixGhz.CHOICE_FILE + "\" ]; then\n"
                + "  mkdir -p \"$PAY/state\" && cp -f \"$SRC/../" + SixGhz.CHOICE_FILE + "\" \"$PAY/state/"
                + SixGhz.CHOICE_FILE + "\" || true\n"
                + "else\n"
                + "  rm -f \"$PAY/state/" + SixGhz.CHOICE_FILE + "\"\n"
                + "fi\n"
                + "echo MODULE_OK\n";
    }

    /** 上游与本分支旧版（1.0.6.2-sm8850 及以前）共用的开机模块目录。 */
    static final String LEGACY_MODULE_DIR = "/data/adb/modules/opairdrop_boot";
    /** 上游与本分支旧版的包名。 */
    static final String LEGACY_PACKAGE = "com.oshare.airdrop";

    /**
     * 清理旧包名留下的开机模块。
     *
     * <p>旧版模块的 service.sh 用 {@code /data/app/*}{@code /*$PKG*} 判断宿主还在不在，新包名
     * {@code com.oshare.airdrop.sm8850} 的安装目录正好匹配它：旧版卸载后，那个模块不会自清，
     * 每次开机继续装旧驱动，和本应用的模块抢。这里只删「确实属于 com.oshare.airdrop、而这个包
     * 已经不在」的那一个；旧包还装着（可能是上游原版）就不碰。一次 su，后台执行。
     */
    public static void cleanupLegacyModuleAsync(Context context) {
        Context app = context.getApplicationContext();
        RootInfo.Snapshot root = RootInfo.get();
        if (!root.checked) {
            // 冷启动时 root 往往还没探测完（实测 App.onCreate 里 granted 仍是 false，清理被跳过）：
            // 挂到同一轮探测上，结果出来再决定。
            RootInfo.probe(app, () -> {
                if (RootInfo.get().granted) {
                    runLegacyCleanup();
                }
            });
            return;
        }
        if (root.granted) {
            runLegacyCleanup();
        }
    }

    private static void runLegacyCleanup() {
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            String cmd = "OLD=" + quote(LEGACY_MODULE_DIR) + "\n"
                    + "[ -d \"$OLD\" ] || { echo NONE; exit 0; }\n"
                    + "grep -qE \"^PKG='?" + LEGACY_PACKAGE.replace(".", "\\\\.") + "'?$\" \"$OLD/service.sh\" 2>/dev/null"
                    + " || { echo FOREIGN; exit 0; }\n"
                    + "if [ -n \"$(pm path " + LEGACY_PACKAGE + " 2>/dev/null)\" ]; then echo OLD_APP_PRESENT; exit 0; fi\n"
                    + "touch \"$OLD/disable\"; rm -rf \"$OLD\" && echo REMOVED\n";
            Su.Result r = Su.sh(cmd, 8_000L);
            String out = r == null ? "" : String.valueOf(r.output).trim();
            if (out.contains("REMOVED")) {
                Log.i(TAG, "boot-module| removed the old-package module " + LEGACY_MODULE_DIR);
            } else if (out.contains("OLD_APP_PRESENT")) {
                Log.i(TAG, "boot-module| " + LEGACY_MODULE_DIR + " kept: " + LEGACY_PACKAGE + " is still installed");
            }
        });
    }

    public static void removeModule() {
        Su.sh("rm -rf " + quote(MODULE_DIR), 5_000L);
    }

    private static String buildModuleProp() {
        return "id=" + MODULE_ID + "\n"
                + "name=OPAirDrop SM8850 Boot Driver\n"
                + "version=v" + BuildConfig.VERSION_NAME + "\n"
                + "versionCode=" + BuildConfig.VERSION_CODE + "\n"
                + "author=いいの\n"
                + "description=Zero-mount early boot driver loader for OPAirDrop (strict driver-pack guard: board/SoC + kernel + WCN7851; a pack not tested on this model only after a manual install on this build; stops after a crash at boot; auto-disables on mismatch or app uninstall).";
    }

    /**
     * 开机守卫：本机平台与内核必须命中 APK 所带的某个驱动包（与 {@link KernelPayload#candidates}、
     * {@code awdl-stack.sh} 的挑包规则相同），否则自禁，防止 OTA 换内核后破坏原厂 Wi-Fi。
     *
     * <p>命中了还要能在开机时加载：本机型在这个包的 {@code devices.verified} 里（只对这个包算数），
     * 或者这个包已在当前内核与系统版本上被手动装成功过——{@code $PAY/state/manual-install} 那一行
     * （脚本 {@code record_install} 写，{@link KernelPayload#installLine} 同一写法）与本机此刻一字
     * 不差。写了本机机型却没实测过的包也一样要等。都不满足只记 {@code WAIT}，由 service.sh 什么都
     * 不做地退出，不自禁：人手动装成功后，下次开机就能加载。
     *
     * <p>需要 service.sh 先给出 {@code PLAT SOC MODEL UNAME BUILD PAY}。
     */
    static String packGuard(List<KernelPayload.Pack> packs) {
        StringBuilder sb = new StringBuilder("PACK_OK=0\nPACK_HIT=\nWAIT=\n")
                .append("MODEL_LC=$(printf '%s' \"$MODEL\" | tr 'A-Z' 'a-z')\n")
                .append("RECORD=$(cat \"$PAY/state/manual-install\" 2>/dev/null)\n");
        for (KernelPayload.Pack p : packs) {
            List<String> conds = new ArrayList<>();
            for (String b : p.boards) {
                conds.add("[ \"$PLAT\" = " + shellWord(b) + " ]");
            }
            for (String m : p.socModels) {
                conds.add("case \"$SOC\" in " + shellWord(m) + "*|" + shellWord(m.toLowerCase(Locale.US))
                        + "*) true ;; *) false ;; esac");
            }
            if (conds.isEmpty()) {
                continue;
            }
            String kernel = p.kernelGlob.isEmpty() ? "*" : p.kernelGlob;
            String id = shellWord(p.id);
            // 在本机型上实测过的包直接放行；其余（不论是否写了本机机型）要手动装成功过的记录。
            String verified = "false";
            if (!p.verified.isEmpty()) {
                List<String> alts = new ArrayList<>();
                for (String m : p.verified) {
                    alts.add(shellWord(m.toLowerCase(Locale.US)));
                }
                verified = "case \"$MODEL_LC\" in " + String.join("|", alts) + ") true ;; *) false ;; esac";
            }
            sb.append("if [ \"$PACK_OK\" = 0 ] && { ").append(String.join(" || ", conds)).append("; }; then\n")
                    .append("  case \"$UNAME\" in ").append(kernel.replaceAll("[^A-Za-z0-9._*?-]", "")).append(")\n")
                    .append("    if ").append(verified)
                    .append(" || [ \"$RECORD\" = \"pack=").append(id).append(" kernel=$UNAME build=$BUILD\" ]; then\n")
                    .append("      PACK_OK=1; PACK_HIT=").append(id).append("\n")
                    .append("    else\n")
                    .append("      WAIT=\"$WAIT ").append(id).append("\"\n")
                    .append("    fi ;;\n")
                    .append("  esac\n")
                    .append("fi\n");
        }
        return sb.toString();
    }

    /** 包字段只允许 [A-Za-z0-9._-]（构建期已拒绝引号与空白），这里再兜一次。 */
    private static String shellWord(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "");
    }

    static String buildServiceScript(String packageName, List<KernelPayload.Pack> packs) {
        return "#!/system/bin/sh\n"
                + "# APatch / KSU / Magisk 默认把 BusyBox 目录放在 PATH 最前面，其中的 runit `svc` 会遮蔽\n"
                + "# Android 系统 `/system/bin/svc`（导致 `svc wifi disable` 失败）。这里必须将系统目录置顶。\n"
                + "export PATH=\"/system/bin:/system/xbin:/vendor/bin:$PATH\"\n"
                + "MODDIR=${0%/*}\n"
                + "PAY=\"$MODDIR/payload\"\n"
                + "LOG=\"$MODDIR/boot.log\"\n"
                + "PKG=" + quote(packageName) + "\n"
                + "log() { printf '%s %s\\n' \"$(date '+%m-%d %H:%M:%S' 2>/dev/null || echo boot)\" \"$*\" >> \"$LOG\"; }\n"
                + "rm -f \"$LOG\"\n"
                + "log \"start path=$PATH\"\n"
                + "\n"
                + "# 1. 若宿主 App 已被卸载，自禁并清理，避免驱动模块残留。\n"
                + "if [ ! -d \"/data/user_de/0/$PKG\" ] && [ ! -d \"/data/data/$PKG\" ]; then\n"
                + "  FOUND_APP=0\n"
                + "  # 精确匹配「包名-」：较长的包名（如 com.oshare.airdrop.sm8850）不能冒充较短的。\n"
                + "  for d in /data/app/*/\"$PKG\"-* /data/app/\"$PKG\"-*; do\n"
                + "    [ -d \"$d\" ] && FOUND_APP=1 && break\n"
                + "  done\n"
                + "  if [ \"$FOUND_APP\" = 0 ]; then\n"
                + "    log \"app uninstalled; self-removing module\"\n"
                + "    touch \"$MODDIR/disable\"\n"
                + "    rm -rf \"$MODDIR\"\n"
                + "    exit 0\n"
                + "  fi\n"
                + "fi\n"
                + "\n"
                + "# 2. 严格三重硬件/内核校验（防止系统 OTA 换内核后破坏原厂 Wi-Fi）。\n"
                + "PLAT=$(getprop ro.board.platform)\n"
                + "SOC=$(getprop ro.soc.model)\n"
                + "MODEL=$(getprop ro.product.model)\n"
                + "UNAME=$(uname -r)\n"
                + "BUILD=$(getprop ro.build.fingerprint)\n"
                + "[ -n \"$BUILD\" ] || BUILD=$(getprop ro.build.display.id)\n"
                + packGuard(packs)
                + "WIFI_OK=0\n"
                + "for p in /sys/bus/pci/devices/*; do\n"
                + "  [ -f \"$p/vendor\" ] && [ -f \"$p/device\" ] || continue\n"
                + "  if [ \"$(cat \"$p/vendor\" 2>/dev/null)\" = \"0x17cb\" ] && [ \"$(cat \"$p/device\" 2>/dev/null)\" = \"0x110e\" ]; then\n"
                + "    WIFI_OK=1; break\n"
                + "  fi\n"
                + "done\n"
                + "if [ \"$WIFI_OK\" = 0 ] && ls -d /sys/bus/platform/devices/*cnss-peach* >/dev/null 2>&1; then\n"
                + "  if [ -f /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko ] || [ -f /vendor/lib/modules/qca_cld3_peach_v2.ko ]; then\n"
                + "    WIFI_OK=1\n"
                + "  fi\n"
                + "fi\n"
                + "# 只有没实测过、也没在这个系统上手动装成功过的包：什么都不做，也不自禁（人手动装成功后下次开机就能加载）。\n"
                + "if [ \"$PACK_OK\" != 1 ] && [ -n \"$WAIT\" ] && [ \"$WIFI_OK\" = 1 ]; then\n"
                + "  log \"autoload pending:$WAIT not verified on this model and not yet installed by hand on this kernel and system build; nothing loaded\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "if [ \"$PACK_OK\" != 1 ] || [ \"$WIFI_OK\" != 1 ]; then\n"
                + "  log \"guard mismatch plat=$PLAT/$SOC uname=$UNAME pack=${PACK_HIT:-none} wifi=$WIFI_OK; disabling module\"\n"
                + "  touch \"$MODDIR/disable\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "\n"
                + "# 3. 等待系统 Wi-Fi Binder 服务（cmd wifi）与 wlan0 均真正就绪（最多 60 秒），避免 early boot 竞态。\n"
                + "log \"secontext=$(id -Z 2>/dev/null)\"\n"
                + "i=0\n"
                + "while [ $i -lt 60 ]; do\n"
                + "  if [ \"$(getprop sys.boot_completed)\" = \"1\" ] && [ -d /sys/class/net/wlan0 ] && /system/bin/cmd wifi status >/dev/null 2>&1; then\n"
                + "    break\n"
                + "  fi\n"
                + "  sleep 1\n"
                + "  i=$((i + 1))\n"
                + "done\n"
                + "if ! /system/bin/cmd wifi status >/dev/null 2>&1; then\n"
                + "  log \"cmd wifi unavailable in service.sh context; deferring to app fallback\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "sleep 1\n"
                + "\n"
                + "# 4. 若本轮已加载且 awdltun0 在位则直接退出。\n"
                + "if [ -d /sys/class/net/awdltun0 ] && grep -q '^wonder ' /proc/modules 2>/dev/null; then\n"
                + "  log \"already up\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "\n"
                + "# 5. 执行驱动加载并立即休眠省电（不占用内核唤醒锁）。\n"
                + "if [ ! -f \"$PAY/awdl-stack.sh\" ]; then\n"
                + "  log \"payload missing\"\n"
                + "  exit 1\n"
                + "fi\n"
                + "chmod 0755 \"$PAY/awdl-stack.sh\" \"$PAY/awdld\" \"$PAY/wonder-ven\" 2>/dev/null || true\n"
                + "# 1) 必须显式用 /system/bin/sh（Android mksh）脱离 APatch/KSU BusyBox ASH_STANDALONE，避免 BusyBox `svc` 遮蔽 `/system/bin/svc`。\n"
                + "# 2) 必须通过匿名管道捕获输出再写 $LOG：若直接 `>> $LOG`，Binder 会把 `adb_data_file` FD 传给 system_server，被 SELinux 拒绝导致 `cmd wifi` 报 Failed transaction (2147483646)。\n"
                + "BOOT_OUT=$(BASE=\"$PAY\" BOOT_AUTOLOAD=1 /system/bin/sh \"$PAY/awdl-stack.sh\" boot \"\" </dev/null 2>&1)\n"
                + "RC=$?\n"
                + "printf '%s\\n' \"$BOOT_OUT\" >> \"$LOG\"\n"
                + "log \"boot rc=$RC\"\n"
                + "if [ \"$RC\" = 0 ]; then\n"
                + "  mkdir -p \"$PAY/state\"\n"
                + "  [ -f \"/data/data/$PKG/files/stack-state\" ] && cp -f \"/data/data/$PKG/files/stack-state\" \"$PAY/state/stack-state\" 2>/dev/null || true\n"
                + "  [ -f \"/data/data/$PKG/files/stack-ko-sha\" ] && cp -f \"/data/data/$PKG/files/stack-ko-sha\" \"$PAY/state/stack-ko-sha\" 2>/dev/null || true\n"
                + "  # 驱动已驻留内核；立即休眠拆除 wonder0/opairsharerx0 释放 wlan_passthrough 内核唤醒锁，\n"
                + "  # 防止重启后长时间锁屏未解锁期间持续持锁耗电。解锁后 App/Job 会走快路径秒级接管。\n"
                + "  SLEEP_OUT=$(BASE=\"$PAY\" /system/bin/sh \"$PAY/awdl-stack.sh\" sleep </dev/null 2>&1)\n"
                + "  SLEEP_RC=$?\n"
                + "  printf '%s\\n' \"$SLEEP_OUT\" >> \"$LOG\"\n"
                + "  log \"sleep rc=$SLEEP_RC\"\n"
                + "  log \"done\"\n"
                + "fi\n"
                + "exit 0";
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
