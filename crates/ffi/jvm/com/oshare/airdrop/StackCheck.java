package com.oshare.airdrop;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The bring-up receipt, driven against every shape the script can write.
 *
 * <p>All of these are sentences that can be wrong without an emulator: a partial bring-up
 * reported as ready, a failure reported with its code instead of its cause, a missing file
 * reported as a failure, a `detail=` containing spaces swallowing the fields before it. The
 * inputs are strings the script really produced on the phone — copied here verbatim, including
 * the empty slots ({@code ll=none}, {@code daemon=none}, {@code tun=absent}).
 *
 * <p>Run: {@code java com.oshare.airdrop.StackCheck <scratch directory>}
 *
 * <p>回执用例一律 {@code parse(text, "")}（桌面语义：本机不报 boot id）。CI 的 runner 是
 * Linux、有 {@code /proc/.../boot_id}——单参 {@code parse(text)} 会拿真实 boot id 对账，
 * 没有 {@code boot=} 字段的回执被判 stale，断言的句子全部换成「上次开机」。本地 Windows
 * 没有 /proc，同样的用例全绿——这就是「本机绿、CI 红」差一个操作系统的全部原因。
 */
public final class StackCheck {
    private static final List<String> failures = new ArrayList<>();
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: StackCheck <scratch directory>");
            System.exit(2);
        }
        File dir = new File(args[0]);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            System.err.println("cannot use " + dir);
            System.exit(2);
        }

        L10n.setOverride(L10n.Lang.ZH_CN);
        noReceiptIsNotAFailure(dir);
        aFullBringUpReadsAsReady(dir);
        aReceiptFromTheLastBootIsNotReady();
        aReceiptWithoutABootNameIsNotStaleWithoutEvidence();
        aLinkWithoutADaemonIsNotReady();
        anAbsentInterfaceSaysSo();
        aDriverSwapFailureNamesTheCause();
        aWifiFailureIsItsOwnStage();
        aDriverThatCouldNotStopAsksForARestart();
        anUnknownLineIsNeitherSuccessNorFailure();
        detailWithSpacesIsKeptWhole();
        paddingAndBlankLinesAreTolerated(dir);
        preflightFailuresGiveHumanNotices();
        localizedNoticesCoverAllFiveLanguages();
        L10n.clearOverride();

        System.out.println();
        if (!failures.isEmpty()) {
            System.out.println("FAILED " + failures.size() + " of " + checks);
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
        System.out.println("ok, " + checks + " checks");
    }

    /** Nothing written yet: "not run", not "failed", and the page must not claim otherwise. */
    private static void noReceiptIsNotAFailure(File dir) throws IOException {
        clear(dir);
        StackState.State state = StackState.read(dir);
        check("no receipt is not present", !state.present(), state.line());
        check("no receipt is not ready", !state.up(), state.standing().toString());
        check("no receipt is not a failure", !state.failed(), state.standing().toString());
        check("no receipt says the drivers were never installed",
                state.subtitle().contains("还没有回执"), state.subtitle());
    }

    /** The line a cold `boot` ended with on the phone, five runs in a row. */
    private static void aFullBringUpReadsAsReady(File dir) throws IOException {
        write(dir, "stack up iface=wonder0 freq=5745 ll=fe80::80ca:efff:fe94:508b"
                + " wifi=0 daemon=28854 tun=up");
        // 这条回执不带 boot= 字段：显式桌面语义读它，否则 Linux 上（/proc 有 boot id）
        // 会被判 stale，"ready" 的断言全反（评审 P1-23 的 CI 教训）。
        StackState.State state = StackState.read(dir, "");
        check("a full line is up", state.up(), state.standing().toString());
        check("the interface is read", "wonder0".equals(state.iface()), state.iface());
        check("the interface is present", state.ifacePresent(), state.iface());
        check("the frequency is read", state.freqMhz() == 5745, "" + state.freqMhz());
        check("the link-local is read", state.linkLocal().startsWith("fe80::"), state.linkLocal());
        check("the daemon pid is read", state.daemonPid() == 28854, "" + state.daemonPid());
        check("the tunnel is read", state.tunnelUp(), state.line());
        check("wifi=0 is off and not unknown", Boolean.FALSE.equals(state.wifiOn()),
                "" + state.wifiOn());
        check("nothing is missing", state.missing().isEmpty(), state.missing());
        check("the sentence names the interface and the channel",
                state.subtitle().contains("wonder0") && state.subtitle().contains("5745"),
                state.subtitle());
        check("a ready stack is not drawn as a failure", !state.failed(), state.subtitle());
    }

    /**
     * The receipt that outlived its boot: the worst sentence this screen can print.
     *
     * <p>Copied from a real cold boot on the phone — after {@code reboot}, with {@code lsmod}
     * showing no {@code wonder} and {@code /sys/class/net} holding no {@code wonder0}, the app
     * still showed the previous run's line and called it ready. Everything in it is a fact about
     * a phone that no longer exists, including the pid.
     */
    private static void aReceiptFromTheLastBootIsNotReady() {
        String lastBoot = "stack up boot=a1b2c3d4 iface=wonder0 freq=5745"
                + " ll=fe80::80ca:efff:fe94:508b wifi=0 daemon=28854 tun=up";

        StackState.State afterReboot = StackState.parse(lastBoot, "9f3c77e1");
        check("a receipt from the last boot is stale", afterReboot.stale(), afterReboot.boot());
        check("a receipt from the last boot is not up, whatever it says",
                !afterReboot.up(), afterReboot.standing().toString());
        check("its own word is not rewritten", afterReboot.standing() == StackState.Standing.UP,
                afterReboot.standing().toString());
        check("it is not drawn as a failure either", !afterReboot.failed(),
                afterReboot.standing().toString());
        check("the sentence says it is from the last boot",
                afterReboot.subtitle().contains("上次开机"), afterReboot.subtitle());
        check("the sentence does not claim ready", !afterReboot.subtitle().contains("已就绪"),
                afterReboot.subtitle());
        check("the boot it belongs to is still readable", "a1b2c3d4".equals(afterReboot.boot()),
                afterReboot.boot());
        check("the line is kept whole for the log", afterReboot.line().equals(lastBoot),
                afterReboot.line());

        StackState.State sameBoot = StackState.parse(lastBoot, "a1b2c3d4");
        check("the same boot is not stale", !sameBoot.stale(), sameBoot.boot());
        check("the same boot reads as ready", sameBoot.up(), sameBoot.subtitle());

        // A failure from the last boot says nothing about this one: it must not be shown as
        // this boot's failure, and it must not be shown as ready either.
        StackState.State staleFailure = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=16 stage=driver-swap detail=no wiphy", "9f3c77e1");
        check("a failure from the last boot is still stale", staleFailure.stale(),
                staleFailure.subtitle());
        check("a stale failure is not up", !staleFailure.up(), staleFailure.subtitle());
        check("a stale failure still names its stage", "driver-swap".equals(staleFailure.stage()),
                staleFailure.stage());
        check("a stale failure's sentence is about the boot, not the drivers",
                staleFailure.subtitle().contains("上次开机"), staleFailure.subtitle());
    }

    /**
     * No boot name on either side: the honest answer is "cannot tell", so nothing is demoted.
     *
     * <p>This is the shape of a receipt written by a script older than {@code boot=}, and it is
     * also every case in this file. If "unknown" were treated as "mismatch", the JVM check would
     * run on a desktop with no {@code /proc/sys/kernel/random/boot_id} and every ready receipt
     * here would silently become stale.
     */
    private static void aReceiptWithoutABootNameIsNotStaleWithoutEvidence() {
        String noBoot = "stack up iface=wonder0 freq=5745 ll=none wifi=0 daemon=7 tun=up";
        StackState.State unknownBoth = StackState.parse(noBoot, "");
        check("no boot anywhere is not stale", !unknownBoth.stale(), unknownBoth.boot());
        check("no boot anywhere still reads as ready", unknownBoth.up(),
                unknownBoth.subtitle());

        // But on a phone that does know its boot, a receipt that does not name one cannot be
        // about this boot: `boot=` is written by the same script on every exit.
        StackState.State oneSided = StackState.parse(noBoot, "9f3c77e1");
        check("a receipt with no boot on a phone that has one is stale", oneSided.stale(),
                oneSided.subtitle());
        check("that receipt is not up", !oneSided.up(), oneSided.subtitle());

        // `boot=unknown` is the script's own "I could not read my id". The run it belongs to
        // may be the one that just finished, so it must not be demoted on that word alone —
        // otherwise a successful install would be reported as stale by its own fallback.
        StackState.State couldNotTell = StackState.parse(
                "stack up boot=unknown iface=wonder0 freq=5745 ll=none wifi=0 daemon=7 tun=up",
                "9f3c77e1");
        check("boot=unknown is not evidence of an older boot", !couldNotTell.stale(),
                couldNotTell.boot());
        check("and it still reads as ready", couldNotTell.up(), couldNotTell.subtitle());
    }

    /** Link up, no daemon: the shape that used to be printed as if it were ready. */
    private static void aLinkWithoutADaemonIsNotReady() {
        StackState.State state = StackState.parse(
                "stack partial iface=wonder0 freq=5745 ll=fe80::80ca:efff:fe94:508b"
                        + " wifi=1 daemon=none tun=absent",
                "");
        check("a partial line is not up", !state.up(), state.standing().toString());
        check("a partial line is not a failure either", !state.failed(),
                state.standing().toString());
        check("a missing daemon is named", "daemon".equals(state.missing()), state.missing());
        check("daemon=none reads as no pid", state.daemonPid() == 0, "" + state.daemonPid());
        check("the sentence says the daemon did not start",
                state.subtitle().contains("守护进程"), state.subtitle());
        check("the sentence keeps the receipt for the log", state.subtitle().contains("stack partial"),
                state.subtitle());
    }

    /** No interface at all: the first thing that goes wrong on a cold boot. */
    private static void anAbsentInterfaceSaysSo() {
        StackState.State state = StackState.parse(
                "stack partial iface=absent freq=? ll=none wifi=1 daemon=none tun=absent",
                "");
        check("iface=absent is not present", !state.ifacePresent(), state.iface());
        check("an absent interface is what is missing", "link".equals(state.missing()),
                state.missing());
        check("the sentence names the missing interface",
                state.subtitle().contains("链路"), state.subtitle());
        check("a placeholder frequency is not a number", state.freqMhz() == 0,
                "" + state.freqMhz());
    }

    /** The rc=16 this week's debugging was about: named, and explained rather than numbered. */
    private static void aDriverSwapFailureNamesTheCause() {
        StackState.State state = StackState.parse("stack failed rc=16 stage=driver-swap"
                + " detail=wonder.ko loaded but registered no wiphy; see dmesg for wonder_probe",
                "");
        check("a failed line is a failure", state.failed(), state.standing().toString());
        check("a failed line is not up", !state.up(), state.standing().toString());
        check("the stage is read", "driver-swap".equals(state.stage()), state.stage());
        check("the code is read", state.rc() == 16, "" + state.rc());
        check("the detail is read whole",
                state.detail().startsWith("wonder.ko loaded") && state.detail().endsWith("wonder_probe"),
                state.detail());
        check("the sentence says the driver swap failed",
                state.subtitle().contains("换驱动失败"), state.subtitle());
        check("the sentence explains 16 instead of only numbering it",
                state.stageInWords().contains("-12"), state.stageInWords());
        check("the sentence carries the code", state.subtitle().contains("16"), state.subtitle());
    }

    /** The driver could not stop its link (rc=26): not an install that failed, a restart. */
    private static void aDriverThatCouldNotStopAsksForARestart() {
        StackState.State state = StackState.parse("stack failed boot=7bae0364 rc=26 stage=driver-stop"
                + " detail=the driver's stop failed: OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=7 timeout; retain resources",
                "7bae0364");
        check("a driver that could not stop is a failure", state.failed(), state.standing().toString());
        check("it is recognised as such", state.driverStopFailed(), state.stage());
        check("the sentence says it cannot be unloaded and asks for a restart",
                state.subtitle().contains("卸载不了") && state.subtitle().contains("重启手机"), state.subtitle());
        check("the sentence does not call it a failed install",
                !state.subtitle().contains("没装成"), state.subtitle());
        check("the notice says the same", state.notice().equals(state.subtitle()), state.notice());
        check("an install failure is not a stop failure",
                !StackState.parse("stack failed rc=16 stage=driver-swap", "").driverStopFailed(), "driver-swap");
        StackState.State retryable = StackState.parse("stack failed boot=7bae0364 rc=26 stage=driver-stop"
                + " detail=the driver's stop failed: WonderTap stop failed -110 (retry possible)", "7bae0364");
        check("a driver that can finish the stop sends the person to the page's uninstall first",
                retryable.subtitle().contains("先在本页点「卸载」") && retryable.subtitle().contains("仍被拒绝时再重启手机"),
                retryable.subtitle());
        check("... and only then to a restart", retryable.subtitle().indexOf("卸载")
                < retryable.subtitle().indexOf("重启手机"), retryable.subtitle());
        StackState.State busy = StackState.parse("stack failed boot=7bae0364 rc=27 stage=driver-busy"
                + " detail=frames still with the firmware; nothing changed, try again later", "7bae0364");
        check("frames still out ask for a later try",
                busy.subtitle().contains("请稍后再试") && !busy.subtitle().contains("重启"), busy.subtitle());
        check("frames still out are not a failed stop", !busy.driverStopFailed(), busy.stage());
        check("a stop failure of the last boot is over after the restart",
                !StackState.parse("stack failed boot=7bae0364 rc=26 stage=driver-stop", "11111111").driverStopFailed(),
                "stale");
    }

    /** Wi-Fi would not turn off: the stage before the swap, and a different cure. */
    private static void aWifiFailureIsItsOwnStage() {
        StackState.State wifiOff = StackState.parse("stack failed rc=4 stage=wifi"
                + " detail=Wi-Fi did not disable",
                "");
        check("the wifi stage is its own", "wifi".equals(wifiOff.stage()), wifiOff.stage());
        check("the sentence names Wi-Fi", wifiOff.subtitle().contains("Wi-Fi"),
                wifiOff.subtitle());
        check("the reason is quoted", wifiOff.subtitle().contains("did not disable"),
                wifiOff.subtitle());

        StackState.State precondition = StackState.parse(
                "stack failed rc=3 stage=precondition"
                        + " detail=module wonder is live and there is no marker for this boot",
                "");
        check("the precondition stage is explained",
                precondition.stageInWords().contains("本轮标记"), precondition.stageInWords());
        check("a precondition is not blamed on the drivers",
                !precondition.stageInWords().contains("驱动"), precondition.stageInWords());
    }

    /** An older or newer script: shown as written, never as a success. */
    private static void anUnknownLineIsNeitherSuccessNorFailure() {
        StackState.State state = StackState.parse("link ready iface=wonder0", "");
        check("an unknown line is not up", !state.up(), state.standing().toString());
        check("an unknown line is not a failure", !state.failed(), state.standing().toString());
        check("an unknown line is quoted, not summarised",
                state.subtitle().contains("link ready iface=wonder0"), state.subtitle());
    }

    /** `detail=` is the only field with spaces; it must not eat the fields before it. */
    private static void detailWithSpacesIsKeptWhole() {
        StackState.State state = StackState.parse("stack failed rc=2 stage=wifi"
                + " detail=cannot read the Wi-Fi state",
                "");
        check("a spaced detail is kept whole",
                "cannot read the Wi-Fi state".equals(state.detail()), state.detail());
        check("a spaced detail does not break the fields before it",
                "wifi".equals(state.stage()) && state.rc() == 2,
                state.stage() + "/" + state.rc());
    }

    /** A trailing newline, leading spaces, and an empty file: the three easy ones to get wrong. */
    private static void paddingAndBlankLinesAreTolerated(File dir) throws IOException {
        StackState.State padded = StackState.parse("  stack up iface=wonder0 freq=5745"
                + " ll=none wifi=unknown daemon=12 tun=up\n",
                "");
        check("surrounding whitespace is trimmed", padded.up(), padded.standing().toString());
        check("wifi=unknown is three-valued, not off", padded.wifiOn() == null,
                "" + padded.wifiOn());
        check("ll=none is not an address", "none".equals(padded.linkLocal()), padded.linkLocal());

        write(dir, "");
        StackState.State blank = StackState.read(dir);
        check("an empty file is not present", !blank.present(), blank.line());
        check("an empty file is not a failure", !blank.failed(), blank.standing().toString());

        blank = StackState.parse(null, "");
        check("null is not present", !blank.present(), blank.line());
    }

    /** Preflight failures turn raw PCI/platform receipts into direct Chinese notices. */
    private static void preflightFailuresGiveHumanNotices() {
        StackState.State gt8 = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported Wi-Fi chip (expected WCN7851 17cb:110e;"
                        + " pci=17cb:011c(060400),17cb:1107(028000);"
                        + " loaded=qca_cld3_kiwi_v2; stock=qca_cld3_kiwi_v2.ko,qca_cld3_peach_v2.ko)",
                "a1b2c3d4");
        check("GT8 WCN7850 notice names the chip",
                "暂不支持高通 WCN7850 Wi-Fi 芯片".equals(gt8.notice()), gt8.notice());
        check("GT8 subtitle does not duplicate rc=22",
                gt8.subtitle().contains("暂不支持高通 WCN7850 Wi-Fi 芯片")
                        && gt8.subtitle().indexOf("rc=22") == gt8.subtitle().lastIndexOf("rc=22"),
                gt8.subtitle());

        StackState.State gt8PciOnly = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported Wi-Fi chip (expected WCN7851 17cb:110e;"
                        + " pci=17cb:011c(060400),17cb:1107(028000); loaded=none; stock=none)",
                "a1b2c3d4");
        check("GT8 PCI-only path skips bridge and maps 17cb:1107 to WCN7850",
                "暂不支持高通 WCN7850 Wi-Fi 芯片".equals(gt8PciOnly.notice()),
                gt8PciOnly.notice());

        StackState.State loadedOnly = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported Wi-Fi driver loaded (expected qca_cld3_peach_v2;"
                        + " pci=17cb:011c(060400); loaded=qca_cld3_peach; stock=qca_cld3_peach.ko)",
                "a1b2c3d4");
        check("loaded-only peach driver maps to WCN7851 (v1)",
                "暂不支持高通 WCN7851 (v1) Wi-Fi 芯片".equals(loadedOnly.notice()),
                loadedOnly.notice());

        StackState.State unknownPci = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported Wi-Fi chip (expected WCN7851 17cb:110e;"
                        + " pci=17cb:011c(060400),17cb:1199(028000); loaded=none; stock=none)",
                "a1b2c3d4");
        check("unknown PCI Wi-Fi ID is preserved in notice",
                "暂不支持当前 Wi-Fi 芯片（17cb:1199）".equals(unknownPci.notice()),
                unknownPci.notice());

        StackState.State legacyChip = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported Wi-Fi chip (expected WCN7851 17cb:110e)",
                "a1b2c3d4");
        check("legacy Wi-Fi receipt falls back cleanly",
                "暂不支持当前 Wi-Fi 芯片".equals(legacyChip.notice()), legacyChip.notice());

        StackState.State socKnown = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported platform: pineapple (expected sun / SM8750)",
                "a1b2c3d4");
        check("known platform codename maps to friendly SoC name",
                "暂不支持该设备处理器（骁龙 8 Gen 3）".equals(socKnown.notice()), socKnown.notice());

        StackState.State socUnknown = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight"
                        + " detail=unsupported platform: exynos2500 (expected sun / SM8750)",
                "a1b2c3d4");
        check("unknown platform keeps raw codename",
                "暂不支持该设备处理器（exynos2500）".equals(socUnknown.notice()),
                socUnknown.notice());

        StackState.State kernel = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=21 stage=preflight"
                        + " detail=kernel mismatch: device=6.1.75 module=6.6.118",
                "a1b2c3d4");
        check("rc=21 notice names kernel version",
                "暂不支持当前系统内核版本".equals(kernel.notice()), kernel.notice());

        // The OnePlus 15 report of 2026-12-16: same 6.12, next KMI generation.
        StackState.State kmi = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=21 stage=preflight"
                        + " detail=kernel mismatch: device=6.12.69-android16-6-g5fd39602326e-ab16372235-4k"
                        + " module=6.12.38-android16-5-o-g150cab866c66-4k",
                "a1b2c3d4");
        check("a KMI generation change names both generations",
                kmi.subtitle().contains("android16-6") && kmi.subtitle().contains("只支持 android16-5"),
                kmi.subtitle());
        check("a KMI generation change is not called an old system", !kmi.systemTooOld(), kmi.subtitle());

        // The 15T on PLZ110_16.0.5.701 of the same day: no factory Wonder yet.
        StackState.State old = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=21 stage=preflight"
                        + " detail=system too old: no factory wonder.ko (pack canoe needs a system build that ships Wonder)",
                "a1b2c3d4");
        check("a system without the factory Wonder is too old", old.systemTooOld(), old.detail());
        check("too old says to update the system", "系统版本太旧，请先升级系统".equals(old.notice()), old.notice());
        check("too old names the tested build", old.subtitle().contains("PLZ110_16.0.10.500"), old.subtitle());

        // A refused insmod: the kernel's reason rides on the detail, the code is said once.
        StackState.State refused = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=12 stage=driver-swap detail=the driver swap failed at rc=12;"
                        + " kernel: unknown symbol cnss_set_vendor_wonder_priv_data in qca_cld3_peach_v2",
                "a1b2c3d4");
        check("the kernel's refusal is read",
                "unknown symbol cnss_set_vendor_wonder_priv_data in qca_cld3_peach_v2".equals(refused.kernelRefusal()),
                refused.kernelRefusal());
        check("the refusal is in the sentence",
                refused.subtitle().contains("cnss_set_vendor_wonder_priv_data"), refused.subtitle());
        check("rc=12 is said once", refused.subtitle().indexOf("rc=12") == refused.subtitle().lastIndexOf("rc=12"),
                refused.subtitle());
        check("a refusal's notice blames the mismatch", refused.notice().contains("不匹配"), refused.notice());

        // Report A: wonder_probe's own cause (no rate control algorithm), which no retry fixes.
        StackState.State rateControl = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=16 stage=driver-swap detail=the driver swap failed at rc=16;"
                        + " kernel: wonder_probe: mac80211 has no rate control algorithm for it"
                        + " (Failed to select rate control algorithm, Ret: -2)",
                "a1b2c3d4");
        check("the probe's cause is the refusal", rateControl.kernelRefusal().startsWith(
                "wonder_probe: mac80211 has no rate control algorithm"), rateControl.kernelRefusal());
        check("the probe's cause is in the sentence",
                rateControl.subtitle().contains("Failed to select rate control algorithm"), rateControl.subtitle());
        check("rc=16 with a cause does not guess memory", !rateControl.subtitle().contains("-12")
                && !rateControl.subtitle().contains("内存"), rateControl.subtitle());
        // A cause that may pass (memory) is said, but is not a refusal.
        StackState.State memory = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=16 stage=driver-swap detail=the driver swap failed at rc=16;"
                        + " wonder_probe: out of memory (Ret: -12)",
                "a1b2c3d4");
        check("a memory cause is no refusal", memory.kernelRefusal().isEmpty(), memory.kernelRefusal());
        check("rc=16 without a cause keeps the guess", memory.subtitle().contains("-12"), memory.subtitle());

        StackState.State abi = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=21 stage=preflight detail=driver interface mismatch:"
                        + " op15-kmi6a17: qca_cld3_peach_v2.op15-kmi6a17.ko first_missing=cnss_get_wlan_tsf_gpio;"
                        + " op15-kmi6: qca_cld3_peach_v2.op15-kmi6.ko first_differ=cfg80211_inform_bss_frame_data",
                "a1b2c3d4");
        check("an interface mismatch is its own kind", "interface-mismatch".equals(abi.unsupportedKind()),
                abi.unsupportedKind());
        check("an interface mismatch says Wi-Fi was not touched", abi.subtitle().contains("Wi-Fi 没有被改动"),
                abi.subtitle());
        check("an interface mismatch notice", abi.notice().contains("驱动接口对不上"), abi.notice());
        check("a KMI change is a kernel mismatch", "kernel-mismatch".equals(kmi.unsupportedKind()),
                kmi.unsupportedKind());
        check("an interface mismatch never says the phone is not SM8850",
                !abi.subtitle().contains("SM8850") && !abi.notice().contains("SM8850"), abi.subtitle());

        // Only packs built for another model, and none could be confirmed: not a mismatch,
        // not an unsupported SoC.
        StackState.State unverified = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=21 stage=preflight detail=driver interface unverified:"
                        + " op15-kmi6: no factory module to compare with; op15-kmi6a17: no awdld to check it",
                "a1b2c3d4");
        check("an unverified compat pack is its own kind", "interface-unverified".equals(unverified.unsupportedKind()),
                unverified.unsupportedKind());
        check("unverified says nothing was installed and Wi-Fi untouched",
                unverified.subtitle().contains("没有安装") && unverified.subtitle().contains("Wi-Fi 没有被改动"),
                unverified.subtitle());
        check("unverified never says the phone is not SM8850", !unverified.subtitle().contains("SM8850"),
                unverified.subtitle());

        // The Find X9 Ultra / ColorOS 17 15T reports of 2026-12-16: an SM8850 phone whose kernel
        // generation has no pack is told so, not that it is not SM8850.
        StackState.State noPack = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=no driver pack for this phone:"
                        + " board=canoe soc=SM8850 model=PLZ110"
                        + " kernel=6.12.69-android16-6-g5fd39602326e-ab16372235-4k (packs: canoe op15-kmi5 )",
                "a1b2c3d4");
        check("an SM8850 phone without a pack hears about its kernel",
                noPack.subtitle().contains("6.12-android16-6") && noPack.subtitle().contains("还没有适配"),
                noPack.subtitle());
        check("an SM8850 phone without a pack is not told it is unsupported hardware",
                !noPack.subtitle().contains("目前仅支持"), noPack.subtitle());
        check("its notice names the kernel too", noPack.notice().contains("6.12-android16-6"), noPack.notice());
        check("it names the phone's own SoC", noPack.subtitle().contains("SM8850"), noPack.subtitle());
        // The OnePlus 15R / Ace 6T / realme Neo 8 report board canoe too, and are probably SM8845.
        StackState.State sm8845 = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=no driver pack for this phone:"
                        + " board=canoe soc=SM8845 model=CPH2769"
                        + " kernel=6.12.80-android16-7-g0-ab1-4k (packs: canoe x9u-kmi6a17 )",
                "a1b2c3d4");
        check("an SM8845 on canoe is told about its kernel, by its own SoC",
                sm8845.subtitle().contains("SM8845") && sm8845.subtitle().contains("6.12-android16-7"),
                sm8845.subtitle());
        check("an SM8845 on canoe is never called SM8850",
                !sm8845.subtitle().contains("SM8850") && !sm8845.notice().contains("SM8850"), sm8845.subtitle());
        StackState.State otherSoc = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=no driver pack for this phone:"
                        + " board=sun soc=SM8750 model=PJZ110 kernel=6.6.66-android15-8-gabc-4k (packs: canoe )",
                "a1b2c3d4");
        check("another SoC still hears that only SM8850 is supported",
                otherSoc.subtitle().contains("SM8850"), otherSoc.subtitle());
        StackState.State wcn7750 = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=unsupported Wi-Fi driver loaded"
                        + " (expected qca_cld3_peach_v2; loaded=qca_cld3_wcn7750)",
                "a1b2c3d4");
        check("a WCN7750 phone is told its chip", wcn7750.notice().contains("WCN7750"), wcn7750.notice());

        StackState.State conflict = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=24 stage=preflight"
                        + " detail=conflicting root module: opairdrop_boot,owly (ships qca_cld3_peach_v2.ko/wonder.ko)",
                "a1b2c3d4");
        check("rc=24 names the conflicting modules",
                conflict.notice().contains("opairdrop_boot,owly"), conflict.notice());
        check("rc=24 says how to fix it", conflict.subtitle().contains("禁用或卸载"), conflict.subtitle());

        StackState.State eperm = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=18 stage=driver-swap detail=the driver swap failed at rc=18",
                "a1b2c3d4");
        check("rc=18 blames permissions", eperm.notice().contains("权限"), eperm.notice());

        StackState.State noReason = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=12 stage=driver-swap detail=the driver swap failed at rc=12",
                "a1b2c3d4");
        check("no refusal, no refusal text", noReason.kernelRefusal().isEmpty(), noReason.kernelRefusal());
        check("rc=12 without a reason keeps the plain notice",
                "加载 AWDL 驱动模块失败".equals(noReason.notice()), noReason.notice());

        StackState.State missingKo = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=20 stage=preflight"
                        + " detail=missing kernel module: wonder.ko",
                "a1b2c3d4");
        check("rc=20 notice names missing driver files",
                "驱动文件缺失，请重新安装应用".equals(missingKo.notice()), missingKo.notice());

        StackState.State up = StackState.parse(
                "stack up boot=a1b2c3d4 iface=wonder0 freq=5745 ll=fe80::1 wifi=0 daemon=12 tun=up",
                "a1b2c3d4");
        check("up state returns empty failure notice", up.notice().isEmpty(), up.notice());
    }

    private static void clear(File dir) {
        for (String name : dir.list()) {
            new File(dir, name).delete();
        }
    }

    private static void write(File dir, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(new File(dir, StackState.RECEIPT))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void localizedNoticesCoverAllFiveLanguages() {
        StackState.State kiwi = StackState.parse(
                "stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=unsupported wi-fi chip: pci=17cb:1107(0x028000)",
                "a1b2c3d4");
        L10n.setOverride(L10n.Lang.EN);
        check("EN preflight notice names Qualcomm WCN7850",
                kiwi.notice().contains("Qualcomm WCN7850"), kiwi.notice());
        L10n.setOverride(L10n.Lang.ZH_HANT);
        check("ZH_HANT preflight notice uses Traditional Chinese",
                kiwi.notice().contains("晶片") && kiwi.notice().contains("WCN7850"), kiwi.notice());
        L10n.setOverride(L10n.Lang.JA);
        check("JA preflight notice uses Japanese",
                kiwi.notice().contains("未対応") && kiwi.notice().contains("WCN7850"), kiwi.notice());
        L10n.setOverride(L10n.Lang.KO);
        check("KO preflight notice uses Korean",
                kiwi.notice().contains("지원되지 않습니다") && kiwi.notice().contains("WCN7850"), kiwi.notice());
        L10n.setOverride(L10n.Lang.ZH_CN);
    }

    private static void check(String what, boolean ok, String detail) {
        checks++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what + (ok ? "" : "  <- " + detail));
        if (!ok) {
            failures.add(what + "  <- " + detail);
        }
    }
}
