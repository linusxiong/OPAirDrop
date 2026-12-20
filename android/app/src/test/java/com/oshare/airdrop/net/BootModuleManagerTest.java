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
        // Packs without devices.verified wait for a manual install on every phone.
        String guard = BootModuleManager.packGuard(KernelPayloadTest.packs());
        assertTrue(guard.contains("PACK_OK=0"));
        assertTrue(guard.contains("[ \"$PLAT\" = canoe ]"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.12.*-android16*)"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.6.*-android15*)"));
        String canoe = "6.12.38-android16-5-g844001fb8721-ab14552068-4k";
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PLZ110", canoe, BUILD, ""));
        assertEquals("canoe", runGuard(guard, "canoe", "SM8850", "PLZ110", canoe, BUILD,
                KernelPayload.installLine("canoe", canoe, BUILD)));
        assertEquals("sun", runGuard(guard, "sun", "SM8750", "", "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k",
                BUILD, KernelPayload.installLine("sun", "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k", BUILD)));
        assertEquals("sun", runGuard(guard, "qcom", "SM8750", "", "6.6.30-android15-8", BUILD,
                KernelPayload.installLine("sun", "6.6.30-android15-8", BUILD)));
        assertEquals("", runGuard(guard, "sun", "SM8750", "", "6.12.1-android16-0", BUILD,
                KernelPayload.installLine("sun", "6.12.1-android16-0", BUILD)));
        assertEquals("", runGuard(guard, "pineapple", "SM8650", "", "6.1.75-android14-11", BUILD, ""));
    }

    @Test
    public void verifiedPacksLoadAtBootEveryOtherOneWaitsForAManualInstall() throws Exception {
        List<KernelPayload.Pack> packs = KernelPayload.parse(KernelPayloadTest.TSV_15);
        String guard = BootModuleManager.packGuard(packs);
        String kmi5 = "6.12.38-android16-5-gbe6292a1543d-ab14525421-4k";
        // canoe lists the 15T in devices.verified: no record needed, whatever the model's case.
        assertEquals("canoe", runGuard(guard, "canoe", "SM8850", "plz110", kmi5, BUILD, ""));
        // The 15T on KMI 6: canoe's verification does not carry over to t15-kmi6 (another
        // kernel), and t15-kmi6 names the 15T but nobody tested it. It waits, and says so,
        // instead of disabling the module.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PLZ110", KMI6, BUILD, ""));
        assertEquals(" op15-kmi6 op15-kmi6a17 t15-kmi6",
                runGuardWait(guard, "canoe", "SM8850", "PLZ110", KMI6, BUILD, ""));
        assertEquals("t15-kmi6", runGuard(guard, "canoe", "SM8850", "PLZ110", KMI6, BUILD,
                KernelPayload.installLine("t15-kmi6", KMI6, BUILD)));
        // A 15 with its own, untested pack: the same (an upgrade from 1.0.7.1 loaded it at boot).
        assertEquals("", runGuard(guard, "canoe", "SM8850", "cph2747", KMI6, BUILD, ""));
        assertEquals("op15-kmi6", runGuard(guard, "canoe", "SM8850", "cph2747", KMI6, BUILD,
                KernelPayload.installLine("op15-kmi6", KMI6, BUILD)));
        // An OPPO Find X9 Ultra on KMI 6 (no pack names it): after a manual install of
        // op15-kmi6a17 on exactly this kernel and build, that pack.
        String record = KernelPayload.installLine("op15-kmi6a17", KMI6, BUILD);
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD, ""));
        assertEquals("op15-kmi6a17", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD, record));
        // After an OTA (new build, or new kernel) the record no longer counts.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120", KMI6, BUILD + ".1", record));
        assertEquals("", runGuard(guard, "canoe", "SM8850", "PMA120",
                "6.12.70-android16-6-g0-ab1-4k", BUILD, record));
        // Model unknown: nothing is verified, so the same rule.
        assertEquals("", runGuard(guard, "canoe", "SM8850", "", kmi5, BUILD, ""));
        // canoe but SM8845 (a OnePlus 15R): the board matches, so it waits like any compat phone.
        assertEquals(" op15-kmi6 op15-kmi6a17 t15-kmi6",
                runGuardWait(guard, "canoe", "SM8845", "CPH2769", KMI6, BUILD, ""));
        assertEquals("op15-kmi6a17", runGuard(guard, "canoe", "SM8845", "CPH2769", KMI6, BUILD,
                KernelPayload.installLine("op15-kmi6a17", KMI6, BUILD)));
        // No pack for the kernel generation: no hit and nothing to wait for (the module disables itself).
        assertEquals("", runGuardWait(guard, "canoe", "SM8850", "PMA120", "6.12.80-android16-7", BUILD, ""));
    }

    /** service.sh as generated: the wait exits without disabling, and the script is told it is autoload. */
    @Test
    public void serviceScriptWaitsForAManualInstallAndMarksItselfAsAutoload() {
        String script = BootModuleManager.buildServiceScript("com.oshare.airdrop", KernelPayloadTest.packs());
        int wait = script.indexOf("autoload pending:");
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
                "[ \"$PACK_OK\" = 1 ] || printf %s \"$WAIT\"\n");
    }

    /** Runs the generated guard in a POSIX shell, the way service.sh does. */
    private static String run(String guard, String plat, String soc, String model, String uname,
            String build, String marker, String tail) throws Exception {
        File pay = Files.createTempDirectory("opairdrop-guard").toFile();
        try {
            if (!marker.isEmpty()) {
                File state = new File(pay, "state");
                assertTrue(state.mkdirs());
                Files.write(new File(state, "manual-install").toPath(),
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
            new File(pay, "state/manual-install").delete();
            new File(pay, "state").delete();
            pay.delete();
        }
    }

    /** The shell the guard runs in: {@code TEST_SH} (e.g. mksh) or the system's {@code sh}. */
    static String shell() {
        String sh = System.getenv("TEST_SH");
        return sh == null || sh.isEmpty() ? "sh" : sh;
    }

    /**
     * Deploying over a 1.0.7.1 module: its payload has every candidate, including a pack this
     * APK no longer carries (op15-kmi6a17). Afterwards it holds the new userspace and envs and
     * only the modules of the pack the boot autoload may load; a later sync with nothing
     * loadable empties the modules and keeps the rest.
     */
    @Test
    public void theBootPayloadKeepsOnlyTheModulesOfLoadablePacks() throws Exception {
        File root = Files.createTempDirectory("opairdrop-payload").toFile();
        File mod = new File(root, "mod");
        File pay = new File(mod, "payload");
        File src = new File(root, "src");
        assertTrue(pay.mkdirs() && src.mkdirs() && new File(src, "state").mkdirs());
        for (String f : new String[] {"SHA256SUMS", "awdl-stack.sh", "pack-op15-kmi6.env", "pack-op15-kmi6a17.env",
                "qca_cld3_peach_v2.op15-kmi6.ko", "wonder.op15-kmi6.ko",
                "qca_cld3_peach_v2.op15-kmi6a17.ko", "wonder.op15-kmi6a17.ko"}) {
            Files.write(new File(pay, f).toPath(), "old".getBytes(StandardCharsets.UTF_8));
        }
        for (String f : new String[] {"SHA256SUMS", "awdl-stack.sh", "awdld", "pack-symbols.txt",
                "pack-op15-kmi6.env", "pack-x9u-kmi6a17.env",
                "qca_cld3_peach_v2.op15-kmi6.ko", "wonder.op15-kmi6.ko",
                "qca_cld3_peach_v2.x9u-kmi6a17.ko", "wonder.x9u-kmi6a17.ko"}) {
            Files.write(new File(src, f).toPath(), ("new " + f).getBytes(StandardCharsets.UTF_8));
        }
        Files.write(new File(src, "state/manual-install").toPath(), "pack=x9u-kmi6a17 kernel=k build=b\n"
                .getBytes(StandardCharsets.UTF_8));
        // The 6 GHz choice, where SixGhz writes it: the app's files, one level above the payload's source.
        Files.write(new File(root, SixGhz.CHOICE_FILE).toPath(), "on\n".getBytes(StandardCharsets.UTF_8));
        try {
            String script = BootModuleManager.moduleSyncScript(mod.getPath(), pay.getPath(), src.getPath(),
                    "id=test", "#!/system/bin/sh", java.util.Arrays.asList(
                            "qca_cld3_peach_v2.x9u-kmi6a17.ko", "wonder.x9u-kmi6a17.ko"));
            assertEquals("MODULE_OK", sh(script));
            assertEquals("[SHA256SUMS, awdl-stack.sh, awdld, pack-op15-kmi6.env, pack-symbols.txt,"
                            + " pack-x9u-kmi6a17.env, qca_cld3_peach_v2.x9u-kmi6a17.ko, state, wonder.x9u-kmi6a17.ko]",
                    new java.util.TreeSet<>(java.util.Arrays.asList(pay.list())).toString());
            assertEquals("new wonder.x9u-kmi6a17.ko", read(new File(pay, "wonder.x9u-kmi6a17.ko")));
            assertEquals("pack=x9u-kmi6a17 kernel=k build=b", read(new File(pay, "state/manual-install")).trim());
            // The boot autoload reads the 6 GHz choice from here, before the first unlock.
            assertEquals("on", read(new File(pay, "state/" + SixGhz.CHOICE_FILE)).trim());
            assertTrue(new File(mod, "service.sh").isFile());
            // Same manifest, nothing loadable any more: the modules go, the rest stays. No choice
            // file (the setting never touched, or a build before it): off, and the copy goes.
            assertTrue(new File(root, SixGhz.CHOICE_FILE).delete());
            assertEquals("MODULE_OK", sh(BootModuleManager.moduleSyncScript(mod.getPath(), pay.getPath(),
                    src.getPath(), "id=test", "#!/system/bin/sh", java.util.Collections.<String>emptyList())));
            for (String f : pay.list()) {
                assertFalse(f, f.endsWith(".ko"));
            }
            assertTrue(new File(pay, "awdl-stack.sh").isFile() && new File(pay, "pack-x9u-kmi6a17.env").isFile());
            assertFalse(new File(pay, "state/" + SixGhz.CHOICE_FILE).exists());
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(java.util.Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    private static String sh(String script) throws Exception {
        Process p = new ProcessBuilder(shell(), "-c", script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out.trim();
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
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
