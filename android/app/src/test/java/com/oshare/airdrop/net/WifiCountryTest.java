package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.L10n;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The country-code setting's pure parts: the code, the gate, the script's status line and its words. */
public class WifiCountryTest {

    @Before
    public void english() {
        L10n.setOverride(L10n.Lang.EN);
    }

    @After
    public void back() {
        L10n.setOverride(L10n.Lang.ZH_CN);
    }

    @Test
    public void aCodeIsTwoLettersUpperCased() {
        assertEquals("US", WifiCountry.normalize("US"));
        assertEquals("US", WifiCountry.normalize(" us "));
        assertEquals("DE", WifiCountry.normalize("de"));
        for (String bad : new String[] {"", "U", "USA", "U1", "00", "1A", "Ü S", "u-s", null}) {
            assertNull(String.valueOf(bad), WifiCountry.normalize(bad));
        }
    }

    @Test
    /** The refusal's words (the gate itself is WifiCountry.apply's first line). */
    public void theRefusalNamesTheTransferBeforeTheStack() {
        assertNull(WifiCountry.refusal(false, false));
        assertTrue(WifiCountry.refusal(true, false).contains("transfer"));
        assertTrue(WifiCountry.refusal(false, true).contains("driver"));
        assertTrue(WifiCountry.refusal(true, true).contains("transfer"));
    }

    private static WifiCountry.Status st(String fields) {
        return WifiCountry.Status.parse("country " + fields + " boot=4f1c at=1766150216");
    }

    @Test
    public void theScriptsLineIsRead() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=ours ours=US six_ghz=59"
                + " six_ghz_noir=59 six_ghz_listed=59 awdl_5745=ok step=applied");
        assertEquals("US", s.effective);
        assertEquals("ours", s.source);
        assertEquals(59, s.sixGhz);
        assertEquals(59, s.sixGhzNoIr);
        assertEquals("ok", s.awdl5745);
        assertEquals("applied", s.step);
        assertTrue(s.holds("US", "4f1c"));
        assertFalse(s.holds("US", "9999"));
        assertFalse(s.holds("DE", "4f1c"));
        assertNull(WifiCountry.Status.parse("COUNTRY_SET step=framework"));
        assertNull(WifiCountry.Status.parse(null));
        assertNull(WifiCountry.Status.parse("stack up boot=4f1c"));
        // Fields it does not know, or missing ones, do not break it.
        s = WifiCountry.Status.parse("country effective=CN newfield=1");
        assertEquals(0, s.sixGhz);
        assertEquals("system", s.source);
    }

    /** A code the driver does not have yet, or one that disables 5745, is not "in effect": apply again. */
    @Test
    public void onlyACodeTheDriverHasAndAirDropCanUseHolds() {
        String boot = "4f1c";
        assertTrue(st("effective=US framework=US driver=US source=ours ours=US awdl_5745=ok step=applied")
                .holds("US", boot));
        // Framework-only at set time (Wi-Fi off): checked again when Wi-Fi comes on.
        assertFalse(st("effective=CN framework=JP driver=CN source=ours ours=JP awdl_5745=ok step=framework-only")
                .holds("JP", boot));
        // The driver has it, and it disables AirDrop's channel: apply again, which undoes it.
        assertFalse(st("effective=JP framework=JP driver=JP source=ours ours=JP awdl_5745=disabled step=diag")
                .holds("JP", boot));
        // The script undid it (rc 31): the choice goes back to the system's code, so no re-apply
        // sets it again; other answers keep the choice.
        assertEquals("", WifiCountry.choiceAfter("JP", 31));
        assertEquals("US", WifiCountry.choiceAfter("US", 0));
        assertEquals("US", WifiCountry.choiceAfter("US", 30));
        assertEquals("US", WifiCountry.choiceAfter("US", 23));
    }

    /** The reviewer's case: a code the script undid (rc 31) is not set again at an app start, a boot or a stop. */
    @Test
    public void aCodeTheScriptUndidIsNotSetAgainByAnyReapply() {
        String after31 = WifiCountry.choiceAfter("JP", 31);
        WifiCountry.Status undone = st("effective=CN framework=CN driver=CN source=system ours=- awdl_5745=ok"
                + " step=refused-awdl-channel");
        // app start (not forced), driver boot / rebind / stop (forced): nothing, each time.
        assertNull(WifiCountry.reapplyAction(after31, false, undone, "4f1c", false));
        assertNull(WifiCountry.reapplyAction(after31, false, undone, "4f1c", true));
        assertNull(WifiCountry.reapplyAction(after31, false, null, "4f1c", true));
        // A chosen code: set when it does not hold, kept when it does, always after a swap.
        WifiCountry.Status us = st("effective=US framework=US driver=US source=ours ours=US awdl_5745=ok step=applied");
        assertNull(WifiCountry.reapplyAction("US", false, us, "4f1c", false));
        assertEquals("US", WifiCountry.reapplyAction("US", false, us, "4f1c", true));
        assertEquals("US", WifiCountry.reapplyAction("US", false, null, "4f1c", false));
        // Following the system with a clear owed: the one clear.
        assertEquals("", WifiCountry.reapplyAction("", true, null, "4f1c", false));
    }

    /** Following the system runs nothing unless this app set a code or owes a clear. */
    @Test
    public void followingTheSystemTouchesNothingThatIsNotOurs() {
        assertFalse(WifiCountry.touchesPhone("", "", false));
        assertTrue(WifiCountry.touchesPhone("", "US", false));
        assertTrue(WifiCountry.touchesPhone("", "", true));
        assertTrue(WifiCountry.touchesPhone("US", "", false));
    }

    /** A status of another boot is not the current one. */
    @Test
    public void aStatusOfAnotherBootIsNotCurrent() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=ours ours=US awdl_5745=ok step=applied");
        assertEquals(s, WifiCountry.current(s, "4f1c"));
        assertEquals(s, WifiCountry.current(s, "4F1C"));
        assertNull(WifiCountry.current(s, "9999"));
        assertNull(WifiCountry.current(s, ""));
        assertNull(WifiCountry.current(null, "4f1c"));
        assertNull(WifiCountry.current(WifiCountry.Status.parse("country effective=US"), "4f1c"));
    }

    /** The exported bundle has the codes; an automatic report never does. */
    @Test
    public void theReportsCountryLineHasNoCode() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=ours ours=US six_ghz=24"
                + " six_ghz_noir=24 six_ghz_listed=59 awdl_5745=ok step=applied");
        String report = WifiCountry.diagnosticsLine("US", s, true);
        assertEquals("set_by_app=yes six_ghz=24/59 (no-IR 24) awdl_5745=ok step=applied", report);
        assertFalse(report, report.contains("US"));
        String bundle = WifiCountry.diagnosticsLine("US", s, false);
        assertTrue(bundle, bundle.startsWith("setting=US effective=US framework=US driver=US source=ours"));
        assertEquals("set_by_app=no status=none-this-boot", WifiCountry.diagnosticsLine("", null, true));
        // Following the system, the system on US: still no code in a report.
        WifiCountry.Status sys = st("effective=US framework=US driver=US source=system ours=- six_ghz=24"
                + " six_ghz_noir=24 six_ghz_listed=59 awdl_5745=ok step=status");
        assertFalse(WifiCountry.diagnosticsLine("", sys, true).contains("US"));
    }

    @Test
    public void theWordsSayWhat6GhzReallyIs() {
        assertEquals("Country US (set by this app); 59 6 GHz channels usable",
                st("effective=US framework=US driver=US source=ours ours=US six_ghz=59 six_ghz_noir=59"
                        + " six_ghz_listed=59 awdl_5745=ok step=applied").sentence("US"));
        // The code took, the driver gives no 6 GHz at all: said, not passed off as success.
        assertEquals("Country is US, but the driver exposes no 6 GHz channel (limited by firmware or board data)",
                st("effective=US framework=US driver=US source=ours ours=US six_ghz=0 six_ghz_noir=0"
                        + " six_ghz_listed=0 awdl_5745=ok step=applied").sentence("US"));
        assertEquals("Country is US, but the driver keeps all 59 6 GHz channels disabled (limited by firmware or board data)",
                st("effective=US framework=US driver=US source=ours ours=US six_ghz=0 six_ghz_noir=0"
                        + " six_ghz_listed=59 awdl_5745=ok step=applied").sentence("US"));
        assertEquals("The system has US; the driver still has CN (takes effect once Wi-Fi is on)",
                st("effective=CN framework=US driver=CN source=ours ours=US six_ghz=0 six_ghz_noir=0"
                        + " six_ghz_listed=59 awdl_5745=ok step=framework-only").sentence("US"));
        assertTrue(st("effective=CN framework=CN driver=CN source=system ours=- six_ghz=0 six_ghz_noir=0"
                + " six_ghz_listed=59 awdl_5745=ok step=framework-refused").sentence("US")
                .startsWith("The system refused to change the country code"));
        assertTrue(st("effective=CN framework=CN driver=CN source=system ours=- six_ghz=0 six_ghz_noir=0"
                + " six_ghz_listed=59 awdl_5745=ok step=refused-awdl-channel").sentence("JP")
                .startsWith("AirDrop's channel 149 (5745 MHz) is not allowed"));
        // Following the system: what the system has.
        assertEquals("Country CN (system); no 6 GHz channel",
                st("effective=CN framework=CN driver=CN source=system ours=- six_ghz=0 six_ghz_noir=0"
                        + " six_ghz_listed=59 awdl_5745=ok step=cleared").sentence(""));
        assertEquals("Country US (system); 24 6 GHz channels usable",
                st("effective=US framework=US driver=US source=system ours=- six_ghz=24 six_ghz_noir=24"
                        + " six_ghz_listed=59 awdl_5745=ok step=status").sentence(""));
    }

    @Test
    public void everyLanguageHasTheWords() {
        WifiCountry.Status none = st("effective=US framework=US driver=US source=ours ours=US six_ghz=0"
                + " six_ghz_noir=0 six_ghz_listed=0 awdl_5745=ok step=applied");
        for (L10n.Lang lang : new L10n.Lang[] {L10n.Lang.ZH_CN, L10n.Lang.ZH_HANT, L10n.Lang.JA, L10n.Lang.KO}) {
            L10n.setOverride(lang);
            String s = none.sentence("US");
            assertTrue(lang + ": " + s, s.contains("US") && s.contains("6") && !s.startsWith("Country is"));
        }
    }
}
