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

    /** The wonder wiphy, never the qca one wondertap0 hangs off (upstream b288125). */
    @Test
    public void theWonderPhyIsNeverTheTapsQcaPhy() throws Exception {
        modules = "qca_cld3_peach_v2 9000000 0 - Live 0x0\nwonder 100 0 - Live 0x0\n";
        File wonderParams = dir(dir(dir(root, "sysmodule"), "wonder"), "parameters");
        write(new File(wonderParams, "virtual_name"), "wonder0\n", false);
        String env = "export SYS_MODULE='" + root + "/sysmodule'; ";
        File ieee = dir(root, "ieee80211");
        File qcaPhy = dir(ieee, "phy0");
        write(new File(qcaPhy, "name"), "phy0\n", false);
        File tap = dir(dir(root, "net"), "wondertap0");
        Files.createSymbolicLink(new File(tap, "phy80211").toPath(), qcaPhy.toPath());
        // wonder0 gone, the tap still there, no wonder wiphy: nothing, not phy0.
        assertEquals("rc=1", sh(env + "find_wonder_phy; echo \"rc=$?\""));
        File wonderPhy = dir(ieee, "wonder");
        write(new File(wonderPhy, "name"), "wonder\n", false);
        assertEquals("wonder\nrc=0", sh(env + "find_wonder_phy; echo \"rc=$?\""));
        // The factory wonder's wiphy has the same name and is not ours to drive.
        new File(wonderParams, "virtual_name").delete();
        assertEquals("rc=1", sh(env + "find_wonder_phy; echo \"rc=$?\""));
    }

    /** A whole link is kept; a tap without carrier is rebuilt the checked way (upstream fe80535, 558a8b1). */
    @Test
    public void aWholeLinkIsKeptAndAHalfOneRebuilt() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + "FAST_WAKE=1; ";
        File wonderParams = dir(dir(dir(root, "sysmodule"), "wonder"), "parameters");
        write(new File(wonderParams, "virtual_name"), "wonder0\n", false);
        dir(dir(root, "ieee80211"), "wonder");
        File net = new File(root, "net");
        write(new File(net, "wonder0/carrier"), "1\n", false);
        write(new File(dir(net, "wondertap0"), "carrier"), "1\n", false);
        write(new File(base, "link-freq"), "5745\n", false);
        write(new File(base, "wonder-ven"), "#!/bin/sh\necho \"wonder-ven $*\" >> '" + fake + "/net'\nexit 0\n", true);
        String out = sh(env + "link_up; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("link already up and joined; keeping the live wonder0"));
        assertTrue(out, out.contains("AWDL_LINK_UP iface=wonder0 freq=5745 source=kept"));
        assertFalse(netLog(), netLog().contains("wonder-ven") || netLog().contains("down") || netLog().contains(" del"));
        // The tap lost its carrier: not kept. The fake feed answers ok, so the link goes on to `up`.
        write(new File(net, "wondertap0/carrier"), "0\n", false);
        out = sh(env + "LINK_UP_MAX_TRIES=1; link_up; echo \"rc=$?\"");
        assertFalse(out, out.contains("keeping the live"));
        assertTrue(netLog(), netLog().contains("wonder-ven wonder0 feed 5745"));
        // No monitor interface: not whole either.
        new File(fake, "net").delete();
        write(new File(net, "wondertap0/carrier"), "1\n", false);
        new File(net, "opairsharerx0/flags").delete();
        new File(net, "opairsharerx0").delete();
        out = sh(env + "LINK_UP_MAX_TRIES=1; link_up; echo \"rc=$?\"");
        assertFalse(out, out.contains("keeping the live"));
    }

    /** MLO: the link that time-shares with AWDL counts, wherever iw prints it. */
    @Test
    public void theStationIsTheLinkThatMatters() throws Exception {
        File bin = dir(root, "bin");
        write(new File(root, "info"), "Interface wlan0\n\tssid X\n\tMLD with links:\n"
                + "\t - link ID  0 link addr 02:00:00:00:00:01\n\t   channel 11 (2462 MHz), width: 20 MHz\n"
                + "\t - link ID  1 link addr 02:00:00:00:00:02\n\t   channel 44 (5220 MHz), width: 160 MHz\n", false);
        write(new File(root, "link"), "Not connected.\n", false);
        write(new File(bin, "iw"), "#!/bin/sh\ncase \"$3\" in info) cat '" + root + "/info' ;; link) cat '"
                + root + "/link' ;; esac\n", true);
        assertEquals("5220", sh("sta_freq"));
        // 6 GHz and an 80 MHz 149: neither conflicts, so the first; a 40 MHz 149 does.
        write(new File(root, "info"), "Interface wlan0\n\tssid X\n\t   channel 37 (6135 MHz), width: 320 MHz\n"
                + "\t   channel 149 (5745 MHz), width: 80 MHz\n", false);
        assertEquals("5745 sta-on-6135", sh("AWDL_FREQ=; pick_freq"));
        write(new File(root, "info"), "Interface wlan0\n\tssid X\n\t   channel 37 (6135 MHz), width: 320 MHz\n"
                + "\t   channel 149 (5745 MHz), width: 40 MHz\n", false);
        assertEquals("5745 sta", sh("AWDL_FREQ=; pick_freq"));
        // 6 GHz alone: said as it is.
        write(new File(root, "info"), "Interface wlan0\n\tssid X\n\tchannel 5 (5975 MHz), width: 160 MHz\n", false);
        assertEquals("5745 sta-on-5975", sh("AWDL_FREQ=; pick_freq"));
        // No channel line (the 15T): `iw dev wlan0 link`, every link.
        write(new File(root, "info"), "Interface wlan0\n\tssid X\n\ttype managed\n", false);
        write(new File(root, "link"), "Connected to 02:00:00:00:00:02 (on wlan0)\n\tLink 0 BSSID x\n\t\tfreq: 2462.0\n"
                + "\tLink 1 BSSID y\n\t\tfreq: 5180.0\n", false);
        assertEquals("5180", sh("sta_freq"));
        write(new File(root, "link"), "Not connected.\n", false);
        assertEquals("rc=1", sh("sta_freq; echo \"rc=$?\""));
    }

    /** `iw reg get` on a phone whose framework set US: the global domain and the qca wiphy's. */
    static final String REG_US = "global\ncountry US: DFS-FCC\n\t(2400 - 2472 @ 40), (N/A, 30), (N/A)\n\n"
            + "phy#0 (self-managed)\ncountry US: DFS-FCC\n\t(2402 - 2472 @ 40), (6, 30), (N/A)\n"
            + "\t(5945 - 7125 @ 320), (N/A, 24), (N/A), NO-OUTDOOR, PASSIVE-SCAN\n\n"
            + "phy#3\ncountry 00: DFS-UNSET\n";
    /** `iw phy#0 info`: a few channels of each band, 6 GHz enabled under US. */
    static final String PHY_US = "Wiphy phy0\n\tBand 1:\n\t\tFrequencies:\n"
            + "\t\t\t* 2412.0 MHz [1] (30.0 dBm)\n\t\t\t* 2484.0 MHz [14] (disabled)\n"
            + "\tBand 2:\n\t\tFrequencies:\n\t\t\t* 5180.0 MHz [36] (24.0 dBm)\n"
            + "\t\t\t* 5260.0 MHz [52] (24.0 dBm) (no IR, radar detection)\n"
            + "\t\t\t* 5745.0 MHz [149] (30.0 dBm)\n"
            + "\tBand 4:\n\t\tFrequencies:\n\t\t\t* 5955.0 MHz [1] (24.0 dBm) (no IR)\n"
            + "\t\t\t* 5975.0 MHz [5] (24.0 dBm)\n\t\t\t* 7115.0 MHz [233] (disabled)\n";

    private void fakeIwRegulatory(String reg, String phy) throws IOException {
        write(new File(root, "reg"), reg, false);
        write(new File(root, "phy"), phy, false);
        write(new File(dir(root, "bin"), "iw"), "#!/bin/sh\necho \"iw $*\" >> '" + fake + "/iw'\n"
                + "case \"$*\" in\n"
                + "  'dev wlan0 info') printf 'Interface wlan0\\n\\tifindex 30\\n\\ttype managed\\n\\twiphy 0\\n' ;;\n"
                + "  'reg get') cat '" + root + "/reg' ;;\n"
                + "  'phy#0 info') cat '" + root + "/phy' ;;\n"
                + "esac\nexit 0\n", true);
    }

    /** The tap carries the driver's own country, not wonder-ven's CN. */
    @Test
    public void theTapCarriesTheDriversOwnCountry() throws Exception {
        String ask = "tap_country; echo \"rc=$? cc=$TAP_CC why=$TAP_CC_WHY\"";
        fakeIwRegulatory(REG_US, PHY_US);
        assertEquals("rc=0 cc=US why=", sh(ask));
        String chans = sh("phy_channels");
        assertTrue(chans, chans.contains("5745 ok") && chans.contains("5260 noir") && chans.contains("2484 disabled")
                && chans.contains("5955 noir") && chans.contains("5975 ok") && chans.contains("7115 disabled"));
        // The qca wiphy's country wins over the global one.
        fakeIwRegulatory(REG_US.replace("phy#0 (self-managed)\ncountry US", "phy#0 (self-managed)\ncountry DE"),
                PHY_US);
        assertEquals("rc=0 cc=DE why=", sh(ask));
        // No country anywhere (world domain only): the old behaviour, said.
        fakeIwRegulatory("global\ncountry 00: DFS-UNSET\n", PHY_US);
        assertEquals("rc=1 cc= why=the driver names no country", sh(ask));
        // 5745 not fully usable -- disabled (JP), no-IR, or not listed: the old feed, and why.
        fakeIwRegulatory(REG_US.replace("US", "JP"), PHY_US.replace("5745.0 MHz [149] (30.0 dBm)",
                "5745.0 MHz [149] (disabled)"));
        assertEquals("rc=1 cc= why=5745 MHz, the only channel the tap starts on, is disabled under JP", sh(ask));
        fakeIwRegulatory(REG_US, PHY_US.replace("5745.0 MHz [149] (30.0 dBm)", "5745.0 MHz [149] (30.0 dBm) (no IR)"));
        assertEquals("rc=1 cc= why=5745 MHz, the only channel the tap starts on, is noir under US", sh(ask));
        fakeIwRegulatory(REG_US, PHY_US.replace("\t\t\t* 5745.0 MHz [149] (30.0 dBm)\n", ""));
        assertEquals("rc=1 cc= why=5745 MHz, the only channel the tap starts on, is not listed under US", sh(ask));
    }

    /** A link_up that builds the vif: what the tap is fed, at both feeds (the second after a refused one). */
    private String linkUpFeeds(String env, boolean refuseFirstFeed) throws Exception {
        File bin = dir(root, "bin");
        File net = dir(root, "net");
        write(new File(dir(dir(dir(root, "sysmodule"), "wonder"), "parameters"), "virtual_name"), "wonder0\n", false);
        dir(dir(root, "ieee80211"), "wonder");
        if (refuseFirstFeed) {
            write(new File(root, "refuse-feed"), "", false);
        }
        write(new File(base, "wonder-ven"), "#!/bin/sh\necho \"wonder-ven $*\" >> '" + fake + "/ven'\n"
                + "if [ \"$2\" = feed ] && [ -f '" + root + "/refuse-feed' ]; then rm -f '" + root + "/refuse-feed'; exit 1; fi\n"
                + "exit 0\n", true);
        write(new File(bin, "ip"), "#!/bin/sh\ncase \"$*\" in 'link set wonder0 up') echo 1 > '" + net + "/wonder0/carrier' ;; esac\n"
                + "exit 0\n", true);
        write(new File(bin, "dmesg"), "#!/bin/sh\nexit 0\n", true);
        sh(env + "export SYS_MODULE='" + root + "/sysmodule'; FAST_WAKE=1; LINK_UP_MAX_TRIES=1; link_up; echo \"rc=$?\"");
        File ven = new File(fake, "ven");
        return ven.isFile() ? read(ven) : "";
    }

    /**
     * The reviewer's case: `country set JP` with Wi-Fi off (the framework has JP, the driver still
     * CN), then the link comes up. The tap is fed the driver's CN at both feeds, never the unchecked JP.
     */
    @Test
    public void aCodeTheDriverDoesNotHaveIsNeverFedToTheTap() throws Exception {
        String env = countryPhone(false);
        assertTrue(sh(env + "cmd_country country set JP; echo \"rc=$?\"").endsWith("rc=0"));
        assertEquals("JP", read(new File(root, "fw")).trim());
        String feeds = linkUpFeeds(env, true);
        assertEquals(feeds, 2, feeds.split("wonder-ven wonder0 feed 5745 ", -1).length - 1);
        for (String line : feeds.split("\n")) {
            if (line.contains(" feed ")) {
                assertTrue(line, line.endsWith(" CN"));
            }
        }
        assertEquals("boot CN 0", read(new File(base, "state/tap-country")).trim());
        // With the driver on US (and 149 usable), US is what both feeds carry.
        tearDown();
        setUp();
        env = countryPhone(true);
        sh(env + "cmd_country country set US");
        feeds = linkUpFeeds(env, false);
        assertTrue(feeds, feeds.contains("wonder-ven wonder0 feed 5745 ") && feeds.trim().split("\n")[0].endsWith(" US"));
    }

    /**
     * A phone for `country`: the framework's country in fw (CN to begin with), the driver's in
     * drv, which follows the framework only while wifi-on is 1 (the framework pushes it to the
     * driver then); `iw phy#0 info` shows 6 GHz enabled under US, all disabled under CN, and
     * no 6 GHz band at all when no-6g exists (a board that exposes none). force-country-code
     * answers with refuse-output when that file exists.
     */
    private String countryPhone(boolean wifiOn) throws IOException {
        File bin = dir(root, "bin");
        write(new File(root, "fw"), "CN\n", false);
        write(new File(root, "drv"), "CN\n", false);
        write(new File(root, "wifi-on"), wifiOn ? "1\n" : "0\n", false);
        String r = "'" + root + "/";
        write(new File(bin, "cmd"), "#!/bin/sh\necho \"cmd $*\" >> '" + fake + "/cmd'\n"
                + "[ \"$1\" = wifi ] || exit 0\n"
                + "case \"$2 $3\" in\n"
                + "  'force-country-code enabled')\n"
                + "    if [ -f " + r + "refuse-output' ]; then cat " + r + "refuse-output'; exit 255; fi\n"
                + "    echo \"$4\" > " + r + "fw' ;;\n"
                + "  'force-country-code disabled')\n"
                + "    if [ -f " + r + "refuse-clear' ]; then echo 'Exception: not now'; exit 1; fi\n"
                + "    echo CN > " + r + "fw' ;;\n"
                + "  'get-country-code '*|'get-country-code') echo \"Wifi Country Code = $(cat " + r + "fw')\"; exit 0 ;;\n"
                + "  *) echo 'Wifi is enabled'; exit 0 ;;\n"
                + "esac\n"
                + "[ \"$(cat " + r + "wifi-on')\" = 1 ] && cp " + r + "fw' " + r + "drv'\nexit 0\n", true);
        write(new File(bin, "iw"), "#!/bin/sh\ncase \"$*\" in\n"
                + "  'dev wlan0 info') printf 'Interface wlan0\\n\\ttype managed\\n\\twiphy 0\\n' ;;\n"
                + "  'reg get') [ -f " + r + "lock-log' ] && echo \"reg get locked=$([ -f " + r + "locked' ] && echo 1 || echo 0)\" >> " + r + "lock-log'\n"
                + "    c=$(cat " + r + "drv'); printf 'global\\ncountry %s: DFS-FCC\\n\\nphy#0 (self-managed)\\ncountry %s: DFS-FCC\\n' $c $c ;;\n"
                + "  'phy wonder interface add wonder0 type ibss') mkdir -p '" + root + "/net/wonder0' ;;\n"
                + "  'dev wonder0 del') rm -rf '" + root + "/net/wonder0' ;;\n"
                + "  'phy#0 info') c=$(cat " + r + "drv')\n"
                + "    printf '\\t\\t\\t* 5180.0 MHz [36] (24.0 dBm)\\n'\n"
                + "    if [ \"$c\" = JP ]; then printf '\\t\\t\\t* 5745.0 MHz [149] (disabled)\\n'; else printf '\\t\\t\\t* 5745.0 MHz [149] (30.0 dBm)\\n'; fi\n"
                + "    [ -f " + r + "no-6g' ] && exit 0\n"
                + "    if [ \"$c\" = US ]; then\n"
                + "      printf '\\t\\t\\t* 5955.0 MHz [1] (24.0 dBm) (no IR)\\n\\t\\t\\t* 5975.0 MHz [5] (24.0 dBm)\\n\\t\\t\\t* 7115.0 MHz [233] (disabled)\\n'\n"
                + "    else\n"
                + "      printf '\\t\\t\\t* 5955.0 MHz [1] (disabled)\\n\\t\\t\\t* 5975.0 MHz [5] (disabled)\\n\\t\\t\\t* 7115.0 MHz [233] (disabled)\\n'\n"
                + "    fi ;;\n"
                + "esac\nexit 0\n", true);
        dir(root, "app");
        return "app_dir() { echo '" + root + "/app'; }; app_uid() { :; }; COUNTRY_SETTLE_TRIES=2; ";
    }

    private String countryState() throws IOException {
        File f = new File(root, "app/country-state");
        return f.isFile() ? read(f).trim() : "";
    }

    @Test
    public void aCountryIsSetThroughTheFrameworkAndReadBack() throws Exception {
        String env = countryPhone(true);
        String out = sh(env + "cmd_country country set us; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("COUNTRY_SET step=framework cmd wifi force-country-code enabled US: ok"));
        String st = countryState();
        assertTrue(st, st.startsWith("country effective=US framework=US driver=US source=ours ours=US"
                + " six_ghz=2 six_ghz_noir=1 six_ghz_listed=3 awdl_5745=ok step=applied boot=boot at="));
        assertEquals("boot-0 US", read(new File(base, "state/country-forced")).trim());
        // The tap follows the driver alone: a code the driver does not have yet is not pushed by it.
        assertEquals("rc=0 cc=US", sh(env + "tap_country; echo \"rc=$? cc=$TAP_CC\""));
        write(new File(root, "drv"), "CN\n", false);
        assertEquals("rc=0 cc=CN", sh(env + "tap_country; echo \"rc=$? cc=$TAP_CC\""));
        write(new File(root, "drv"), "US\n", false);
        // Clear: the framework's own code again, ours gone.
        out = sh(env + "cmd_country country clear; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("COUNTRY_CLEARED"));
        assertFalse(new File(base, "state/country-forced").exists());
        st = countryState();
        assertTrue(st, st.startsWith("country effective=CN framework=CN driver=CN source=system ours=-"
                + " six_ghz=0 six_ghz_noir=0 six_ghz_listed=3 awdl_5745=ok step=cleared"));
        // Status: read only, nothing asked of the framework but its code.
        new File(fake, "cmd").delete();
        sh(env + "cmd_country country status");
        assertEquals("cmd wifi get-country-code", read(new File(fake, "cmd")).trim());
    }

    @Test
    public void whatTheCountryCannotDoIsSaidNotPretended() throws Exception {
        // The driver exposes no 6 GHz band at all (firmware or board data): said as 0 of 0.
        String env = countryPhone(true);
        write(new File(root, "no-6g"), "", false);
        assertTrue(sh(env + "cmd_country country set US; echo \"rc=$?\"").endsWith("rc=0"));
        assertTrue(countryState(), countryState().contains("driver=US source=ours ours=US six_ghz=0 six_ghz_noir=0"
                + " six_ghz_listed=0 awdl_5745=ok step=applied"));
        tearDown();
        setUp();
        // Wi-Fi off: the framework has it, the driver does not yet.
        env = countryPhone(false);
        String out = sh(env + "cmd_country country set US; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("COUNTRY_PENDING the framework has US; the driver still says CN"));
        assertTrue(countryState(), countryState().contains("effective=CN framework=US driver=CN source=ours ours=US"));
        assertTrue(countryState(), countryState().contains("step=framework-only"));
        // The tap does not push the unchecked code: it has the driver's CN.
        assertEquals("rc=0 cc=CN", sh(env + "tap_country; echo \"rc=$? cc=$TAP_CC\""));
        tearDown();
        setUp();
        // Framework-only at set time, then Wi-Fi comes on and the driver takes a code that
        // disables 5745: the app's next apply (the same `set`) finds it and undoes it.
        env = countryPhone(false);
        out = sh(env + "cmd_country country set JP; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("COUNTRY_PENDING the framework has JP"));
        write(new File(root, "wifi-on"), "1\n", false);
        write(new File(root, "drv"), "JP\n", false);
        out = sh(env + "cmd_country country set JP; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=31") && out.contains("COUNTRY_REFUSED JP disables 5745 MHz"));
        assertEquals("CN", read(new File(root, "fw")).trim());
        assertFalse(new File(base, "state/country-forced").exists());
        assertTrue(countryState(), countryState().contains("step=refused-awdl-channel"));
        tearDown();
        setUp();
        // The framework refuses: its words, rc 30, nothing recorded as ours.
        env = countryPhone(true);
        write(new File(root, "refuse-output"), "Unknown command: force-country-code\n", false);
        out = sh(env + "cmd_country country set US; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=30"));
        assertTrue(out, out.contains("COUNTRY_SET_FAILED step=framework rc=255: Unknown command: force-country-code"));
        assertFalse(new File(base, "state/country-forced").exists());
        assertTrue(countryState(), countryState().contains("framework=CN driver=CN source=system")
                && countryState().contains("step=framework-refused"));
        tearDown();
        setUp();
        // A code without AirDrop's channel: undone and refused.
        env = countryPhone(true);
        out = sh(env + "cmd_country country set JP; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=31"));
        assertTrue(out, out.contains("COUNTRY_REFUSED JP disables 5745 MHz (channel 149)"));
        assertEquals("CN", read(new File(root, "fw")).trim());
        assertFalse(new File(base, "state/country-forced").exists());
        assertTrue(countryState(), countryState().contains("step=refused-awdl-channel"));
        // Not a code: refused before anything is asked.
        new File(fake, "cmd").delete();
        for (String bad : new String[] {"U1", "USA", "", "00"}) {
            out = sh(env + "cmd_country country set '" + bad + "'; echo \"rc=$?\"");
            assertTrue(bad + ": " + out, out.endsWith("rc=2") && out.contains("COUNTRY_REFUSED"));
        }
        assertFalse(new File(fake, "cmd").exists());
    }

    /**
     * Stack-lock stubs that say what they do in lock-log and hold a `locked` file while held
     * (the fake `iw reg get` logs whether it is); a `busy` file makes a try fail, `busy-after`
     * makes every try after the first fail.
     */
    private String lockLog() throws IOException {
        File log = new File(root, "lock-log");
        write(log, "", false);
        String r = "'" + root + "/";
        return "n_lock=0; stack_lock() { n_lock=$((n_lock + 1));"
                + " if [ -f " + r + "busy' ] || { [ -f " + r + "busy-after' ] && [ $n_lock -gt 1 ]; }; then"
                + " echo \"lock $1 busy\" >> " + r + "lock-log'; STACK_LOCK_BUSY='9 boot'; return 1; fi;"
                + " echo \"lock $1\" >> " + r + "lock-log'; : > " + r + "locked'; STACK_LOCK_HELD=1; };"
                + " stack_unlock() { [ -n \"$STACK_LOCK_HELD\" ] || return 0; STACK_LOCK_HELD=;"
                + " echo unlock >> " + r + "lock-log'; rm -f " + r + "locked'; }; ";
    }

    /** The country changes hold the stack lock only around each change; the driver wait runs without it. */
    @Test
    public void theCountryHoldsTheStackLockOnlyAroundItsChanges() throws Exception {
        String env = countryPhone(true) + lockLog();
        String out = sh(env + "cmd_country country set US; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        String log = read(new File(root, "lock-log"));
        // The change under the lock, the read-back after it.
        assertTrue(log, log.startsWith("lock 3\nunlock\n"));
        assertTrue(log, log.contains("reg get locked=0") && !log.contains("reg get locked=1"));
        // Busy at the change: refused (rc 23) before anything is asked of the framework.
        write(new File(root, "busy"), "", false);
        new File(fake, "cmd").delete();
        out = sh(env + "cmd_country country set DE; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=23") && out.contains("STACK_BUSY country refused after 3s"));
        assertFalse(new File(fake, "cmd").isFile() && read(new File(fake, "cmd")).contains("enabled DE"));
        new File(root, "busy").delete();
        tearDown();
        setUp();
        // Busy at the undo of a code that disables 5745: left for the app's next apply, said.
        env = countryPhone(true) + lockLog();
        write(new File(root, "busy-after"), "", false);
        out = sh(env + "cmd_country country set JP; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=23"));
        assertEquals("JP", read(new File(root, "fw")).trim());
        assertTrue(countryState(), countryState().contains("step=undo-pending"));
    }

    /** Clear touches the phone only for a code this app set in this boot, and keeps the record if refused. */
    @Test
    public void clearOnlyUndoesOurOwnCode() throws Exception {
        String env = countryPhone(true);
        // Someone else's override (no record of ours): nothing cleared.
        write(new File(root, "fw"), "DE\n", false);
        String out = sh(env + "cmd_country country clear; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("COUNTRY_CLEAR_SKIPPED no code of ours in this boot"));
        assertFalse(read(new File(fake, "cmd")).contains("force-country-code disabled"));
        assertEquals("DE", read(new File(root, "fw")).trim());
        // Ours from an earlier boot: not ours any more.
        write(new File(dir(base, "state"), "country-forced"), "boot-9 US\n", false);
        assertTrue(sh(env + "cmd_country country clear").contains("COUNTRY_CLEAR_SKIPPED"));
        // Ours, and the framework refuses: rc 30, the record (and so the status) still ours.
        sh(env + "cmd_country country set US");
        write(new File(root, "refuse-clear"), "", false);
        out = sh(env + "cmd_country country clear; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=30") && out.contains("COUNTRY_CLEAR_FAILED step=framework rc=1: Exception: not now"));
        assertEquals("boot-0 US", read(new File(base, "state/country-forced")).trim());
        assertTrue(countryState(), countryState().contains("source=ours ours=US") && countryState().contains("step=clear-refused"));
        // Accepted: the record goes.
        new File(root, "refuse-clear").delete();
        assertTrue(sh(env + "cmd_country country clear; echo \"rc=$?\"").endsWith("rc=0"));
        assertFalse(new File(base, "state/country-forced").exists());
    }

    /** Before every stop: one `iw reg get` when the driver still has what the tap was fed; a reg only if not. */
    @Test
    public void theStopKeepsTheDriversCountryCheaply() throws Exception {
        String env = countryPhone(true);
        File net = dir(root, "net");
        dir(net, "wonder0");
        File iwLog = new File(root, "iw-calls");
        // Count iw calls: wrap the fake.
        File iw = new File(root, "bin/iw");
        java.nio.file.Files.move(iw.toPath(), new File(root, "bin/iw-real").toPath());
        write(iw, "#!/bin/sh\necho \"$*\" >> '" + iwLog + "'\nexec '" + root + "/bin/iw-real' \"$@\"\n", true);
        write(new File(base, "wonder-ven"), "#!/bin/sh\necho \"wonder-ven $*\" >> '" + fake + "/ven'\nexit 0\n", true);
        // The start fed CN on wiphy 0.
        sh(env + "tap_country; note_tap_country");
        assertEquals("boot CN 0", read(new File(base, "state/tap-country")).trim());
        iwLog.delete();
        String out = sh(env + "tap_country_refresh");
        assertEquals("", out);
        assertEquals("reg get", read(iwLog).trim());
        assertFalse(new File(fake, "ven").exists());
        // The framework pushed US since: the tap's cache follows, so its stop changes nothing.
        write(new File(root, "drv"), "US\n", false);
        out = sh(env + "tap_country_refresh");
        assertEquals("tap_country=US kept for the stop (fed CN at the start)", out);
        assertEquals("wonder-ven wonder0 reg US", read(new File(fake, "ven")).trim());
        assertEquals("boot US 0", read(new File(base, "state/tap-country")).trim());
        // No wonder0: nothing at all.
        iwLog.delete();
        new File(net, "wonder0").delete();
        assertEquals("", sh(env + "tap_country_refresh"));
        assertFalse(iwLog.exists());
    }

    /** The refresh runs before the leave and the frames' wait: nothing between the verdict and the down. */
    @Test
    public void theStopRefreshesTheCountryBeforeItsLeave() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        File net = new File(root, "net");
        String log = "'" + fake + "/net'";
        write(new File(root, "bin/iw"), "#!/bin/sh\necho \"iw $*\" >> " + log + "\n"
                + "case \"$*\" in\n"
                + "  'dev wlan0 info') printf '\\twiphy 0\\n' ;;\n"
                + "  'reg get') printf 'phy#0\\ncountry US: DFS-FCC\\n' ;;\n"
                + "  'dev wonder0 del') rm -rf '" + net + "/wonder0' ;;\n"
                + "esac\nexit 0\n", true);
        write(new File(base, "wonder-ven"), "#!/bin/sh\necho \"wonder-ven $*\" >> " + log + "\nexit 0\n", true);
        File state = dir(base, "state");
        write(new File(state, "tap-country"), "boot CN 0\n", false);
        String out = sh(env + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("verdict=ok pre_ms="));
        String calls = netLog();
        int reg = calls.indexOf("wonder-ven wonder0 reg US");
        int leave = calls.indexOf("iw dev wonder0 ibss leave");
        int down = calls.indexOf("ip link set wonder0 down");
        assertTrue(calls, reg >= 0 && reg < leave && leave < down);
        // Between the leave and the down, only the leave itself.
        assertEquals("iw dev wonder0 ibss leave\nip link set wonder0 down", calls.substring(leave, down + 24));
    }

    /** The rows of tools/testdata/sta-link-pick.txt (RadioSessionIwTest.sharedLinkTable), through the script's own pick. */
    @Test
    public void theSharedLinkTableIsTheScriptsToo() throws Exception {
        for (int[][] row : RadioSessionIwTest.sharedLinkTable()) {
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < row.length - 1; i++) {
                lines.append(row[i][0]);
                if (row[i][1] > 0) {
                    lines.append(' ').append(row[i][1]);
                }
                lines.append("\\n");
            }
            assertEquals(java.util.Arrays.deepToString(row), String.valueOf(row[row.length - 1][0]),
                    sh("printf '" + lines + "' | pick_sta_link"));
        }
        // And from `iw dev wlan0 info` lines, widths included.
        assertEquals("5220 160\n2462 20\n5975", sh("printf 'Interface wlan0\\n\\t   channel 44 (5220 MHz), width: 160 MHz, center1: 5250 MHz\\n"
                + "\\t   channel 11 (2462 MHz), width: 20 MHz\\n\\tchannel 5 (5975 MHz)\\n' | sta_links_of_info"));
    }

    /** A locked phone is not an uninstall (upstream 7fa8093): cmd_guard's loop, driven. */
    @Test
    public void theGuardTellsALockedPhoneFromAnUninstall() throws Exception {
        String app = "com.oshare.airdrop.sm8850";
        File data = dir(root, "data");
        String env = guardEnv();
        // Not installed at all: an uninstall, and the daemon goes.
        String out = sh(env + "cmd_guard; echo \"rc=$?\"");
        assertTrue(out, out.contains("GUARD_EXIT app uninstalled; stopping awdld"));
        assertEquals("stop_daemon", read(new File(fake, "guard")).trim());
        new File(fake, "guard").delete();
        // Installed (its code directory), data still locked: the loop waits and keeps the daemon.
        dir(dir(dir(data, "app"), "~~Xy12=="), app + "-Ab3==");
        out = sh(env + "cmd_guard; echo \"rc=$?\"");
        assertFalse(out, out.contains("uninstalled"));
        assertTrue(out, out.contains("GUARD_EXIT stack is sleeping"));
        String calls = read(new File(fake, "guard"));
        assertEquals("sleep 2\nsleep 2\nsleep 2\n", calls);
        new File(fake, "guard").delete();
        new File(base, "state/stack-sleeping").delete();
        // The device-encrypted data alone counts as installed too.
        tearDown();
        setUp();
        data = dir(root, "data");
        dir(dir(data, "user_de/0"), app);
        out = sh(guardEnv() + "cmd_guard; echo \"rc=$?\"");
        assertFalse(out, out.contains("uninstalled"));
        assertTrue(out, out.contains("GUARD_EXIT stack is sleeping"));
        assertEquals("sleep 2\nsleep 2\nsleep 2\n", read(new File(fake, "guard")));
    }

    /** sleep and stop_daemon as stubs: the loop's third sleep puts the stack to sleep, so the loop ends by itself. */
    private String guardEnv() {
        String log = "'" + fake + "/guard'";
        return "GUARD_PID='" + root + "/guard.pid'; stop_daemon() { echo stop_daemon >> " + log + "; };"
                + " n_sl=0; sleep() { n_sl=$((n_sl + 1)); echo \"sleep $1\" >> " + log + ";"
                + " [ $n_sl -ge 3 ] && date +%s > \"$STATE/stack-sleeping\"; return 0; }; mkdir -p \"$STATE\"; ";
    }

    // ------------------------------------------------------------------ the driver's stop, before any delete

    /** The kernel log before the stop: a failure of an earlier link, then this link's start. */
    private static final String DMESG_BEFORE =
            "[   50.000000][T1] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=3 timeout; retain resources\n"
            + "[   60.000000][T1] OPAIRSHAREBRIDGESTART: vdev=0 freq=5745\n"
            + "[  100.000000][T1] wlan: something else entirely\n";
    /** What the 15T's kernel printed when the stop failed (the round-2 test driver). */
    private static final String DMESG_STOP_FAILED =
            "[  104.636148][T25608] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=7 timeout; retain resources\n"
            + "[  104.636161][T25608] [ip][0x30913f95893][03:41:57.696181] peach_v2: [25608:E:HDD] "
            + "wlan_hdd_wondertap_deinit: WonderTap stop failed -110; retaining adapter and sync\n";
    private static final String DMESG_STOP_OK = "[  101.000000][T9] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=0\n";

    /**
     * A live link: wonder0 (up or down) and opairsharerx0 under a fake /sys/class/net, the
     * driver's pending-frames counter, and fakes for dmesg, ip, iw, sleep and the module tools
     * that log every call to fake/net. {@code stopOutput} is what the driver prints when wonder0
     * goes down; {@code drainPerSleep} frames complete late per half second. Returns the shell
     * lines that point the script at them.
     */
    private String liveLink(boolean up, String stopOutput, int pending, int drainPerSleep) throws Exception {
        File net = dir(root, "net");
        write(new File(dir(net, "wonder0"), "flags"), up ? "0x1003\n" : "0x1002\n", false);
        write(new File(net, "wonder0/carrier"), up ? "1\n" : "0\n", false);
        write(new File(dir(net, "opairsharerx0"), "flags"), "0x1003\n", false);
        File params = dir(dir(dir(root, "sysmodule"), "qca_cld3_peach_v2"), "parameters");
        write(new File(params, "opairshare_bridge_pending"), pending + "\n", false);
        write(new File(params, "opairshare_bridge_submitted"), "1200\n", false);
        write(new File(params, "passthru_coex_modem_active"), "1\n", false);
        write(new File(params, "opairshare_bridge_completed"), "1193\n", false);
        write(new File(root, "dmesg"), DMESG_BEFORE, false);
        write(new File(root, "stop-output"), stopOutput, false);
        write(new File(root, "drain-per-sleep"), drainPerSleep + "\n", false);
        File bin = new File(root, "bin");
        String log = "'" + fake + "/net'";
        write(new File(bin, "dmesg"), "#!/bin/sh\ncat '" + root + "/dmesg'\n", true);
        write(new File(bin, "ip"), "#!/bin/sh\necho \"ip $*\" >> " + log + "\n"
                + "case \"$*\" in\n"
                + "  'link set wonder0 down') echo 0x1002 > '" + net + "/wonder0/flags'; cat '" + root + "/stop-output' >> '"
                + root + "/dmesg' ;;\n"
                + "  'link set opairsharerx0 down') echo 0x1002 > '" + net + "/opairsharerx0/flags' ;;\n"
                + "  'link del '*) rm -rf '" + net + "'/\"$3\" ;;\n"
                + "esac\nexit 0\n", true);
        write(new File(bin, "iw"), "#!/bin/sh\necho \"iw $*\" >> " + log + "\n"
                + "case \"$1 $3\" in 'dev del') rm -rf '" + net + "'/\"$2\" ;; esac\n" + IW_IBSS.replace("NET", net + "")
                .replace("ROOT", root + "") + "exit 0\n", true);
        write(new File(bin, "sleep"), "#!/bin/sh\necho sleep >> '" + fake + "/sleeps'\n"
                + "f='" + params + "/opairshare_bridge_pending'\n"
                + "n=$(cat \"$f\"); d=$(cat '" + root + "/drain-per-sleep'); m=$((n - d)); [ \"$m\" -lt 0 ] && m=0\n"
                + "echo \"$m\" > \"$f\"\nexit 0\n", true);
        for (String tool : new String[] {"rmmod", "insmod", "svc", "settings"}) {
            write(new File(bin, tool), "#!/bin/sh\necho \"" + tool + " $*\" >> " + log + "\nexit 0\n", true);
        }
        write(new File(bin, "cmd"), "#!/bin/sh\necho 'Wifi is enabled'\n", true);
        // The clock, when a test sets one (root/now); otherwise the real one.
        String realDate = new File("/bin/date").canExecute() ? "/bin/date" : "/usr/bin/date";
        write(new File(bin, "date"), "#!/bin/sh\nif [ -f '" + root + "/now' ] && [ \"$1\" = +%s ]; then cat '" + root
                + "/now'; else exec " + realDate + " \"$@\"; fi\n", true);
        for (String tool : new String[] {"pidof", "pkill", "kill"}) {
            write(new File(bin, tool), "#!/bin/sh\nexit 1\n", true);
        }
        File app = dir(root, "app");
        return "export SYS_MODULE='" + root + "/sysmodule'; app_dir() { echo '" + app + "'; }; ";
    }

    /**
     * The fake iw's IBSS, as mac80211 keeps it: a leave takes wonder0's carrier, a join gives it
     * back (refused while ROOT/join-refused exists), and `iw dev X link` says which.
     */
    private static final String IW_IBSS = "case \"$1 $3 $4\" in\n"
            + "  'dev ibss leave') echo 0 > 'NET'/\"$2\"/carrier 2>/dev/null ;;\n"
            + "  'dev ibss join') [ -e 'ROOT/join-refused' ] && exit 1; echo 1 > 'NET'/\"$2\"/carrier ;;\n"
            + "esac\n"
            + "if [ \"$1 $2 $3\" = 'dev wlan0 link' ]; then cat 'ROOT/wlan0-link' 2>/dev/null || echo 'Not connected.';"
            + " exit 0; fi\n"
            + "if [ \"$1 $3\" = 'dev link' ]; then\n"
            + "  if grep -q '^1$' 'NET'/\"$2\"/carrier 2>/dev/null; then echo \"Joined IBSS 00:25:00:ff:94:73 (on $2)\";"
            + " else echo 'Not connected.'; fi\n"
            + "fi\n";

    /** What a driver that can retry a failed stop is said to need (the script's restart_advice / restart_needed). */
    private static final String RETRY_ADVICE = "stop the driver from the app page (Uninstall) to finish it; restart the phone only if that is refused again";
    private static final String RETRY_SHORT = "stop it from the app page first, restart only if that is refused";

    private String netLog() throws IOException {
        File log = new File(fake, "net");
        return log.isFile() ? read(log) : "";
    }

    private String slip() throws IOException {
        File[] slips = new File(root, "app").listFiles((d, n) -> n.startsWith("fault-"));
        return slips == null || slips.length == 0 ? "" : read(slips[0]);
    }

    @Test
    public void aCleanStopDeletesOnlyAfterTheDriverHasStopped() throws Exception {
        String out = sh(liveLink(true, DMESG_STOP_OK, 0, 0) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("STOP_CHECK pending=0 t0=100.000000 verdict=ok pre_ms="));
        assertTrue(out, out.contains(" down_ms=") && out.contains(" verdict_ms=") && out.contains(" check_ms="));
        // The failure of an earlier link, before this one's stop, does not count.
        assertEquals("iw dev wonder0 ibss leave\nip link set wonder0 down\niw dev wonder0 del\n"
                + "ip link set opairsharerx0 down\niw dev opairsharerx0 del\n", netLog());
        assertFalse(new File(base, "state/driver-stop-failed").exists());
        assertEquals("", slip());
    }

    @Test
    public void aStopTheDriverCouldNotDoDeletesNothing() throws Exception {
        String env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        String out = sh(env + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertTrue(out, out.contains("DRIVER_STOP_FAILED the driver's stop failed:"));
        // A driver without the retry: nothing but a restart finishes it, and the line says so as it always did.
        assertTrue(out, out.contains("; nothing deleted or unloaded; the phone needs a restart"));
        assertEquals("iw dev wonder0 ibss leave\nip link set wonder0 down\n", netLog());
        assertEquals("boot-0", read(new File(base, "state/driver-stop-failed")).trim());
        assertTrue(read(new File(base, "state/driver-stop-why")).contains("WonderTap stop failed -110"));
        // The report: the driver's two lines, the bridge counters, and nothing else.
        String slip = slip();
        assertTrue(slip, slip.startsWith("kind=driver-stop-failed\n"));
        assertTrue(slip, slip.contains("pending=7 timeout; retain resources"));
        assertTrue(slip, slip.contains("WonderTap stop failed -110"));
        assertTrue(slip, slip.contains("bridge=pending=0 submitted=1200 completed=1193"));
        assertFalse(slip, slip.contains("something else") || slip.contains("pending=3"));
        // Asked again: refused at once, nothing touched.
        new File(fake, "net").delete();
        out = sh(env + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertTrue(out, out.contains("DRIVER_STOP_FAILED_EARLIER"));
        assertEquals("", netLog());
    }

    /** Frames still out: the stop is not tried, and nothing is broken -- no mark, no report. */
    @Test
    public void framesThatDoNotDrainAreASoftNoNotAFailure() throws Exception {
        String out = sh(liveLink(true, DMESG_STOP_OK, 7, 0) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27"));
        assertTrue(out, out.contains("STOP_CHECK pending=7,7,7,7,7,7,7,7,7 verdict=busy"));
        // The leave let the frames drain; the stop not tried, the join is given back and checked.
        assertTrue(out, out.contains("LINK_REJOINED wonder0 joined its IBSS again on 5745"));
        String calls = netLog();
        assertTrue(calls, calls.startsWith("iw dev wonder0 ibss leave\niw dev wonder0 ibss join awdl0 5745 ")
                && calls.endsWith(" fixed-freq 00:25:00:ff:94:73\niw dev wonder0 link\n"));
        assertEquals("1", read(new File(root, "net/wonder0/carrier")).trim());
        // Eight half seconds: a frame can take 1.5 s to come back during a transfer.
        assertEquals(8, read(new File(fake, "sleeps")).split("\n").length);
        assertFalse(new File(base, "state/driver-stop-failed").exists());
        assertEquals("", slip());
        // And the next try is a try, not a refusal.
        new File(fake, "net").delete();
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_bridge_pending"), "0\n", false);
        out = sh(liveLink(true, DMESG_STOP_OK, 0, 0) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertFalse(new File(base, "state/driver-busy").exists());
    }

    /** A counter that has not fallen at all across three tries over two minutes: one report. */
    @Test
    public void aCounterStuckForMinutesIsReportedOnceAndDisablesNothing() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 7, 0);
        for (String now : new String[] {"1000", "1070", "1140", "1300"}) {
            write(new File(root, "now"), now + "\n", false);
            assertTrue(sh(env + "link_teardown; echo \"rc=$?\"").endsWith("rc=27"));
        }
        File[] slips = new File(root, "app").listFiles((d, n) -> n.startsWith("fault-"));
        assertEquals(1, slips.length);
        String slip = read(slips[0]);
        assertTrue(slip, slip.startsWith("kind=driver-busy\n"));
        assertTrue(slip, slip.contains("has not fallen below 7 in 3 tries over 140s"));
        assertTrue(slip, slip.contains("samples=7,7,7,7,7,7,7,7,7"));
        assertFalse(new File(base, "state/driver-stop-failed").exists());
        tearDown();
        setUp();
        // A counter that moves is busy, not stuck.
        env = liveLink(true, DMESG_STOP_OK, 9, 0);
        String[][] tries = {{"1000", "9"}, {"1070", "7"}, {"1140", "8"}, {"1300", "9"}};
        for (String[] t : tries) {
            write(new File(root, "now"), t[0] + "\n", false);
            write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_bridge_pending"), t[1] + "\n", false);
            assertTrue(sh(env + "link_teardown; echo \"rc=$?\"").endsWith("rc=27"));
        }
        assertEquals("", slip());
    }

    /** A sleep that meets frames still out stays awake and undoes what it had begun -- over a link joined again. */
    @Test
    public void aSleepThatMeetsFramesStaysAwake() throws Exception {
        for (String entry : new String[] {"cmd_sleep", "cmd_sleep_iface"}) {
            String env = liveLink(true, DMESG_STOP_OK, 7, 0);
            String out = sh(env + entry + "; echo \"rc=$?\"");
            assertTrue(entry + ": " + out, out.endsWith("rc=27"));
            assertTrue(entry + ": " + out, out.contains("STACK_AWAKE_KEPT") && out.contains("LINK_REJOINED"));
            assertEquals(entry, "1", read(new File(root, "net/wonder0/carrier")).trim());
            assertFalse(entry, new File(base, "state/stack-sleeping").exists());
            assertEquals(entry, "1", read(new File(root,
                    "sysmodule/qca_cld3_peach_v2/parameters/passthru_coex_modem_active")).trim());
            assertFalse(entry + ": " + netLog(), netLog().contains("ip link set wonder0 down"));
            assertFalse(entry, new File(base, "state/driver-stop-failed").exists());
            tearDown();
            setUp();
        }
    }

    /**
     * A stop that went through leaves no receipt: the last bring-up's `stack up` would go on
     * describing drivers that are gone (the app reads no receipt as not installed). One that was
     * refused for frames still out keeps the stack, and a receipt that says so.
     */
    @Test
    public void aStopThatWentThroughWithdrawsTheReceipt() throws Exception {
        String up = "stack up boot=boot iface=wonder0 freq=5745 ll=none wifi=0 daemon=4242 tun=up\n";
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(root, "app/stack-state"), up, false);
        write(new File(state, "stack-state"), up, false);
        String out = sh(env + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.contains("verdict=ok") && out.contains("RECEIPT_CLEARED no stack of this boot is left"));
        assertFalse(new File(root, "app/stack-state").exists() || new File(state, "stack-state").exists());
        assertFalse(com.oshare.airdrop.StackState.read(new File(root, "app"), "boot").present());
        tearDown();
        setUp();
        env = liveLink(true, DMESG_STOP_OK, 7, 0) + "start_daemon() { DAEMON_PID=4242; DAEMON_TUN=up; }; ";
        write(new File(dir(base, "state"), "stack-boot"), "boot-0\n", false);
        write(new File(root, "app/stack-state"), up, false);
        out = sh(env + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27") && !out.contains("RECEIPT_CLEARED"));
        assertTrue(read(new File(root, "app/stack-state")).startsWith("stack up boot=boot"));
    }

    /**
     * Asleep, the receipt still says the last bring-up's `stack up` -- what the boot job and the
     * module's adoption read so as never to load over a sleeping stack -- and the bundle's line
     * says the link is asleep next to it, from the script's own mark; awake again after a wake.
     */
    @Test
    public void aStackAsleepIsSaidAsleepNextToItsReceipt() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        Files.createSymbolicLink(new File(root, "app/kernel").toPath(), base.toPath());
        String up = "stack up boot=boot iface=wonder0 freq=5745 ll=none wifi=0 daemon=4242 tun=up\n";
        write(new File(root, "app/stack-state"), up, false);
        String bundle = com.oshare.airdrop.DiagBundle.stackLineScript(root + "/app", root + "/no-module");
        String out = sh(env + "cmd_sleep; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_SLEEPING"));
        assertEquals(up, read(new File(root, "app/stack-state")));
        String line = sh(bundle);
        assertTrue(line, line.contains("stack_state=[stack up boot=boot iface=wonder0") && line.contains("link=[asleep since "));
        out = sh(env + "find_wonder_phy() { echo wonder; }; ctl_daemon() { return 1; }; stop_daemon() { :; };"
                + " link_up() { mkdir -p \"$PCI/wonder0\"; return 0; }; start_daemon() { DAEMON_PID=4242; DAEMON_TUN=up; };"
                + " ensure_tun_route() { :; }; listening() { return 1; }; app_uid() { :; }; cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_AWAKE"));
        line = sh(bundle);
        assertTrue(line, line.contains("stack_state=[stack up boot=boot") && line.contains("link=[awake]"));
        // No receipt at all (after a stop): said as none.
        new File(root, "app/stack-state").delete();
        assertTrue(sh(bundle).contains("stack_state=[none]"));
    }

    /** A stop waits longer for the frames: up to 15 s, then asks for a later try. */
    @Test
    public void aStopWaitsLongerAndThenAsksForALaterTry() throws Exception {
        String out = sh(liveLink(true, DMESG_STOP_OK, 7, 0) + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27"));
        assertEquals(30, read(new File(fake, "sleeps")).split("\n").length);
        assertFalse(netLog(), netLog().contains("rmmod") || netLog().contains("ip link set wonder0 down"));
        assertFalse(new File(base, "state/driver-stop-failed").exists());
        tearDown();
        setUp();
        // Frames that come back within the 15 s: the stop goes through.
        out = sh(liveLink(true, DMESG_STOP_OK, 20, 1) + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.contains("STOP_CHECK pending=20,19,18"));
        assertTrue(out, out.contains("verdict=ok"));
        assertTrue(netLog(), netLog().contains("iw dev wonder0 del") && netLog().contains("rmmod wonder"));
    }

    @Test
    public void lateCompletionsLetTheStopGoAhead() throws Exception {
        String out = sh(liveLink(true, DMESG_STOP_OK, 3, 1) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertEquals(3, read(new File(fake, "sleeps")).split("\n").length);
        assertTrue(netLog(), netLog().contains("iw dev wonder0 del"));
    }

    /** Down already: its stop ran at that down, and is judged from this link's start on. */
    @Test
    public void anInterfaceAlreadyDownIsJudgedFromItsStart() throws Exception {
        String env = liveLink(false, "", 0, 0);
        write(new File(root, "dmesg"), DMESG_BEFORE + DMESG_STOP_FAILED, false);
        String out = sh(env + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertFalse(netLog(), netLog().contains(" del"));
        tearDown();
        setUp();
        // Only the earlier link's failure, before this link's start: this one stopped cleanly.
        out = sh(liveLink(false, "", 0, 0) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(netLog(), netLog().contains("iw dev wonder0 del"));
        tearDown();
        setUp();
        // A drain that timed out at a pause during this link's life and recovered is not a stop.
        env = liveLink(false, "", 0, 0);
        write(new File(root, "dmesg"), DMESG_BEFORE
                + "[   80.000000][T7] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=2 timeout; retain resources\n"
                + "[   90.000000][T7] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=0\n", false);
        out = sh(env + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
    }

    /** A driver that says so itself (a read-only parameter, when there is one) decides alone. */
    @Test
    public void theDriversOwnParameterDecides() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        File param = new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_wondertap_retained");
        write(param, "1\n", false);
        assertTrue(sh(env + "link_teardown; echo \"rc=$?\"").endsWith("rc=26"));
        tearDown();
        setUp();
        env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_wondertap_retained"), "0\n", false);
        assertTrue(sh(env + "link_teardown; echo \"rc=$?\"").endsWith("rc=0"));
    }

    /** The uninstall: no unload, Wi-Fi left as it is, the receipt says why. */
    @Test
    public void stopWithADriverThatCouldNotStopUnloadsNothing() throws Exception {
        String env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "qca-swapped"), "boot-0\n", false);
        String out = sh(env + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        String calls = netLog();
        assertFalse(calls, calls.contains("rmmod") || calls.contains("insmod") || calls.contains("svc wifi"));
        assertFalse(calls, calls.contains("iw dev wonder0 del") || calls.contains("opairsharerx0 del"));
        // The state stays true: the stack is still this boot's.
        assertTrue(new File(state, "stack-boot").exists() && new File(state, "qca-swapped").exists());
        String receipt = read(new File(root, "app/stack-state")).trim();
        assertTrue(receipt, receipt.startsWith("stack failed boot=")
                && receipt.contains(" rc=26 stage=driver-stop detail=the driver's stop failed: "));
    }

    // ------------------------------------------------------------------ drivers that can finish a failed stop

    /** The fixed drivers' parameters: the retained count and the write-only retry. */
    private void retryableDriver(String retained) throws Exception {
        File params = new File(root, "sysmodule/qca_cld3_peach_v2/parameters");
        write(new File(params, "opairshare_wondertap_retained"), retained + "\n", false);
        write(new File(params, "opairshare_teardown_retry"), "", false);
    }

    /** The retry's answer: finished (the retained count drops to 0) or still busy. */
    private String retryWrite(boolean finishes) {
        String retained = root + "/sysmodule/qca_cld3_peach_v2/parameters/opairshare_wondertap_retained";
        return finishes
                ? "qca_param_write() { echo \"retry $1\" >> '" + fake + "/net'; echo 0 > '" + retained + "'; return 0; }; "
                : "qca_param_write() { echo \"retry $1\" >> '" + fake + "/net'; return 1; }; ";
    }

    @Test
    public void aFailedStopThatTheRetryFinishesGoesOnWithoutAMark() throws Exception {
        String env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        retryableDriver("1");
        String out = sh(env + retryWrite(true) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("STOP_RETRY try=1 pending=0 write=ok retained=0"));
        assertTrue(out, out.contains("verdict=recovered") && out.contains("DRIVER_STOP_RECOVERED"));
        assertTrue(netLog(), netLog().contains("ip link set wonder0 down\nretry opairshare_teardown_retry\n"
                + "iw dev wonder0 del"));
        assertFalse(new File(base, "state/driver-stop-failed").exists());
        assertEquals("", slip());
    }

    @Test
    public void aRetryThatStaysBusyMarksTheBootAndSaysARetryIsPossible() throws Exception {
        String env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        retryableDriver("1");
        String out = sh(env + retryWrite(false) + "link_teardown; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        // An automatic teardown tries once.
        assertEquals(1, out.split("STOP_RETRY try=", -1).length - 1);
        assertFalse(netLog(), netLog().contains(" del"));
        assertTrue(read(new File(base, "state/driver-stop-why")).trim().endsWith("(retry possible)"));
        // A driver that can retry: the page's stop finishes it, a restart only after that.
        assertTrue(out, out.contains("; nothing deleted or unloaded; " + RETRY_ADVICE));
        assertFalse(out, out.contains("the phone needs a restart"));
        // A person's stop tries a few times before it gives up.
        tearDown();
        setUp();
        env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        retryableDriver("1");
        out = sh(env + retryWrite(false) + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertEquals(3, out.split("STOP_RETRY try=", -1).length - 1);
    }

    /** After a failed stop a person's uninstall tries once more; the automatic paths still refuse. */
    @Test
    public void aPersonsStopRetriesAfterTheMarkWhileAutomaticPathsRefuse() throws Exception {
        String env = liveLink(false, "", 0, 0);
        retryableDriver("1");
        File state = dir(base, "state");
        write(new File(state, "driver-stop-failed"), "boot-0\n", false);
        write(new File(state, "driver-stop-why"), "the driver's stop failed: WonderTap stop failed -110 (retry possible)\n", false);
        write(new File(root, "dmesg"), DMESG_BEFORE + DMESG_STOP_FAILED, false);
        for (String auto : new String[] {"cmd_sleep", "cmd_sleep_iface", "cmd_wake", "link_up", "cmd_boot boot Air"}) {
            String out = sh(env + retryWrite(true) + auto + "; echo \"rc=$?\"");
            assertTrue(auto + ": " + out, out.endsWith("rc=26") && !out.contains("STOP_RETRY"));
        }
        assertTrue(new File(state, "driver-stop-failed").exists());
        // The failed stop's receipt, as the phone had it: gone once this stop has finished it.
        write(new File(root, "app/stack-state"), "stack failed boot=boot rc=26 stage=driver-stop detail=the driver's"
                + " stop failed: WonderTap stop failed -110 (retry possible)\n", false);
        write(new File(state, "stack-state"), read(new File(root, "app/stack-state")), false);
        String out = sh(env + retryWrite(true) + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.contains("DRIVER_STOP_RECOVERED"));
        assertFalse(new File(state, "driver-stop-failed").exists());
        assertTrue(out, out.contains("RECEIPT_CLEARED"));
        assertFalse(new File(root, "app/stack-state").exists() || new File(state, "stack-state").exists());
        assertFalse(com.oshare.airdrop.StackState.read(new File(root, "app"), "boot").present());
        assertTrue(netLog(), netLog().contains("iw dev wonder0 del") && netLog().contains("rmmod wonder"));
        // An old driver (no retry parameter) keeps the refusal.
        tearDown();
        setUp();
        env = liveLink(false, "", 0, 0);
        state = dir(base, "state");
        write(new File(state, "driver-stop-failed"), "boot-0\n", false);
        out = sh(env + "cmd_stop; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertEquals("", netLog());
    }

    /** After it, nothing deletes, unloads, brings the link up or swaps drivers until a restart. */
    @Test
    public void afterAFailedStopEveryEntryRefuses() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        File state = dir(base, "state");
        write(new File(state, "driver-stop-failed"), "boot-0\n", false);
        write(new File(state, "driver-stop-why"), "the driver's stop failed: WonderTap stop failed -110\n", false);
        for (String entry : new String[] {"cmd_stop", "cmd_boot boot Air", "cmd_start", "cmd_sleep", "cmd_sleep_iface",
                "cmd_wake", "cmd_wake_iface", "cmd_link", "cmd_heal_5g", "start_guard", "restore_drivers",
                "load_stack", "link_up", "link_teardown"}) {
            String out = sh(env + entry + "; echo \"rc=$?\"");
            assertTrue(entry + ": " + out, out.endsWith("rc=26"));
            assertTrue(entry + ": " + out, out.contains("DRIVER_STOP_FAILED_EARLIER"));
            // A driver without the retained/teardown parameters cannot say it finished: the mark
            // stands until the restart, as it always did.
            assertFalse(entry + ": " + out, out.contains("DRIVER_STOP_RECOVERED") || out.contains("the driver says now"));
            assertTrue(entry + ": " + out, out.contains("WonderTap stop failed -110); restart the phone")
                    && !out.contains("app page"));
        }
        assertTrue(new File(state, "driver-stop-failed").exists());
        assertEquals("", netLog());
        // A restart is a new boot: the marker of the last one refuses nothing.
        write(new File(root, "boot_id"), "boot-1\n", false);
        assertTrue(sh(env + "stop_failure_refuses x; echo \"rc=$?\"").endsWith("rc=1"));
    }

    /**
     * A boot marked after a failed stop on a fixed driver ({@code (retry possible)}), as on the phone:
     * the receipt and both mark files, the driver's retained count and teardown state as given, and
     * the tap and its monitor in place or (gone) removed. Returns the stubs for what lies outside
     * the stop's bookkeeping.
     */
    private String markedFixedDriver(String retained, String teardownState, boolean gone) throws Exception {
        String env = liveLink(false, "", 0, 0);
        if (gone) {
            for (String i : new String[] {"wonder0", "opairsharerx0"}) {
                new File(root, "net/" + i + "/flags").delete();
                new File(root, "net/" + i).delete();
            }
        }
        retryableDriver(retained);
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_teardown_state"), teardownState + "\n", false);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "driver-stop-failed"), "boot-0\n", false);
        write(new File(state, "driver-stop-why"), "the driver's stop failed: opairshare_wondertap_retained=1 (retry possible)\n", false);
        write(new File(root, "app/stack-state"), "stack failed boot=boot rc=26 stage=driver-stop detail=the driver's stop"
                + " failed: opairshare_wondertap_retained=1 (retry possible)\n", false);
        return env + "start_guard() { :; }; stop_guard() { :; }; freezer_off() { :; }; find_wonder_phy() { echo wonder; };"
                + " ctl_daemon() { return 1; }; stop_daemon() { :; }; link_up() { mkdir -p \"$PCI/wonder0\"; return 0; };"
                + " start_daemon() { DAEMON_PID=4242; DAEMON_TUN=up; }; ensure_tun_route() { :; }; listening() { return 1; };"
                + " app_uid() { :; }; ";
    }

    private static final String[][] MARK_ENTRIES = {
            {"cmd_sleep", "STACK_SLEEPING"},
            {"cmd_sleep_iface", "STACK_SLEEPING_IFACE"},
            {"cmd_wake wake Air", "STACK_AWAKE"},
            {"cmd_wake_iface", "STACK_WAKE_IFACE ok"},
            {"cmd_boot boot Air", "BOOT_RESULT stack up"}};

    /**
     * The driver finished its retained stop outside the script (its retry written by hand, the tap
     * and the monitor gone, `state=ok`): the next sleep, wake or boot reads the driver, lifts the
     * mark in one line, replaces the failed stop's receipt and carries on -- nothing retried. The
     * app follows: the receipt no longer asks for a restart, and the wakes it held off may go on.
     */
    @Test
    public void aStopTheDriverFinishedSinceLiftsTheMarkAndTheEntryCarriesOn() throws Exception {
        for (String[] e : MARK_ENTRIES) {
            String env = markedFixedDriver("0", "state=ok reason=none failures=1 last_rc=0 pending=0", true);
            String out = sh(env + e[0] + "; echo \"rc=$?\"");
            assertTrue(e[0] + ": " + out, out.endsWith("rc=0") && out.contains(e[1]));
            assertTrue(out, out.contains("DRIVER_STOP_RECOVERED the driver reports the stop finished"
                    + " (opairshare_wondertap_retained=0, state=ok reason=none"));
            assertEquals(out, 1, out.split("DRIVER_STOP_RECOVERED", -1).length - 1);
            assertFalse(out, out.contains("DRIVER_STOP_FAILED_EARLIER") || out.contains("STOP_RETRY"));
            assertFalse(new File(base, "state/driver-stop-failed").exists() || new File(base, "state/driver-stop-why").exists());
            String receipt = read(new File(root, "app/stack-state")).trim();
            com.oshare.airdrop.StackState.State st = com.oshare.airdrop.StackState.parse(receipt, "boot");
            assertTrue(receipt, st.present() && !st.failed() && !st.driverStopFailed());
            WakeRun run = new WakeRun();
            run.onFailure(null, DriverSetup.DRIVER_STOP_RC, 0L, false, true, false);
            run.followReceipt(st.driverStopFailed());
            assertTrue(e[0], run.wakeAllowed(1L));
            assertFalse(netLog(), netLog().contains("retry "));
            tearDown();
            setUp();
        }
    }

    /**
     * Still retained: refused as before -- no retry from an automatic entry, the mark and its
     * receipt kept -- but the refusal says what the driver says now, not only what the mark
     * recorded. A teardown state that is not ok keeps it too, whatever the count reads.
     */
    @Test
    public void aStopStillRetainedIsRefusedWithWhatTheDriverSaysNow() throws Exception {
        String[][] drivers = {
                {"2", "state=retained reason=stop_drain failures=2 last_rc=-110 pending=3"},
                {"0", "state=retained reason=init_cleanup failures=1 last_rc=-16 pending=0"}};
        for (String[] d : drivers) {
            for (String[] e : MARK_ENTRIES) {
                String env = markedFixedDriver(d[0], d[1], false);
                String out = sh(env + retryWrite(true) + e[0] + "; echo \"rc=$?\"");
                assertTrue(e[0] + ": " + out, out.endsWith("rc=26"));
                assertTrue(out, out.contains("DRIVER_STOP_FAILED_EARLIER") && out.contains("(the driver's stop failed:"
                        + " opairshare_wondertap_retained=1 (retry possible)); the driver says now: opairshare_wondertap_retained="
                        + d[0] + ", " + d[1] + "; " + RETRY_ADVICE));
                assertFalse(out, out.contains("DRIVER_STOP_RECOVERED") || out.contains("STOP_RETRY") || out.contains(e[1]));
                assertTrue(new File(base, "state/driver-stop-failed").exists());
                assertTrue(read(new File(root, "app/stack-state")).contains(" rc=26 stage=driver-stop "));
                assertEquals("", netLog());
                tearDown();
                setUp();
            }
        }
    }

    /** Every delete of the link and every unload of our modules sits behind the check. */
    @Test
    public void everyTeardownGoesThroughTheCheck() throws Exception {
        String script = read(new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh"));
        Map<String, String> bodies = new LinkedHashMap<>();
        String name = null;
        StringBuilder body = new StringBuilder();
        for (String line : script.split("\n")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([a-z_0-9]+)\\(\\) \\{").matcher(line);
            if (m.find()) {
                name = m.group(1);
                body.setLength(0);
                continue;
            }
            if (name != null && line.equals("}")) {
                bodies.put(name, body.toString());
                name = null;
                continue;
            }
            if (name != null && !line.trim().startsWith("#")) {
                body.append(line).append('\n');
            }
        }
        java.util.Set<String> deleting = new java.util.TreeSet<>();
        java.util.Set<String> unloading = new java.util.TreeSet<>();
        for (Map.Entry<String, String> e : bodies.entrySet()) {
            if (e.getValue().matches("(?s).*(iw dev \"\\$AWDL_IF\" del|iw dev opairsharerx0 del|ip link del).*")) {
                deleting.add(e.getKey());
            }
            if (e.getValue().matches("(?s).*rmmod (wonder|qca_cld3_peach_v2|opairshare_wonder_provider|mac80211).*")) {
                unloading.add(e.getKey());
            }
        }
        assertEquals("[link_teardown, wonder_down_checked]", deleting.toString());
        assertEquals("[load_stack, load_wonder, restore_drivers]", unloading.toString());
        for (String f : unloading) {
            String first = bodies.get(f).trim().split("\n")[0];
            assertTrue(f + ": " + first, first.startsWith("stop_failure_refuses"));
        }
        assertTrue(bodies.get("restore_drivers").contains("link_teardown \"$STOP_DRAIN_TRIES_STOP\""));
        assertTrue(bodies.get("restore_drivers").contains("[ \"$_rd_rc\" = 0 ] || return \"$_rd_rc\""));
    }

    // ------------------------------------------------------------------ why wonder registered no wiphy

    /** Report A's probe, the same on all six tries over two boots. */
    private static final String DMESG_PROBE_RATE_CONTROL =
            "[   26.100000][T1] wonder wonder: wonder_probe(): probe\n"
            + "[   26.110000][T1] [wonder][mac80211] Set MAC addrs from wlan0: xx\n"
            + "[   26.120000][T1] ieee80211 wonder: Failed to select rate control algorithm\n"
            + "[   26.130000][T1] ieee80211 wonder: Failed to initialize rate control algorithm\n"
            + "[   26.140000][T1] [wonder][mac80211] Wonder Virtual Soft-MAC Driver loaded failed.\n"
            + "[   26.150000][T1] [wonder][mac80211] Failed to register mac80211 hardware. Ret: -2\n";
    private static final String DMESG_PROBE_NOMEM =
            "[   40.100000][T1] wonder wonder: wonder_probe(): probe\n"
            + "[   40.120000][T1] [wonder][mac80211] Failed to register mac80211 hardware. Ret: -12\n";

    @Test
    public void aProbeThatCannotWorkSaysWhyAndIsNotRetried() throws Exception {
        String ask = "wonder_probe_reason 20.0; echo \"fatal=$WONDER_PROBE_FATAL why=$WONDER_PROBE_WHY\"; "
                + "module_refusal() { :; }; echo \"detail=$(swap_failure_detail 16 20.0)\"";
        File bin = dir(root, "bin");
        write(new File(bin, "dmesg"), "#!/bin/sh\ncat '" + root + "/dmesg'\n", true);
        write(new File(root, "dmesg"), DMESG_PROBE_RATE_CONTROL, false);
        String out = sh(ask);
        assertTrue(out, out.contains("fatal=1 why=wonder_probe: mac80211 has no rate control algorithm for it"
                + " (Failed to select rate control algorithm, Ret: -2)"));
        assertTrue(out, out.contains("detail=the driver swap failed at rc=16; kernel: wonder_probe: mac80211 has no"
                + " rate control algorithm for it (Failed to select rate control algorithm, Ret: -2)"));
        // Memory may pass on a retry: said, but not as the kernel's refusal.
        write(new File(root, "dmesg"), DMESG_PROBE_NOMEM, false);
        out = sh(ask);
        assertTrue(out, out.contains("fatal=0 why=wonder_probe: out of memory (Ret: -12)"));
        assertTrue(out, out.contains("detail=the driver swap failed at rc=16; wonder_probe: out of memory (Ret: -12)"));
        assertFalse(out, out.contains("kernel:"));
        // Only lines after the probe's stamp count: an earlier probe's cause is not this one's.
        write(new File(root, "dmesg"), DMESG_PROBE_RATE_CONTROL + DMESG_PROBE_NOMEM, false);
        out = sh(ask.replace("20.0", "30.0"));
        assertTrue(out, out.contains("fatal=0 why=wonder_probe: out of memory (Ret: -12)"));
        // Nothing in the log: nothing claimed, the receipt as before.
        write(new File(root, "dmesg"), "[    1.0][T1] wlan: other\n", false);
        out = sh(ask);
        assertTrue(out, out.contains("fatal=0 why=\n") && out.endsWith("detail=the driver swap failed at rc=16"));
    }

    /**
     * load_wonder, driven: each insmod's probe prints its lines after the last one (the fake
     * kernel log); {@code probe} is what it prints, {@code okAt} the try that registers (0: none).
     */
    private String loadWonder(String probe, int okAt, String extra) throws Exception {
        File k = new File(root, "klog");
        write(k, "[    1.000000][T1] boot\n", false);
        String env = "dmesg() { cat '" + k + "'; }; n_ins=0; "
                + "insmod_safe() { n_ins=$((n_ins + 1)); echo \"insmod $*\" >> '" + fake + "/ld'; "
                + " printf '[ %d.000000][T1] %s\\n' $((n_ins * 10)) \"$PROBE\" >> '" + k + "'; return 0; }; "
                + "find_wonder_phy() { [ \"$n_ins\" = \"$OK_AT\" ]; }; rmmod() { :; }; defrag_memory() { :; }; "
                + "sleep() { echo \"sleep $1\" >> '" + fake + "/ld'; }; mem_avail_kb() { echo 3371884; }; mem_max_order() { echo 8; }; "
                + "KO_WONDER=wonder.canoe.ko; ";
        String out = sh(env + "PROBE='" + probe + "'; OK_AT=" + okAt + "; " + extra + " load_wonder; echo \"rc=$?\"");
        File ld = new File(fake, "ld");
        String calls = ld.isFile() ? read(ld) : "";
        ld.delete();
        return out + "\n--calls--\n" + calls;
    }

    @Test
    public void theWonderLoopStopsAtACauseNoRetryFixes() throws Exception {
        // Report A: no rate control algorithm. One try, no sleep, rc 16, the cause said.
        String r = loadWonder("ieee80211 wonder: Failed to select rate control algorithm", 0, "");
        assertTrue(r, r.contains("WONDER_PROBE_FAILED wonder_probe: mac80211 has no rate control algorithm for it"));
        assertTrue(r, r.contains("rc=16"));
        assertEquals(r, 1, r.split("insmod ", -1).length - 1);
        assertFalse(r, r.contains("sleep "));
        // Out of memory: retried with the backoff, every retry line says why, six tries in all.
        r = loadWonder("[wonder][mac80211] Failed to register mac80211 hardware. Ret: -12", 0, "");
        assertTrue(r, r.contains("rc=16") && r.contains("wonder registered no wiphy (wonder_probe: out of memory"
                + " (Ret: -12); mem=3371884k max_order=8); retry 1 in 3s"));
        assertEquals(r, 6, r.split("insmod ", -1).length - 1);
        StringBuilder sleeps = new StringBuilder();
        for (String line : r.split("\n")) {
            if (line.startsWith("sleep ")) {
                sleeps.append(line.substring(6)).append(' ');
            }
        }
        assertEquals("3 5 7 9 11 ", sleeps.toString());
        // A probe that registers on its third try: rc 0.
        r = loadWonder("[wonder][mac80211] Failed to register mac80211 hardware. Ret: -12", 3, "");
        assertTrue(r, r.contains("rc=0"));
        assertEquals(r, 3, r.split("insmod ", -1).length - 1);
        // rate_control is passed only when the debug variable asks for it.
        assertTrue(r, r.contains("insmod " + base + "/wonder.canoe.ko physical_name=wondertap0 virtual_name=wonder0\n"));
        r = loadWonder("x", 1, "WONDER_RATE_CONTROL=driver;");
        assertTrue(r, r.contains("virtual_name=wonder0 rate_control=driver\n"));
    }

    /** A swap that fails at the probe for good: the receipt carries the cause as the kernel's refusal. */
    @Test
    public void theReceiptCarriesTheProbesCause() throws Exception {
        String env = "app_dir() { echo '" + root + "/app'; }; app_uid() { :; }; "
                + "start_guard() { :; }; stop_guard() { :; }; freezer_off() { :; }; freezer_restore() { :; };"
                + " stop_daemon() { :; }; check_conflicting_modules() { return 0; }; our_wonder_loaded() { return 1; };"
                + " loaded() { return 1; }; boot_autoload() { return 1; }; preflight_check() { return 0; };"
                + " wifi_state() { echo 0; }; wifi_stack_set() { :; }; wifi_wait() { return 0; }; svc() { :; };"
                + " module_refusal() { :; }; dump_driver_diag() { :; }; restore_drivers() { :; }; dmesg_now() { echo 1.0; };"
                + " load_stack() { WONDER_PROBE_WHY='wonder_probe: mac80211 has no rate control algorithm for it"
                + " (Failed to select rate control algorithm, Ret: -2)'; WONDER_PROBE_FATAL=1; return 16; }; ";
        dir(root, "app");
        String out = sh(env + "cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=16"));
        String receipt = read(new File(base, "state/stack-state")).trim();
        assertTrue(receipt, receipt.contains("rc=16 stage=driver-swap detail=the driver swap failed at rc=16;"
                + " kernel: wonder_probe: mac80211 has no rate control algorithm for it"));
    }

    /** The fixed wonder says which rate control it uses; the driver diagnostics carry it. */
    @Test
    public void theDriverDiagnosticsSayWhichRateControlWonderUses() throws Exception {
        String env = "export SYS_MODULE='" + root + "/sysmodule'; dmesg() { :; }; ";
        assertTrue(sh(env + "dump_driver_diag").contains("DIAG_WONDER rate_control=unknown"));
        write(new File(dir(dir(dir(root, "sysmodule"), "wonder"), "parameters"), "rate_control"), "driver\n", false);
        assertTrue(sh(env + "dump_driver_diag").contains("DIAG_WONDER rate_control=driver"));
        assertEquals("rate_control=driver", sh(env + "wonder_rate_control_line"));
    }

    // ------------------------------------------------------------------ wakes that keep failing

    /** The first attempt of report B: the start refused with EBUSY, then EALREADY. */
    private static final String DMESG_WAKE_EBUSY =
            "[  200.000000][T1] wlan: an older line\n"
            + "[  209.100000][T5] [wonder][wondertap] Channel: Freq=5745, Bw=2\n"
            + "[  209.200000][T5] OPAIRSHARERXAUTO: start vdev=2 freq=5745 bandwidth_enum=2 rc=-16 active=0 used=1\n"
            + "[  209.300000][T5] wlan: an unrelated line\n"
            + "[  209.400000][T5] [wonder][mac80211] Failed to initialize wondertap0, error: -16\n";
    private static final String DMESG_WAKE_EALREADY =
            "[  230.000000][T5] OPAIRSHARERXAUTO: start vdev=2 freq=5745 bandwidth_enum=2 rc=-114 active=0 used=1\n"
            + "[  230.100000][T5] [wonder][mac80211] Failed to initialize wondertap0, error: -114\n";

    /** The first failure of a run keeps its kernel lines; later ones leave them; a working wake clears them. */
    @Test
    public void theFirstFailedWakeKeepsItsKernelLines() throws Exception {
        String env = liveLink(false, "", 0, 0);
        File slip = new File(root, "app/wake-fail-first");
        write(new File(root, "dmesg"), DMESG_WAKE_EBUSY, false);
        String out = sh(env + "note_wake_failure \"$(uptime_cs)\" wake-iface 'RTNETLINK answers: Operation already in progress'");
        assertTrue(out, out.contains("WAKE_FAIL_NOTED wake-iface"));
        String first = read(slip);
        assertTrue(first, first.startsWith("boot=boot\nentry=wake-iface\nreason=RTNETLINK answers: Operation already in progress\nat="));
        assertTrue(first, first.contains("rc=-16 active=0 used=1"));
        assertTrue(first, first.contains("Failed to initialize wondertap0, error: -16"));
        // Only this attempt's lines, and only the driver's.
        assertFalse(first, first.contains("an older line") || first.contains("unrelated"));
        // The next failure does not replace it.
        write(new File(root, "dmesg"), DMESG_WAKE_EBUSY + DMESG_WAKE_EALREADY, false);
        out = sh(env + "note_wake_failure \"$(uptime_cs)\" wake 'RTNETLINK answers: Operation already in progress'");
        assertFalse(out, out.contains("WAKE_FAIL_NOTED"));
        assertEquals(first, read(slip));
        // One from an earlier boot is replaced.
        write(new File(root, "boot_id"), "other-1\n", false);
        sh(env + "note_wake_failure \"$(uptime_cs)\" wake 'x'");
        assertTrue(read(slip), read(slip).startsWith("boot=other\nentry=wake\n"));
        assertTrue(read(slip), read(slip).contains("rc=-114") && !read(slip).contains("rc=-16"));
        sh(env + "clear_wake_failure");
        assertFalse(slip.exists());
    }

    /**
     * Both wake entries, driven: a link_up failure names the fixed driver's init stage and keeps
     * the attempt's lines (OPAIRSHAREINIT, OPAIRSHARECOUNTRY included); a wake that works clears them.
     */
    @Test
    public void aFailedWakeNamesTheDriversStageAndAWorkingOneClears() throws Exception {
        String env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; start_daemon() { DAEMON_PID=1; DAEMON_TUN=up; };"
                + " ensure_tun_route() { :; }; boot_receipt() { :; }; listening() { return 1; }; ctl_daemon() { return 1; };"
                + " link_up() { if [ -f '" + root + "/link-ok' ]; then return 0; fi;"
                + " LINK_UP_ERR='RTNETLINK answers: Operation already in progress'; return 1; }; ";
        File slip = new File(root, "app/wake-fail-first");
        write(new File(root, "dmesg"), "[  100.000000][T1] wlan: before\n"
                + "[  200.100000][T5] OPAIRSHARECOUNTRY: tap cc=US curr=US kept\n"
                + "[  200.200000][T5] OPAIRSHAREINIT: vdev=2 stage=rx_setup rc=-16\n"
                + "[  200.300000][T5] OPAIRSHAREINIT: vdev=2 stage=rx_auto rc=-114\n", false);
        String out = sh(env + "cmd_wake_iface; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=1"));
        assertTrue(out, out.contains("WAKE_IFACE_FAILED link_up (RTNETLINK answers: Operation already in progress;"
                + " stage=rx_auto rc=-114)"));
        String first = read(slip);
        assertTrue(first, first.contains("entry=wake-iface\nreason=RTNETLINK answers: Operation already in progress;"
                + " stage=rx_auto rc=-114\n"));
        assertTrue(first, first.contains("OPAIRSHARECOUNTRY: tap cc=US") && first.contains("stage=rx_setup rc=-16"));
        // The su path says it the same way, and the slip keeps the first.
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=1") && out.contains("WAKE_FAILED link_up (RTNETLINK answers: Operation already"
                + " in progress; stage=rx_auto rc=-114)"));
        assertEquals(first, read(slip));
        // No stage line: the error alone.
        write(new File(root, "dmesg"), "[  300.000000][T5] [wonder][mac80211] Failed to initialize wondertap0, error: -114\n", false);
        out = sh(env + "cmd_wake_iface");
        assertTrue(out, out.contains("WAKE_IFACE_FAILED link_up (RTNETLINK answers: Operation already in progress)"));
        // A working wake through either entry clears it.
        write(new File(root, "link-ok"), "", false);
        assertTrue(sh(env + "cmd_wake_iface").contains("STACK_WAKE_IFACE ok"));
        assertFalse(slip.exists());
        sh(env + "rm -f '" + root + "/link-ok'; cmd_wake_iface >/dev/null");
        assertTrue(slip.exists());
        write(new File(root, "link-ok"), "", false);
        assertTrue(sh(env + "cmd_wake wake Air").contains("STACK_AWAKE"));
        assertFalse(slip.exists());
    }

    /**
     * A phone whose first `ip link set wonder0 up` fails with {@code upError} and, like a fixed
     * driver whose start could not clean up after itself (kernel/packs/fixes/0010), leaves the
     * driver retained: its count reads 1, its state says init_cleanup, the kernel says so, and
     * every later `up` is refused (EBUSY) while it stays retained. Each `up` is logged in net.
     */
    private String failedStartPhone(String upError) throws Exception {
        String env = liveLink(false, "", 0, 0);
        File net = new File(root, "net");
        File params = new File(root, "sysmodule/qca_cld3_peach_v2/parameters");
        retryableDriver("0");
        write(new File(params, "opairshare_teardown_state"), "state=ok reason=none failures=0 last_rc=0 pending=0\n", false);
        write(new File(root, "dmesg"), DMESG_BEFORE, false);
        String p = "'" + params + "/";
        String dm = "'" + root + "/dmesg'";
        write(new File(root, "bin/ip"), "#!/bin/sh\necho \"ip $*\" >> '" + fake + "/net'\n"
                + "case \"$*\" in\n"
                + "  'link set wonder0 up')\n"
                + "    if [ \"$(cat " + p + "opairshare_wondertap_retained')\" != 0 ]; then\n"
                + "      echo '[  200.900000][T5] OPAIRSHAREINIT: refused stage=retained rc=-16' >> " + dm + "\n"
                + "      echo 'RTNETLINK answers: Device or resource busy' >&2; exit 2; fi\n"
                + "    if [ ! -f '" + root + "/started-once' ]; then touch '" + root + "/started-once'\n"
                + "      echo '[  200.500000][T5] OPAIRSHAREINIT: failed stage=rx_auto rc=-110; cleanup failed -16, adapter retained' >> " + dm + "\n"
                + "      echo '[  200.510000][T5] OPAIRSHARETEARDOWN: state=retained rc=-16 pending=0 (a failed start could not clean up)' >> " + dm + "\n"
                + "      echo 1 > " + p + "opairshare_wondertap_retained'\n"
                + "      echo 'state=retained reason=init_cleanup failures=1 last_rc=-16 pending=0' > " + p + "opairshare_teardown_state'\n"
                + "      echo '" + upError + "' >&2; exit 2; fi\n"
                + "    echo 1 > '" + net + "/wonder0/carrier' ;;\n"
                + "esac\nexit 0\n", true);
        write(new File(base, "wonder-ven"), "#!/bin/sh\nexit 0\n", true);
        return env + "find_wonder_phy() { echo wonder; }; our_qca_loaded() { return 0; }; tap_country() { return 1; };"
                + " FAST_WAKE=1; LINK_UP_MAX_TRIES=2; ";
    }

    private int ups() throws IOException {
        return netLog().split("ip link set wonder0 up", -1).length - 1;
    }

    /**
     * A start the driver kept (fixes/0010) is a failed stop, not a failed wake: the driver's retry
     * once; still kept, the boot is marked, nothing is deleted or unloaded, no second `up`, rc 26,
     * and the slip carries the start's kernel lines.
     */
    @Test
    public void aStartTheDriverKeptIsHandledAsAFailedStop() throws Exception {
        String env = failedStartPhone("RTNETLINK answers: Connection timed out");
        String out = sh(env + retryWrite(false) + "link_up; echo \"rc=$? err=$LINK_UP_ERR\"");
        assertTrue(out, out.endsWith("rc=26 err=the driver kept a failed start; " + RETRY_SHORT));
        assertTrue(out, out.contains("START_RETAINED the driver kept a failed start (opairshare_wondertap_retained=1,"
                + " state=retained reason=init_cleanup"));
        assertEquals(1, out.split("STOP_RETRY try=", -1).length - 1);
        assertEquals(1, ups());
        String calls = netLog();
        assertFalse(calls, calls.contains(" del") || calls.contains("rmmod") || calls.contains("insmod"));
        assertTrue(read(new File(base, "state/driver-stop-why")).startsWith("a failed start could not clean up: "
                + "opairshare_wondertap_retained=1"));
        assertTrue(out, out.contains("DRIVER_STOP_FAILED a failed start could not clean up"));
        String slip = slip();
        assertTrue(slip, slip.contains("cleanup failed -16, adapter retained")
                && slip.contains("OPAIRSHARETEARDOWN: state=retained rc=-16"));
        // From now on every entry refuses at once: the marker names this boot.
        out = sh(env + "link_up; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26") && out.contains("DRIVER_STOP_FAILED_EARLIER bringing the link up refused"));
        assertEquals(1, ups());
    }

    /** The driver's retry finishes the failed start's cleanup: no mark, and the next `up` builds the link. */
    @Test
    public void aStartTheDriversRetryFinishesGoesOn() throws Exception {
        String env = failedStartPhone("RTNETLINK answers: Connection timed out");
        String out = sh(env + retryWrite(true) + "link_up; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("DRIVER_STOP_RECOVERED the failed start's cleanup was finished by the driver's retry"));
        assertTrue(out, out.contains("WONDER0_UP"));
        assertEquals(2, ups());
        assertTrue(netLog(), netLog().contains("ip link set wonder0 up\nretry opairshare_teardown_retry\n"));
        assertFalse(new File(base, "state/driver-stop-failed").exists());
    }

    /**
     * Both wake entries answer 26 for it, say so, keep no wake slip, and do not rebind -- even when
     * the `up` error is one that would otherwise ask for it -- and write the receipt a failed stop
     * writes. Fed to the app's run of failures, as AwdlPower feeds it: nothing counted, no further
     * automatic wake, no pause (and so no "awdl-wake-paused" report), and the receipt reads as the
     * feature page's "restart the phone". The wakes after it are refused at once, the same way.
     */
    @Test
    public void aWakeWhoseStartTheDriverKeptIsNotAWakeFailure() throws Exception {
        String[] first = {"cmd_wake wake Air", "cmd_wake_iface"};
        String[] said = {"WAKE_REFUSED the driver kept a failed start; " + RETRY_SHORT,
                "WAKE_IFACE_REFUSED the driver kept a failed start"};
        for (int i = 0; i < first.length; i++) {
            if (i > 0) {
                tearDown();
                setUp();
            }
            String env = failedStartPhone("RTNETLINK answers: Operation not supported");
            String wake = "stop_daemon() { :; }; ctl_daemon() { return 1; }; cmd_boot() { echo REBOUND; }; ";
            WakeRun run = new WakeRun();
            String out = sh(env + wake + retryWrite(false) + first[i] + "; echo \"rc=$?\"");
            assertTrue(out, out.endsWith("rc=26"));
            assertTrue(out, out.contains(said[i]));
            assertFalse(out, out.contains("WAKE_FAILED") || out.contains("WAKE_IFACE_FAILED")
                    || out.contains("WAKE_REBIND") || out.contains("REBOUND"));
            assertFalse(new File(root, "app/wake-fail-first").exists());
            String receipt = read(new File(root, "app/stack-state")).trim();
            assertTrue(receipt, receipt.startsWith("stack failed boot=boot rc=26 stage=driver-stop"
                    + " detail=a failed start could not clean up: opairshare_wondertap_retained=1"));
            com.oshare.airdrop.L10n.setOverride(com.oshare.airdrop.L10n.Lang.EN);
            try {
                com.oshare.airdrop.StackState.State st = com.oshare.airdrop.StackState.parse(receipt, "boot");
                assertTrue(st.driverStopFailed() && st.failed());
                assertTrue(st.subtitle(), st.subtitle().contains("restart the phone"));
            } finally {
                com.oshare.airdrop.L10n.clearOverride();
            }
            // The wake, then every automatic one after it: each refused at once with the same answer.
            for (int n = 0; n < 4; n++) {
                if (n > 0) {
                    new File(root, "app/stack-state").delete();
                    out = sh(env + wake + (n % 2 == 0 ? "cmd_wake wake Air" : "cmd_wake_iface") + "; echo \"rc=$?\"");
                    assertTrue(out, out.endsWith("rc=26") && out.contains("DRIVER_STOP_FAILED_EARLIER"));
                    assertTrue(read(new File(root, "app/stack-state")).contains(" rc=26 stage=driver-stop "));
                }
                java.util.List<String> lines = java.util.Arrays.asList(out.split("\n"));
                assertEquals(WakeRun.Verdict.STOP_FAILED, run.onFailure(AwdlPower.Policy.wakeFailureSignature(lines),
                        26, n * 1000L, false, true, false));
            }
            assertEquals(0, run.failures);
            assertFalse(run.wakeAllowed(Long.MAX_VALUE / 2));
            assertEquals(0L, run.backoffMs());
            // One `up`, the one that failed: nothing after it tried the driver again.
            assertEquals(1, ups());
        }
    }

    /**
     * The cold path of a boot (and of the app's restart) whose link_up met a start the driver kept:
     * Wi-Fi comes back on our drivers, rc 26 with the stop receipt, no daemon and no install record;
     * the guard holds, since the load itself stayed up.
     */
    @Test
    public void aColdBootWhoseStartTheDriverKeptStopsAsAfterAFailedStop() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0)
                + "link_up() { mark_stop_failed 'a failed start could not clean up: opairshare_wondertap_retained=1';"
                + " return 26; }; resume_hal() { echo HAL_BACK; }; start_daemon() { echo DAEMON_STARTED; };"
                + " record_install() { echo RECORDED; }; ";
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        String out = sh(env + "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26"));
        assertTrue(out, out.contains("HAL_BACK"));
        assertFalse(out, out.contains("DAEMON_STARTED") || out.contains("RECORDED"));
        assertEquals("held", read(new File(fake, "hold")).trim());
        String receipt = read(new File(root, "app/stack-state")).trim();
        assertTrue(receipt, receipt.contains(" rc=26 stage=driver-stop detail=a failed start could not clean up: "));
    }

    /**
     * The driver refusing a wake for the station's links (a Wi-Fi multi-link connection with 5 GHz
     * and 6 GHz both active, until fixes/0012): the wake's reason says so by mode and frequency --
     * never a MAC -- and is marked coex-refused, so two of them ask for no restart; the slip it
     * keeps is what the 6 GHz row reads to say it on the page.
     */
    @Test
    public void aWakeRefusedForTheStationsLinksIsSaidAndAsksForNoRestart() throws Exception {
        String env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; ctl_daemon() { return 1; };"
                + " link_up() { LINK_UP_ERR='RTNETLINK answers: Operation not permitted'; return 1; }; cmd_boot() { echo REBOUND; }; ";
        write(new File(root, "dmesg"), "[  100.000000][T1] wlan: before\n"
                + "[  200.100000][T5] OPAIRSHARECOEXTOPO: refused freq=5745 reason=channels conns=[ sta:5180:02:11:22:33:44:55"
                + " sta:6455:02:11:22:33:44:66 ] disabled_ml=[ ] dbs=1 sbs=0\n"
                + "[  200.200000][T5] OPAIRSHAREINIT: start failed stage=concurrency rc=-1 vdev=2\n", false);
        String said = "stage=concurrency rc=-1; coex-refused: Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's"
                + " channel (reason=channels conns=sta:5180,sta:6455)";
        WakeRun run = new WakeRun();
        for (int i = 0; i < 2; i++) {
            String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
            assertTrue(out, out.endsWith("rc=1") && out.contains("WAKE_FAILED link_up (RTNETLINK answers: Operation not"
                    + " permitted; " + said + ")"));
            assertFalse(out, out.contains("44:55") || out.contains("REBOUND"));
            String signature = AwdlPower.Policy.wakeFailureSignature(java.util.Arrays.asList(out.split("\n")));
            assertEquals(WakeRun.Verdict.COUNTED, run.onFailure(signature, 1, i, false, false, false));
        }
        assertFalse(run.restartTried);
        String slip = read(new File(root, "app/wake-fail-first"));
        String refusal = SixGhz.wakeRefusal(slip, sh(env + "boot_short"));
        assertTrue(slip, refusal != null && refusal.endsWith(said));
        com.oshare.airdrop.L10n.setOverride(com.oshare.airdrop.L10n.Lang.EN);
        try {
            assertTrue(SixGhz.sentence(true, null, null, refusal).startsWith(
                    "On, but Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel"));
        } finally {
            com.oshare.airdrop.L10n.clearOverride();
        }
        // Links that are not 5 + 6 GHz: said more plainly.
        write(new File(root, "dmesg"), "[  300.100000][T5] OPAIRSHARECOEXTOPO: refused freq=5745 reason=personas"
                + " conns=[ sta:5180:02:aa:bb:cc:dd:ee p2p-go:2437:02:aa:bb:cc:dd:ef ] disabled_ml=[ 6455 ] dbs= sbs=\n", false);
        assertEquals("x; coex-refused: the Wi-Fi connection's links conflict with AirDrop's channel (reason=personas"
                + " conns=sta:5180,p2p-go:2437)", sh(env + "wake_failure_reason \"$(uptime_cs)\" x"));
    }

    /** MLO on 5180 + 6455 with the 6 GHz link kept disabled while AirDrop is up, as iw prints it. */
    private static final String MLO_LINK = "Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n"
            + "\tLink 0 BSSID 02:00:00:00:00:03\n\t\tfreq: 5180.0\n\t\tsignal: -48 dBm\n"
            + "\t\ttx bitrate: 2401.9 MBit/s 160MHz EHT-MCS 11\n"
            + "\tLink 1 BSSID 02:00:00:00:00:04\n\t\tfreq: 6455.0\n\t\tsignal: -128 dBm\n\t\ttx bitrate: unknown\n";

    /**
     * Each wake records the station's link set: in its own line (STACK_AWAKE for the su wake,
     * STACK_POST_WAKE for awdld's -- read there, after awdld has its tunnel back, never in the
     * wake-iface it waits on), WAKE_STA and the slip for a failed one, and files/sta-links for the
     * snapshot. One `iw dev wlan0 link`, after the hot part.
     */
    @Test
    public void eachWakeRecordsTheStationsLinkSet() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + wakeablePhone() + lifeStubs();
        write(new File(root, "wlan0-link"), MLO_LINK, false);
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_AWAKE pid=4242 tun=up sta_links=2 active=5180 inactive=6455"));
        String file = read(new File(root, "app/sta-links"));
        assertTrue(file, file.startsWith("sta_links=2 active=5180 inactive=6455 at=") && file.trim().endsWith(" boot=boot"));
        String snap = com.oshare.airdrop.Diagnostics.staLinksLine(file, "boot");
        assertTrue(snap, snap.matches("sta_links=2 active=5180 inactive=6455 \\(\\d\\d:\\d\\d:\\d\\d\\)"));
        assertEquals("none this boot", com.oshare.airdrop.Diagnostics.staLinksLine(file, "boot-9"));
        assertEquals("none this boot", com.oshare.airdrop.Diagnostics.staLinksLine(null, "boot"));
        // awdld's wake: wake-iface reads nothing; post-wake does.
        write(new File(root, "wlan0-link"), "Connected to 02:00:00:00:00:02 (on wlan0)\n\tfreq: 6135.0\n"
                + "\tsignal: -60 dBm\n\ttx bitrate: 1441.1 MBit/s\n", false);
        new File(fake, "net").delete();
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        out = sh(env + "cmd_wake_iface; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_WAKE_IFACE ok") && !out.contains("sta_links="));
        assertFalse(netLog(), netLog().contains("iw dev wlan0 link"));
        out = sh(env + "tune_tcp() { :; }; boot_receipt() { :; }; listening() { return 1; }; cmd_post_wake; wait");
        assertTrue(out, out.contains("STACK_POST_WAKE ok sta_links=1 active=6135 inactive=-"));
        // A failed wake: its own line, and the slip.
        write(new File(root, "wlan0-link"), "Not connected.\n", false);
        out = sh(env + "find_wonder_phy() { echo wonder; }; link_up() { LINK_UP_ERR='RTNETLINK answers: Device or resource busy';"
                + " return 1; }; cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=1") && out.contains("WAKE_STA wake sta_links=0 active=- inactive=-"));
        assertTrue(read(new File(root, "app/wake-fail-first")).contains("\nsta=sta_links=0 active=- inactive=-\n"));
    }

    /**
     * A wake refused while the station reconnects right after a firmware restart (the phone: the
     * next try worked every time): said as "Wi-Fi restarted, reconnecting", the seconds apart, and
     * no restart of the stack for two of them. The same stage with no restart before it is the
     * ordinary failure it was.
     */
    @Test
    public void aWakeRefusedWhileWifiReconnectsAfterAFirmwareRestartAsksNoRestart() throws Exception {
        String env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; ctl_daemon() { return 1; };"
                + " link_up() { LINK_UP_ERR='RTNETLINK answers: Device or resource busy'; return 1; }; cmd_boot() { echo REBOUND; }; ";
        String refused = "[  200.200000][T5] OPAIRSHAREINIT: start failed stage=sta-connection-in-progress rc=-114 vdev=2\n";
        write(new File(root, "dmesg"), "[  150.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n"
                + "[  150.100000][T1] icnss: Received firmware hang event\n" + refused, false);
        WakeRun run = new WakeRun();
        for (int i = 0; i < 2; i++) {
            String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
            assertTrue(out, out.endsWith("rc=1") && out.contains("WAKE_FAILED link_up (RTNETLINK answers: Device or resource busy;"
                    + " stage=sta-connection-in-progress rc=-114; fw-restarted: Wi-Fi restarted, reconnecting)"));
            assertTrue(out, out.matches("(?s).*FW_RESTART_BEFORE_WAKE the firmware restarted \\d+s before this wake.*"));
            String signature = AwdlPower.Policy.wakeFailureSignature(java.util.Arrays.asList(out.split("\n")));
            assertEquals(WakeRun.Verdict.COUNTED, run.onFailure(signature, 1, i, false, false, false));
        }
        assertFalse(run.restartTried);
        // A restart long before (more than FW_RECENT_S): the stage alone, the ordinary failure, and
        // two of them ask the restart as they always did.
        write(new File(root, "dmesg"), "[   10.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n" + refused, false);
        run = new WakeRun();
        WakeRun.Verdict last = null;
        for (int i = 0; i < 2; i++) {
            String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
            assertFalse(out, out.contains("fw-restarted") || out.contains("FW_RESTART_BEFORE_WAKE"));
            last = run.onFailure(AwdlPower.Policy.wakeFailureSignature(java.util.Arrays.asList(out.split("\n"))), 1, i,
                    false, false, false);
        }
        assertEquals(WakeRun.Verdict.RESTART, last);
    }

    /**
     * The same refusal after a reload of the driver -- our own stop and install, as the phone's
     * kernel printed it (de-init, the QMI disconnect, the load, the QMI connect) -- is no firmware
     * restart and is not called one: `driver-reloaded`, its own seconds line, and no restart of the
     * stack for two of them either (a restart there would only reload again). A firmware restart's
     * own QMI disconnect stays the restart's; a reload a minute after a restart is the reload.
     */
    @Test
    public void aWakeRefusedAfterADriverReloadIsNotCalledAFirmwareRestart() throws Exception {
        String env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; ctl_daemon() { return 1; };"
                + " link_up() { LINK_UP_ERR='RTNETLINK answers: Device or resource busy'; return 1; }; cmd_boot() { echo REBOUND; }; ";
        String refused = "[39431.200000][T5] OPAIRSHAREINIT: start failed stage=sta-connection-in-progress rc=-114 vdev=2\n";
        String reload = "[39417.531257] OPAIRSHAREABANDON: vdev=255 pending=0 still_held=0 puts=25\n"
                + "[39418.234810] qca_cld3_peach_v2: Driver De-initialized\n"
                + "[39418.381534] msm_pcie_disable: PCIe: Assert the reset of endpoint of RC0.\n"
                + "[39418.384185] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n"
                + "[39418.529915] qca_cld3_peach_v2: Loading driver v5.2.1.144V\n"
                + "[39419.221903] cnss: QMI WLFW service connected, state: 0x46f26011\n";
        write(new File(root, "dmesg"), reload + refused, false);
        WakeRun run = new WakeRun();
        for (int i = 0; i < 2; i++) {
            String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
            assertTrue(out, out.endsWith("rc=1") && out.contains("WAKE_FAILED link_up (RTNETLINK answers: Device or resource busy;"
                    + " stage=sta-connection-in-progress rc=-114; driver-reloaded: the Wi-Fi driver was reloaded, reconnecting)"));
            assertTrue(out, out.matches("(?s).*DRIVER_RELOAD_BEFORE_WAKE the Wi-Fi driver was reloaded \\d+s before this wake"
                    + " \\(no firmware restart\\).*"));
            assertFalse(out, out.contains("fw-restarted") || out.contains("FW_RESTART_BEFORE_WAKE") || out.contains("REBOUND"));
            String signature = AwdlPower.Policy.wakeFailureSignature(java.util.Arrays.asList(out.split("\n")));
            assertEquals(WakeRun.Verdict.COUNTED, run.onFailure(signature, 1, i, false, false, false));
            assertEquals("AWDL wake failed 3 times in a row; automatic wake paused: Wi-Fi was reconnecting after the driver"
                    + " was reloaded", AwdlPower.Policy.pausedTitle(3, signature));
        }
        assertFalse(run.restartTried);
        assertTrue(read(new File(root, "app/wake-fail-first")).contains("driver-reloaded"));
        // A firmware restart: its own QMI disconnect (within a minute of its anchors) does not make it a reload.
        write(new File(root, "dmesg"), "[39410.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n"
                + "[39410.100000][T1] peach_v2: hdd_wlan_shutdown: Invoking packetdump deregistration API\n"
                + "[39410.300000][T1] [wonder][ssr] Physical device wlan0 is down. Triggering recovery.\n"
                + "[39410.400000][T1] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n" + refused, false);
        String out = sh(env + "wake_failure_reason \"$(uptime_cs)\" x");
        assertTrue(out, out.endsWith("fw-restarted: Wi-Fi restarted, reconnecting"));
        // A restart, then a reload a minute later: the reload is what the wake met.
        write(new File(root, "dmesg"), "[39350.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n" + reload + refused, false);
        out = sh(env + "wake_failure_reason \"$(uptime_cs)\" x");
        assertTrue(out, out.endsWith("driver-reloaded: the Wi-Fi driver was reloaded, reconnecting"));
    }

    /** Replaces the fixture's dmesg with one that counts its calls (fake/dmesg-calls). */
    private void countKernelLogReads() throws IOException {
        write(new File(root, "bin/dmesg"), "#!/bin/sh\necho x >> '" + fake + "/dmesg-calls'\ncat '" + root + "/dmesg'\n", true);
        new File(fake, "dmesg-calls").delete();
    }

    private int kernelLogReads() throws IOException {
        File f = new File(fake, "dmesg-calls");
        int n = f.isFile() ? read(f).split("\n").length : 0;
        f.delete();
        return n;
    }

    /**
     * Device phase 4: on a boot with a long kernel log (17,568 lines) one read of it costs
     * 140-150 ms, and the sleep's pre_ms went 130 -> 250. Counted through the real entries
     * (BEFORE: the counts before this change, measured with the same test; AFTER: now):
     *
     * <pre>
     *                                                     BEFORE  AFTER
     *   sleep, the driver reports its stop (retained param)   1      0
     *   sleep, an older driver (no retained param)            2      2   the stamp must come before the down
     *   a successful wake from sleep                          0      0
     *   the first failed wake of the boot, after a restart    8      1
     *   a later failed wake (the slip is kept already)        6      1
     * </pre>
     *
     * The lines each check parses are the same: what is read once is read after the attempt.
     */
    @Test
    public void theHotPathsReadTheKernelLogAtMostOnce() throws Exception {
        int[] got = new int[5];
        // Sleep, a driver with the retained parameter: its own word decides, no stamp is needed.
        String env = liveLink(true, DMESG_STOP_OK, 0, 0);
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_wondertap_retained"), "0\n", false);
        countKernelLogReads();
        String out = sh(env + "cmd_sleep; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STOP_CHECK pending=0 t0=param verdict=ok"));
        got[0] = kernelLogReads();
        tearDown();
        setUp();
        // Sleep, an older driver: a stamp before the down, the stop's lines after it.
        env = liveLink(true, DMESG_STOP_FAILED, 0, 0);
        countKernelLogReads();
        out = sh(env + "cmd_sleep; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=26") && out.contains("verdict=failed"));
        got[1] = kernelLogReads();
        tearDown();
        setUp();
        // A wake from sleep that works.
        env = liveLink(true, DMESG_STOP_OK, 0, 0) + wakeablePhone() + lifeStubs();
        new File(root, "net/wonder0/flags").delete();
        new File(root, "net/wonder0/carrier").delete();
        new File(root, "net/wonder0").delete();
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        countKernelLogReads();
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_AWAKE"));
        got[2] = kernelLogReads();
        tearDown();
        setUp();
        // Failed wakes after a firmware restart: the first of the boot (the slip is written), then a later one.
        env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; ctl_daemon() { return 1; };"
                + " link_up() { LINK_UP_ERR='RTNETLINK answers: Device or resource busy'; return 1; }; ";
        write(new File(root, "dmesg"), "[  150.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n"
                + "[  200.200000][T5] OPAIRSHAREINIT: start failed stage=sta-connection-in-progress rc=-114 vdev=2\n", false);
        countKernelLogReads();
        for (int i = 3; i < 5; i++) {
            out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
            assertTrue(out, out.endsWith("rc=1") && out.contains("fw-restarted: Wi-Fi restarted, reconnecting")
                    && out.contains("FW_RESTART_BEFORE_WAKE"));
            got[i] = kernelLogReads();
        }
        assertTrue(read(new File(root, "app/wake-fail-first")).contains("OPAIRSHAREINIT: start failed stage=sta-connection"));
        assertEquals("sleep(param) sleep(old) wake-ok wake-fail-first wake-fail-later",
                "0 2 0 1 1", got[0] + " " + got[1] + " " + got[2] + " " + got[3] + " " + got[4]);

    }

    /**
     * A run killed between klog_hold and klog_drop leaves megabytes of kernel log behind. Swept when
     * an operation takes the stack lock and at every hold: a copy whose run is gone, or one older
     * than KLOG_HELD_MAX_S, never a live run's fresh one; a failed wake leaves none of its own.
     */
    @Test
    public void copiesOfTheKernelLogLeftByAKilledRunAreSwept() throws Exception {
        File state = dir(base, "state");
        // A live run's fresh copy: the JVM's pid, the test shell's parent.
        String live = sh("echo $PPID").trim();
        File dead = new File(state, "klog-held.999999");
        File fresh = new File(state, "klog-held." + live);
        File oldAlive = new File(state, "klog-held.1");
        for (File f : new File[] {dead, fresh, oldAlive}) {
            write(f, "[  1.0] a copy of the kernel log\n", false);
        }
        assertTrue(oldAlive.setLastModified(System.currentTimeMillis() - 3_600_000L));
        // An operation takes the stack lock.
        String out = sh("stack_lock 0 test && echo LOCKED; stack_unlock");
        assertTrue(out, out.contains("LOCKED") && out.contains("KLOG_SWEPT klog-held.999999"));
        assertFalse(dead.exists());
        assertTrue("a live run's fresh copy stays", fresh.exists());
        assertFalse("pid 1 is alive, but no hold lasts an hour", oldAlive.exists());
        // A failed wake: its hold sweeps too, and its own copy is gone when it answers.
        write(dead, "x\n", false);
        String env = liveLink(false, "", 0, 0)
                + "find_wonder_phy() { echo wonder; }; stop_daemon() { :; }; ctl_daemon() { return 1; };"
                + " link_up() { LINK_UP_ERR='RTNETLINK answers: Device or resource busy'; return 1; }; ";
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=1") && out.contains("KLOG_SWEPT klog-held.999999"));
        String[] left = state.list((d, n) -> n.startsWith("klog-held."));
        assertEquals(java.util.Arrays.toString(left), 1, left.length);
        assertEquals(fresh.getName(), left[0]);
        // The bundle reads named files from the state directory, never all of it.
        String bundle = read(new File(System.getProperty("user.dir"), "src/main/java/com/oshare/airdrop/DiagBundle.java"));
        assertFalse(bundle.contains("kState + \"/*") || bundle.contains("klog-held") || bundle.contains("ls '\" + kState"));
    }

    /**
     * The wake's stages, timed where they run, so that a device run says where a slow wake goes:
     * the su wake's STACK_AWAKE, awdld's STACK_WAKE_IFACE and STACK_POST_WAKE (awdld adds its own
     * POWER_WAKE wake_iface_ms / open_ms / post_wake_ms / total_ms). From /proc/uptime with the
     * shell's own read: no kernel log, no sleep, no fork for the timing.
     */
    @Test
    public void aWakeSaysWhereItsTimeWent() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + wakeablePhone() + lifeStubs();
        // Asleep: no vif.
        new File(root, "net/wonder0/flags").delete();
        new File(root, "net/wonder0/carrier").delete();
        new File(root, "net/wonder0").delete();
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        countKernelLogReads();
        String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        String stages = " link_ms=(\\d+) phy_ms=(\\d+) add_ms=(\\d+) tap_ms=(\\d+) feed_ms=(\\d+) cache_ms=(\\d+) up_ms=(\\d+)"
                + " join_ms=(\\d+) addr_ms=(\\d+) tuning_ms=(\\d+)";
        assertTrue(out, out.endsWith("rc=0") && out.matches("(?s).*STACK_AWAKE pid=4242 tun=up sta_links=0 active=- inactive=-"
                + " ms=\\d+" + stages + " daemon_ms=\\d+ sta_ms=\\d+\n.*"));
        // The stages add up to the whole of link_up: nothing in it is unattributed.
        java.util.regex.Matcher st = java.util.regex.Pattern.compile(stages).matcher(out);
        assertTrue(out, st.find());
        long sum = 0;
        for (int g = 2; g <= 10; g++) {
            sum += Long.parseLong(st.group(g));
        }
        assertEquals(out, Long.parseLong(st.group(1)), sum);
        new File(fake, "net").delete();
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        out = sh(env + "cmd_wake_iface; echo \"rc=$?\"");
        assertTrue(out, out.matches("(?s).*STACK_WAKE_IFACE ok ms=\\d+" + stages + "\n.*"));
        out = sh(env + "tune_tcp() { :; }; boot_receipt() { :; }; listening() { return 1; }; cmd_post_wake; wait");
        assertTrue(out, out.matches("(?s).*STACK_POST_WAKE ok sta_links=0 active=- inactive=- ms=\\d+ route_ms=\\d+ tcp_ms=\\d+"
                + " sta_ms=\\d+(\n.*|)"));
        // The link set did not change: the file is not written again (its time is the first wake's).
        File links = new File(root, "app/sta-links");
        String first = read(links);
        assertTrue(links.setLastModified(1_000_000L));
        sh(env + "tune_tcp() { :; }; boot_receipt() { :; }; listening() { return 1; }; cmd_post_wake; wait");
        assertEquals(first, read(links));
        assertEquals(1_000_000L, links.lastModified());
        assertEquals(0, kernelLogReads());
        // The clock itself: hundredths of a second since boot, as uptime_cs reads them.
        String[] t = sh("cs_now a; b=$(uptime_cs); echo \"$a $b\"").trim().split(" ");
        assertTrue(java.util.Arrays.toString(t), Long.parseLong(t[1]) - Long.parseLong(t[0]) >= 0
                && Long.parseLong(t[1]) - Long.parseLong(t[0]) < 100);
    }

    /** A real program copied to {@code to}, executable: a process whose image the test knows. */
    private static void copyProgram(String from, File to) throws IOException {
        java.nio.file.Files.copy(java.nio.file.Paths.get(from), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertTrue(to.setExecutable(true));
    }

    /**
     * Device phase 5: after an app update the previous build's awdld went on running the new
     * script for a whole session. daemon-refresh replaces a daemon that is not the packaged
     * binary -- compared by content -- only while the stack sleeps; awake it touches nothing (rc
     * 25) and the app's next sleep (through su, which stops the daemon) does it. start_daemon over
     * one says so and keeps it. The answers are the ones DaemonRefresh reads.
     */
    @Test
    public void aDaemonOfThePreviousBuildIsReplacedOnlyWhileAsleep() throws Exception {
        // The running image: a copy of sh in a loop (not every host's sleep runs under another name).
        File previous = new File(base, "awdld-previous");
        copyProgram("/bin/sh", previous);
        copyProgram("/bin/true", new File(base, "awdld"));
        String run = "'" + previous + "' -c 'while :; do /bin/sleep 1; done' >/dev/null 2>&1 & P=$!; /bin/sleep 0.3;"
                + " ctl_daemon() { kill -0 $P 2>/dev/null && echo $P; }; stop_daemon() { kill $P; wait $P 2>/dev/null; echo STOPPED; };"
                + " tune_tcp() { :; }; ";
        String out = sh(run + "cmd_daemon_refresh; echo \"rc=$?\"; kill $P 2>/dev/null; true");
        assertTrue(out, out.contains("rc=25") && out.matches("(?s).*DAEMON_STALE pid=\\d+ \\(running [0-9a-f]{12}, packaged"
                + " [0-9a-f]{12}\\) and the stack is awake: replaced at the next sleep.*"));
        assertFalse(out, out.contains("STOPPED"));
        assertFalse(DaemonRefresh.done(java.util.Arrays.asList(out.split("\n"))));
        // Kept by a start too, and said.
        out = sh(run + "start_daemon Air; kill $P 2>/dev/null; true");
        assertTrue(out, out.matches("(?s).*DAEMON_ALREADY pid=\\d+ \\(not the packaged awdld: running [0-9a-f]{12}, packaged"
                + " [0-9a-f]{12}; replaced at the next sleep\\).*") && !out.contains("STOPPED"));
        // Asleep: stopped, and the next wake starts the packaged one.
        write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
        out = sh(run + "cmd_daemon_refresh; echo \"rc=$?\"");
        assertTrue(out, out.contains("STOPPED") && out.contains("DAEMON_REFRESHED pid=") && out.endsWith("rc=0"));
        assertTrue(DaemonRefresh.done(java.util.Arrays.asList(out.split("\n"))));
        // The packaged one running: nothing to do.
        copyProgram("/bin/sh", new File(base, "awdld"));
        out = sh(run + "cmd_daemon_refresh; echo \"rc=$?\"; kill $P 2>/dev/null; true");
        assertTrue(out, out.contains("DAEMON_CURRENT pid=") && out.contains("rc=0") && !out.contains("STOPPED"));
        assertTrue(DaemonRefresh.done(java.util.Arrays.asList(out.split("\n"))));
        out = sh(run + "start_daemon Air; kill $P 2>/dev/null; true");
        assertTrue(out, out.matches("(?s).*DAEMON_ALREADY pid=\\d+(\n.*)?"));
        // None running.
        out = sh("ctl_daemon() { return 1; }; cmd_daemon_refresh");
        assertTrue(out, out.contains("DAEMON_REFRESH_NONE"));
        assertTrue(DaemonRefresh.done(java.util.Arrays.asList(out.split("\n"))));
        // The app reaches it as an entry under the stack lock.
        String script = read(new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh"));
        assertTrue(script.contains("    daemon-refresh) locked 3 cmd_daemon_refresh ;;"));
    }

    /**
     * awdld's own entries (wake-iface, post-wake, sleep-iface) run without the pack match -- three
     * getprop, a uname and a subshell or more per pack description on every run, some 55 forks and
     * 40 execs on the phone, twice per wake -- and every other entry still selects it. Through
     * the real entries, with a getprop that counts its calls.
     */
    @Test
    public void awdldsOwnEntriesSkipThePackMatch() throws Exception {
        File bin = new File(root, "bin");
        File calls = new File(fake, "getprop");
        // Counts only where GP_LOG is set: the entry run below, not the harness's own sourcing.
        write(new File(bin, "getprop"), "#!/bin/sh\n[ -n \"$GP_LOG\" ] && echo \"$1\" >> \"$GP_LOG\"\nexit 0\n", true);
        File script = new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh").getCanonicalFile();
        // Never the host's sysctls: post-wake's tune_tcp is pointed at paths that do not exist.
        // As an entry, not the library the harness sources (AWDL_STACK_LIB cleared).
        String run = "AWDL_STACK_LIB= GP_LOG='" + calls + "' TCP_SYSCTL='" + root + "/no-sysctl' TCP_CUBIC_PARAMS='" + root
                + "/no-cubic' \"$0\" '" + script + "' ";
        String out = sh(run + "sleep-iface; echo \"rc=$?\"");
        assertTrue(out, out.contains("STACK_SLEEPING_IFACE") && out.endsWith("rc=0"));
        assertFalse(calls.isFile() ? read(calls) : "", calls.isFile());
        sh(run + "post-wake >/dev/null 2>&1; true");
        assertFalse(calls.isFile());
        sh(run + "no-such-entry >/dev/null 2>&1; true");
        assertEquals("ro.board.platform\nro.soc.model\nro.product.model\n", read(calls));
        // Selected once, where a fault slip needs the pack's name.
        calls.delete();
        sh("export GP_LOG='" + calls + "'; PACK_SELECTED=; pack_select; pack_select; note_busy >/dev/null 2>&1; true");
        assertEquals(3, read(calls).split("\n").length);
    }

    /**
     * tune_tcp, which post-wake runs before awdld answers the wake: the sysctls read and written
     * with the shell's own read and printf, one `tc` to read the qdisc and none after a replace
     * that worked, the queue length only when it is not set, and the daemon's affinity once (post-
     * wake names its caller). Against files of the test's own, never the host's.
     */
    @Test
    public void tuneTcpForksOnlyForWhatItMustChange() throws Exception {
        File sys = dir(root, "tcp");
        File ipv4 = dir(sys, "ipv4");
        File core = dir(sys, "core");
        File cubic = dir(root, "cubic");
        write(new File(ipv4, "tcp_congestion_control"), "reno\n", false);
        write(new File(ipv4, "tcp_available_congestion_control"), "reno cubic\n", false);
        write(new File(ipv4, "tcp_wmem"), "4096 16384 4194304\n", false);
        write(new File(core, "wmem_max"), "212992\n", false);
        write(new File(cubic, "beta"), "717\n", false);
        File bin = new File(root, "bin");
        String log = "'" + fake + "/tune'";
        write(new File(bin, "tc"), "#!/bin/sh\necho \"tc $*\" >> " + log + "\n"
                + "[ \"$2\" = show ] && echo 'qdisc noqueue 0: root refcnt 2'\nexit 0\n", true);
        for (String t : new String[] {"ip", "taskset"}) {
            write(new File(bin, t), "#!/bin/sh\necho \"" + t + " $*\" >> " + log + "\nexit 0\n", true);
        }
        write(new File(bin, "pidof"), "#!/bin/sh\necho \"pidof $*\" >> " + log + "\necho 4242\n", true);
        String env = "TCP_SYSCTL='" + sys + "'; TCP_CUBIC_PARAMS='" + cubic + "'; tun_dev() { echo awdltun0; }; ";
        String out = sh(env + "tune_tcp");
        assertTrue(out, out.contains("TCP_TUNING cc=cubic qdisc=fq dev=awdltun0 rps=fe"));
        assertEquals("tc qdisc show dev awdltun0\ntc qdisc replace dev awdltun0 root fq flow_limit 4000\n"
                + "ip link set dev awdltun0 txqueuelen 2500\npidof awdld\ntaskset -p fe 4242\n", read(new File(fake, "tune")));
        assertEquals("cubic", read(new File(ipv4, "tcp_congestion_control")).trim());
        assertEquals("870", read(new File(cubic, "beta")).trim());
        assertEquals("16777216", read(new File(core, "wmem_max")).trim());
        assertEquals("reno", read(new File(base, "state/cc-before")).trim());
        // post-wake's call: the same daemon keeps its affinity, nothing asks for it again.
        new File(fake, "tune").delete();
        out = sh(env + "TUNE_DAEMON_PID=4242 tune_tcp");
        assertTrue(out, out.contains("TCP_TUNING cc=cubic qdisc=fq"));
        assertEquals("tc qdisc show dev awdltun0\ntc qdisc replace dev awdltun0 root fq flow_limit 4000\n"
                + "ip link set dev awdltun0 txqueuelen 2500\n", read(new File(fake, "tune")));
        // A new daemon (another pid) gets it.
        new File(fake, "tune").delete();
        sh(env + "TUNE_DAEMON_PID=5555 tune_tcp");
        assertTrue(read(new File(fake, "tune")).endsWith("pidof awdld\ntaskset -p fe 4242\n"));
        // And stop gives the sysctls back, on the same files.
        sh(env + "restore_cc");
        assertEquals("reno", read(new File(ipv4, "tcp_congestion_control")).trim());
        assertEquals("717", read(new File(cubic, "beta")).trim());
        assertEquals("212992", read(new File(core, "wmem_max")).trim());
    }

    /**
     * Phase 5 on the phone: the 15T prints each Wi-Fi 7 MLO link as its own `Connected to` block,
     * and every wake said `sta_links=1 active=- inactive=6455` for its 5180 + 6455 station. Every
     * reader of `iw dev wlan0 link` in the script, over every shape in tools/testdata/iw-link
     * (iw-link-cases.txt, which the app's and awdld's tests read too): the link set, the 6 GHz
     * link's state, the link that counts (sta_freq, with `iw dev wlan0 info` carrying no channel
     * as the 15T's does under MLO), and heal-5g's highest link.
     */
    @Test
    public void everyReaderOfIwLinkReadsEveryShape() throws Exception {
        File testdata = new File(System.getProperty("user.dir"), "../../tools/testdata").getCanonicalFile();
        File bin = new File(root, "bin");
        write(new File(bin, "iw"), "#!/bin/sh\n"
                + "case \"$*\" in\n"
                + "  'dev wlan0 link') cat '" + root + "/link' ;;\n"
                + "  'dev wlan0 info') printf 'Interface wlan0\\n\\tifindex 739\\n'; grep -q '^Connected' '" + root + "/link'"
                + " && printf '\\tssid example-net\\n\\ttype managed\\n' ;;\n"
                + "esac\nexit 0\n", true);
        int n = 0;
        for (String line : java.nio.file.Files.readAllLines(new File(testdata, "iw-link-cases.txt").toPath())) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            String file = l.substring(0, l.indexOf("->")).trim();
            java.util.Map<String, String> want = new java.util.HashMap<>();
            for (String w : l.substring(l.indexOf("->") + 2).trim().split("\\s+")) {
                want.put(w.substring(0, w.indexOf('=')), w.substring(w.indexOf('=') + 1));
            }
            java.nio.file.Files.copy(new File(testdata, file).toPath(), new File(root, "link").toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertEquals(file, "sta_links=" + want.get("links") + " active=" + want.get("active") + " inactive="
                    + want.get("inactive"), sh("sta_link_words"));
            assertEquals(file, want.get("six"), sh("sta_six_ghz_link"));
            String pick = "0".equals(want.get("pick")) ? "none" : want.get("pick");
            assertEquals(file, pick, sh("sta_freq || echo none"));
            assertEquals(file, want.get("high"), sh("iw dev wlan0 link | sta_highest_freq"));
            n++;
        }
        assertTrue(n >= 5);
    }

    /** The station's 6 GHz link from one `iw dev wlan0 link`, into the country status the app reads. */
    @Test
    public void theStationsSixGhzLinkIsReadActiveOrInactive() throws Exception {
        String env = countryPhone(true);
        String[][] cases = {
                {"Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n\tLink 0 BSSID 02:00:00:00:00:03\n\t\tfreq: 5180.0\n"
                        + "\t\tsignal: -48 dBm\n\t\ttx bitrate: 2401.9 MBit/s 160MHz EHT-MCS 11\n"
                        + "\tLink 1 BSSID 02:00:00:00:00:04\n\t\tfreq: 6455.0\n\t\tsignal: -128 dBm\n\t\ttx bitrate: unknown\n",
                        "inactive"},
                {"Connected to 02:00:00:00:00:02 (on wlan0)\n\tLink 0 BSSID x\n\t\tfreq: 6455.0\n\t\tsignal: -52 dBm\n"
                        + "\t\ttx bitrate: 4803.9 MBit/s 320MHz EHT-MCS 11\n\tLink 1 BSSID y\n\t\tfreq: 5180.0\n\t\tsignal: -48 dBm\n"
                        + "\t\ttx bitrate: 1200.0 MBit/s\n", "active"},
                {"Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n\tfreq: 6135.0\n\tsignal: -60 dBm\n"
                        + "\ttx bitrate: 1441.1 MBit/s\n", "active"},
                {"Connected to 02:00:00:00:00:02 (on wlan0)\n\tfreq: 5180.0\n\tsignal: -50 dBm\n", "none"},
                {"Not connected.\n", "none"}};
        File iw = new File(root, "bin/iw");
        java.nio.file.Files.move(iw.toPath(), new File(root, "bin/iw-real").toPath());
        write(iw, "#!/bin/sh\nif [ \"$*\" = 'dev wlan0 link' ]; then cat '" + root + "/link'; exit 0; fi\nexec '" + root
                + "/bin/iw-real' \"$@\"\n", true);
        for (String[] c : cases) {
            write(new File(root, "link"), c[0], false);
            assertEquals(c[0], c[1], sh(env + "sta_six_ghz_link"));
        }
        write(new File(root, "link"), cases[0][0], false);
        sh(env + "COUNTRY_STEP=diag; country_status >/dev/null");
        WifiCountry.Status st = WifiCountry.Status.parse(countryState());
        assertEquals("inactive", st.sta6);
    }

    /** The one failure the stack's restart is for is named in the wake's reason. */
    @Test
    public void aQuarantinedRxFilterIsNamedInTheWakesReason() throws Exception {
        String env = liveLink(false, "", 0, 0);
        write(new File(root, "dmesg"), "[  100.000000][T1] wlan: before\n"
                + "[  200.100000][T5] OPAIRSHARERXSESSION: start refused: vdev=3 of an earlier session not confirmed"
                + " deleted fault=2 (quarantined)\n"
                + "[  200.200000][T5] OPAIRSHAREINIT: start failed stage=rx_session rc=-114 vdev=3\n", false);
        String out = sh(env + "wake_failure_reason \"$(uptime_cs)\" 'RTNETLINK answers: Operation already in progress'");
        assertEquals("RTNETLINK answers: Operation already in progress; stage=rx_session rc=-114;"
                + " rx filter quarantined (an earlier session's vdev not confirmed deleted)", out);
        // A session retired at start is not a quarantine.
        write(new File(root, "dmesg"), "[  200.100000][T5] OPAIRSHARERXSESSION: retired at start: old vdev=3 was deleted"
                + " fault=2 generation=4\n[  200.200000][T5] OPAIRSHAREINIT: start failed stage=start rc=-16 vdev=3\n", false);
        out = sh(env + "wake_failure_reason \"$(uptime_cs)\" 'RTNETLINK answers: Device or resource busy'");
        assertEquals("RTNETLINK answers: Device or resource busy; stage=start rc=-16", out);
    }

    /** The app's restart: refused, with nothing changed, without a stack of this boot or under the crash guard. */
    @Test
    public void aRestartIsRefusedWithoutAStackOrUnderTheCrashGuard() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0)
                + "start_guard() { echo GUARD_STARTED; }; stop_guard() { :; }; ";
        File state = dir(base, "state");
        String boot = "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"";
        String out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=25"));
        assertTrue(out, out.contains("REBIND_SKIPPED no stack of this boot to restart"));
        assertFalse(out, out.contains("GUARD_STARTED"));
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "stack-sleeping"), "1\n", false);
        String[][] guards = {
                {"autoload-stopped", "the driver was loaded at boot and the phone went down\n", "autoload stopped"},
                {"autoload-skip", "boot-0\n", "skipped in this boot"},
                {"autoload-loading", "boot-0\n", "window after this boot's autoload"}};
        for (String[] g : guards) {
            write(new File(state, g[0]), g[1], false);
            out = sh(env + boot);
            assertTrue(g[0] + ": " + out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED crash guard: "));
            assertTrue(g[0] + ": " + out, out.contains(g[2]));
            new File(state, g[0]).delete();
        }
        // Nothing was touched: still asleep, no receipt, no teardown.
        assertTrue(new File(state, "stack-sleeping").exists());
        assertFalse(new File(state, "stack-state").exists());
        assertEquals("", netLog());
        // An autoload marker of another boot is the guard's business at the next autoload, not here.
        write(new File(state, "autoload-loading"), "boot-9\n", false);
        assertTrue(sh(env + "rebind_allowed; echo \"rc=$?\"").endsWith("rc=0"));
    }

    /** The restart is the stop every automatic teardown makes: frames out or a failed stop changes nothing. */
    @Test
    public void aRestartStopsTheCheckedWayFirst() throws Exception {
        String quiet = "start_guard() { :; }; stop_guard() { :; }; stop_daemon() { :; }; freezer_off() { :; }; "
                + "wifi_recover_value() { RECOVER_WIFI=1; }; ";
        String boot = "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"";
        File state = dir(base, "state");
        // Frames still out: rc 27, nothing unloaded, and no link_up was tried first.
        String env = liveLink(true, DMESG_STOP_OK, 7, 0) + quiet;
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "qca-swapped"), "boot-0\n", false);
        String out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=27"));
        assertTrue(out, out.contains("REBIND_REQUESTED wake failed twice: x"));
        assertTrue(out, out.contains("restart asked for (wake failed twice: x); rebinding full driver stack (wifi=1)"));
        assertFalse(out, out.contains("WONDER0_UP") || out.contains("link_freq="));
        assertFalse(netLog(), netLog().contains("rmmod") || netLog().contains("ip link set wonder0 down"));
        tearDown();
        setUp();
        // The driver's stop failed: rc 26, the boot marked, nothing unloaded.
        env = liveLink(true, DMESG_STOP_FAILED, 0, 0) + quiet;
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "qca-swapped"), "boot-0\n", false);
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=26"));
        assertTrue(new File(state, "driver-stop-failed").exists());
        assertFalse(netLog(), netLog().contains("rmmod"));
        tearDown();
        setUp();
        // A clean stop: the factory drivers go back before the cold path loads ours again.
        env = liveLink(true, DMESG_STOP_OK, 0, 0) + quiet;
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "qca-swapped"), "boot-0\n", false);
        out = sh(env + boot);
        assertTrue(out, out.contains("rebinding full driver stack") && out.contains("verdict=ok"));
        assertTrue(out, out.indexOf("rebinding full driver stack") < out.indexOf("verdict=ok"));
        String calls = netLog();
        assertTrue(calls, calls.contains("iw dev wonder0 del") && calls.contains("rmmod qca_cld3_peach_v2"));
        assertTrue(calls, calls.indexOf("iw dev wonder0 del") < calls.indexOf("rmmod qca_cld3_peach_v2"));
        assertFalse(new File(state, "driver-stop-failed").exists());
    }

    /** The cold path after a restart's clean stop, stubbed past the teardown; {@code loadRc} is load_stack's answer. */
    private String rebindColdPath(int loadRc) throws Exception {
        String hold = "'" + fake + "/hold'";
        return "start_guard() { :; }; stop_guard() { :; }; stop_daemon() { :; }; freezer_off() { :; }; freezer_restore() { :; };"
                + " wifi_recover_value() { RECOVER_WIFI=1; }; restore_drivers() { :; }; clear_ko_fp() { :; };"
                + " check_conflicting_modules() { return 0; }; our_wonder_loaded() { return 1; }; loaded() { return 1; };"
                + " preflight_check() { return 0; }; wifi_state() { echo 1; }; wifi_stack_set() { :; }; wifi_wait() { return 0; };"
                + " svc() { :; }; module_refusal() { :; }; dump_driver_diag() { :; };"
                + " load_stack() { echo \"LOADING armed=$(cat \"$(crash_dir)/autoload-loading\" 2>/dev/null)\"; return " + loadRc + "; };"
                + " link_up() { return 0; }; resume_hal() { :; }; choose_radio() { :; }; start_daemon() { DAEMON_PID=1; DAEMON_TUN=up; };"
                + " publish_ko_fp() { :; }; dump_radio_snapshot() { :; }; record_install() { :; };"
                + " crash_guard_hold() { echo held >> " + hold + "; }; ";
    }

    /** The restart is an unattended load: crash guard armed around it, held after; one per boot. */
    @Test
    public void aRestartArmsTheCrashGuardAndIsMadeOncePerBoot() throws Exception {
        String boot = "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"";
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        String out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=0"));
        // Armed with this boot's id while the drivers load, held (240 s) once the load is done.
        assertTrue(out, out.contains("LOADING armed=boot-0"));
        assertEquals("held", read(new File(fake, "hold")).trim());
        assertEquals("boot-0", read(new File(state, "rebind-done")).trim());
        // A second run of failures in the same boot: refused, nothing touched.
        write(new File(state, "stack-boot"), "boot-0\n", false);
        new File(fake, "net").delete();
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED a restart was already made in this boot"));
        assertEquals("", netLog());
        // The next boot may have one again.
        write(new File(root, "boot_id"), "boot-1\n", false);
        assertTrue(sh(env + "rebind_allowed; echo \"rc=$?\"").endsWith("rc=1")); // no stack of boot-1 yet
        write(new File(state, "stack-boot"), "boot-1\n", false);
        assertTrue(sh(env + "rebind_allowed; echo \"rc=$?\"").endsWith("rc=0"));
        tearDown();
        setUp();
        // A load that fails the ordinary way disarms: the factory driver is back, nothing crashed.
        env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(12);
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=12") && out.contains("LOADING armed=boot-0"));
        assertFalse(new File(state, "autoload-loading").exists());
        assertFalse(new File(fake, "hold").exists());
    }

    /**
     * The app's restart over a stack whose modules this APK has replaced (DRIVER_UPDATE_DETECTED):
     * the swap is the update's, the restart still this boot's one -- armed, held, rebind-done.
     */
    @Test
    public void aRestartThatSwapsInAnUpdatedDriverIsStillTheBootsOne() throws Exception {
        String boot = "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"";
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0)
                + "ko_fingerprint() { echo new:new; }; adopt_pack_by_fp() { return 1; }; ";
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "stack-ko-sha"), "old:old\n", false);
        String out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("DRIVER_UPDATE_DETECTED loaded=old:old target=new:new"));
        assertTrue(out, out.contains("LOADING armed=boot-0"));
        assertEquals("held", read(new File(fake, "hold")).trim());
        assertEquals("boot-0", read(new File(state, "rebind-done")).trim());
        // A second one in this boot is refused before anything is touched.
        write(new File(state, "stack-ko-sha"), "old:old\n", false);
        new File(fake, "net").delete();
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED a restart was already made in this boot"));
        assertEquals("", netLog());
        // Frames still out there: postponed and left asleep, not kept running over a vif outside its IBSS.
        tearDown();
        setUp();
        env = liveLink(true, DMESG_STOP_OK, 7, 0) + rebindColdPath(0)
                + "ko_fingerprint() { echo new:new; }; adopt_pack_by_fp() { return 1; }; ";
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "stack-ko-sha"), "old:old\n", false);
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=27") && out.contains("REBIND_POSTPONED"));
        assertTrue(new File(state, "stack-sleeping").exists());
        assertFalse(new File(state, "rebind-done").exists());
    }

    /**
     * A wake that only a reload can answer goes to the stack's restart, under its rules: armed
     * around the load, this boot's one, and refused after it -- both ways a wake gets there.
     */
    @Test
    public void aWakeThatCanOnlyRebindIsTheBootsOneRestartUnderTheCrashGuard() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0)
                + "find_wonder_phy() { echo wonder; }; ctl_daemon() { return 1; };"
                + " n_lu=0; link_up() { n_lu=$((n_lu + 1)); if [ \"$n_lu\" = 1 ]; then"
                + " LINK_UP_ERR='RTNETLINK answers: Operation not supported on transport endpoint'; return 1; fi; return 0; }; ";
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "stack-sleeping"), "1\n", false);
        String out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("WAKE_REBIND link_up refused (RTNETLINK answers: Operation not supported"));
        assertTrue(out, out.contains("REBIND_REQUESTED wake: link_up refused (RTNETLINK answers: Operation not supported"));
        assertTrue(out, out.contains("LOADING armed=boot-0"));
        assertEquals("held", read(new File(fake, "hold")).trim());
        assertEquals("boot-0", read(new File(state, "rebind-done")).trim());
        assertTrue(DriverSetup.wakeRebound(java.util.Arrays.asList(out.split("\n"))));
        // The next wake that meets it, either way: refused with nothing changed, and the app counts it.
        new File(fake, "net").delete();
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED a restart was already made in this boot"));
        assertEquals("", netLog());
        out = sh(env + "find_wonder_phy() { return 1; }; our_wonder_loaded() { return 0; }; cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.contains("WAKE_REBIND wonder phy absent while driver loaded"));
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED a restart was already made in this boot"));
        assertFalse(DriverSetup.wakeRebound(java.util.Arrays.asList(out.split("\n"))));
        assertEquals("", netLog());
        // Under the crash guard (this boot's autoload still in its window): refused too.
        tearDown();
        setUp();
        env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0)
                + "find_wonder_phy() { return 1; }; our_wonder_loaded() { return 0; }; ctl_daemon() { return 1; }; ";
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "autoload-loading"), "boot-0\n", false);
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED crash guard: inside the 240s window"));
        assertEquals("", netLog());
    }

    /**
     * The pieces of a phone whose link_up can run for real over {@link #liveLink}: our wonder's
     * wiphy, an {@code iw} that adds wonder0 (down) and gives it carrier at the IBSS join, and a
     * {@code wonder-ven} that refuses to feed a vif that is up, as the driver does. Returns the
     * stubs for the daemon and what lies outside the link.
     */
    private String wakeablePhone() throws Exception {
        write(new File(dir(dir(dir(root, "sysmodule"), "wonder"), "parameters"), "virtual_name"), "wonder0\n", false);
        dir(dir(root, "ieee80211"), "wonder");
        String net = "'" + root + "/net'";
        String log = "'" + fake + "/net'";
        write(new File(root, "bin/iw"), "#!/bin/sh\necho \"iw $*\" >> " + log + "\n"
                + "case \"$1 $3\" in 'dev del') rm -rf " + net + "/\"$2\" ;; esac\n"
                + "case \"$1 $3 $4\" in\n"
                + "  'phy interface add') mkdir -p " + net + "/\"$5\"; echo 0x1002 > " + net + "/\"$5\"/flags ;;\n"
                + "esac\n" + IW_IBSS.replace("NET", root + "/net").replace("ROOT", root + "") + "exit 0\n", true);
        write(new File(base, "wonder-ven"), "#!/bin/sh\necho \"wonder-ven $*\" >> " + log + "\n"
                + "if [ \"$2\" = feed ]; then case \"$(cat " + net + "/wonder0/flags 2>/dev/null)\" in *[13579bBdDfF]) exit 1 ;; esac; fi\n"
                + "exit 0\n", true);
        return "stop_daemon() { :; }; ctl_daemon() { return 1; }; start_daemon() { DAEMON_PID=4242; DAEMON_TUN=up; };"
                + " ensure_tun_route() { :; }; listening() { return 1; }; apply_tuning() { :; }; tap_country() { return 1; };"
                + " app_uid() { :; }; ";
    }

    /**
     * A restart whose stop finds frames out: nothing unloaded, the stack left asleep (no guard may
     * revive a daemon onto a vif that left its IBSS), the receipt -- this boot's, not a failure --
     * left as it is, so the app may wake; and not the boot's one restart. Then the frames come
     * back and the app's ordinary wake rebuilds the link the checked way.
     */
    @Test
    public void aPostponedRestartLeavesTheStackAsleepAndTheNextWakeBringsTheLinkBack() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 7, 0) + rebindColdPath(0);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        String up = "stack up boot=boot iface=wonder0 freq=5745 ll=none wifi=0 daemon=4242 tun=up\n";
        write(new File(root, "app/stack-state"), up, false);
        String out = sh(env + "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27"));
        assertTrue(out, out.contains("REBIND_POSTPONED frames still with the firmware; nothing was unloaded;"
                + " the stack sleeps until the next wake"));
        assertTrue(new File(state, "stack-sleeping").exists());
        assertFalse(new File(state, "rebind-done").exists());
        assertFalse(new File(state, "autoload-loading").exists());
        assertEquals(up, read(new File(root, "app/stack-state")));
        assertFalse(new File(state, "stack-state").exists());
        assertFalse(netLog(), netLog().contains("ip link set wonder0 down") || netLog().contains("rmmod"));
        // What the app reads from it: a stack of this boot it may wake (AwdlPower.driverReadyThisBoot),
        // and the restart's outcome quoting the script.
        com.oshare.airdrop.StackState.State receipt = com.oshare.airdrop.StackState.parse(up, "boot");
        assertTrue(receipt.present() && !receipt.stale() && !receipt.failed());
        assertTrue(AwdlPower.Policy.restartOutcome(27, false, java.util.Arrays.asList(out.split("\n")))
                .endsWith("the next wake rebuilds the link: REBIND_POSTPONED frames still with the firmware;"
                        + " nothing was unloaded; the stack sleeps until the next wake"));
        // The frames come back; the app's wake (the su path: the daemon was stopped).
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_bridge_pending"), "0\n", false);
        new File(fake, "net").delete();
        out = sh(liveLinkEnv() + wakeablePhone() + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_AWAKE pid=4242 tun=up"));
        assertTrue(out, out.contains("feed refused; recreating the interface and retrying once") && out.contains("verdict=ok"));
        String calls = netLog();
        int down = calls.indexOf("ip link set wonder0 down");
        int del = calls.indexOf("iw dev wonder0 del");
        int add = calls.indexOf("iw phy wonder interface add wonder0 type ibss");
        int join = calls.indexOf("iw dev wonder0 ibss join awdl0 5745");
        assertTrue(calls, down >= 0 && down < del && del < add && add < join);
        assertFalse(new File(state, "stack-sleeping").exists());
        assertTrue(read(new File(root, "app/stack-state")), read(new File(root, "app/stack-state"))
                .startsWith("stack up boot=boot iface=wonder0 freq=5745"));
    }

    /** liveLink's lines for a second shell over the same fixture files. */
    private String liveLinkEnv() {
        return "export SYS_MODULE='" + root + "/sysmodule'; app_dir() { echo '" + root + "/app'; }; ";
    }

    /**
     * Frames still out where a wake rebuilds the vif: the wake answers 27 (WAKE_BUSY), not a
     * link_up failure, so two of them in a row are never "the same failure twice" and ask for no
     * restart -- through either entry -- and the stack is left asleep as it was.
     */
    @Test
    public void framesStillOutAtAWakeAreNotAFailureToRestartFor() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 7, 0) + wakeablePhone();
        WakeRun run = new WakeRun();
        String[] entries = {"cmd_wake wake Air", "cmd_wake_iface"};
        for (int i = 0; i < entries.length; i++) {
            write(new File(dir(base, "state"), "stack-sleeping"), "1\n", false);
            String out = sh(env + "cmd_boot() { echo REBOUND; }; " + entries[i] + "; echo \"rc=$?\"");
            assertTrue(entries[i] + ": " + out, out.endsWith("rc=27"));
            assertTrue(out, out.contains("WAKE_BUSY frames still with the firmware; try again later"));
            assertFalse(out, out.contains("WAKE_FAILED") || out.contains("WAKE_IFACE_FAILED") || out.contains("REBOUND"));
            assertTrue(new File(base, "state/stack-sleeping").exists());
            String signature = AwdlPower.Policy.wakeFailureSignature(java.util.Arrays.asList(out.split("\n")));
            assertEquals(out, null, signature);
            assertEquals(WakeRun.Verdict.COUNTED, run.onFailure(signature, 27, i, false, false, false));
        }
        assertFalse(run.restartTried);
        assertFalse(netLog(), netLog().contains("ip link set wonder0 down") || netLog().contains(" del"));
        // The first one keeps its kernel lines for the report, as any failed wake.
        assertTrue(read(new File(root, "app/wake-fail-first")).contains("reason=frames still with the firmware"));
    }

    /** Stubs that log the daemon's and the guard's comings and goings to fake/life. */
    private String lifeStubs() {
        String log = "'" + fake + "/life'";
        return "start_daemon() { echo start_daemon >> " + log + "; DAEMON_PID=4242; DAEMON_TUN=up; };"
                + " stop_daemon() { echo stop_daemon >> " + log + "; }; start_guard() { echo start_guard >> " + log + "; };"
                + " stop_guard() { echo stop_guard >> " + log + "; }; guard_alive() { return 0; }; listening() { return 0; };"
                + " ensure_tun_route() { :; }; app_uid() { :; }; ";
    }

    private String life() throws IOException {
        File f = new File(fake, "life");
        return f.isFile() ? read(f) : "";
    }

    /**
     * The phone, device phase 3: a transfer under way, wonder0 had left its IBSS, and `boot` met
     * the frames where it rebuilds the vif. It used to answer `stack up` rc 0 over a vif that was
     * `Not connected.` (0.4 MB/s for ten minutes). Now: no success -- 27, no receipt -- and the
     * link really as it was: joined again and checked. When the join cannot be had, the stack
     * sleeps with no daemon on the vif, and the app's next wake rebuilds the link.
     */
    @Test
    public void aBootThatMeetsFramesOutIsNoSuccessAndLeavesTheLinkJoinedOrAsleep() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 7, 0) + wakeablePhone() + lifeStubs();
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        String up = "stack up boot=boot iface=wonder0 freq=5745 ll=none wifi=1 daemon=4242 tun=up\n";
        write(new File(root, "app/stack-state"), up, false);
        // It had left its IBSS before the boot.
        write(new File(root, "net/wonder0/carrier"), "0\n", false);
        String out = sh(env + "cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27"));
        assertTrue(out, out.contains("feed refused; recreating the interface and retrying once")
                && out.contains("verdict=busy") && out.contains("DRIVER_BUSY "));
        assertTrue(out, out.contains("LINK_REJOINED wonder0 joined its IBSS again on 5745")
                && out.contains("BOOT_LINK_BUSY frames still with the firmware; the link was not rebuilt"));
        assertFalse(out, out.contains("BOOT_RESULT") || out.contains("stack up"));
        assertEquals(up, read(new File(root, "app/stack-state")));
        assertEquals("1", read(new File(root, "net/wonder0/carrier")).trim());
        assertTrue(sh(env + "link_joined; echo \"rc=$?\"").endsWith("rc=0"));
        assertFalse(life(), life().contains("start_daemon") || life().contains("stop_daemon"));
        assertFalse(new File(state, "stack-sleeping").exists());
        assertEquals(DriverSetup.DRIVER_BUSY_RC, 27);
        // The join refused: the truth, and a stack the next wake rebuilds.
        new File(fake, "life").delete();
        write(new File(root, "net/wonder0/carrier"), "0\n", false);
        write(new File(root, "join-refused"), "", false);
        out = sh(env + "cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=27"));
        assertTrue(out, out.contains("LINK_NOT_REJOINED wonder0 could not join its IBSS again (the join on 5745 was refused,"
                + " carrier=0)"));
        assertTrue(out, out.contains("LINK_LOST wonder0 is outside its IBSS") && out.contains("the stack sleeps until the next"
                + " wake rebuilds the link"));
        assertFalse(out, out.contains("BOOT_RESULT") || out.contains("BOOT_LINK_BUSY"));
        assertTrue(new File(state, "stack-sleeping").exists());
        assertTrue(life(), life().contains("stop_guard\nstop_daemon\n") && !life().contains("start_daemon"));
        assertEquals(up, read(new File(root, "app/stack-state")));
        // The frames come back, the join is possible again: the app's wake rebuilds the link.
        new File(root, "join-refused").delete();
        write(new File(root, "sysmodule/qca_cld3_peach_v2/parameters/opairshare_bridge_pending"), "0\n", false);
        new File(fake, "net").delete();
        out = sh(env + "cmd_wake wake Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("STACK_AWAKE pid=4242") && out.contains("verdict=ok"));
        String calls = netLog();
        assertTrue(calls, calls.indexOf("iw dev wonder0 del") < calls.indexOf("iw phy wonder interface add wonder0 type ibss")
                && calls.indexOf("iw phy wonder interface add") < calls.lastIndexOf("iw dev wonder0 ibss join awdl0 5745"));
        assertEquals("1", read(new File(root, "net/wonder0/carrier")).trim());
        assertFalse(new File(state, "stack-sleeping").exists());
    }

    /**
     * A sleep or a stop that met frames still out "keeps the stack awake" only over a link joined
     * again; otherwise the stack sleeps -- no daemon, no guard on the vif -- through each entry.
     */
    @Test
    public void aBusySleepOrStopKeepsTheStackAwakeOnlyOverAJoinedLink() throws Exception {
        String up = "stack up boot=boot iface=wonder0 freq=5745 ll=none wifi=1 daemon=4242 tun=up\n";
        for (String entry : new String[] {"cmd_sleep", "cmd_stop", "cmd_sleep_iface"}) {
            String env = liveLink(true, DMESG_STOP_OK, 7, 0) + lifeStubs();
            File state = dir(base, "state");
            write(new File(state, "stack-boot"), "boot-0\n", false);
            write(new File(root, "app/stack-state"), up, false);
            String out = sh(env + entry + "; echo \"rc=$?\"");
            assertTrue(entry + ": " + out, out.endsWith("rc=27") && out.contains("LINK_REJOINED"));
            assertFalse(entry + ": " + out, out.contains("LINK_LOST"));
            assertFalse(entry, new File(state, "stack-sleeping").exists());
            if (!"cmd_sleep_iface".equals(entry)) {
                assertTrue(entry + ": " + life(), life().contains("start_daemon\nstart_guard\n"));
            }
            // The join refused.
            new File(fake, "life").delete();
            write(new File(root, "app/stack-state"), up, false);
            write(new File(root, "join-refused"), "", false);
            out = sh(env + entry + "; echo \"rc=$?\"");
            assertTrue(entry + ": " + out, out.endsWith("rc=27") && out.contains("LINK_NOT_REJOINED")
                    && out.contains("LINK_LOST wonder0 is outside its IBSS"));
            assertFalse(entry + ": " + out, out.contains("STACK_AWAKE_KEPT"));
            assertTrue(entry, new File(state, "stack-sleeping").exists());
            String l = life();
            assertFalse(entry + ": " + l, l.contains("start_daemon") || l.contains("start_guard"));
            // sleep-iface is the daemon's own call: its socket and tunnel are closed, it is not stopped here.
            assertEquals(entry + ": " + l, !"cmd_sleep_iface".equals(entry), l.contains("stop_daemon"));
            assertEquals(entry, up, read(new File(root, "app/stack-state")));
            assertFalse(entry + ": " + netLog(), netLog().contains("ip link set wonder0 down"));
            tearDown();
            setUp();
        }
    }

    /** The guard revives no daemon onto a vif outside its IBSS (said once), and does once it is joined. */
    @Test
    public void theGuardRevivesNoDaemonOntoAVifOutsideItsIbss() throws Exception {
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + lifeStubs() + "note_fault() { :; }; pidof() { return 1; }; ";
        write(new File(dir(base, "state"), "stack-boot"), "boot-0\n", false);
        write(new File(dir(dir(root, "net"), "wondertap0"), "carrier"), "1\n", false);
        write(new File(root, "net/wonder0/carrier"), "0\n", false);
        String out = sh(env + "revive_n=0; revive_daemon; revive_daemon; echo \"n=$revive_n\"");
        assertTrue(out, out.endsWith("n=0"));
        assertEquals(out, 1, out.split("DAEMON_REVIVE_SKIPPED wonder0 is not joined to its IBSS", -1).length - 1);
        assertEquals("", life());
        write(new File(root, "net/wonder0/carrier"), "1\n", false);
        out = sh(env + "revive_n=0; revive_daemon; echo \"n=$revive_n\"");
        assertTrue(out, out.endsWith("n=1") && out.contains("DAEMON_REVIVE try=1"));
        assertEquals("start_daemon\n", life());
    }

    /**
     * The guard's boot (wonder0 missing while listening): it rebuilds the link of the loaded
     * drivers as before, but a reload only under the app's restart's rules -- this boot's one,
     * not under the crash guard, armed around the load -- and never an update.
     */
    @Test
    public void theGuardsBootReloadsOnlyUnderTheUnattendedRules() throws Exception {
        // revive_link runs the boot with GUARD_BOOT=1.
        File bin = new File(root, "bin");
        write(new File(bin, "sh"), "#!/bin/sh\necho \"GUARD_BOOT=$GUARD_BOOT $*\" >> '" + fake + "/guardboot'\n", true);
        File state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "boot-name"), "Air", false);
        new File(root, "net/wonder0").delete();
        sh("revive_n=0; revive_link");
        assertTrue(read(new File(fake, "guardboot")).trim().matches("GUARD_BOOT=1 \\S+ boot Air"));
        new File(bin, "sh").delete();
        // A link_up refusal that only a rebind mends, under the guard's boot.
        String refuse = "n_lu=0; link_up() { n_lu=$((n_lu + 1)); [ $n_lu -ge 2 ] && return 0;"
                + " LINK_UP_ERR='RTNETLINK answers: Operation not supported'; return 1; }; ";
        String boot = "GUARD_BOOT=1; cmd_boot boot Air; echo \"rc=$?\"";
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0) + refuse;
        write(new File(state, "rebind-done"), "boot-0\n", false);
        String out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED a restart was already made in this boot"
                + " (the guard's boot: link_up failed (RTNETLINK answers: Operation not supported); the link is left as it is)"));
        assertEquals("", netLog());
        new File(state, "rebind-done").delete();
        write(new File(state, "autoload-loading"), "boot-0\n", false);
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=25") && out.contains("REBIND_SKIPPED crash guard: inside the"));
        assertEquals("", netLog());
        new File(state, "autoload-loading").delete();
        // Allowed: the reload is this boot's one, and the load is armed and held.
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=0") && out.contains("REBIND_REQUESTED by the guard"));
        assertTrue(out, out.contains("LOADING armed=boot-0"));
        assertEquals("held", read(new File(fake, "hold")).trim());
        assertEquals("boot-0", read(new File(state, "rebind-done")).trim());
        tearDown();
        setUp();
        // An update on disk: the guard's boot keeps the loaded drivers and only rebuilds the link.
        state = dir(base, "state");
        write(new File(state, "stack-boot"), "boot-0\n", false);
        write(new File(state, "stack-ko-sha"), "old\n", false);
        env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0) + "ko_fingerprint() { echo new; };"
                + " adopt_pack_by_fp() { return 1; }; ";
        out = sh(env + boot);
        assertTrue(out, out.endsWith("rc=0") && out.contains("GUARD_BOOT_KEEPS_DRIVERS loaded=old target=new"));
        assertFalse(out, out.contains("DRIVER_UPDATE_DETECTED") || out.contains("LOADING"));
        assertFalse(netLog(), netLog().contains("ip link set wonder0 down"));
        // Without GUARD_BOOT the same boot is the update it always was.
        out = sh(env + "cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.contains("DRIVER_UPDATE_DETECTED loaded=old target=new"));
    }

    /** `cmd wifi status`: only the line that states the Wi-Fi state counts. */
    @Test
    public void wifiStateIsReadFromItsOwnLine() throws Exception {
        File bin = new File(root, "bin");
        String[][] cases = {
                {"Wifi is enabled\nWifi scanning is always available\nVerbose logging is disabled\n", "1"},
                {"Wifi is disabled\nWifi scanning is always available\n", "0"},
                {"Wifi is enabled\n  network 3 is disabled\n", "1"},
                {"Wi-Fi state unknown\nsomething is disabled\n", "rc=3"},
                {"", "rc=3"}};
        for (String[] c : cases) {
            write(new File(root, "status"), c[0], false);
            write(new File(bin, "cmd"), "#!/bin/sh\ncat '" + root + "/status'\n", true);
            assertEquals(c[0], c[1], sh("wifi_state || echo \"rc=$?\""));
        }
    }

    /**
     * Turned off and on again by the person around the stack's own switching: what is given back is
     * what is true when the stop (or a reload) begins -- on, here -- not the `off` recorded in
     * between. Through the real entries: the off settled where the stack switches the radio, the
     * stop that gives Wi-Fi back, and the reload's carry-over.
     */
    @Test
    public void wifiTurnedOffAndOnAgainIsGivenBackOn() throws Exception {
        for (String then : new String[] {"cmd_stop", "wifi_recover_value; echo \"R=$RECOVER_WIFI\""}) {
            String env = wifiFakes("1", "1", "1", false, null);
            // The person turns Wi-Fi off; a settle records it (radio_request and heal-5g settle first).
            write(new File(root, "wifi"), "0\n", false);
            String out = sh(env + "wifi_settle_before");
            assertTrue(out, out.contains("WIFI_BEFORE 1 -> 0 (changed outside the stack since it set 1)"));
            assertEquals("0", read(new File(base, "state/wifi-stack")).trim());
            // And on again, before the stop or the reload begins.
            write(new File(root, "wifi"), "1\n", false);
            out = sh(env + then);
            assertTrue(then + ": " + out, out.contains("WIFI_BEFORE 0 -> 1"));
            if ("cmd_stop".equals(then)) {
                assertEquals(out, "1", read(new File(root, "wifi")).trim());
            } else {
                assertTrue(out, out.endsWith("R=1"));
            }
            tearDown();
            setUp();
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

    // ------------------------------------------------------------------ the 6 GHz band

    /**
     * A phone for load_stack's qca insmod: this pack's qca (legacy names), with or without the
     * parameter in its .modinfo; a kernel log; and an insmod that, for a qca that has the
     * parameter, sets it and prints the driver's OPAIRSHAREBAND line as the fixed driver does.
     * Every other kernel call is a stub. Returns the stubs.
     */
    private String bandPhone(boolean qcaHasParam) throws Exception {
        write(new File(base, "qca_cld3_peach_v2.ko"), "\u007fELF\u0000\u0000parm=passthru_ht:x\u0000parmtype=passthru_ht:int\u0000"
                + (qcaHasParam ? "parm=passthru_band_capability:bitmap\u0000parmtype=passthru_band_capability:uint\u0000" : "")
                + "vermagic=6.12.69\u0000", false);
        File params = dir(dir(dir(root, "sysmodule"), "qca_cld3_peach_v2"), "parameters");
        new File(params, "passthru_band_capability").delete();
        write(new File(root, "dmesg"), "[  100.000000][T1] boot\n", false);
        write(new File(dir(root, "bin"), "dmesg"), "#!/bin/sh\ncat '" + root + "/dmesg'\n", true);
        if (qcaHasParam) {
            write(new File(root, "has-param"), "", false);
        } else {
            new File(root, "has-param").delete();
        }
        dir(root, "app");
        String r = root.getPath();
        return "export SYS_MODULE='" + r + "/sysmodule'; app_dir() { echo '" + r + "/app'; }; app_uid() { :; };"
                + " rmmod() { :; }; stop_hal() { :; }; defrag_memory() { :; }; load_wonder() { return 0; };"
                + " wonder_rate_control_line() { echo rate_control=driver; }; provider_needed() { return 1; };"
                + " replaces_factory_wonder() { return 1; };"
                + " insmod_safe() { echo \"insmod $*\" >> '" + fake + "/ld'; case \"$1\" in *qca_cld3*) ;; *) return 0 ;; esac;"
                + "  [ -f '" + r + "/has-param' ] || return 0; v=0; case \"$*\" in *passthru_band_capability=7*) v=7 ;; esac;"
                + "  echo $v > '" + params + "/passthru_band_capability';"
                + "  if [ $v = 7 ]; then f=7; o=on; else f=3; o=off; fi;"
                + "  t=$((500 + $(wc -l < '" + r + "/dmesg')));"
                + "  [ $v = 7 ] && echo \"[  $t.000000][T1] OPAIRSHAREBAND: ini BandCapability=3 overridden by passthru_band_capability=7\" >> '" + r + "/dmesg';"
                + "  echo \"[  $t.100000][T1] OPAIRSHAREBAND: mlme=$f reg=$f after_dot11mode=$f target=$f six_ghz_service=$([ $v = 7 ] && echo 1 || echo 0)\" >> '" + r + "/dmesg';"
                + "  echo \"[  $t.200000][T1] OPAIRSHAREBAND: final band_capability=$f (6 GHz $o)\" >> '" + r + "/dmesg';"
                + "  return 0; }; ";
    }

    /** The qca insmod's arguments, the last one. */
    private String qcaInsmod() throws IOException {
        String last = "";
        for (String line : read(new File(fake, "ld")).split("\n")) {
            if (line.contains("qca_cld3_peach_v2.ko")) {
                last = line;
            }
        }
        return last;
    }

    /**
     * The person's choice reaches the qca's insmod only when it is on and this pack's qca has the
     * parameter; the load says so in one line, reads back what the driver took, and publishes it
     * (band-state) for the app's status. Off -- no file, as for anyone who never touched it --
     * passes nothing, as before.
     */
    @Test
    public void theSixGhzBandIsPassedOnlyWhenChosenAndTheQcaHasIt() throws Exception {
        String env = bandPhone(true);
        String out = sh(env + "load_stack; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("BAND_CAPABILITY passed=none why=off (the 6 GHz band is off: nothing passed, the Wi-Fi ini decides)"));
        assertFalse(qcaInsmod(), qcaInsmod().contains("passthru_band_capability"));
        assertTrue(out, out.contains("BAND_CAPABILITY_LOADED param=0 final=3 six_ghz=off"));
        assertEquals("band choice=off passed=none why=off option=yes param=0 final=3 six_ghz=off boot=boot",
                read(new File(root, "app/band-state")).trim());
        // The page offers the setting for this pack, whatever the choice was.
        assertTrue(SixGhz.offered(SixGhz.Loaded.parse(read(new File(root, "app/band-state")))));
        // On: passed, taken, said; the choice mirrored into the script's own state.
        write(new File(root, "app/" + SixGhz.CHOICE_FILE), "on\n", false);
        out = sh(env + "load_stack; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("BAND_CAPABILITY passed=7 why=on (the 6 GHz band is on: 2.4 + 5 + 6 GHz)"));
        assertTrue(qcaInsmod(), qcaInsmod().endsWith(" passthru_band_capability=7"));
        assertTrue(out, out.contains("BAND_CAPABILITY_LOADED param=7 final=7 six_ghz=on"));
        String state = read(new File(root, "app/band-state")).trim();
        assertEquals("band choice=on passed=7 why=on option=yes param=7 final=7 six_ghz=on boot=boot", state);
        SixGhz.Loaded loaded = SixGhz.Loaded.parse(state);
        assertEquals("7", loaded.passed);
        assertEquals("on", read(new File(base, "state/" + SixGhz.CHOICE_FILE)).trim());
        // Read from the file once per hash: one line for this module after two loads.
        String cache = read(new File(base, "state/qca-band-param"));
        assertEquals(cache, 1, cache.trim().split("\n").length);
        assertTrue(cache, cache.trim().endsWith(" yes"));
        // A remembered answer is the answer: the file is not read again for that hash.
        write(new File(base, "state/qca-band-param"), cache.trim().replace(" yes", " no") + "\n", false);
        out = sh(env + "load_stack");
        assertTrue(out, out.contains("passed=none why=no-param"));
        new File(base, "state/qca-band-param").delete();
        // An older qca without it: never given an unknown parameter, and the status says why.
        env = bandPhone(false);
        out = sh(env + "load_stack; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("BAND_CAPABILITY passed=none why=no-param (the 6 GHz band is on,"
                + " but this pack's qca (qca_cld3_peach_v2.ko) has no passthru_band_capability; nothing passed)"));
        assertFalse(qcaInsmod(), qcaInsmod().contains("passthru_band_capability"));
        assertTrue(out, out.contains("BAND_CAPABILITY_LOADED param=absent final=? six_ghz=?"));
        loaded = SixGhz.Loaded.parse(read(new File(root, "app/band-state")));
        assertEquals(SixGhz.Shape.NO_OPTION, SixGhz.shape(true, null, loaded));
        // And the page does not offer it at all for such a pack.
        assertEquals("no", loaded.option);
        assertFalse(SixGhz.offered(loaded));
        // The driver diagnostics carry the same words.
        assertTrue(sh(env + "dump_driver_diag").contains("DIAG_BAND choice=on param=absent final=? six_ghz=?"));
        // With a qca that took it, the driver's own lines too, after the read-back.
        env = bandPhone(true);
        sh(env + "load_stack");
        String diag = sh(env + "dump_driver_diag");
        assertTrue(diag, diag.contains("DIAG_BAND choice=on param=7 final=7 six_ghz=on"));
        assertTrue(diag, diag.contains("DIAG_BAND_LOG [  501.000000][T1] OPAIRSHAREBAND: ini BandCapability=3 overridden by"
                + " passthru_band_capability=7"));
        assertTrue(diag, diag.contains("OPAIRSHAREBAND: final band_capability=7 (6 GHz on)"));
    }

    /**
     * The boot autoload runs before the first unlock, when the app's files cannot be read: it
     * loads with the copy a person's run mirrored into the boot module's state -- on, then off.
     */
    @Test
    public void theBootAutoloadLoadsWithTheChoiceThePersonMadeBeforeTheUnlock() throws Exception {
        String env = bandPhone(true);
        File payload = dir(root, "payload");
        dir(payload, "state");
        for (String choice : new String[] {"on", "off"}) {
            // A person's run (the app's files readable) mirrors the choice into the module's state.
            write(new File(root, "app/" + SixGhz.CHOICE_FILE), choice + "\n", false);
            assertEquals(choice, sh(env + "BOOT_MODULE_PAYLOAD='" + payload + "'; band_choice"));
            assertEquals(choice, read(new File(payload, "state/" + SixGhz.CHOICE_FILE)).trim());
            // The module's own boot, as service.sh runs it: its payload is this run's BASE, so its
            // state is STATE; the app's files are still locked.
            write(new File(dir(base, "state"), SixGhz.CHOICE_FILE), read(new File(payload, "state/" + SixGhz.CHOICE_FILE)), false);
            new File(fake, "ld").delete();
            String out = sh(env + "BOOT_MODULE_PAYLOAD='" + base + "'; app_dir() { echo '" + root + "/locked/files'; };"
                    + " start_guard() { :; }; stop_guard() { :; }; freezer_off() { :; }; freezer_restore() { :; }; stop_daemon() { :; };"
                    + " check_conflicting_modules() { return 0; }; our_wonder_loaded() { return 1; }; loaded() { return 1; };"
                    + " preflight_check() { return 0; }; wifi_state() { echo 1; }; wifi_stack_set() { :; }; wifi_wait() { return 0; };"
                    + " svc() { :; }; link_up() { return 0; }; resume_hal() { :; }; choose_radio() { :; };"
                    + " start_daemon() { DAEMON_PID=1; DAEMON_TUN=up; }; publish_ko_fp() { :; }; dump_radio_snapshot() { :; };"
                    + " record_install() { :; }; crash_guard_hold() { :; };"
                    + " cmd_boot boot Air; echo \"rc=$?\"");
            assertTrue(choice + ": " + out, out.endsWith("rc=0") && out.contains("CRASH_GUARD armed"));
            if ("on".equals(choice)) {
                assertTrue(out, out.contains("BAND_CAPABILITY passed=7 why=on"));
                assertTrue(qcaInsmod(), qcaInsmod().endsWith(" passthru_band_capability=7"));
            } else {
                assertTrue(out, out.contains("BAND_CAPABILITY passed=none why=off"));
                assertFalse(qcaInsmod(), qcaInsmod().contains("passthru_band_capability"));
            }
            new File(base, "state/autoload-loading").delete();
            new File(base, "state/stack-boot").delete();
        }
    }

    /** A file of /data/system/shutdown-checkpoints, as ShutdownThread writes one. */
    private void checkpoint(String name, String... reasons) throws IOException {
        File ck = dir(dir(dir(root, "data"), "system"), "shutdown-checkpoints");
        StringBuilder text = new StringBuilder();
        for (String r : reasons) {
            text.append("Shutdown request from BINDER").append(r.isEmpty() ? "" : " for reason " + r)
                    .append(" at 2026-12-19 15:17:30.000 UTC (epoch=1766157450000)\n")
                    .append("com.android.server.power.PowerManagerService$BinderService.reboot\n");
        }
        write(new File(ck, name), text.toString(), false);
    }

    /**
     * ColorOS says a bare `reboot` for a panic and for the power menu alike. A reboot the framework
     * recorded as asked for -- a shutdown checkpoint new since the load, every request in it a
     * reason someone asks for -- adds no strike (that boot is still skipped, as for any user
     * reboot), however often. Anything less is judged as before.
     */
    @Test
    public void aRebootTheFrameworkRecordsAsAskedForAddsNoStrike() throws Exception {
        checkpoint("checkpoints-1000", "userrequested");
        String[] ids = {"a", "c", "e"};
        for (int i = 0; i < ids.length; i++) {
            assertEquals("rc=0", guard("boot-" + ids[i], ""));
            load("boot-" + ids[i]);
            checkpoint("checkpoints-" + (2000 + i), "userrequested");
            String next = guard("boot-" + ids[i] + "2", "reboot");
            assertTrue(next, next.startsWith("rc=25 not this boot")
                    && next.contains("(boot reason reboot: user, by the shutdown checkpoint: userrequested; 0 of 2)"));
        }
        assertFalse(stopped());
        assertFalse(new File(base, "state/autoload-loading.ckpt").exists());
    }

    /** No new checkpoint, one without a reason, one RescueParty wrote, or a panic named: a strike, as before. */
    @Test
    public void aCheckpointThatDoesNotSayAPersonAskedChangesNothing() throws Exception {
        // Only the one from before the load.
        checkpoint("checkpoints-1000", "userrequested");
        load("boot-a");
        assertTrue(guard("boot-b", "reboot").contains("(boot reason reboot: unknown; 1 of 2)"));
        tearDown();
        setUp();
        String[][] cases = {{""}, {"RescueParty"}, {"userrequested", "RescueParty"}};
        for (String[] reasons : cases) {
            load("boot-a");
            checkpoint("checkpoints-2000", reasons);
            String b = guard("boot-b", "reboot");
            assertTrue(java.util.Arrays.toString(reasons) + ": " + b, b.contains("(boot reason reboot: unknown; 1 of 2)"));
            tearDown();
            setUp();
        }
        // The boot reason names a panic: stopped at once, whatever the framework wrote.
        load("boot-a");
        checkpoint("checkpoints-2000", "userrequested");
        assertTrue(guard("boot-b", "kernel_panic").startsWith("rc=25 autoload stopped"));
        tearDown();
        setUp();
        // No directory at all (another ROM): as before.
        load("boot-a");
        assertTrue(guard("boot-b", "reboot").contains("1 of 2"));
    }

    /** The app's restart arms the same marker, and a person's reboot inside its window is judged the same way. */
    @Test
    public void aRebootAfterTheRestartIsJudgedAsAfterTheAutoload() throws Exception {
        checkpoint("checkpoints-1000", "userrequested");
        String env = liveLink(true, DMESG_STOP_OK, 0, 0) + rebindColdPath(0);
        write(new File(dir(base, "state"), "stack-boot"), "boot-0\n", false);
        String out = sh(env + "BOOT_REBIND=1; REBIND_REASON='wake failed twice: x'; cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("LOADING armed=boot-0"));
        assertEquals("checkpoints-1000", read(new File(base, "state/autoload-loading.ckpt")).trim());
        checkpoint("checkpoints-2000", "userrequested");
        String next = guard("boot-1", "reboot");
        assertTrue(next, next.contains("user, by the shutdown checkpoint: userrequested; 0 of 2"));
        assertFalse(stopped());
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

    /** The boot autoload's cold path, driven: armed after preflight and before the load, disarmed on an ordinary failure, held after the receipt. */
    @Test
    public void theColdPathArmsBeforeTheLoadDisarmsOnAnOrdinaryFailureAndHoldsAfterTheReceipt() throws Exception {
        String hold = "'" + fake + "/hold'";
        String probe = " preflight_check() { echo \"PREFLIGHT armed=$(cat \"$(crash_dir)/autoload-loading\" 2>/dev/null)\"; return 0; };"
                + " crash_guard_hold() { [ -f \"$STATE/stack-state\" ] && echo after-receipt >> " + hold + "; }; ";
        dir(root, "app");
        String env = "app_dir() { echo '" + root + "/app'; }; app_uid() { :; }; " + rebindColdPath(0) + probe;
        String out = sh(env + "BOOT_AUTOLOAD=1; cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0"));
        assertTrue(out, out.contains("PREFLIGHT armed=\n"));
        assertTrue(out, out.contains("LOADING armed=boot-0"));
        assertEquals("after-receipt", read(new File(fake, "hold")).trim());
        tearDown();
        setUp();
        dir(root, "app");
        env = "app_dir() { echo '" + root + "/app'; }; app_uid() { :; }; " + rebindColdPath(12) + probe;
        out = sh(env + "BOOT_AUTOLOAD=1; cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=12") && out.contains("LOADING armed=boot-0"));
        assertFalse(new File(base, "state/autoload-loading").exists());
        assertFalse(new File(fake, "hold").exists());
        // A person's install is not unattended: no arming.
        tearDown();
        setUp();
        dir(root, "app");
        env = "app_dir() { echo '" + root + "/app'; }; app_uid() { :; }; " + rebindColdPath(0) + probe;
        out = sh(env + "cmd_boot boot Air; echo \"rc=$?\"");
        assertTrue(out, out.endsWith("rc=0") && out.contains("LOADING armed=\n"));
        assertFalse(new File(fake, "hold").exists());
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
        // Never the host's own interfaces.
        env.put("SYS_NET", dir(root, "net").getPath());
        env.put("SYS_IEEE80211", dir(root, "ieee80211").getPath());
        env.put("DATA_DIR", dir(root, "data").getPath());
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
