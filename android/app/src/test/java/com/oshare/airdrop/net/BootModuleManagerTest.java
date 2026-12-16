package com.oshare.airdrop.net;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 纯 JVM 单元测试：开机自动加载按驱动包（平台 + 内核，机型只分先后）与 WCN7851 的校验规则。
 *
 * <p>守卫在 POSIX shell 里真跑（默认 {@code sh}；设环境变量 {@code TEST_SH} 换成 mksh 之类，
 * 与 Android 的 {@code /system/bin/sh} 更接近），与 service.sh 的跑法相同。
 */
public class BootModuleManagerTest {

    static final String KMI6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
    static final String BUILD = "OPPO/PMA120/OP5D:16/BP2A.250605.015/V.1a2b:user/release-keys";

    @Test
    public void bootGuardAcceptsExactlyThePackedPlatforms() throws Exception {
        // Packs without a model list are compat for every phone: they need a manual install.
        String guard = BootModuleManager.packGuard(KernelPayloadTest.packs());
        assertTrue(guard.contains("PACK_OK=0"));
        assertTrue(guard.contains("[ \"$PLAT\" = canoe ]"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.12.*-android16*)"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.6.*-android15*)"));
        String canoe = "6.12.38-android16-5-g844001fb8721-ab14552068-4k";
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PLZ110", canoe, BUILD, ""));
        assertEquals("canoe", runGuard(guard, "canoe", "SM8850", "PLZ110", canoe, BUILD,
                KernelPayload.compatLine("canoe", canoe, BUILD)));
        assertEquals("sun", runGuard(guard, "sun", "SM8750", "", "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k",
                BUILD, KernelPayload.compatLine("sun", "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k", BUILD)));
        assertEquals("sun", runGuard(guard, "qcom", "SM8750", "", "6.6.30-android15-8", BUILD,
                KernelPayload.compatLine("sun", "6.6.30-android15-8", BUILD)));
        assertEquals("", runGuard(guard, "sun", "SM8750", "", "6.12.1-android16-0", BUILD,
                KernelPayload.compatLine("sun", "6.12.1-android16-0", BUILD)));
        assertEquals("", runGuard(guard, "pineapple", "SM8650", "", "6.1.75-android14-11", BUILD, ""));
    }

    @Test
    public void namedPacksLoadAtBootCompatOnesWaitForAManualInstall() throws Exception {
        List<KernelPayload.Pack> packs = KernelPayload.parse(KernelPayloadTest.TSV_15);
        String guard = BootModuleManager.packGuard(packs);
        String kmi5 = "6.12.38-android16-5-gbe6292a1543d-ab14525421-4k";
        // Named: no marker needed, and the model is matched whatever its case.
        assertEquals("canoe", runGuard(guard, "canoe", "SM8850", "PLZ110", kmi5, BUILD, ""));
        assertEquals("op15-kmi6", runGuard(guard, "canoe", "SM8850", "cph2747", KMI6, BUILD, ""));
        // A 15 on KMI 5: the 15T's pack is compat there. Before a manual install: nothing,
        // and the guard says what it is waiting for instead of disabling the module.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PLK110-X", kmi5, BUILD, ""));
        assertEquals(" canoe op15-kmi5", runGuardWait(guard, "canoe", "SM8850", "PLK110-X", kmi5, BUILD, ""));
        // An OPPO on KMI 6 (no pack names it). After a manual install of op15-kmi6a17 on
        // exactly this kernel and build: that pack.
        String marker = KernelPayload.compatLine("op15-kmi6a17", KMI6, BUILD);
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD, ""));
        assertEquals("op15-kmi6a17", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD, marker));
        // After an OTA (new build, or new kernel) the marker no longer counts.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD + ".1", marker));
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120",
                "6.12.70-android16-6-g0-ab1-4k", BUILD, marker));
        // Model unknown: nothing is named, so the same rule.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "", kmi5, BUILD, ""));
        // No pack for the kernel generation: no hit and nothing to wait for (the module disables itself).
        assertEquals("", runGuardWait(guard, "canoe", "SM8850", "PMA120", "6.12.80-android16-7", BUILD, ""));
    }

    /** service.sh as generated: the compat wait exits without disabling, and the script is told it is autoload. */
    @Test
    public void serviceScriptWaitsForCompatAndMarksItselfAsAutoload() {
        String script = BootModuleManager.buildServiceScript("com.oshare.airdrop", KernelPayloadTest.packs());
        int wait = script.indexOf("compat pending:");
        int mismatch = script.indexOf("guard mismatch");
        assertTrue(wait > 0 && mismatch > wait);
        assertTrue(script.substring(wait, mismatch).contains("exit 0"));
        assertFalse(script.substring(wait, mismatch).contains("disable"));
        assertTrue(script.contains("BUILD=$(getprop ro.build.fingerprint)"));
        assertTrue(script.contains("BOOT_AUTOLOAD=1 /system/bin/sh \"$PAY/awdl-stack.sh\" boot"));
    }

    private static String runGuard(String guard, String plat, String soc, String model, String uname,
            String build, String marker) throws Exception {
        return run(guard, plat, soc, model, uname, build, marker,
                "[ \"$PACK_OK\" = 1 ] && printf %s \"$PACK_HIT\"\n");
    }

    private static String runGuardWait(String guard, String plat, String soc, String model, String uname,
            String build, String marker) throws Exception {
        return run(guard, plat, soc, model, uname, build, marker,
                "[ \"$PACK_OK\" = 1 ] || printf %s \"$COMPAT_WAIT\"\n");
    }

    /** Runs the generated guard in a POSIX shell, the way service.sh does. */
    private static String run(String guard, String plat, String soc, String model, String uname,
            String build, String marker, String tail) throws Exception {
        File pay = Files.createTempDirectory("opairdrop-guard").toFile();
        try {
            if (!marker.isEmpty()) {
                File state = new File(pay, "state");
                assertTrue(state.mkdirs());
                Files.write(new File(state, "compat-verified").toPath(),
                        (marker + "\n").getBytes(StandardCharsets.UTF_8));
            }
            String script = "PAY='" + pay.getAbsolutePath() + "'\nPLAT='" + plat + "'\nSOC='" + soc
                    + "'\nMODEL='" + model + "'\nUNAME='" + uname + "'\nBUILD='" + build + "'\n"
                    + guard + tail;
            Process p = new ProcessBuilder(shell(), "-c", script).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            return out.replace("\n", "");
        } finally {
            new File(pay, "state/compat-verified").delete();
            new File(pay, "state").delete();
            pay.delete();
        }
    }

    /** The shell the guard runs in: {@code TEST_SH} (e.g. mksh) or the system's {@code sh}. */
    static String shell() {
        String sh = System.getenv("TEST_SH");
        return sh == null || sh.isEmpty() ? "sh" : sh;
    }

    @Test
    public void wifiChipCheckAcceptsPciOrPeachNodeWithStockKo() {
        assertTrue(BootModuleManager.isSupportedWifiChip(true, false, false));
        assertTrue(BootModuleManager.isSupportedWifiChip(false, true, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, true, false));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, false));
    }

    @Test
    public void serviceScriptSleepsAfterBootToReleaseWakelocks() {
        String script = BootModuleManager.buildServiceScript("com.oshare.airdrop", KernelPayloadTest.packs());
        int bootIdx = script.indexOf("awdl-stack.sh\" boot");
        int sleepIdx = script.indexOf("awdl-stack.sh\" sleep");
        assertTrue("service.sh must invoke awdl-stack.sh boot", bootIdx > 0);
        assertTrue("service.sh must invoke awdl-stack.sh sleep after boot", sleepIdx > bootIdx);
        assertTrue("service.sh must log sleep rc marker for sync detection", script.contains("sleep rc="));
    }
}
