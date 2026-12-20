package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.oshare.airdrop.L10n;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;

/**
 * The 6 GHz band setting: its status from the lines the script really prints, the file it hands
 * the script (read back by the script's own band_choice), and the reload a change needs, through
 * DriverSetup's stop and install answers.
 */
public class SixGhzTest {

    private File root;

    @Before
    public void setUp() throws IOException {
        L10n.setOverride(L10n.Lang.EN);
        root = Files.createTempDirectory("opairdrop-band").toFile();
    }

    @After
    public void tearDown() throws IOException {
        Su.resetSuCache();
        L10n.clearOverride();
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
            walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
        }
    }

    /** A country-state line as country_status prints it. */
    private static WifiCountry.Status country(String cc, int usable, int listed) {
        return WifiCountry.Status.parse("country effective=" + cc + " framework=" + cc + " driver=" + cc
                + " source=system ours=- six_ghz=" + usable + " six_ghz_noir=0 six_ghz_listed=" + listed
                + " awdl_5745=ok step=diag boot=4f1c at=1766150216");
    }

    /** A band-state line as band_after_load publishes it. */
    private static SixGhz.Loaded loaded(String choice, String passed, String why, String param) {
        return SixGhz.Loaded.parse("band choice=" + choice + " passed=" + passed + " why=" + why + " param=" + param
                + " final=7 six_ghz=on boot=4f1c");
    }

    @Test
    public void theStatusSaysWhat6GhzIsUnderTheDriverAndTheCountry() {
        SixGhz.Loaded with = loaded("on", "7", "on", "7");
        // The 15T with the option and US: Band 4, 58 usable channels.
        assertEquals("On: 58 6 GHz channels usable", SixGhz.sentence(true, country("US", 58, 59), with));
        // On, but the driver lists no 6 GHz band.
        assertEquals("On, but the driver has no 6 GHz band (this driver build lacks the option, or the firmware reports none)",
                SixGhz.sentence(true, country("US", 0, 0), with));
        // On, the band is there, the country disables all of it: the page points at the country setting.
        assertEquals("On, and the band is there, but every channel is disabled under country CN (see the Wi-Fi country code"
                + " setting)", SixGhz.sentence(true, country("CN", 0, 59), with));
        assertTrue(SixGhz.pointsAtCountry(true, country("CN", 0, 59), with));
        assertFalse(SixGhz.pointsAtCountry(true, country("US", 58, 59), with));
        assertFalse(SixGhz.pointsAtCountry(false, country("CN", 0, 59), null));
        // This driver build has no option: said, whatever the country.
        assertEquals("On, but this driver build has no such option; 6 GHz could not be turned on",
                SixGhz.sentence(true, country("US", 0, 0), loaded("on", "none", "no-param", "absent")));
        // Turned on after the driver loaded without it: next load.
        assertTrue(SixGhz.sentence(true, country("US", 0, 0), loaded("off", "none", "off", "0"))
                .startsWith("On: takes effect the next time the driver is installed"));
        // Off: the system decides; turned off with the band still loaded: next load.
        assertEquals("Off: nothing is changed; the system's Wi-Fi configuration decides",
                SixGhz.sentence(false, country("US", 0, 0), null));
        assertTrue(SixGhz.sentence(false, country("US", 58, 59), with).startsWith("Off: takes effect the next time"));
        // On, nothing of this boot yet.
        assertEquals("On: the status is known once the driver is installed", SixGhz.sentence(true, null, null));
    }

    /** The inactive 6 GHz link, and a wake refused for the links: both said; a slip of another boot, or another failure, is not. */
    @Test
    public void theLinksStateIsSaidWhenTheScriptSawIt() {
        SixGhz.Loaded with = loaded("on", "7", "on", "7");
        WifiCountry.Status idle = WifiCountry.Status.parse("country effective=US framework=US driver=US source=system"
                + " ours=- six_ghz=58 six_ghz_noir=0 six_ghz_listed=59 awdl_5745=ok step=diag boot=4f1c at=1 sta6=inactive");
        assertEquals("On: 58 6 GHz channels usable; Wi-Fi's 6 GHz link is connected but unused while AirDrop is awake",
                SixGhz.sentence(true, idle, with));
        assertEquals("none", country("US", 58, 59).sta6);
        String slip = "boot=4f1c\nentry=wake\nreason=RTNETLINK answers: x; stage=concurrency rc=-1; coex-refused: Wi-Fi"
                + " multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel (reason=channels conns=sta:5180,sta:6455)\nat=1\n---\n";
        String refusal = SixGhz.wakeRefusal(slip, "4f1c");
        assertTrue(refusal, refusal.contains("coex-refused"));
        assertNull(SixGhz.wakeRefusal(slip, "9999"));
        assertNull(SixGhz.wakeRefusal("boot=4f1c\nreason=RTNETLINK answers: Operation already in progress\n---\n", "4f1c"));
        assertTrue(SixGhz.sentence(true, country("US", 58, 59), with, refusal)
                .startsWith("On, but Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel"));
        // Said with the switch off too: a phone whose ini has 6 GHz joins such a network as well.
        assertEquals("Off, but Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel: AirDrop cannot wake"
                + " while both links are active", SixGhz.sentence(false, country("US", 0, 0), null, refusal));
        assertEquals("On, but the Wi-Fi connection's links conflict with AirDrop's channel; AirDrop did not wake",
                SixGhz.sentence(true, null, null, "x; coex-refused: the Wi-Fi connection's links conflict with AirDrop's"
                        + " channel (reason=personas conns=sta:5180,p2p-go:2437)"));
        assertEquals("setting=on shape=link_conflict passed=7 why=on param=7 six_ghz=58/59 country=US sta6=none",
                SixGhz.diagnosticsLine(true, country("US", 58, 59), with, refusal, false));
    }

    /** The row is offered only for a pack whose qca has the option, as the last load said. */
    @Test
    public void theSettingIsOfferedOnlyWhereThePackHasIt() throws Exception {
        assertTrue(SixGhz.offered(SixGhz.Loaded.parse("band choice=off passed=none why=off option=yes param=0 boot=x")));
        assertFalse(SixGhz.offered(SixGhz.Loaded.parse("band choice=on passed=none why=no-param option=no param=absent boot=x")));
        // A line from before the script said it, or none at all: not offered.
        assertFalse(SixGhz.offered(SixGhz.Loaded.parse("band choice=on passed=7 why=on param=7 boot=x")));
        assertFalse(SixGhz.offered((SixGhz.Loaded) null));
        // From the file, of any boot.
        File files = new File(root, "files");
        assertTrue(files.mkdirs());
        WifiCountryApplyTest.TestContext ctx = new WifiCountryApplyTest.TestContext(files);
        assertFalse(SixGhz.offered(ctx));
        Files.write(new File(files, SixGhz.STATE_FILE).toPath(),
                "band choice=off passed=none why=off option=yes param=0 boot=an-old-boot\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(SixGhz.offered(ctx));
        assertNull(SixGhz.readLoaded(ctx));
    }

    @Test
    public void everyLanguageHasTheWords() {
        for (L10n.Lang lang : new L10n.Lang[] {L10n.Lang.ZH_CN, L10n.Lang.ZH_HANT, L10n.Lang.JA, L10n.Lang.KO}) {
            L10n.setOverride(lang);
            String s = SixGhz.sentence(true, country("US", 58, 59), loaded("on", "7", "on", "7"));
            assertTrue(lang + ": " + s, s.contains("58") && !s.startsWith("On"));
            assertTrue(lang + ": " + s, SixGhz.sentence(true, country("CN", 0, 59), null).contains("CN"));
        }
    }

    /** An automatic report: on/off and the channel count, nothing else -- no country code. */
    @Test
    public void theReportCarriesOnlyTheSwitchAndTheCount() {
        SixGhz.Loaded with = loaded("on", "7", "on", "7");
        assertEquals("on six_ghz=58", SixGhz.diagnosticsLine(true, country("US", 58, 59), with, true));
        assertEquals("off six_ghz=0", SixGhz.diagnosticsLine(false, country("US", 0, 0), null, true));
        assertEquals("on six_ghz=?", SixGhz.diagnosticsLine(true, null, null, true));
        String bundle = SixGhz.diagnosticsLine(true, country("US", 58, 59), with, false);
        assertEquals("setting=on shape=usable passed=7 why=on param=7 six_ghz=58/59 country=US sta6=none", bundle);
        assertNull(SixGhz.Loaded.parse("country effective=US"));
        assertNull(SixGhz.Loaded.parse(null));
    }

    /** The file the app writes is the one the script's band_choice reads: on, off, and absent as off. */
    @Test
    public void theScriptReadsTheChoiceTheAppWrote() throws Exception {
        File files = new File(root, "files");
        assertTrue(files.mkdirs());
        WifiCountryApplyTest.TestContext ctx = new WifiCountryApplyTest.TestContext(files);
        assertEquals("off", bandChoice(files));
        SixGhz.setEnabled(ctx, true);
        assertTrue(SixGhz.enabled(ctx));
        assertEquals("on\n", read(new File(files, SixGhz.CHOICE_FILE)));
        assertEquals("on", bandChoice(files));
        SixGhz.setEnabled(ctx, false);
        assertEquals("off", bandChoice(files));
    }

    /** The real script sourced for its functions, its app files at {@code files}; band_choice's answer. */
    private String bandChoice(File files) throws Exception {
        File script = new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh").getCanonicalFile();
        File base = new File(root, "base");
        assertTrue(base.isDirectory() || base.mkdirs());
        ProcessBuilder pb = new ProcessBuilder(BootModuleManagerTest.shell(), "-c", ". '" + script + "'\n"
                + "app_dir() { echo '" + files + "'; }; band_choice").redirectErrorStream(true);
        pb.environment().put("AWDL_STACK_LIB", "1");
        pb.environment().put("BASE", base.getPath());
        pb.environment().put("BOOT_MODULE_PAYLOAD", new File(root, "no-module").getPath());
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        String[] lines = out.split("\n");
        return lines[lines.length - 1];
    }

    // ------------------------------------------------------------------ the reload

    /**
     * A phone for the reload: DriverSetup's own commands through a fake su, to a fake
     * awdl-stack.sh that answers `stop` and `boot` with the codes, lines and receipts given.
     */
    private WifiCountryApplyTest.TestContext reloadPhone(int stopRc, int bootRc, String bootReceipt) throws Exception {
        assumeTrue("needs a Linux boot id", new File("/proc/sys/kernel/random/boot_id").isFile());
        File files = new File(root, "files");
        File kernel = new File(files, "kernel");
        File bin = new File(root, "bin");
        assertTrue(kernel.mkdirs() && bin.mkdirs());
        String boot = com.oshare.airdrop.StackState.currentBoot();
        for (String f : new String[] {"wonder-ven", "awdld"}) {
            write(new File(kernel, f), "#!/bin/sh\n");
        }
        write(new File(kernel, "awdl-stack.sh"), "echo STACK_SCRIPT_BEGIN\necho \"$1\" >> '" + root + "/calls'\n"
                + "case \"$1\" in\n"
                + "  stop) rc=" + stopRc + " ;;\n"
                + "  boot) rc=" + bootRc + "; echo '" + bootReceipt.replace("BOOT", boot) + "' > '" + files + "/stack-state' ;;\n"
                + "esac\n"
                + "case $rc in\n"
                + "  23) echo \"STACK_BUSY $1 refused after 30s: another stack operation is running (holder=9 wake)\" ;;\n"
                + "  27) echo 'DRIVER_BUSY frames still with the firmware (opairshare_bridge_pending=3); the stop was not attempted, nothing changed' ;;\n"
                + "  26) echo 'stack failed boot=" + boot + " rc=26 stage=driver-stop detail=the driver'\"'\"'s stop failed: x (retry possible)' > '"
                + files + "/stack-state' ;;\n"
                + "esac\nexit $rc\n");
        File su = new File(bin, "su");
        write(su, "#!/bin/sh\n[ \"$1\" = -c ] || exit 1\nexec /bin/sh -c \"$2\"\n");
        java.lang.reflect.Field cached = Su.class.getDeclaredField("cachedSuBin");
        cached.setAccessible(true);
        cached.set(null, su.getPath());
        return new WifiCountryApplyTest.TestContext(files);
    }

    private String calls() throws IOException {
        File f = new File(root, "calls");
        return f.isFile() ? read(f).trim().replace('\n', ' ') : "";
    }

    /** Both steps are the page's own: DriverSetup's stop, and its install (the same command and answer). */
    private SixGhz.Reload reload(WifiCountryApplyTest.TestContext ctx) {
        return SixGhz.reload(ctx, () -> DriverSetup.run("stop", ctx), () -> DriverSetup.run("boot 'Air'", ctx));
    }

    @Test
    public void aReloadStopsThenInstallsAndSaysSo() throws Exception {
        WifiCountryApplyTest.TestContext ctx = reloadPhone(0, 0,
                "stack up boot=BOOT iface=wonder0 freq=5745 ll=none wifi=1 daemon=1 tun=up");
        SixGhz.Reload r = reload(ctx);
        assertTrue(r.said, r.done);
        assertEquals("stop boot", calls());
        assertEquals("The driver was reloaded", r.said);
    }

    /** A stop that does not go through: nothing is installed after it, and the refusal is said as what it is. */
    @Test
    public void aRefusedStopIsSaidAsWhatItIsAndInstallsNothing() throws Exception {
        String later = "(the 6 GHz setting is saved and applies the next time the driver is installed)";
        WifiCountryApplyTest.TestContext ctx = reloadPhone(27, 0, "x");
        SixGhz.Reload r = reload(ctx);
        assertFalse(r.done);
        assertEquals("stop", calls());
        assertEquals("Data is still being sent; try again in a moment " + later, r.said);
        tearDown();
        setUp();
        ctx = reloadPhone(23, 0, "x");
        r = reload(ctx);
        assertTrue(r.said, r.said.startsWith("Another driver operation (install, uninstall, sleep, or wake) is in progress")
                && r.said.endsWith(later));
        assertEquals("stop", calls());
        tearDown();
        setUp();
        ctx = reloadPhone(26, 0, "x");
        r = reload(ctx);
        assertTrue(r.said, r.said.startsWith("The driver has not finished stopping: tap Uninstall on this page"));
        assertEquals("stop", calls());
    }

    /** The stop went through and the install did not: the install's own sentence. */
    @Test
    public void aFailedInstallAfterTheStopSaysTheInstallsSentence() throws Exception {
        WifiCountryApplyTest.TestContext ctx = reloadPhone(0, 16,
                "stack failed boot=BOOT rc=16 stage=driver-swap detail=wonder.ko loaded but registered no wiphy");
        SixGhz.Reload r = reload(ctx);
        assertFalse(r.done);
        assertEquals("stop boot", calls());
        assertTrue(r.said, r.said.startsWith("Install failed: Driver swap failed (rc=16"));
    }

    private static void write(File f, String text) throws IOException {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        assertTrue(f.setExecutable(true));
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
