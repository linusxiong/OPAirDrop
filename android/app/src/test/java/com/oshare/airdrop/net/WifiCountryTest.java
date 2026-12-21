package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.L10n;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The country code's pure parts, read only: the script's status line, its sentence and the diagnostics' line. */
public class WifiCountryTest {

    @Before
    public void english() {
        L10n.setOverride(L10n.Lang.EN);
    }

    @After
    public void back() {
        L10n.setOverride(L10n.Lang.ZH_CN);
    }

    private static WifiCountry.Status st(String fields) {
        return WifiCountry.Status.parse("country " + fields + " boot=4f1c at=1766150216");
    }

    @Test
    public void theScriptsLineIsRead() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=system ours=- six_ghz=59"
                + " six_ghz_noir=59 six_ghz_listed=59 awdl_5745=ok step=status sta6=inactive");
        assertEquals("US", s.effective);
        assertEquals("system", s.source);
        assertEquals(59, s.sixGhz);
        assertEquals(59, s.sixGhzNoIr);
        assertEquals("ok", s.awdl5745);
        assertEquals("status", s.step);
        assertEquals("4f1c", s.boot);
        assertEquals(1766150216L, s.at);
        assertEquals("inactive", s.sta6);
        assertNull(WifiCountry.Status.parse("COUNTRY_CLEARED step=framework"));
        assertNull(WifiCountry.Status.parse(null));
        assertNull(WifiCountry.Status.parse("stack up boot=4f1c"));
        // Fields it does not know, or missing ones, do not break it.
        s = WifiCountry.Status.parse("country effective=CN newfield=1");
        assertEquals(0, s.sixGhz);
        assertEquals("system", s.source);
        assertEquals("?", s.awdl5745);
        assertEquals("none", s.sta6);
    }

    /** A status of another boot is not the current one. */
    @Test
    public void aStatusOfAnotherBootIsNotCurrent() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=system ours=- awdl_5745=ok step=status");
        assertEquals(s, WifiCountry.current(s, "4f1c"));
        assertEquals(s, WifiCountry.current(s, "4F1C"));
        assertNull(WifiCountry.current(s, "9999"));
        assertNull(WifiCountry.current(s, ""));
        assertNull(WifiCountry.current(null, "4f1c"));
        assertNull(WifiCountry.current(WifiCountry.Status.parse("country effective=US"), "4f1c"));
    }

    /** The page asks the script again when there is none of this boot, or it is a minute old. */
    @Test
    public void aStatusIsReadAgainOnceAMinuteOld() {
        WifiCountry.Status s = st("effective=US awdl_5745=ok");
        assertFalse(WifiCountry.stale(s, 1766150216L + 60));
        assertTrue(WifiCountry.stale(s, 1766150216L + 61));
        assertTrue(WifiCountry.stale(null, 1766150216L));
        assertTrue(WifiCountry.stale(WifiCountry.Status.parse("country effective=US boot=4f1c"), 1766150216L));
    }

    /**
     * The page's line says plainly when AirDrop's channel 149 is not usable under the code in
     * effect -- whoever set it -- since AirDrop cannot work then; and that it is usable when it is.
     */
    @Test
    public void theLineSaysWhenAirDropsChannelIsNotUsable() {
        WifiCountry.Status jp = st("effective=JP framework=JP driver=JP source=system awdl_5745=disabled step=status");
        assertFalse(jp.airdropChannelUsable());
        assertEquals("Country JP: AirDrop's channel 149 (5745 MHz) is disabled under this code, so AirDrop cannot work",
                jp.sentence());
        WifiCountry.Status noir = st("effective=XX awdl_5745=noir step=status");
        assertFalse(noir.airdropChannelUsable());
        assertEquals("Country XX: AirDrop's channel 149 (5745 MHz) is passive-only (no-IR) under this code, so AirDrop cannot work",
                noir.sentence());
        WifiCountry.Status us = st("effective=US awdl_5745=ok six_ghz=24 six_ghz_listed=59 step=status");
        assertTrue(us.airdropChannelUsable());
        assertEquals("Country US: AirDrop's channel 149 (5745 MHz) is usable", us.sentence());
        WifiCountry.Status unknown = st("effective=US awdl_5745=? step=status");
        assertFalse(unknown.airdropChannelUsable());
        assertEquals("Country US (whether AirDrop's channel 149 is usable is unknown)", unknown.sentence());
        // Nothing about setting a code, or about the 6 GHz band: neither is this app's.
        for (WifiCountry.Status s : new WifiCountry.Status[] {jp, noir, us, unknown}) {
            assertFalse(s.sentence(), s.sentence().contains("6 GHz") || s.sentence().contains("set"));
        }
    }

    /** The exported bundle has the codes; an automatic report never does. */
    @Test
    public void theReportsCountryLineHasNoCode() {
        WifiCountry.Status s = st("effective=US framework=US driver=US source=system ours=- six_ghz=24"
                + " six_ghz_noir=24 six_ghz_listed=59 awdl_5745=ok step=status");
        String report = WifiCountry.diagnosticsLine(s, true);
        assertEquals("source=system six_ghz=24/59 (no-IR 24) awdl_5745=ok step=status", report);
        assertFalse(report, report.contains("US"));
        String bundle = WifiCountry.diagnosticsLine(s, false);
        assertTrue(bundle, bundle.startsWith("effective=US framework=US driver=US source=system"));
        assertEquals("status=none-this-boot", WifiCountry.diagnosticsLine(null, true));
        // A test build's own code, still in this boot: said as such, still no code.
        WifiCountry.Status ours = st("effective=JP framework=JP driver=JP source=ours ours=JP six_ghz=0"
                + " six_ghz_noir=0 six_ghz_listed=59 awdl_5745=disabled step=diag");
        report = WifiCountry.diagnosticsLine(ours, true);
        assertTrue(report, report.startsWith("source=ours ") && report.contains("awdl_5745=disabled"));
        assertFalse(report, report.contains("JP"));
    }

    /** The page's line when there is no status of this boot: why, never "Reading…" for good. */
    @Test
    public void withoutAStatusThePageSaysWhy() {
        assertFalse(WifiCountry.mayReadThroughSu(false, false));
        assertFalse(WifiCountry.mayReadThroughSu(true, false));
        assertTrue(WifiCountry.mayReadThroughSu(true, true));
        assertEquals("The country code is read once root access is known", WifiCountry.pageLine(null, false, false, ""));
        assertEquals("Without root access the country code cannot be read", WifiCountry.pageLine(null, true, false, ""));
        assertEquals("Could not read the country code: no answer", WifiCountry.pageLine(null, true, true, "no answer"));
        assertEquals("Reading…", WifiCountry.pageLine(null, true, true, ""));
        WifiCountry.Status us = st("effective=US awdl_5745=ok step=status");
        assertEquals(us.sentence(), WifiCountry.pageLine(us, false, false, "no answer"));
    }

    @Test
    public void everyLanguageHasTheWords() {
        WifiCountry.Status jp = st("effective=JP awdl_5745=disabled step=status");
        WifiCountry.Status us = st("effective=US awdl_5745=ok step=status");
        String en = jp.sentence();
        for (L10n.Lang lang : new L10n.Lang[] {L10n.Lang.ZH_CN, L10n.Lang.ZH_HANT, L10n.Lang.JA, L10n.Lang.KO}) {
            L10n.setOverride(lang);
            String s = jp.sentence();
            assertTrue(lang + ": " + s, s.contains("JP") && s.contains("149") && s.contains("5745") && !s.equals(en));
            assertTrue(lang + ": " + us.sentence(), us.sentence().contains("US") && us.sentence().contains("149"));
        }
    }
}
