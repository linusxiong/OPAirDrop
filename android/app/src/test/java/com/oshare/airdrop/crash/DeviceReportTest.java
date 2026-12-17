package com.oshare.airdrop.crash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * The unsupported-SM8850 report with fakes for the store, the transport (nothing ever reaches
 * the real DSN) and the root survey.
 */
public class DeviceReportTest {

    private final Map<String, String> prefs = new HashMap<>();
    private final List<String> sent = new ArrayList<>();
    private boolean serverTakesIt = true;
    private int surveys;

    private final DeviceReport.Store store = new DeviceReport.Store() {
        @Override
        public String get(String key) {
            return prefs.get(key);
        }

        @Override
        public void put(String key, String value) {
            prefs.put(key, value);
        }
    };

    private final DeviceReport.Transport transport = json -> {
        if (!serverTakesIt) {
            return false;
        }
        sent.add(json);
        return true;
    };

    @Before
    public void setUp() {
        DeviceReport.resetForTest();
    }

    static DeviceReport.Facts findX9Ultra() {
        DeviceReport.Facts f = new DeviceReport.Facts();
        f.manufacturer = "OPPO";
        f.brand = "OPPO";
        f.model = "PMA120";
        f.device = "OP5D55L1";
        f.build = "PMA120_16.0.10.200(CN01)";
        f.android = "16";
        f.sdk = 36;
        f.kernel = "6.12.80-android16-7-g0123456789ab-ab16999999-4k";
        f.soc = "SM8850";
        f.board = "canoe";
        f.appId = "com.oshare.airdrop.sm8850";
        f.appVersion = "1.0.7.1-sm8850";
        f.appBuild = "10701";
        f.packs = new ArrayList<>(Arrays.asList("canoe", "op15-kmi5", "op15-kmi6", "op15-kmi6a17"));
        return f;
    }

    private DeviceReport.Outcome send(DeviceReport.Facts f, String kind, boolean enabled, boolean root,
            String survey) {
        return DeviceReport.maybeSend(enabled, f, kind, "", root, () -> {
            surveys++;
            return survey;
        }, store, transport, 1_765_000_000_000L);
    }

    @Test
    public void whichDriverResultsAreReported() {
        assertEquals(DeviceReport.KIND_NO_PACK, DeviceReport.kindForFailure("", 22, "preflight"));
        assertEquals(DeviceReport.KIND_MISMATCH, DeviceReport.kindForFailure("", 21, "preflight"));
        assertEquals(DeviceReport.KIND_MISMATCH, DeviceReport.kindForFailure(null, 21, "preflight"));
        // No root, busy, reboot needed, other preflight refusals: not reported.
        assertNull(DeviceReport.kindForFailure("Root 授权未通过或已失效（exit=1）", 22, "preflight"));
        assertNull(DeviceReport.kindForFailure("另一个驱动操作正在进行", 21, "preflight"));
        assertNull(DeviceReport.kindForFailure("", 3, "precondition"));
        assertNull(DeviceReport.kindForFailure("", 22, "precondition"));
        assertNull(DeviceReport.kindForFailure("", 24, "preflight"));
        assertNull(DeviceReport.kindForFailure("", 20, "preflight"));
        assertNull(DeviceReport.kindForFailure("", 12, "driver-swap"));
    }

    /** rc=22 at install and the empty candidate list at start are one report, not two. */
    @Test
    public void noPackIsReportedOnce() {
        DeviceReport.Facts f = findX9Ultra();
        assertEquals(DeviceReport.Outcome.SENT_BASIC, send(f, DeviceReport.KIND_NO_PACK, true, false, null));
        assertEquals(DeviceReport.Outcome.DUPLICATE, send(f, DeviceReport.KIND_NO_PACK, true, false, null));
        assertEquals(1, sent.size());
        assertEquals(0, surveys);
        // Persisted: a new process (same store) does not send it again either.
        DeviceReport.resetForTest();
        assertEquals(DeviceReport.Outcome.DUPLICATE, send(f, DeviceReport.KIND_NO_PACK, true, false, null));
        assertEquals(DeviceReport.KIND_NO_PACK, DeviceReport.basicKind(f, store));
        // Another ROM build, app version or set of packs is another report.
        f.build = "PMA120_16.0.10.300(CN01)";
        assertEquals(DeviceReport.Outcome.SENT_BASIC, send(f, DeviceReport.KIND_NO_PACK, true, false, null));
        DeviceReport.Facts g = findX9Ultra();
        g.packs.add("t15-kmi6");
        assertEquals(DeviceReport.Outcome.SENT_BASIC, send(g, DeviceReport.KIND_NO_PACK, true, false, null));
        assertEquals(3, sent.size());
    }

    @Test
    public void theSwitchOffCollectsAndSendsNothing() throws Exception {
        assertEquals(DeviceReport.Outcome.OFF,
                send(findX9Ultra(), DeviceReport.KIND_NO_PACK, false, true, survey(sampleTable())));
        assertEquals(0, surveys);
        assertTrue(sent.isEmpty());
        assertTrue(prefs.isEmpty());
    }

    /** canoe but SM8845 (OnePlus 15R, Ace 6T, realme Neo 8): reported, under its own SoC. */
    @Test
    public void anSm8845OnCanoeIsReportedUnderItsOwnSoc() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        f.model = "CPH2769";
        f.soc = "SM8845";
        assertTrue(DeviceReport.inScope(f));
        assertEquals(DeviceReport.Outcome.SENT_FULL, send(f, DeviceReport.KIND_NO_PACK, true, true, survey(sampleTable())));
        String json = sent.get(0);
        assertTrue(json, json.contains("unsupported SM8845 phone: CPH2769"));
        assertFalse(json, json.contains("SM8850"));
        assertTrue(json, json.contains("\"soc\":\"SM8845\""));
        f.soc = "";
        assertEquals("canoe", DeviceReport.socOf(f));
    }

    @Test
    public void anotherSocIsNotReported() {
        DeviceReport.Facts f = findX9Ultra();
        f.soc = "SM8750";
        f.board = "sun";
        assertEquals(DeviceReport.Outcome.OUT_OF_SCOPE, send(f, DeviceReport.KIND_NO_PACK, true, true, "x"));
        assertEquals(0, surveys);
        assertTrue(sent.isEmpty());
        // Either name is enough to be in scope.
        f.board = "canoe";
        assertTrue(DeviceReport.inScope(f));
        f.board = "";
        f.soc = "SM8850P";
        assertTrue(DeviceReport.inScope(f));
    }

    @Test
    public void withoutRootBasicThenFullOnceRootIsThere() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        String survey = survey(sampleTable());
        assertEquals(DeviceReport.Outcome.SENT_BASIC, send(f, DeviceReport.KIND_NO_PACK, true, false, survey));
        assertEquals("no su without a grant", 0, surveys);
        String basic = sent.get(0);
        assertTrue(basic, basic.contains("\"abi_table\":\"missing\""));
        assertTrue(basic, basic.contains("\"abi_table\":\"missing (no root)\""));
        assertTrue(basic, basic.contains("\"report\":\"basic\""));
        assertFalse(basic, basic.contains("\"survey_1\""));

        assertEquals(DeviceReport.Outcome.SENT_FULL, send(f, DeviceReport.KIND_NO_PACK, true, true, survey));
        assertEquals(1, surveys);
        String full = sent.get(1);
        assertTrue(full, full.contains("\"abi_table\":\"present\""));
        assertTrue(full, full.contains("\"abi_table_1\":\"ABIDUMP 1 "));
        assertEquals(DeviceReport.Outcome.DUPLICATE, send(f, DeviceReport.KIND_NO_PACK, true, true, survey));
        assertEquals("a sent full report needs no second survey", 1, surveys);
        assertEquals(2, sent.size());
    }

    @Test
    public void aFailedUploadIsNotCountedAsSent() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        serverTakesIt = false;
        assertEquals(DeviceReport.Outcome.FAILED, send(f, DeviceReport.KIND_MISMATCH, true, true, survey(sampleTable())));
        assertTrue(prefs.isEmpty());
        serverTakesIt = true;
        assertEquals(DeviceReport.Outcome.SENT_FULL, send(f, DeviceReport.KIND_MISMATCH, true, true, survey(sampleTable())));
        assertEquals(1, sent.size());
    }

    @Test
    public void aSurveyWithoutTableIsBasicAndNotRetriedInTheSameProcess() {
        DeviceReport.Facts f = findX9Ultra();
        String noTable = "SURVEY 1\nSURVEY wifi pci=17cb:110e\nABIDUMP missing no awdld or pack-symbols.txt\nSURVEY end\n";
        assertEquals(DeviceReport.Outcome.SENT_BASIC, send(f, DeviceReport.KIND_NO_PACK, true, true, noTable));
        assertEquals(DeviceReport.Outcome.DUPLICATE, send(f, DeviceReport.KIND_NO_PACK, true, true, noTable));
        assertEquals(1, surveys);
        assertEquals(1, sent.size());
    }

    /** The full event: what is in it, what is not, and that the table survives chunking byte for byte. */
    @Test
    @SuppressWarnings("unchecked")
    public void theFullPayloadCarriesTheTableIntactAndNothingElse() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        f.candidates = "";
        String table = sampleTable();
        String survey = survey(table);
        assertEquals(table, DeviceReport.abiTable(survey));
        assertEquals("the table goes through Scrub untouched", table, Scrub.full(table));
        CrashEvent event = DeviceReport.build(f, DeviceReport.KIND_NO_PACK,
                "receipt: stack failed boot=a1b2c3d4 rc=22 stage=preflight detail=no driver pack for this phone:"
                        + " board=canoe soc=SM8850 model=PMA120 kernel=" + f.kernel,
                survey, table, 1_765_000_000_000L);
        String json = event.toJson();
        assertEquals("device-unsupported", event.tagValue("fault"));
        assertEquals("no-pack", event.tagValue("unsupported"));
        assertEquals("full", event.tagValue("report"));
        assertEquals("android16-7", event.tagValue("kmi"));
        assertEquals(f.build, event.tagValue("rom"));
        assertEquals(f.kernel, event.tagValue("kernel"));
        assertEquals(Arrays.asList("device-unsupported", "PMA120", "android16-7", "no-pack"),
                event.field("fingerprint"));
        assertEquals("warning", event.field("level"));
        assertNull("no breadcrumbs", event.field("breadcrumbs"));
        assertNull("no app log", event.extra("app_log"));
        assertNull("no collected context", event.extra("context_collected"));
        String device = (String) event.extra("device");
        assertTrue(device.contains("model=PMA120"));
        assertTrue(device.contains("build=" + f.build));
        assertTrue(device.contains("kernel=" + f.kernel));
        assertTrue(device.contains("soc=SM8850 board=canoe"));
        assertTrue(((String) event.extra("survey_1")).contains("driver_version=5.2.1.144V"));
        assertFalse("the table is not in the survey part", ((String) event.extra("survey_1")).contains("ABIDUMP 1 "));
        assertTrue(((String) event.extra("receipt")).contains("no driver pack for this phone"));
        // Reassembled in order, the chunks are the table exactly; none is over the cap.
        StringBuilder joined = new StringBuilder();
        int n = 0;
        while (event.extra("abi_table_" + (n + 1)) != null) {
            String chunk = (String) event.extra("abi_table_" + (++n));
            assertTrue(chunk.length() <= DeviceReport.CHUNK);
            joined.append(chunk);
        }
        assertTrue("split over several extras, not cut", n >= 2);
        assertEquals(table, joined.toString());
        // No identifier of the phone or its owner.
        for (String banned : new String[] {"serial", "imei", "ssid", "android_id", "user"}) {
            assertFalse(banned, json.toLowerCase(Locale.ROOT).contains("\"" + banned));
        }

        // The sample for the record, and the maintainer's checker on it when python3 is here.
        File out = new File("build/device-report-sample.json");
        Files.write(out.toPath(), json.getBytes(StandardCharsets.UTF_8));
        System.out.println("device report sample: " + out.getAbsolutePath() + " " + json.length()
                + " chars, " + json.getBytes(StandardCharsets.UTF_8).length + " bytes, abi_table in " + n
                + " extras, gzip " + Sentry.gzip(json.getBytes(StandardCharsets.UTF_8)).length + " bytes");
        File checker = new File("../../tools/abi-check.py");
        if (checker.isFile() && onPath("python3")) {
            Process p = new ProcessBuilder("python3", checker.getPath(), out.getPath())
                    .redirectErrorStream(true).start();
            String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int rc = p.waitFor();
            assertEquals(said, 0, rc);
            assertFalse(said, said.contains("truncated or altered"));
            assertTrue(said, said.contains("fits:"));
        }
    }

    // ------------------------------------------------------------------ tap-free check at start

    static String fitSurvey(String table, String... packs) throws Exception {
        StringBuilder s = new StringBuilder("SURVEY 1\nSURVEY wifi pci=17cb:110e loaded_qca=qca_cld3_peach_v2 ours=no"
                + " stock_qca=qca_cld3_peach_v2.ko driver_version=5.2.1.144V vermagic=x factory_wonder=yes"
                + " wonder_hook=exported\n");
        for (String p : packs) {
            s.append(p).append('\n');
        }
        return s.append(table).append("SURVEY end\n").toString();
    }

    private DeviceReport.Fit atStart(DeviceReport.Facts f, boolean enabled, boolean root, boolean ours,
            String survey) {
        return DeviceReport.checkFitAtStart(enabled, f, root, ours, () -> {
            surveys++;
            return survey;
        }, store, transport, 1_765_000_000_000L);
    }

    @Test
    public void theFitOfASurveyIsJudgedOnThisPhonesCandidatesOnly() throws Exception {
        String t = sampleTable();
        assertEquals(DeviceReport.Fit.MISMATCH, DeviceReport.fitOf(fitSurvey(t,
                "SURVEY pack op15-kmi6 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=fail",
                "SURVEY pack op15-kmi6a17 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=noverdict",
                "SURVEY pack canoe tier=other-kernel kernel=6.12.*-android16-5* driver_version=- verdict=ok")));
        assertEquals(DeviceReport.Fit.FITS, DeviceReport.fitOf(fitSurvey(t,
                "SURVEY pack op15-kmi6 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=fail",
                "SURVEY pack op15-kmi6a17 tier=named kernel=6.12.*-android16-6* driver_version=- verdict=ok")));
        assertEquals("no candidate lines", DeviceReport.Fit.UNKNOWN, DeviceReport.fitOf(fitSurvey(t,
                "SURVEY pack canoe tier=other-kernel kernel=6.12.*-android16-5* driver_version=- verdict=fail")));
        assertEquals("our own driver in the kernel", DeviceReport.Fit.UNKNOWN, DeviceReport.fitOf(fitSurvey(t,
                "SURVEY pack x tier=compat kernel=* driver_version=- verdict=fail").replace("ours=no", "ours=yes")));
        assertEquals(DeviceReport.Fit.UNKNOWN, DeviceReport.fitOf(null));
    }

    /** No tap: root granted, our driver out of the kernel, a key not checked yet -- one survey, one report. */
    @Test
    public void candidatesThatAllFailAreReportedWithoutATap() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        f.kernel = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        String mismatch = fitSurvey(sampleTable(),
                "SURVEY pack op15-kmi6 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=fail",
                "SURVEY pack op15-kmi6a17 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=fail");
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, true, true, false, mismatch));
        assertEquals(1, surveys);
        assertEquals(1, sent.size());
        assertTrue(sent.get(0), sent.get(0).contains("\"unsupported\":\"mismatch\""));
        assertTrue(sent.get(0), sent.get(0).contains("\"report\":\"full\""));
        assertTrue(sent.get(0), sent.get(0).contains("\"kmi\":\"android16-6\""));
        // Checked for this key: no second survey, no second report.
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, true, false, mismatch));
        assertEquals(1, surveys);
        assertEquals(1, sent.size());
        // A new ROM build is a new key: asked again.
        f.build = "PMA120_16.0.10.300(CN01)";
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, true, true, false, mismatch));
        assertEquals(2, sent.size());
    }

    @Test
    public void aFittingCandidateSendsNothing() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        String fits = fitSurvey(sampleTable(),
                "SURVEY pack op15-kmi6a17 tier=compat kernel=6.12.*-android16-6* driver_version=- verdict=ok");
        assertEquals(DeviceReport.Fit.FITS, atStart(f, true, true, false, fits));
        assertTrue(sent.isEmpty());
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, true, false, fits));
        assertEquals(1, surveys);
    }

    @Test
    public void theTapFreeCheckNeedsRootOurDriverOutAndAnSm8850() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        String mismatch = fitSurvey(sampleTable(),
                "SURVEY pack op15-kmi6 tier=compat kernel=* driver_version=- verdict=fail");
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, false, false, mismatch));
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, true, true, mismatch));
        assertEquals("no su without root, none with our driver loaded", 0, surveys);
        // Our driver came up between the receipt and the survey: no verdict, not marked checked.
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, true, false, mismatch.replace("ours=no", "ours=yes")));
        assertEquals(1, surveys);
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, true, true, false, mismatch));
        assertEquals(2, surveys);
        DeviceReport.Facts other = findX9Ultra();
        other.soc = "SM8750";
        other.board = "sun";
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(other, true, true, false, mismatch));
        assertEquals(2, surveys);
        assertEquals(1, sent.size());
    }

    @Test
    public void withTheSwitchOffTheCheckStillDrivesTheChipRowButSendsNothing() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        String mismatch = fitSurvey(sampleTable(),
                "SURVEY pack op15-kmi6 tier=compat kernel=* driver_version=- verdict=fail");
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, false, true, false, mismatch));
        assertTrue(sent.isEmpty());
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, false, true, false, mismatch));
    }

    @Test
    public void aFailedUploadAtStartIsTriedAgainNextStart() throws Exception {
        DeviceReport.Facts f = findX9Ultra();
        String mismatch = fitSurvey(sampleTable(),
                "SURVEY pack op15-kmi6 tier=compat kernel=* driver_version=- verdict=fail");
        serverTakesIt = false;
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, true, true, false, mismatch));
        assertTrue(sent.isEmpty());
        serverTakesIt = true;
        assertEquals(DeviceReport.Fit.MISMATCH, atStart(f, true, true, false, mismatch));
        assertEquals(1, sent.size());
        assertEquals(2, surveys);
        assertEquals(DeviceReport.Fit.UNKNOWN, atStart(f, true, true, false, mismatch));
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * An abidump table of realistic size: the names the bundled packs import (staged by the
     * build into build/kernelAssets) when present, or 665 made-up ones, with made-up CRCs.
     */
    static String sampleTable() throws Exception {
        List<String> names = new ArrayList<>();
        File staged = new File("build/kernelAssets/kernel/pack-symbols.txt");
        if (staged.isFile()) {
            for (String line : new String(Files.readAllBytes(staged.toPath()), StandardCharsets.UTF_8).split("\n")) {
                if (!line.trim().isEmpty()) {
                    names.add(line.trim());
                }
            }
        } else {
            for (int i = 0; i < 665; i++) {
                names.add(String.format(Locale.US, "cfg80211_symbol_%03d", i));
            }
        }
        java.util.Collections.sort(names);
        StringBuilder body = new StringBuilder("ABIDUMP 1 refs=412 kallsyms=complete names=" + names.size() + "\n");
        for (int i = 0; i < names.size(); i++) {
            String status = i % 97 == 5 ? "absent" : i % 113 == 7 ? "present"
                    : String.format(Locale.US, "%08x", (names.get(i).hashCode() * 2654435761L) & 0xffffffffL);
            body.append(names.get(i)).append(' ').append(status).append('\n');
        }
        CRC32 crc = new CRC32();
        crc.update(body.toString().getBytes(StandardCharsets.UTF_8));
        return body + String.format(Locale.US, "ABIDUMP end lines=%d crc32=%08x\n", names.size(), crc.getValue());
    }

    static String survey(String table) throws Exception {
        return "SURVEY 1\n"
                + "SURVEY wifi pci=17cb:110e loaded_qca=qca_cld3_peach_v2 stock_qca=qca_cld3_kiwi_v2.ko,qca_cld3_peach_v2.ko"
                + " driver_version=5.2.1.144V vermagic=6.12.80-android16-7-o-g0123456789ab-4k factory_wonder=yes"
                + " wonder_hook=exported\n"
                + "SURVEY pack canoe tier=other-kernel kernel=6.12.*-android16-5* driver_version=- verdict=not-unpacked\n"
                + "SURVEY pack op15-kmi5 tier=other-kernel kernel=6.12.*-android16-5* driver_version=- verdict=not-unpacked\n"
                + "SURVEY pack op15-kmi6 tier=other-kernel kernel=6.12.*-android16-6* driver_version=- verdict=not-unpacked\n"
                + "SURVEY pack op15-kmi6a17 tier=other-kernel kernel=6.12.*-android16-6* driver_version=- verdict=not-unpacked\n"
                + table
                + "SURVEY end\n";
    }

    private static boolean onPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (new File(dir, exe).canExecute()) {
                return true;
            }
        }
        return false;
    }

    /** After the driver page's uninstall the receipt still says up; the fit check must still run. */
    @Test
    public void anUninstallMeansOurDriverIsOutDespiteTheReceipt() {
        com.oshare.airdrop.StackState.State up = com.oshare.airdrop.StackState.parse(
                "stack up boot=7bae0364 iface=wonder0 freq=5745 ll=fe80::1 wifi=1 daemon=1 tun=up",
                "7bae0364");
        assertTrue(CrashReporter.driverInKernel(up, false));
        assertFalse(CrashReporter.driverInKernel(up, true));
        com.oshare.airdrop.StackState.State earlier = com.oshare.airdrop.StackState.parse(
                "stack up boot=7bae0364 iface=wonder0 freq=5745 ll=fe80::1 wifi=1 daemon=1 tun=up",
                "11111111");
        assertFalse(CrashReporter.driverInKernel(earlier, false));
        assertFalse(CrashReporter.driverInKernel(com.oshare.airdrop.StackState.parse("", "x"), false));
    }


    /** The script's slip when the driver could not stop: its lines, its header, nothing else. */
    @Test
    public void aDriverThatCouldNotStopIsReportedWithItsOwnLinesOnly() {
        String head = "kind=driver-stop-failed\nboot=7bae0364\nreason=the driver's stop failed: WonderTap stop failed -110\n"
                + "bridge=pending=7 submitted=1200 completed=1193 dropped=0 last_status=1";
        String lines = "[99406.636148][T25608] OPAIRSHAREBRIDGEDRAIN: vdev=0 pending=7 timeout; retain resources\n"
                + "[99406.636161][T25608] [ip][0x30913f95893][03:41:57.696181] peach_v2: [25608:E:HDD] "
                + "wlan_hdd_wondertap_deinit: WonderTap stop failed -110; retaining adapter and sync\n";
        CrashEvent event = CrashReporter.driverStopEvent(head, lines, 1_797_400_000_000L, new CrashEvent.Env());
        assertEquals("fault.driver-stop-failed", event.tagValue("fault"));
        assertEquals("error", event.field("level"));
        String dmesg = String.valueOf(event.extra("dmesg_lines"));
        assertTrue(dmesg, dmesg.contains("WonderTap stop failed -110") && dmesg.contains("pending=7 timeout"));
        assertTrue(String.valueOf(event.extra("fault_header")).contains("pending=7 submitted=1200"));
        assertNull("no app log", event.extra("app_log"));
        assertNull("no daemon log", event.extra("awdld_log"));
        // withContext adds nothing to an event that already says its context was decided.
        assertTrue(String.valueOf(event.extra("context_collected")).startsWith("not collected"));
        assertTrue(event.toJson(), event.toJson().contains("restart needed"));
    }


    /** A counter stuck for minutes: a warning with the counters, nothing else. */
    @Test
    public void aStuckCounterIsAWarningWithItsCountersOnly() {
        CrashEvent event = CrashReporter.driverBusyEvent("kind=driver-busy\nreason=has not fallen below 7 in 3 tries",
                "bridge=pending=7 submitted=1200 completed=1193\nsamples=7,7,7", 1_797_400_000_000L, new CrashEvent.Env());
        assertEquals("fault.driver-busy", event.tagValue("fault"));
        assertEquals("warning", event.field("level"));
        assertTrue(String.valueOf(event.extra("bridge")).contains("samples=7,7,7"));
        assertNull(event.extra("app_log"));
        assertTrue(String.valueOf(event.extra("context_collected")).startsWith("not collected"));
    }

}
