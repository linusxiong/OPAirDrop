package com.oshare.airdrop.crash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class CrashEventTest {

    // ------------------------------------------------------------------ DSN

    @Test
    public void dsnGivesStoreUrlAndKey() {
        Sentry.Dsn dsn = Sentry.Dsn.parse("https://09a454c81f89433aa3f08094d91db8fd@app.glitchtip.com/30681");
        assertNotNull(dsn);
        assertEquals("https://app.glitchtip.com/api/30681/store/", dsn.storeUrl);
        assertEquals("Sentry sentry_version=7, sentry_client=c/1, sentry_key=09a454c81f89433aa3f08094d91db8fd",
                dsn.authHeader("c/1"));
    }

    @Test
    public void dsnKeepsPortAndPathPrefix() {
        Sentry.Dsn dsn = Sentry.Dsn.parse("http://k:secret@host:9000/sub/7");
        assertNotNull(dsn);
        assertEquals("http://host:9000/sub/api/7/store/", dsn.storeUrl);
        assertTrue(dsn.authHeader("x").endsWith("sentry_key=k"));
    }

    @Test
    public void unusableDsnTurnsReportingOff() {
        assertNull(Sentry.Dsn.parse(""));
        assertNull(Sentry.Dsn.parse(null));
        assertNull(Sentry.Dsn.parse("https://app.glitchtip.com/30681"));
        assertNull(Sentry.Dsn.parse("https://key@app.glitchtip.com/"));
        assertNull(Sentry.Dsn.parse("https://key@app.glitchtip.com/abc"));
    }

    // ------------------------------------------------------------------ JSON

    @Test
    public void jsonEscapesControlAndQuotes() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("a", "x\"y\\z\n\t\u0001");
        m.put("n", 3);
        m.put("skip", null);
        m.put("l", java.util.Arrays.asList(true, 1.5, "s"));
        assertEquals("{\"a\":\"x\\\"y\\\\z\\n\\t\\u0001\",\"n\":3,\"l\":[true,1.5,\"s\"]}", Json.write(m));
    }

    // ------------------------------------------------------------------ 脱敏

    @Test
    public void scrubRemovesFileNamesUrisNamesAndAddresses() {
        String raw = "open failed: /storage/emulated/0/Download/张三的 护照.pdf (Permission denied) "
                + "uri=content://media/external/images/media/42 "
                + "peer 11:22:33:44:55:66 at 192.168.1.20 name=Linus的 15T";
        String s = Scrub.text(raw);
        assertFalse(s, s.contains("护照"));
        assertTrue(s, s.contains("/storage/emulated/0/<user-file>"));
        assertTrue(s, s.contains("content://media/<redacted>"));
        assertFalse(s, s.contains("Linus"));
        assertFalse(s, s.contains("15T"));
        assertFalse(s, s.contains("44:55:66"));
        assertFalse(s, s.contains("1.20"));
    }

    @Test
    public void scrubRemovesReceivedFileNamesFromCache() {
        String s = Scrub.text("rename /data/user/0/com.oshare.airdrop.sm8850/cache/incoming/IMG 0001.HEIC: EACCES");
        assertFalse(s, s.contains("IMG"));
        assertTrue(s, s.contains("/cache/<user-file>: EACCES"));
        String kept = "load /data/user/0/com.oshare.airdrop.sm8850/files/kernel/awdl-stack.sh";
        assertEquals(kept, Scrub.text(kept));
    }

    @Test
    public void scrubLeavesDriverLinesReadable() {
        String line = "driver| BOOT_RESULT stack failed boot=a1b2c3d4 rc=16 stage=driver-swap";
        assertEquals(line, Scrub.text(line));
    }

    @Test
    public void onlySubsystemLinesBecomeBreadcrumbs() {
        assertTrue(CrashReporter.safe("power| wake failed rc=1"));
        assertTrue(CrashReporter.safe("boot-driver| finished code=0"));
        assertFalse(CrashReporter.safe("invitation 3 from Alice's iPhone"));
        assertFalse(CrashReporter.safe("live card: 张三 · 2 张照片"));
    }

    // ------------------------------------------------------------------ 事件

    private static CrashEvent.Env env() {
        CrashEvent.Env env = new CrashEvent.Env();
        env.release = "com.oshare.airdrop.sm8850@1.0.6.4-sm8850";
        env.dist = "10064";
        env.appId = "com.oshare.airdrop.sm8850";
        env.model = "PLZ110";
        env.breadcrumbs.add(new CrashEvent.Breadcrumb(0L, "info", "OPAirDrop", "power| awake"));
        return env;
    }

    @Test
    public void throwableBecomesChainedExceptionInnermostFirst() {
        IllegalStateException outer = new IllegalStateException("outer /sdcard/DCIM/secret.jpg",
                new java.io.IOException("inner"));
        CrashEvent event = CrashEvent.fromThrowable(outer, "main", true, "UncaughtExceptionHandler", 0L, env());
        String json = event.toJson();
        int inner = json.indexOf("\"type\":\"IOException\"");
        int out = json.indexOf("\"type\":\"IllegalStateException\"");
        assertTrue(json, inner > 0 && out > inner);
        assertTrue(json.contains("\"level\":\"fatal\""));
        assertTrue(json.contains("\"handled\":false"));
        assertTrue(json.contains("\"release\":\"com.oshare.airdrop.sm8850@1.0.6.4-sm8850\""));
        assertTrue(json.contains("\"message\":\"power| awake\""));
        assertFalse(json, json.contains("secret.jpg"));
        assertFalse(json, json.contains("\"user\""));
        assertFalse(json, json.contains("server_name"));
        // 帧是外层在前：本测试方法在 JUnit 运行器的帧之后。
        int runner = json.indexOf("\"module\":\"org.junit");
        int self = json.indexOf("throwableBecomesChainedExceptionInnermostFirst");
        assertTrue(runner > 0 && self > runner);
    }

    @Test
    public void severeMessageCarriesFingerprintAndDetail() {
        String json = CrashEvent.message("driver-failed", "driver bring-up failed: stage=driver-swap rc=16",
                        0L, env())
                .tag("fault", "driver-failed")
                .extraText("detail", "x\nlast line ssid=\"Home\"", 100)
                .fingerprint("driver-failed", "driver-swap", "16")
                .toJson();
        assertTrue(json, json.contains("\"fingerprint\":[\"driver-failed\",\"driver-swap\",\"16\"]"));
        assertTrue(json, json.contains("\"formatted\":\"driver bring-up failed: stage=driver-swap rc=16\""));
        assertTrue(json, json.contains("\"level\":\"error\""));
        assertFalse(json, json.contains("Home"));
    }

    @Test
    public void anrKeepsOnlyTheMainThread() {
        String trace = "----- pid 1 at 2026-12-15 -----\nCmd line: com.oshare.airdrop.sm8850\n\n"
                + "\"main\" prio=5 tid=1 Blocked\n"
                + "  | group=\"main\" sCount=1\n"
                + "  at com.oshare.airdrop.net.Su.sh(Su.java:120)\n"
                + "  - waiting to lock <0x1> held by thread 22\n"
                + "  at com.oshare.airdrop.MainActivity.onResume(MainActivity.java:300)\n"
                + "  native: #00 pc 000000000004f3c8  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24)\n"
                + "\n"
                + "\"opairdrop-io-1\" prio=5 tid=22 Runnable\n"
                + "  at com.oshare.airdrop.Other.run(Other.java:1)\n\n";
        String json = CrashEvent.fromAnr(trace, "Input dispatching timed out", 0L, env()).toJson();
        assertTrue(json, json.contains("\"type\":\"ApplicationNotResponding\""));
        assertTrue(json, json.contains("\"module\":\"com.oshare.airdrop.net.Su\""));
        assertTrue(json, json.contains("\"lineno\":120"));
        assertTrue(json, json.contains("syscall+24"));
        assertFalse(json, json.contains("Other.java"));
        // 外层在前：onResume 在 Su.sh 之前。
        assertTrue(json.indexOf("onResume") < json.indexOf("\"function\":\"sh\""));
    }

    // ------------------------------------------------------------------ 墓碑

    @Test
    public void tombstoneYieldsSignalAbortMessageAndCrashingThread() throws IOException {
        byte[] frame0 = msg(
                varintField(1, 0x1234), varintField(2, 0x7000001234L),
                stringField(6, "/data/app/~~x/com.oshare.airdrop.sm8850-1/lib/arm64/libopairdrop_ffi.so"),
                stringField(8, "abcdef"));
        byte[] frame1 = msg(varintField(1, 0x40), stringField(4, "abort"), varintField(5, 8),
                stringField(6, "/apex/com.android.runtime/lib64/bionic/libc.so"));
        byte[] crashing = msg(varintField(1, 42), stringField(2, "opairdrop-net-3"),
                bytesField(4, frame1), bytesField(4, frame0));
        byte[] other = msg(varintField(1, 7), stringField(2, "main"),
                bytesField(4, msg(stringField(4, "nativePollOnce"))));
        byte[] signal = msg(varintField(1, 6), stringField(2, "SIGABRT"), varintField(3, -6 & 0xffffffffL),
                stringField(4, "SI_TKILL"));
        byte[] data = msg(
                stringField(2, "OnePlus/PLZ110/..."),
                varintField(5, 40), varintField(6, 42),
                bytesField(10, signal),
                stringField(14, "rust panic in opairdrop_ffi: panicked at crates/ffi/src/send.rs:10:5:\nboom"),
                bytesField(15, msg(stringField(1, "abort"))),
                bytesField(16, msg(varintField(1, 7), bytesField(2, other))),
                bytesField(16, msg(varintField(1, 42), bytesField(2, crashing))),
                // 一个不认识的大字段（像 log_buffers），必须被跳过。
                bytesField(18, new byte[300]),
                varintField(20, 12));
        Tombstone t = Tombstone.parse(data);
        assertEquals(6, t.signal);
        assertEquals("SIGABRT", t.signalName);
        assertEquals("opairdrop-net-3", t.threadName);
        assertEquals(2, t.frames.size());
        assertEquals(12, t.processUptimeSeconds);
        assertTrue(t.abortMessage.contains("send.rs:10:5"));

        String json = CrashEvent.fromTombstone(t, "crash", 0L, env()).toJson();
        assertTrue(json, json.contains("\"type\":\"SIGABRT\""));
        assertTrue(json, json.contains("\"function\":\"libopairdrop_ffi.so+0x1234\""));
        assertTrue(json, json.contains("\"in_app\":true"));
        assertTrue(json, json.contains("\"libopairdrop_ffi.so\":\"abcdef\""));
        assertTrue(json, json.contains("boom"));
        // 外层在前：我们的帧（调用方）在 abort 之前。
        assertTrue(json.indexOf("libopairdrop_ffi.so+0x1234") < json.indexOf("\"function\":\"abort+8\""));
        assertFalse(json, json.contains("nativePollOnce"));
    }

    @Test
    public void truncatedTombstoneStillReportsWhatItRead() throws IOException {
        byte[] signal = msg(varintField(1, 11), stringField(2, "SIGSEGV"));
        byte[] whole = msg(bytesField(10, signal), varintField(6, 1), bytesField(17, new byte[1000]));
        byte[] cut = java.util.Arrays.copyOf(whole, whole.length - 500);
        Tombstone t = Tombstone.parse(cut);
        assertEquals("SIGSEGV", t.signalName);
    }

    @Test(expected = IOException.class)
    public void garbageIsNotATombstone() throws IOException {
        Tombstone.parse("not a protobuf at all".getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ protobuf 写入（测试用）

    private static byte[] msg(byte[]... fields) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] f : fields) {
            out.write(f, 0, f.length);
        }
        return out.toByteArray();
    }

    private static byte[] varintField(int field, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) field << 3));
        writeVarint(out, value);
        return out.toByteArray();
    }

    private static byte[] bytesField(int field, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) field << 3) | 2);
        writeVarint(out, value.length);
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    private static byte[] stringField(int field, String value) {
        return bytesField(field, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7fL) != 0) {
            out.write((int) ((v & 0x7f) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }
}
