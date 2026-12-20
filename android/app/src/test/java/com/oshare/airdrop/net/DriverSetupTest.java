package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.L10n;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

public class DriverSetupTest {

    @Before
    public void pinLocale() {
        L10n.setOverride(L10n.Lang.ZH_CN);
    }

    @After
    public void clearLocale() {
        L10n.clearOverride();
    }

    @Test
    public void parseManifestHandlesValidCommentsAndRejectsTraversal() {
        String raw = "# generated manifest\n"
                + "\n"
                + "aaaa1111  wonder.ko\n"
                + "bbbb2222 qca_cld3_peach_v2.ko\n"
                + "cccc3333 ../evil.sh\n"
                + "dddd4444 sub/dir.ko\n"
                + "malformed_line_without_space\n"
                + "eeee5555  awdld\n";
        Map<String, String> parsed = DriverSetup.parseManifest(raw);
        assertEquals(3, parsed.size());
        assertEquals("aaaa1111", parsed.get("wonder.ko"));
        assertEquals("bbbb2222", parsed.get("qca_cld3_peach_v2.ko"));
        assertEquals("eeee5555", parsed.get("awdld"));
    }

    @Test
    public void noDriverUpdateIsOfferedAfterAnUninstall() {
        java.util.Set<String> targets = new java.util.HashSet<>(Arrays.asList("q1:w1", "q2:w2"));
        assertFalse(DriverSetup.updateAvailable(true, false, targets, "q1:w1"));
        assertTrue(DriverSetup.updateAvailable(true, false, targets, "q0:w0"));
        assertTrue(DriverSetup.updateAvailable(true, false, targets, null));
        // The page's uninstall: the receipt still says up and the fingerprint is gone.
        assertFalse(DriverSetup.updateAvailable(true, true, targets, null));
        assertFalse(DriverSetup.updateAvailable(false, false, targets, null));
        assertFalse(DriverSetup.updateAvailable(true, false, Collections.emptySet(), null));
    }

    /** Seen on the 15T after updating over 1.0.7.1: the removed op15-kmi6a17 pack's env stayed. */
    @Test
    public void aPackThisBuildNoLongerShipsIsRemoved() {
        Map<String, String> manifest = DriverSetup.parseManifest("a  pack-canoe.env\nb  qca_cld3_peach_v2.canoe.ko\n"
                + "c  awdl-stack.sh\nd  pack-symbols.txt\n");
        String[] present = {"pack-canoe.env", "pack-op15-kmi6a17.env", "qca_cld3_peach_v2.canoe.ko",
                "qca_cld3_peach_v2.op15-kmi6a17.ko", "awdl-stack.sh", "pack-symbols.txt", "state", "link-freq",
                "wonder-ven", "SHA256SUMS"};
        assertEquals(Arrays.asList("pack-op15-kmi6a17.env", "qca_cld3_peach_v2.op15-kmi6a17.ko"),
                DriverSetup.unshippedFiles(present, manifest));
        assertTrue(DriverSetup.unshippedFiles(null, manifest).isEmpty());
    }

    @Test
    public void detectRootFailureDistinguishesMarkerFromDenied() {
        assertEquals("", DriverSetup.detectRootFailure(0, Collections.emptyList()));
        assertEquals("", DriverSetup.detectRootFailure(
                21, Arrays.asList("STACK_SCRIPT_BEGIN", "PREFLIGHT_FAIL vermagic")));
        assertTrue(DriverSetup.detectRootFailure(1, Collections.emptyList())
                .contains("Root 授权未通过或已失效"));
        String denied = DriverSetup.detectRootFailure(
                13, Collections.singletonList("Permission denied"));
        assertTrue(denied.contains("Permission denied"));
    }

    @Test
    public void detectStackBusyOnlyForLockRefusal() {
        assertEquals("", DriverSetup.detectStackBusy(0, Collections.emptyList()));
        // 23 但没有 STACK_BUSY 行：不是锁拒绝，不冒充。
        assertEquals("", DriverSetup.detectStackBusy(
                DriverSetup.STACK_BUSY_RC, Collections.singletonList("STACK_SCRIPT_BEGIN")));
        String busy = DriverSetup.detectStackBusy(DriverSetup.STACK_BUSY_RC, Arrays.asList(
                "STACK_SCRIPT_BEGIN",
                "STACK_BUSY boot refused after 30s: another stack operation is running (holder=4242 wake)"));
        assertTrue(busy.contains("正在进行"));
    }

    @Test
    public void parsePowerSeqReadsSecondFieldOfEveryPowerLine() {
        assertEquals(12L, DriverSetup.parsePowerSeq("wake 12"));
        assertEquals(12L, DriverSetup.parsePowerSeq("awake 12\n"));
        assertEquals(1765500000123L,
                DriverSetup.parsePowerSeq("failed 1765500000123 wake-iface rc=23"));
        assertEquals(0L, DriverSetup.parsePowerSeq("awake 0"));
        assertEquals(0L, DriverSetup.parsePowerSeq(""));
        assertEquals(0L, DriverSetup.parsePowerSeq(null));
        assertEquals(0L, DriverSetup.parsePowerSeq("working"));
        assertEquals(0L, DriverSetup.parsePowerSeq("wake soon"));
    }

    /** awdld's `failed <seq> <entry> rc=<n>`: 26 is answered as a failed stop, without su; the rest fall back. */
    @Test
    public void theDaemonsFailureLineNamesTheScriptsStatus() {
        assertEquals(DriverSetup.DRIVER_STOP_RC, DriverSetup.ctlFailureCode("failed 1765500000123 wake-iface rc=26"));
        assertEquals(27, DriverSetup.ctlFailureCode("failed 12 sleep-iface rc=27"));
        assertEquals(-1, DriverSetup.ctlFailureCode("failed 12 wake-iface spawn: No such file or directory"));
        assertEquals(-1, DriverSetup.ctlFailureCode("failed 12 Network is down (os error 100)"));
        assertEquals(-1, DriverSetup.ctlFailureCode(null));
    }

    @Test
    public void commandBuildsPrivateDirExecutionWithLegacyMigration() {
        String cmd = DriverSetup.command("/data/user/0/com.oshare.airdrop/files/kernel", "boot 'Air'");
        assertTrue(cmd.contains("D='/data/user/0/com.oshare.airdrop/files/kernel'"));
        assertTrue(cmd.contains("L='/data/local/tmp/opairdrop'"));
        assertTrue(cmd.contains("BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" boot 'Air'"));
        assertFalse(cmd.contains("sha256sum -c"));
    }

    @Test
    public void quoteStripsControlCharsAndEscapesSingleQuotes() {
        assertEquals("''", DriverSetup.quote(null));
        assertEquals("'OnePlus'\\''s 13'", DriverSetup.quote("OnePlus's\n 13\r"));
    }
}
