package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The pack choice in {@code tools/awdl-stack.sh}, run for real in a POSIX shell (the system's
 * {@code sh}, or {@code TEST_SH}, e.g. mksh, the shell Android has) with the script sourced for
 * its functions ({@code AWDL_STACK_LIB=1}). {@code getprop}, {@code uname}, {@code id} and
 * {@code awdld} are fakes; {@code /proc/modules}, kallsyms and the factory module directory are
 * fixture files. The rule is the one {@link KernelPayload#candidates} and the boot guard apply.
 */
public class AwdlStackScriptTest {

    private File root;
    private File base;
    private File fake;
    private final Map<String, String> props = new LinkedHashMap<>();
    private String uname = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
    private String modules = "qca_cld3_peach_v2 9000000 0 - Live 0x0\nwonder 100 0 - Live 0x0\n";

    @Before
    public void setUp() throws IOException {
        root = Files.createTempDirectory("opairdrop-stack").toFile();
        base = dir(root, "base");
        fake = dir(root, "fake");
        File bin = dir(root, "bin");
        write(new File(bin, "getprop"), "#!/bin/sh\nsed -n \"s|^$1=||p\" '" + root + "/props' | head -n 1\n", true);
        write(new File(bin, "uname"), "#!/bin/sh\ncat '" + root + "/uname'\n", true);
        write(new File(bin, "id"), "#!/bin/sh\necho 0\n", true);
        // The factory driver of a 15T: its qcacld version sits between NULs in .rodata.
        File vendor = dir(root, "vendor_dlkm");
        write(new File(vendor, "qca_cld3_peach_v2.ko"),
                "\u007fELF\u0000\u0000vermagic=6.12.69-android16-6-o-g1-4k SMP preempt mod_unload modversions aarch64"
                        + "\u0000x\u00005.2.1.144V\u0000y\u00005.2.1.144V\u0000", false);
        write(new File(vendor, "wonder.ko"), "\u007fELF wonder", false);
        write(new File(root, "kallsyms"), "ffffffc008000000 T _text\nffffffc009a00000 D jiffies\n", false);
        props.put("ro.board.platform", "canoe");
        props.put("ro.soc.model", "SM8850");
        props.put("ro.product.model", "PMA120");
        props.put("ro.build.fingerprint", "OPPO/PMA120/OP5D:16/BP2A/V.1:user/release-keys");
    }

    @After
    public void tearDown() throws IOException {
        if (root != null) {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    // ------------------------------------------------------------------ the order

    @Test
    public void namedPacksComeFirstThenCompatByDriverVersionThenId() throws Exception {
        pack("a-compat", "PLK110", "6.12.*-android16-6*", "5.2.1.137C");
        pack("b-compat", "PLK110", "6.12.*-android16-6*", "");
        pack("c-compat", "PLK110", "6.12.*-android16-6*", "5.2.1.144V");
        pack("z-named", "PMA120 PMA110", "6.12.*-android16-6*", "");
        pack("other-kmi", "PMA120", "6.12.*-android16-5*", "");
        // Before preflight has read the factory version: id order within compat.
        assertEquals("z-named a-compat b-compat c-compat", order(""));
        // With it (5.2.1.144V, read from the factory module file): that pack first.
        assertEquals("z-named c-compat a-compat b-compat", order("factory_driver_version; "));
        props.put("ro.product.model", "pma110");
        assertEquals("z-named c-compat a-compat b-compat", order("factory_driver_version; "));
        props.put("ro.product.model", "PJZ110");
        assertEquals("c-compat a-compat b-compat z-named", order("factory_driver_version; "));
        assertEquals("FDV=5.2.1.144V", sh("factory_driver_version; echo \"FDV=$FACTORY_DRV_VER\""));
        // Within the named tier as well: a second named pack from the factory's version goes first.
        props.put("ro.product.model", "PMA120");
        pack("zz-named", "PMA120", "6.12.*-android16-6*", "5.2.1.144V");
        assertEquals("zz-named z-named c-compat a-compat b-compat", order("factory_driver_version; "));
        assertEquals("z-named zz-named a-compat b-compat c-compat", order(""));
    }

    // ------------------------------------------------------------------ compat needs a yes

    @Test
    public void aCompatPackIsTakenOnlyOnAPositiveModcheck() throws Exception {
        pack("op15-kmi6", "PLK110", "6.12.*-android16-6*", "5.2.1.137C");
        fakeAwdld();
        modcheck("op15-kmi6", 0, "MODCHECK summary ok kallsyms=complete");
        assertEquals("rc=0 pack=op15-kmi6 tier=compat", select());

        modcheck("op15-kmi6", 3, "MODCHECK summary noverdict kallsyms=complete");
        String noVerdict = select();
        assertTrue(noVerdict, noVerdict.startsWith("rc=21 "));
        assertTrue(noVerdict, noVerdict.contains("driver interface unverified: op15-kmi6: no factory module to compare with"));

        modcheck("op15-kmi6", 2, "MODCHECK error missing wonder.op15-kmi6.ko");
        String broken = select();
        assertTrue(broken, broken.contains("driver interface unverified: op15-kmi6: missing wonder.op15-kmi6.ko"));

        modcheck("op15-kmi6", 1, "MODCHECK wonder.op15-kmi6.ko fail imports=97 differ=1 missing=0"
                + " first_differ=cfg80211_rx_mgmt_ext refs=34\nMODCHECK summary fail kallsyms=complete");
        String fail = select();
        assertTrue(fail, fail.contains("rc=21 "));
        assertTrue(fail, fail.contains("driver interface mismatch: op15-kmi6: wonder.op15-kmi6.ko first_differ=cfg80211_rx_mgmt_ext"));

        new File(base, "awdld").delete();
        String noAwdld = select();
        assertTrue(noAwdld, noAwdld.contains("driver interface unverified: op15-kmi6: no awdld to check it"));
    }

    @Test
    public void aNamedPackKeepsTodaysRules() throws Exception {
        pack("t15", "PMA120", "6.12.*-android16-6*", "");
        // No awdld: the first named pack goes unchecked, as before.
        assertEquals("rc=0 pack=t15 tier=named", select());
        fakeAwdld();
        // No factory module to compare with: still taken when nothing fits.
        modcheck("t15", 3, "MODCHECK summary noverdict kallsyms=complete");
        assertEquals("rc=0 pack=t15 tier=named", select());
    }

    @Test
    public void aNamedPackThatFailsFallsThroughToAFittingCompatOne() throws Exception {
        pack("a-other", "PLK110", "6.12.*-android16-6*", "");
        pack("t15", "PMA120", "6.12.*-android16-6*", "");
        fakeAwdld();
        modcheck("t15", 1, "MODCHECK qca.ko fail imports=1 differ=1 missing=0 first_differ=x refs=3");
        modcheck("a-other", 0, "MODCHECK summary ok kallsyms=complete");
        assertEquals("rc=0 pack=a-other tier=compat", select());
        assertTrue(calls().indexOf("t15") < calls().indexOf("a-other"));
    }

    @Test
    public void anotherChipIsRefusedBeforeModcheckWithItsName() throws Exception {
        pack("op15-kmi6", "PLK110", "6.12.*-android16-6*", "");
        fakeAwdld();
        modcheck("op15-kmi6", 0, "MODCHECK summary ok kallsyms=complete");
        modules = "qca_cld3_kiwi_v2 9000000 0 - Live 0x0\n";
        assertEquals("rc=22 pack=op15-kmi6 tier= detail=unsupported Wi-Fi driver loaded"
                + " (expected qca_cld3_peach_v2; loaded=qca_cld3_kiwi_v2)", select());
        modules = "qca_cld3_wcn7750 9000000 0 - Live 0x0\n";
        assertTrue(select().contains("loaded=qca_cld3_wcn7750"));
        // No factory Wi-Fi driver loaded at all: nothing to compare with.
        modules = "wonder 100 0 - Live 0x0\n";
        String none = select();
        assertTrue(none, none.contains("rc=21 ") && none.contains("qca_cld3_peach_v2 not loaded"));
        assertFalse("modcheck is not even asked", calls().contains("modcheck"));
    }

    // ------------------------------------------------------------------ boot autoload

    @Test
    public void theBootAutoloadTakesAnUntestedPackOnlyAfterAManualInstallOnThisBuild() throws Exception {
        pack("op15-kmi6a17", "PLK110", "6.12.*-android16-6*", "");
        fakeAwdld();
        modcheck("op15-kmi6a17", 0, "MODCHECK summary ok kallsyms=complete");
        // By hand: taken.
        assertEquals("rc=0 pack=op15-kmi6a17 tier=compat", select());
        // At boot, before any manual install: skipped before modcheck, as rc=25 (no receipt).
        String before = sh("BOOT_AUTOLOAD=1; " + SELECT);
        assertTrue(before, before.startsWith("rc=25 ") && before.contains("autoload pending: op15-kmi6a17"));
        // The manual install records itself; the next boot takes the pack.
        sh("use_pack \"$BASE/pack-op15-kmi6a17.env\"; record_install >/dev/null");
        assertEquals("pack=op15-kmi6a17 kernel=" + uname + " build=OPPO/PMA120/OP5D:16/BP2A/V.1:user/release-keys",
                read(new File(base, "state/manual-install")).trim());
        assertEquals("rc=0 pack=op15-kmi6a17 tier=compat", sh("BOOT_AUTOLOAD=1; " + SELECT));
        // The same line the app and the boot module's guard build.
        assertEquals(KernelPayload.installLine("op15-kmi6a17", uname, props.get("ro.build.fingerprint")),
                read(new File(base, "state/manual-install")).trim());
        // An OTA: new build id, the record no longer matches.
        props.put("ro.build.fingerprint", "OPPO/PMA120/OP5D:16/BP2A/V.2:user/release-keys");
        assertTrue(sh("BOOT_AUTOLOAD=1; " + SELECT).contains("autoload pending"));
        // A pack that names this model but was never tested on it waits too.
        pack("t15", "PMA120", "6.12.*-android16-6*", "");
        modcheck("t15", 0, "MODCHECK summary ok kallsyms=complete");
        assertTrue(sh("BOOT_AUTOLOAD=1; " + SELECT).contains("autoload pending: t15 op15-kmi6a17"));
        // One that lists this model in devices.verified goes straight through.
        pack("t15", "PMA120", "6.12.*-android16-6*", "", "canoe", "SM8850", "PMA120");
        assertEquals("rc=0 pack=t15 tier=named", sh("BOOT_AUTOLOAD=1; " + SELECT));
        // Verified for another model only: not for this one.
        pack("t15", "PMA120", "6.12.*-android16-6*", "", "canoe", "SM8850", "PLZ110");
        assertTrue(sh("BOOT_AUTOLOAD=1; " + SELECT).contains("autoload pending"));
        // A verified pack that does not fit still fails as a mismatch, waits are only noted.
        pack("t15", "PMA120", "6.12.*-android16-6*", "", "canoe", "SM8850", "PMA120");
        modcheck("t15", 1, "MODCHECK qca.ko fail imports=1 differ=1 missing=0 first_differ=x refs=3");
        String mixed = sh("BOOT_AUTOLOAD=1; " + SELECT);
        assertTrue(mixed, mixed.startsWith("rc=21 ") && mixed.contains("driver interface mismatch: t15"));
    }

    // ------------------------------------------------------------------ the boot module's payload

    /** At boot, a pack whose modules are not in the payload is skipped with a reason, never a fault. */
    @Test
    public void theBootPayloadOnlyOffersThePacksWhoseModulesItCarries() throws Exception {
        pciWcn7851();
        pack("t15", "PMA120", "6.12.*-android16-6*", "", "canoe", "SM8850", "PMA120");
        pack("op15", "PLK110", "6.12.*-android16-6*", "");
        fakeAwdld();
        modcheck("t15", 0, "MODCHECK summary ok kallsyms=complete");
        modcheck("op15", 0, "MODCHECK summary ok kallsyms=complete");
        // The payload carries op15 (as if a manual install of it were recorded) but not t15,
        // whose modules the first-match preflight checks used to demand: no rc=20.
        new File(base, "qca_cld3_peach_v2.t15.ko").delete();
        new File(base, "wonder.t15.ko").delete();
        String pending = sh("BOOT_AUTOLOAD=1; preflight_check; r=$?; echo \"rc=$r $PREFLIGHT_DETAIL\"");
        assertTrue(pending, pending.contains("PACK_ABI t15 autoload skipped: its modules are not in this payload"));
        assertTrue(pending, pending.endsWith("rc=25 autoload pending: t15 op15 (untested on this model and not installed"
                + " by hand on this kernel and system build, or its modules are not in the boot payload)"));
        sh("use_pack \"$BASE/pack-op15.env\"; record_install >/dev/null");
        String recorded = sh("BOOT_AUTOLOAD=1; preflight_check >/dev/null; r=$?; echo \"rc=$r pack=$PACK_ID\"");
        assertEquals("rc=0 pack=op15", recorded);
    }

    /** A manual install brings the boot payload to the packs the autoload may load, and no more. */
    @Test
    public void aManualInstallLeavesOnlyLoadablePacksInTheBootPayload() throws Exception {
        pack("t15", "PMA120", "6.12.*-android16-6*", "", "canoe", "SM8850", "PMA120");
        pack("op15", "PLK110", "6.12.*-android16-6*", "");
        pack("x9u", "PMA120", "6.12.*-android16-6*", "");
        pack("kmi5", "PMA120", "6.12.*-android16-5*", "", "canoe", "SM8850", "PMA120");
        File pay = dir(root, "modpay");
        // What an older deploy left: every candidate, and a pack this APK no longer carries.
        for (String f : base.list()) {
            if (f.startsWith("pack-") || f.endsWith(".ko")) {
                Files.copy(new File(base, f).toPath(), new File(pay, f).toPath());
            }
        }
        write(new File(pay, "qca_cld3_peach_v2.gone.ko"), "old", false);
        write(new File(base, "wonder.op15.ko"), "newer", false);
        sh("BOOT_MODULE_PAYLOAD='" + pay + "'; use_pack \"$BASE/pack-op15.env\"; record_install >/dev/null");
        java.util.Set<String> kos = new java.util.TreeSet<>();
        for (String f : pay.list()) {
            if (f.endsWith(".ko")) {
                kos.add(f);
            }
        }
        // t15: tested on this model; op15: just installed by hand. Not x9u, not another kernel's, not the gone one.
        assertEquals("[qca_cld3_peach_v2.op15.ko, qca_cld3_peach_v2.t15.ko, wonder.op15.ko, wonder.t15.ko]", kos.toString());
        assertEquals("newer", read(new File(pay, "wonder.op15.ko")));
        assertTrue(new File(pay, "state/manual-install").isFile());
    }

    // ------------------------------------------------------------------ upgrade from 1.0.7.1

    /**
     * 1.0.7.1 loaded op15-kmi6a17, a pack this APK no longer carries, in this boot. Its name is
     * still in pack-chosen and its hashes in stack-ko-sha. The new selection must not trust
     * either, and `stop` must still put the factory drivers back while the old module is loaded.
     */
    @Test
    public void anOldPackStillLoadedFromARemovedPackFallsBackAndStopStillRestores() throws Exception {
        props.put("ro.product.model", "PLK110");
        pack("op15-kmi6", "PLK110", "6.12.*-android16-6*", "5.2.1.137C");
        pack("x9u-kmi6a17", "PLK110 PMA120", "6.12.*-android16-6*", "5.2.1.144V");
        File state = dir(base, "state");
        for (String marker : new String[] {"stack-boot", "qca-swapped", "stock-wonder-removed"}) {
            write(new File(state, marker), "boot-0\n", false);
        }
        write(new File(state, "pack-chosen"), "boot op15-kmi6a17\n", false);
        write(new File(state, "stack-ko-sha"), "aaaa:bbbb\n", false);
        write(new File(state, "wifi-before"), "1\n", false);
        // A small kernel: our qca and our wonder are loaded (theirs carry our parameters).
        File sysmod = dir(root, "sysmodule");
        dir(dir(dir(sysmod, "qca_cld3_peach_v2"), "parameters"), "passthru_fwtype");
        dir(dir(dir(sysmod, "wonder"), "parameters"), "virtual_name");
        modules = "qca_cld3_peach_v2 9000000 0 - Live 0x0\nwonder 100 0 - Live 0x0\n";
        File bin = new File(root, "bin");
        write(new File(bin, "rmmod"), "#!/bin/sh\necho \"rmmod $1\" >> '" + fake + "/kernel'\n"
                + "grep -v \"^$1 \" \"$PROC_MODULES\" > \"$PROC_MODULES.new\"; mv \"$PROC_MODULES.new\" \"$PROC_MODULES\"\n"
                + "[ -n \"$SYS_MODULE\" ] && [ -d \"$SYS_MODULE/$1\" ] && rm -rf \"${SYS_MODULE:?}/$1\"\nexit 0\n", true);
        write(new File(bin, "insmod"), "#!/bin/sh\nn=$(basename \"$1\" .ko | tr - _)\n"
                + "echo \"insmod $1\" >> '" + fake + "/kernel'\necho \"$n 1 0 - Live 0x0\" >> \"$PROC_MODULES\"\n", true);
        write(new File(bin, "svc"), "#!/bin/sh\necho \"svc $*\" >> '" + fake + "/kernel'\n", true);
        String out = sh("export SYS_MODULE='" + sysmod + "'; echo \"pack=$PACK_ID\"; "
                + "adopt_pack_by_fp aaaa:bbbb; echo \"adopt=$?\"; restore_drivers; echo \"restore=$?\"; "
                + "echo \"modules=$(cut -d' ' -f1 \"$PROC_MODULES\" | tr '\\n' ' ')\"");
        assertTrue(out, out.startsWith("pack=op15-kmi6\n"));
        assertTrue("the loaded modules are nobody's now: no adoption, so boot swaps", out.contains("adopt=1"));
        assertTrue(out, out.contains("STOCK_DRIVERS_RESTORED") && out.contains("restore=0"));
        assertTrue(out, out.endsWith("modules=qca_cld3_peach_v2 wonder"));
        String kernel = read(new File(fake, "kernel"));
        assertEquals("rmmod wonder\nrmmod qca_cld3_peach_v2\n"
                + "insmod " + root + "/vendor_dlkm/qca_cld3_peach_v2.ko\n"
                + "insmod " + root + "/vendor_dlkm/wonder.ko\nsvc wifi enable\n", kernel);
        assertFalse(new File(sysmod, "wonder").exists());
        // A manual-install record naming the removed pack opens nothing at boot.
        write(new File(state, "manual-install"), KernelPayload.installLine("op15-kmi6a17", uname,
                props.get("ro.build.fingerprint")) + "\n", false);
        modules = "qca_cld3_peach_v2 9000000 0 - Live 0x0\n";
        assertTrue(sh("BOOT_AUTOLOAD=1; " + SELECT).startsWith("rc=25 "));
    }

    // ------------------------------------------------------------------ Wi-Fi given back by stop

    /**
     * `stop` with our modules loaded this boot. {@code before} is what `boot` recorded,
     * {@code stack} what the stack itself last left Wi-Fi in ({@code null}: a stack started
     * by a version that did not record it), {@code now} the switch at the moment of `stop`.
     * Returns the Wi-Fi state `stop` leaves, then its svc calls, then its output.
     */
    private String[] stop(String before, String stack, String now, boolean rmmodFails) throws Exception {
        return stop(before, stack, now, rmmodFails, null);
    }

    /** As above, with {@code want} in the app's radio request file (null: none, which reads as share). */
    private String[] stop(String before, String stack, String now, boolean rmmodFails, String want) throws Exception {
        String out = sh(wifiFakes(before, stack, now, rmmodFails, want) + "cmd_stop");
        File log = new File(fake, "svc");
        return new String[] {read(new File(root, "wifi")).trim(), log.isFile() ? read(log).trim() : "", out};
    }

    /** The fakes behind {@link #stop}; returns the shell lines that point the script at them. */
    private String wifiFakes(String before, String stack, String now, boolean rmmodFails, String want) throws Exception {
        pack("t15", "PMA120", "6.12.*-android16-6*", "");
        File state = dir(base, "state");
        for (String marker : new String[] {"stack-boot", "qca-swapped", "stock-wonder-removed"}) {
            write(new File(state, marker), "boot-0\n", false);
        }
        write(new File(state, "wifi-before"), before + "\n", false);
        if (stack != null) {
            write(new File(state, "wifi-stack"), stack + "\n", false);
        }
        File sysmod = dir(root, "sysmodule");
        dir(dir(dir(sysmod, "qca_cld3_peach_v2"), "parameters"), "passthru_fwtype");
        dir(dir(dir(sysmod, "wonder"), "parameters"), "virtual_name");
        modules = "qca_cld3_peach_v2 9000000 0 - Live 0x0\nwonder 100 0 - Live 0x0\n";
        File bin = new File(root, "bin");
        write(new File(root, "wifi"), now + "\n", false);
        write(new File(bin, "svc"), "#!/bin/sh\necho \"svc $*\" >> '" + fake + "/svc'\n"
                + "case \"$2\" in enable) echo 1 ;; disable) echo 0 ;; *) exit 1 ;; esac > '" + root + "/wifi'\n", true);
        write(new File(bin, "cmd"), "#!/bin/sh\n[ \"$1 $2\" = 'wifi status' ] || exit 1\n"
                + "if [ \"$(cat '" + root + "/wifi')\" = 1 ]; then echo 'Wifi is enabled'; else echo 'Wifi is disabled'; fi\n", true);
        write(new File(bin, "settings"), "#!/bin/sh\nexit 0\n", true);
        // No real process of this host is ever looked up or signalled.
        write(new File(bin, "pidof"), "#!/bin/sh\nexit 1\n", true);
        write(new File(bin, "pkill"), "#!/bin/sh\nexit 1\n", true);
        write(new File(bin, "kill"), "#!/bin/sh\nexit 1\n", true);
        write(new File(bin, "rmmod"), "#!/bin/sh\n"
                + (rmmodFails ? "[ \"$1\" = qca_cld3_peach_v2 ] && { echo 'rmmod: Device or resource busy'; exit 1; }\n" : "")
                + "grep -v \"^$1 \" \"$PROC_MODULES\" > \"$PROC_MODULES.new\"; mv \"$PROC_MODULES.new\" \"$PROC_MODULES\"\n"
                + "[ -n \"$SYS_MODULE\" ] && [ -d \"$SYS_MODULE/$1\" ] && rm -rf \"${SYS_MODULE:?}/$1\"\nexit 0\n", true);
        write(new File(bin, "insmod"), "#!/bin/sh\nn=$(basename \"$1\" .ko | tr - _)\n"
                + "echo \"$n 1 0 - Live 0x0\" >> \"$PROC_MODULES\"\n", true);
        new File(fake, "svc").delete();
        File app = dir(root, "app");
        if (want != null) {
            write(new File(app, "radio-share"), want + "\n", false);
        }
        return "export SYS_MODULE='" + sysmod + "'; app_dir() { echo '" + app + "'; }; ";
    }

    @Test
    public void wifiTurnedOnAfterBootStaysOnAfterStop() throws Exception {
        // Off when the stack came up (share mode left it off), turned on by the person later.
        String[] r = stop("0", "0", "1", false);
        assertEquals("1", r[0]);
        assertTrue(r[2], r[2].contains("WIFI_BEFORE 0 -> 1"));
        assertEquals("1", read(new File(base, "state/wifi-before")).trim());
        assertEquals("1", read(new File(base, "state/wifi-stack")).trim());
    }

    @Test
    public void wifiOnAtBootIsOnAfterStop() throws Exception {
        String[] r = stop("1", "1", "1", false);
        assertEquals("1", r[0]);
        assertEquals("svc wifi disable\nsvc wifi enable\nsvc wifi enable", r[1]);
        assertFalse(r[2], r[2].contains("WIFI_BEFORE "));
    }

    @Test
    public void wifiOffAtBootAndStillOffStaysOff() throws Exception {
        String[] r = stop("0", "0", "0", false);
        assertEquals("0", r[0]);
        assertFalse(r[1], r[1].contains("enable"));
    }

    /** Exclusive mode: the stack turned Wi-Fi on for the session, so the recorded off wins. */
    @Test
    public void exclusiveModeGivesBackTheRecordedState() throws Exception {
        // Exclusive from the start: choose_radio turned Wi-Fi on and said so.
        String[] r = stop("0", "1", "1", false, "exclusive");
        assertEquals("0", r[0]);
        assertFalse(r[2], r[2].contains("WIFI_BEFORE "));
        // Switched to exclusive later: the daemon turned Wi-Fi on and wrote nothing here.
        tearDown();
        setUp();
        r = stop("0", "0", "1", false, "exclusive");
        assertEquals("0", r[0]);
        assertFalse(r[2], r[2].contains("WIFI_BEFORE "));
        // Exclusive, and the person turned Wi-Fi off: that is not the stack's doing.
        tearDown();
        setUp();
        assertEquals("0", stop("1", "1", "0", false, "exclusive")[0]);
    }

    /** An update swap or a rebind carries over the state `stop` would give back. */
    @Test
    public void aReloadCarriesTheSettledState() throws Exception {
        String out = sh(wifiFakes("0", "0", "1", false, null) + "wifi_recover_value; echo \"R=$RECOVER_WIFI\"");
        assertTrue(out, out.endsWith("R=1"));
        tearDown();
        setUp();
        out = sh(wifiFakes("0", "1", "1", false, "exclusive") + "wifi_recover_value; echo \"R=$RECOVER_WIFI\"");
        assertTrue(out, out.endsWith("R=0"));
        // No record of its own (an older stack): the state of the moment, as before.
        tearDown();
        setUp();
        out = sh(wifiFakes("1", null, "0", false, null) + "wifi_recover_value; echo \"R=$RECOVER_WIFI\"");
        assertTrue(out, out.endsWith("R=0"));
    }

    /** On when the stack came up, switched off by the person afterwards: stop leaves it off. */
    @Test
    public void wifiTurnedOffAfterBootStaysOff() throws Exception {
        String[] r = stop("1", "1", "0", false);
        assertEquals("0", r[0]);
        assertTrue(r[2], r[2].contains("WIFI_BEFORE 1 -> 0"));
    }

    /** A stack started by an older version (no wifi-stack): Wi-Fi that is on stays on; otherwise as before. */
    @Test
    public void withoutTheStacksOwnRecordOnStaysOnAndTheRestIsAsBefore() throws Exception {
        assertEquals("1", stop("0", null, "1", false)[0]);
        tearDown();
        setUp();
        assertEquals("1", stop("1", null, "0", false)[0]);
    }

    /** A stop whose driver restore fails still gives Wi-Fi back as settled. */
    @Test
    public void aFailedStopStillGivesWifiBack() throws Exception {
        String[] r = stop("0", "0", "1", true);
        assertTrue(r[2], r[2].contains("STOCK_DRIVERS_RESTORE_PARTIAL"));
        assertEquals("1", r[0]);
    }

    /** The stack's own last word is what `choose_radio` sets: share keeps the phone's state, exclusive turns Wi-Fi on. */
    @Test
    public void chooseRadioRecordsWhatTheStackLeftWifiIn() throws Exception {
        File bin = new File(root, "bin");
        write(new File(root, "wifi"), "0\n", false);
        write(new File(bin, "svc"), "#!/bin/sh\ncase \"$2\" in enable) echo 1 ;; disable) echo 0 ;; esac > '"
                + root + "/wifi'\n", true);
        write(new File(bin, "cmd"), "#!/bin/sh\nif [ \"$(cat '" + root + "/wifi')\" = 1 ]; then echo 'Wifi is enabled';"
                + " else echo 'Wifi is disabled'; fi\n", true);
        sh("KEEP_WIFI=1; choose_radio 0 >/dev/null");
        assertEquals("0", read(new File(base, "state/wifi-stack")).trim());
        sh("KEEP_WIFI=1; choose_radio 1 >/dev/null");
        assertEquals("1", read(new File(base, "state/wifi-stack")).trim());
        sh("KEEP_WIFI=0; choose_radio 0 >/dev/null");
        assertEquals("1", read(new File(base, "state/wifi-stack")).trim());
        // Both state directories carry it: the app adopts it with the boot module's markers.
        String script = read(new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh"));
        assertTrue(script.contains("rm -f \"$STATE/wifi-stack\"\n        for _mf in stack-boot mac-swapped qca-swapped"
                + " provider-added stock-wonder-removed stock-mac-path stock-qca-path stock-wonder-path stack-ko-sha"
                + " wifi-before wifi-stack pack-chosen; do"));
    }

    /**
     * Toybox {@code tr} on Android retries a failed read forever: reading the cmdline of a
     * process that exits in between, it spun for hours on the 15T. The cmdline is read by
     * {@code cat}, and {@code tr} only ever reads a pipe. The fake {@code tr} records any read
     * that is not from a pipe.
     */
    @Test
    public void processCommandLinesAreNotReadByTr() throws Exception {
        String realTr = new File("/usr/bin/tr").canExecute() ? "/usr/bin/tr" : "/bin/tr";
        File spun = new File(root, "tr-spun");
        write(new File(root, "bin/tr"), "#!/bin/sh\nif [ ! -p /dev/stdin ]; then echo spun >> '" + spun
                + "'; exit 1; fi\nexec " + realTr + " \"$@\"\n", true);
        String out = sh("GUARD_PID=" + new File(root, "guard.pid") + "\n"
                + "sh -c 'sleep 5; :' awdl-stack.sh guard & g=$!\n"
                + "sleep 6 & o=$!\n"
                + "sleep 0.3\n"
                + "echo $g > \"$GUARD_PID\"; guard_alive; echo \"guard=$?\"\n"
                + "echo $o > \"$GUARD_PID\"; guard_alive; echo \"other=$?\"\n"
                + "echo \"cmd=[$(proc_cmdline $o)]\"\n"
                + "kill $g $o 2>/dev/null");
        assertTrue(out, out.contains("guard=0"));
        assertTrue(out, out.contains("other=1"));
        assertTrue(out, out.contains("cmd=[sleep 6 ]"));
        assertFalse(spun.exists() ? read(spun) : "", spun.exists());
        String script = read(new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh"));
        for (String line : script.split("\n")) {
            if (!line.trim().startsWith("#")) {
                assertFalse(line, line.matches(".*\\btr [^|]*< *\"?/proc/.*"));
            }
        }
    }

    private void pciWcn7851() throws IOException {
        File wlan = dir(dir(root, "pci"), "0000:01:00.0");
        write(new File(wlan, "vendor"), "0x17cb\n", false);
        write(new File(wlan, "device"), "0x110e\n", false);
        write(new File(wlan, "class"), "0x028000\n", false);
    }

    // ------------------------------------------------------------------ crash guard

    /** Runs the autoload's crash guard as {@code cmd_boot} would, in boot {@code id}. */
    private String guard(String id, String reason) throws Exception {
        props.put("sys.boot.reason", reason);
        return sh("echo " + id + " > \"$BOOT_ID_FILE\"; BOOT_AUTOLOAD=1; crash_guard_check; "
                + "echo \"rc=$? $CRASH_GUARD_WHY\"");
    }

    /** The load: arms the guard (marker = this boot's id, synced). */
    private void load(String id) throws Exception {
        sh("echo " + id + " > \"$BOOT_ID_FILE\"; crash_guard_arm >/dev/null");
        assertEquals(id, read(new File(base, "state/autoload-loading")).trim());
    }

    /** The phone stayed up for the window after the load in boot {@code id}. */
    private void heldUp(String id) throws Exception {
        sh("echo " + id + " > \"$BOOT_ID_FILE\"; CRASH_HOLD_S=0; cmd_crash_hold crash-hold " + id);
    }

    private boolean stopped() {
        return new File(base, "state/autoload-stopped").isFile();
    }

    @Test
    public void aBootThatWentDownAfterTheLoadIsSkippedAndTheSecondInARowStopsTheAutoload() throws Exception {
        assertEquals("rc=0", guard("boot-a", ""));
        load("boot-a");
        // boot-a panicked: boot-b does not load, and says why.
        String b = guard("boot-b", "");
        assertTrue(b, b.startsWith("rc=25 not this boot") && b.contains("1 of 2"));
        assertFalse(stopped());
        // boot-c: nothing armed any more, it loads again; it panics as well.
        assertEquals("rc=0", guard("boot-c", ""));
        load("boot-c");
        String d = guard("boot-d", "reboot");
        assertTrue(d, d.startsWith("rc=25 autoload stopped") && d.contains("2 in a row"));
        assertTrue(stopped());
        // Stopped for good: every later boot, until the person turns it back on.
        assertTrue(guard("boot-e", "").startsWith("rc=25 autoload stopped"));
        assertTrue(guard("boot-f", "reboot,userrequested").startsWith("rc=25 autoload stopped"));
    }

    @Test
    public void aPanicNamedByTheBootReasonStopsAtOnce() throws Exception {
        load("boot-a");
        String b = guard("boot-b", "kernel_panic,sysrq");
        assertTrue(b, b.startsWith("rc=25 autoload stopped") && b.contains("kernel_panic"));
        assertTrue(stopped());
        load("boot-c");
        new File(base, "state/autoload-stopped").delete();
        new File(base, "state/autoload-strikes").delete();
        assertTrue(guard("boot-d", "watchdog").startsWith("rc=25 autoload stopped"));
    }

    @Test
    public void aBootThatStaysUpStartsTheCountAgain() throws Exception {
        load("boot-a");
        assertTrue(guard("boot-b", "").contains("1 of 2"));
        // boot-c loads and stays up for the window: the count is back to zero.
        assertEquals("rc=0", guard("boot-c", ""));
        load("boot-c");
        heldUp("boot-c");
        assertFalse(new File(base, "state/autoload-loading").exists());
        assertFalse(new File(base, "state/autoload-strikes").exists());
        // boot-d loads and goes down: one strike, not two.
        assertEquals("rc=0", guard("boot-d", ""));
        load("boot-d");
        String e = guard("boot-e", "");
        assertTrue(e, e.contains("1 of 2"));
        assertFalse(stopped());
        // A hold from an earlier boot clears nothing of a later one.
        load("boot-f");
        heldUp("boot-e");
        assertEquals("boot-f", read(new File(base, "state/autoload-loading")).trim());
    }

    @Test
    public void aRebootSomeoneAskedForInsideTheWindowNeverStopsTheAutoload() throws Exception {
        for (String id : new String[] {"a", "c", "e", "g"}) {
            assertEquals("rc=0", guard("boot-" + id, ""));
            load("boot-" + id);
            String next = guard("boot-" + id + "2", "reboot,userrequested");
            assertTrue(next, next.startsWith("rc=25 not this boot") && next.contains(": user"));
            assertTrue(next, next.contains("0 of 2"));
        }
        assertFalse(stopped());
        // A bare `reboot` proves nothing either way: it counts.
        load("boot-x");
        assertTrue(guard("boot-y", "reboot").contains("1 of 2"));
        // The same boot asking twice (the job after the module) is not a crash.
        load("boot-z");
        assertEquals("rc=0", guard("boot-z", ""));
    }

    /** The job after unlock runs `boot` itself when service.sh deferred: it must not load what service.sh skipped. */
    @Test
    public void aSkippedBootStaysSkippedForTheJobAfterUnlock() throws Exception {
        load("boot-a");
        assertTrue(guard("boot-b", "").startsWith("rc=25 not this boot"));
        String job = guard("boot-b", "");
        assertTrue(job, job.startsWith("rc=25 not this boot: already skipped"));
        // The next boot is a new one.
        assertEquals("rc=0", guard("boot-c", ""));
    }

    @Test
    public void theColdPathArmsBeforeTheLoadDisarmsOnAnOrdinaryFailureAndHoldsAfterTheReceipt() throws Exception {
        String script = read(new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh"));
        int boot = script.indexOf("\ncmd_boot() {");
        int check = script.indexOf("if boot_autoload && ! crash_guard_check; then", boot);
        int preflight = script.indexOf("    if ! preflight_check; then", boot);
        int arm = script.indexOf("boot_autoload && crash_guard_arm", boot);
        int load = script.indexOf("\n    load_stack\n", boot);
        int disarm = script.indexOf("boot_autoload && crash_guard_disarm", load);
        int failed = script.indexOf("DRIVER_SWAP_FAILED", load);
        int receipt = script.indexOf("    boot_receipt 0\n    if boot_autoload; then\n        crash_guard_hold", load);
        assertTrue(boot > 0 && check > boot && preflight > check && arm > preflight && load > arm);
        assertTrue(disarm > load && disarm < failed && receipt > failed);
    }

    // ------------------------------------------------------------------ survey

    @Test
    public void surveyReportsTheFactoryDriverEveryPackAndTheTable() throws Exception {
        pack("op15-kmi6", "PLK110", "6.12.*-android16-6*", "5.2.1.137C");
        pack("t15-kmi5", "PMA120", "6.12.*-android16-5*", "");
        pack("sun", "PJZ110", "6.6.*-android15*", "", "sun", "SM8750");
        new File(base, "qca_cld3_peach_v2.t15-kmi5.ko").delete();
        fakeAwdld();
        modcheck("op15-kmi6", 1, "MODCHECK wonder.op15-kmi6.ko fail imports=97 differ=2 missing=0"
                + " first_differ=a refs=34\nMODCHECK wonder.op15-kmi6.ko differ a,b\nMODCHECK summary fail kallsyms=complete");
        write(new File(fake, "abidump.out"), "ABIDUMP 1 refs=34 kallsyms=complete names=1\nkfree 1a2b3c4d\n"
                + "ABIDUMP end lines=1 crc32=00000000\n", false);
        write(new File(base, "pack-symbols.txt"), "kfree\n", false);
        // The WCN7851 endpoint, and a PCIe root port that stays visible with Wi-Fi off.
        File wlan = dir(dir(root, "pci"), "0000:01:00.0");
        write(new File(wlan, "vendor"), "0x17cb\n", false);
        write(new File(wlan, "device"), "0x110e\n", false);
        write(new File(wlan, "class"), "0x028000\n", false);
        File port = dir(new File(root, "pci"), "0000:00:00.0");
        write(new File(port, "vendor"), "0x17cb\n", false);
        write(new File(port, "device"), "0x0111\n", false);
        write(new File(port, "class"), "0x060400\n", false);
        String out = sh("cmd_survey");
        assertTrue(out, out.startsWith("SURVEY 1\n"));
        assertTrue(out, out.contains("SURVEY wifi pci=17cb:110e loaded_qca=qca_cld3_peach_v2 ours=no stock_qca=qca_cld3_peach_v2.ko"
                + " driver_version=5.2.1.144V vermagic=6.12.69-android16-6-o-g1-4k factory_wonder=yes wonder_hook=missing"));
        assertTrue(out, out.contains("SURVEY pack op15-kmi6 tier=compat kernel=6.12.*-android16-6* driver_version=5.2.1.137C verdict=fail"));
        assertTrue(out, out.contains("PACK_ABI op15-kmi6 MODCHECK wonder.op15-kmi6.ko differ a,b"));
        assertTrue(out, out.contains("SURVEY pack t15-kmi5 tier=other-kernel kernel=6.12.*-android16-5* driver_version=- verdict=not-unpacked"));
        assertTrue(out, out.contains("SURVEY pack sun tier=other-platform"));
        assertTrue(out, out.contains("ABIDUMP 1 refs=34 kallsyms=complete names=1\nkfree 1a2b3c4d\nABIDUMP end"));
        assertTrue(out, out.trim().endsWith("SURVEY end"));
        assertTrue("survey asks for every symbol", calls().contains("modcheck --list"));
        assertTrue(calls().contains("abidump --loaded"));
        assertTrue(calls().contains("--names " + base + "/pack-symbols.txt"));
    }

    // ------------------------------------------------------------------ fixtures

    private static final String SELECT = "select_pack_by_abi >/dev/null; r=$?; "
            + "echo \"rc=$r pack=$PACK_ID tier=$PACK_TIER${PREFLIGHT_DETAIL:+ detail=$PREFLIGHT_DETAIL}\"";

    private String select() throws Exception {
        return sh(SELECT);
    }

    private String order(String prefix) throws Exception {
        return sh(prefix + "for e in $(matching_packs); do e=${e##*/pack-}; printf '%s ' \"${e%.env}\"; done")
                .trim();
    }

    private void pack(String id, String models, String kernel, String driverVersion) throws IOException {
        pack(id, models, kernel, driverVersion, "canoe", "SM8850", "");
    }

    private void pack(String id, String models, String kernel, String driverVersion, String board, String soc)
            throws IOException {
        pack(id, models, kernel, driverVersion, board, soc, "");
    }

    /** A pack env in the shape stageKernelAssets writes, and its (dummy) modules. */
    private void pack(String id, String models, String kernel, String driverVersion, String board, String soc,
            String verified) throws IOException {
        write(new File(base, "pack-" + id + ".env"), "PACK_ID='" + id + "'\n"
                + "PACK_TITLE='" + id + "'\nPACK_BOARD='" + board + "'\nPACK_SOC='" + soc + "'\n"
                + "PACK_KERNEL='" + kernel + "'\nPACK_MODEL='" + models + "'\n"
                + "PACK_KO_QCA='qca_cld3_peach_v2." + id + ".ko'\nPACK_KO_WONDER='wonder." + id + ".ko'\n"
                + "PACK_KO_PROVIDER=''\nPACK_KO_MAC=''\nPACK_FACTORY_WONDER='replace'\nPACK_QCA_PARAMS=''\n"
                + "PACK_DRIVER_VERSION='" + driverVersion + "'\nPACK_VERIFIED='" + verified + "'\n", false);
        write(new File(base, "qca_cld3_peach_v2." + id + ".ko"), "ko", false);
        write(new File(base, "wonder." + id + ".ko"), "ko", false);
    }

    /** An awdld whose modcheck answers per pack from {@code fake/<id>.rc|out}, and logs its calls. */
    private void fakeAwdld() throws IOException {
        write(new File(base, "awdld"), "#!/bin/sh\n"
                + "F='" + fake + "'\n"
                + "echo \"$*\" >> \"$F/calls\"\n"
                + "if [ \"$1\" = abidump ]; then cat \"$F/abidump.out\"; exit 0; fi\n"
                + "[ \"$1\" = modcheck ] || exit 9\n"
                + "id=\n"
                + "for a in \"$@\"; do case \"$a\" in *.ko) id=${a##*/}; id=${id#*.}; id=${id%.ko} ;; esac; done\n"
                + "[ -f \"$F/$id.out\" ] && cat \"$F/$id.out\"\n"
                + "exit \"$(cat \"$F/$id.rc\" 2>/dev/null || echo 0)\"\n", true);
    }

    private void modcheck(String id, int rc, String out) throws IOException {
        write(new File(fake, id + ".rc"), String.valueOf(rc), false);
        write(new File(fake, id + ".out"), out + "\n", false);
    }

    private String calls() throws IOException {
        File f = new File(fake, "calls");
        return f.isFile() ? read(f) : "";
    }

    /** Sources the script for its functions and runs {@code body} after it. */
    private String sh(String body) throws Exception {
        StringBuilder p = new StringBuilder();
        for (Map.Entry<String, String> e : props.entrySet()) {
            p.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        write(new File(root, "props"), p.toString(), false);
        write(new File(root, "uname"), uname + "\n", false);
        write(new File(root, "modules"), modules, false);
        File script = new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh").getCanonicalFile();
        assertTrue(script.getPath(), script.isFile());
        ProcessBuilder pb = new ProcessBuilder(BootModuleManagerTest.shell(), "-c",
                ". '" + script + "'\n" + body).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("AWDL_STACK_LIB", "1");
        env.put("BASE", base.getPath());
        env.put("PROC_MODULES", new File(root, "modules").getPath());
        env.put("PROC_KALLSYMS", new File(root, "kallsyms").getPath());
        env.put("STOCK_KO_DIRS", new File(root, "vendor_dlkm").getPath());
        env.put("MODCHECK_REF_DIRS", new File(root, "vendor_dlkm").getPath());
        env.put("SYS_PCI", new File(root, "pci").getPath());
        env.put("BOOT_ID_FILE", new File(root, "boot_id").getPath());
        env.put("PATH", new File(root, "bin").getPath() + File.pathSeparator + env.get("PATH"));
        env.remove("PACK");
        if (!new File(root, "boot_id").isFile()) {
            write(new File(root, "boot_id"), "boot-0\n", false);
        }
        env.remove("BOOT_AUTOLOAD");
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        proc.waitFor();
        return out.trim();
    }

    private static File dir(File parent, String name) {
        File d = new File(parent, name);
        assertTrue(d.isDirectory() || d.mkdirs());
        return d;
    }

    private static void write(File f, String text, boolean executable) throws IOException {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.ISO_8859_1));
        if (executable) {
            assertTrue(f.setExecutable(true));
        }
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
