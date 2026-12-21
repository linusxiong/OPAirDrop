package com.oshare.airdrop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 验证诊断脱敏器（MAC/IP/SSID/邮箱/配置）与诊断 ZIP 包结构（含杜绝 .log.txt 双重后缀）。
 */
public class DiagBundleTest {

    @Test
    public void crashReportsCountRootModulesInsteadOfNamingThem() {
        String section = "平台/硬件: platform=canoe\n"
                + "Root模块: zygisksu(active) impad_ultra_zygisk(active) owly(active)[CONFLICT:ko] RescueBrick(disabled) \n"
                + "守护/路由: awdld_pid=1\n";
        String out = DiagBundle.summarizeRootModules(section);
        org.junit.Assert.assertTrue(out, out.contains("Root模块: 4 个，冲突: owly(active)[CONFLICT:ko]"));
        org.junit.Assert.assertFalse(out, out.contains("zygisksu"));
        org.junit.Assert.assertFalse(out, out.contains("RescueBrick"));
        org.junit.Assert.assertTrue(out, out.startsWith("平台/硬件: platform=canoe\n"));
        org.junit.Assert.assertTrue(out, out.endsWith("守护/路由: awdld_pid=1\n"));
        org.junit.Assert.assertEquals("Root模块: none", DiagBundle.summarizeRootModules("Root模块: none"));
    }

    @Test
    public void sanitizeText_masksPersonalIdsButPreservesProtocolConstantsAndTimestamps() {
        String raw = "17:24:36.123 I/OPAirDrop: peer=a4:83:e7:11:22:33 bssid=00:25:00:ff:94:73 "
                + "awdl=00:25:00:ff:94:73 zero=00:00:00:00:00:00 bcast=ff:ff:ff:ff:ff:ff\n"
                + "addr=fe80::1a2b:3c4d:5e6f:7080%awdltun0 mdns=ff02::fb lo=::1\n"
                + "lan=192.168.50.88 corp=10.12.34.56 pub=8.8.8.8 local=127.0.0.1\n"
                + "rom=PJZ110_16.0.0.500 ssid=\"MyHomeWiFi\" serialno=ABC123456 email=user@example.com";

        String out = DiagSanitizer.sanitizeText(raw);

        // 时间戳与协议常量完整保留
        assertTrue(out.contains("17:24:36.123 I/OPAirDrop:"));
        assertTrue(out.contains("awdl=00:25:00:ff:94:73"));
        assertTrue(out.contains("zero=00:00:00:00:00:00"));
        assertTrue(out.contains("bcast=ff:ff:ff:ff:ff:ff"));
        assertTrue(out.contains("mdns=ff02::fb"));
        assertTrue(out.contains("lo=::1"));
        assertTrue(out.contains("local=127.0.0.1"));
        assertTrue(out.contains("rom=PJZ110_16.0.0.500"));

        // 个人 MAC / IPv6 / IPv4 / SSID / serialno / email 均已脱敏
        assertTrue(out.contains("peer=a4:83:e7:**:**:**"));
        assertFalse(out.contains("11:22:33"));
        assertTrue(out.contains("addr=fe80::****%awdltun0"));
        assertFalse(out.contains("1a2b:3c4d:5e6f:7080"));
        assertTrue(out.contains("lan=192.168.*.*"));
        assertTrue(out.contains("corp=10.*.*.*"));
        assertTrue(out.contains("pub=<IPv4>"));
        assertFalse(out.contains("192.168.50.88"));
        assertTrue(out.contains("ssid=<REDACTED>"));
        assertFalse(out.contains("MyHomeWiFi"));
        assertTrue(out.contains("serialno=<REDACTED>"));
        assertFalse(out.contains("ABC123456"));
        assertTrue(out.contains("email=<EMAIL>"));
        assertFalse(out.contains("user@example.com"));
    }

    @Test
    public void sanitizeText_masksOldDiagStaLineFromCmdWifiStatus() {
        // 旧版脚本 DIAG_STA 写进日志的那种整行（字段顺序同 WifiInfo.toString）。
        String raw = "driver| DIAG_STA Wifi is enabled Wifi is connected to \"My Home 5G\" "
                + "WifiInfo: SSID: \"My Home 5G\", BSSID: 9c:a6:15:aa:bb:cc, "
                + "MAC: 3a:1f:5e:dd:ee:ff, IP: /192.168.31.20, Wi-Fi standard: 11ax, "
                + "RSSI: -52, Link speed: 1201Mbps, Frequency: 5200MHz, "
                + "Requesting package name: <none>\"My Home 5G\"wpa2-pskMLO Information: , "
                + "AP MLD Address: <none>\n"
                + "power| connected to awdltun0";

        String out = DiagSanitizer.sanitizeText(raw);

        assertFalse(out.contains("My Home 5G"));
        assertTrue(out.contains("connected to \"<REDACTED>\""));
        assertTrue(out.contains("SSID: <REDACTED>"));
        assertFalse(out.contains("aa:bb:cc"));
        assertFalse(out.contains("dd:ee:ff"));
        assertFalse(out.contains("192.168.31.20"));
        // 排查要用的值和没带引号的普通日志都留着
        assertTrue(out.contains("Frequency: 5200MHz"));
        assertTrue(out.contains("Wi-Fi standard: 11ax"));
        assertTrue(out.contains("power| connected to awdltun0"));
        // config key：引号里的 SSID 打码，后面的安全类型留着。
        assertTrue(out.contains("<none>\"<REDACTED>\"wpa2-psk"));
    }

    @Test
    public void sanitizeText_configKeyMaskingPairsQuotesAndLeavesOrdinaryQuotesAlone() {
        String raw = "a {\"k\":\"v\"} say \"hi\" there\n"
                + "connected to \"Cafe\" x <none>\"Cafe\"WPA_PSK end";

        String out = DiagSanitizer.sanitizeText(raw);

        assertTrue(out.contains("{\"k\":\"v\"}"));
        assertTrue(out.contains("say \"hi\" there"));
        assertFalse(out.contains("Cafe"));
        assertTrue(out.contains("x <none>\"<REDACTED>\"WPA_PSK end"));
    }

    @Test
    public void sanitizeSettingsConf_redactsPersonalKeysOnly() {
        String raw = "# OPAirDrop settings\n"
                + "log.level=info\n"
                + "device.name=MySecretPhone\n"
                + "save.dir=/sdcard/MyPrivateFolder\n"
                + "receive.decision_timeout_ms=60000\n";

        String out = DiagSanitizer.sanitizeSettingsConf(raw);

        assertTrue(out.contains("log.level=info"));
        assertTrue(out.contains("receive.decision_timeout_ms=60000"));
        assertTrue(out.contains("device.name=<REDACTED>"));
        assertTrue(out.contains("save.dir=<REDACTED>"));
        assertFalse(out.contains("MySecretPhone"));
        assertFalse(out.contains("MyPrivateFolder"));
    }

    @Test
    public void normalizeLogFileName_stripsDoubleTxtSuffix() {
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("airdrop-2026-12-11.log"));
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("airdrop-2026-12-11.log.txt"));
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("/data/files/logs/airdrop-2026-12-11.log.txt"));
        assertEquals("custom.log",
                DiagSanitizer.normalizeLogFileName("custom"));
    }

    @Test
    public void buildZipBytes_packagesSanitizedEntriesAndDaemonLogsWithoutDoubleExtension() throws Exception {
        Map<String, String> daemonLogs = new LinkedHashMap<>();
        daemonLogs.put("awdld.log", "peer=aa:bb:cc:11:22:33 fe80::1234:5678%awdltun0\n");
        daemonLogs.put("guard.log", "revive ok 192.168.0.12\n");
        daemonLogs.put("boot-module.log", "boot ok peer=aa:bb:cc:44:55:66\n");

        byte[] zip = DiagBundle.buildZipBytes(
                "应用版本: 1.0.3\npeer=aa:bb:cc:dd:ee:ff\n",
                "[12.34] OPAIRSHARE peer fe80::abcd:1234%awdltun0\n",
                "log.level=debug\ndevice.name=AlicePhone\n",
                Arrays.asList(
                        new DiagBundle.LogEntry(
                                "airdrop-2026-12-11.log.txt",
                                "17:24:36.000 I/OPAirDrop: ip=192.168.1.99\n"
                                        .getBytes(StandardCharsets.UTF_8))),
                daemonLogs);

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                assertFalse("never emit .log.txt", e.getName().endsWith(".log.txt"));
                byte[] buf = zis.readAllBytes();
                entries.put(e.getName(), new String(buf, StandardCharsets.UTF_8));
            }
        }

        assertTrue(entries.containsKey("snapshot.txt"));
        assertTrue(entries.containsKey("dmesg.log"));
        assertTrue(entries.containsKey("settings.conf"));
        assertTrue(entries.containsKey("daemon/awdld.log"));
        assertTrue(entries.containsKey("daemon/guard.log"));
        assertTrue(entries.containsKey("daemon/boot-module.log"));
        assertTrue(entries.containsKey("logs/airdrop-2026-12-11.log"));

        assertTrue(entries.get("snapshot.txt").contains("peer=**:**:**:**:**:**#"));
        assertTrue(entries.get("dmesg.log").contains("fe80::****%awdltun0"));
        assertTrue(entries.get("daemon/awdld.log").contains("peer=**:**:**:**:**:**#"));
        assertTrue(entries.get("daemon/awdld.log").contains("fe80::****%awdltun0"));
        assertTrue(entries.get("daemon/guard.log").contains("192.168.*.*"));
        assertTrue(entries.get("daemon/boot-module.log").contains("peer=**:**:**:**:**:**#"));
        assertTrue(entries.get("settings.conf").contains("device.name=<REDACTED>"));
        assertFalse(entries.get("settings.conf").contains("AlicePhone"));
        assertTrue(entries.get("logs/airdrop-2026-12-11.log").contains("192.168.*.*"));
        assertTrue(entries.get("logs/airdrop-2026-12-11.log").contains("17:24:36.000"));
    }

    @Test
    public void buildRawLogsZipBytes_compressesMultipleDaysWithPureLogSuffix() throws Exception {
        byte[] zip = DiagBundle.buildRawLogsZipBytes(Arrays.asList(
                new DiagBundle.LogEntry("airdrop-2026-12-10.log", "day1\n".getBytes(StandardCharsets.UTF_8)),
                new DiagBundle.LogEntry("airdrop-2026-12-11.log.txt", "day2\n".getBytes(StandardCharsets.UTF_8))));

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                assertTrue(e.getName().endsWith(".log"));
                assertFalse(e.getName().endsWith(".log.txt"));
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        assertEquals(2, entries.size());
        assertEquals("day1\n", entries.get("airdrop-2026-12-10.log"));
        assertEquals("day2\n", entries.get("airdrop-2026-12-11.log"));
    }

    @Test
    public void buildZipBytes_includesSanitizedPstoreLogWhenPresent() throws Exception {
        byte[] zip = DiagBundle.buildZipBytes(
                "应用版本: 1.0.4\n",
                "# dmesg\n",
                "",
                Arrays.asList(),
                new LinkedHashMap<>(),
                "===== console-ramoops-0 =====\nKernel panic peer=aa:bb:cc:dd:ee:ff\n");

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        assertTrue(entries.containsKey("pstore.log"));
        assertTrue(entries.get("pstore.log").contains("Kernel panic peer=**:**:**:**:**:**#"));
    }

    /**
     * The crash-log scan, run for real in a POSIX shell ({@code TEST_SH}, e.g. mksh, or the
     * system's {@code sh}) against a fixture tree laid out like a 15T after a kernel panic.
     */
    @Test
    public void crashLogScriptFindsColorOsPanicLogsAndKeepsOnlyText() throws Exception {
        File root = Files.createTempDirectory("opairdrop-crashlogs").toFile();
        try {
            File backup = new File(root, "data/persist_log/backup");
            assertTrue(backup.mkdirs());
            write(new File(backup, "SYSTEM_LAST_KMSG.txt"),
                    "[    1.0] boot\n\u0001\u0002[ 9152.1] Kernel panic - not syncing: Fatal exception\n");

            File md = new File(root, "mnt/vendor/oplusreserve/media/log/minidump");
            assertTrue(md.mkdirs());
            File staging = new File(root, "staging");
            assertTrue(staging.mkdirs());
            StringBuilder bin = new StringBuilder();
            bin.append("\u0000\u0007ELF\u0003junk\nSECRET_FAR_AWAY\n");
            for (int i = 0; i < 100; i++) {
                bin.append("filler ").append(i).append("\n");
            }
            bin.append("\u0001[ 9164.2] kernel BUG at net/core/dev.c:10888!\u0002\n");
            bin.append("[ 9164.2] Call trace:\n netdev_run_todo+0x2c4/0x2d0\n");
            write(new File(staging, "minidump.bin"), bin.toString());
            write(new File(staging, "summary.txt"), "summary: panic in netdev_run_todo\n");
            File archive = new File(md, "SYSTEM_LAST_KMSG@2026-12-16_22-42-01.dat.gz");
            ProcessBuilder tar = new ProcessBuilder("tar", "-czf", archive.getPath(), "-C",
                    staging.getPath(), "minidump.bin", "summary.txt").redirectErrorStream(true);
            tar.environment().put("COPYFILE_DISABLE", "1");
            Process t = tar.start();
            String tarOut = new String(t.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(tarOut, 0, t.waitFor());

            File dropbox = new File(root, "data/system/dropbox");
            assertTrue(dropbox.mkdirs());
            try (OutputStream out = new GZIPOutputStream(
                    new FileOutputStream(new File(dropbox, "SYSTEM_LAST_KMSG@1765900000000.txt.gz")))) {
                out.write("dropbox kmsg: Unable to handle kernel paging request\n".getBytes(StandardCharsets.UTF_8));
            }
            write(new File(dropbox, "data_app_crash@1765900000001.txt"), "an app crash, not ours\n");

            String sh = System.getenv("TEST_SH");
            Process p = new ProcessBuilder(sh == null || sh.isEmpty() ? "sh" : sh, "-c",
                    DiagBundle.crashLogScript(root.getPath())).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(out, 0, p.waitFor());

            assertTrue(out, out.contains("===== /data/persist_log/backup/SYSTEM_LAST_KMSG.txt ("));
            assertTrue(out, out.contains("Kernel panic - not syncing: Fatal exception"));
            assertTrue(out, out.contains("===== ls /mnt/vendor/oplusreserve/media/log/minidump ====="));
            assertTrue(out, out.contains("summary: panic in netdev_run_todo"));
            assertTrue(out, out.contains("--- minidump.bin (crash lines) ---"));
            assertTrue(out, out.contains("kernel BUG at net/core/dev.c:10888!"));
            assertTrue(out, out.contains("netdev_run_todo+0x2c4/0x2d0"));
            // Only the lines around a crash marker come out of the minidump, and only text.
            assertFalse(out, out.contains("SECRET_FAR_AWAY"));
            assertFalse(out, out.contains("\u0001") || out.contains("\u0000") || out.contains("\u0007"));
            assertTrue(out, out.contains("===== dropbox (kernel) ====="));
            assertTrue(out, out.contains("dropbox kmsg: Unable to handle kernel paging request"));
            assertFalse(out, out.contains("an app crash, not ours"));
            // Paths are the phone's, not the fixture's.
            assertFalse(out, out.contains(root.getPath()));
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    @Test
    public void crashLogsGoIntoTheirOwnEntry() throws Exception {
        byte[] zip = DiagBundle.buildZipBytes("snap\n", "# dmesg\n", "", Arrays.asList(),
                new LinkedHashMap<>(), "", "===== /data/persist_log/backup/SYSTEM_LAST_KMSG.txt =====\n"
                        + "Kernel panic peer=aa:bb:cc:dd:ee:ff\n");
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertFalse(entries.containsKey("pstore.log"));
        assertTrue(entries.keySet().toString(), entries.containsKey(DiagBundle.CRASH_LOG_ENTRY));
        assertTrue(entries.get(DiagBundle.CRASH_LOG_ENTRY).contains("Kernel panic peer=**:**:**:**:**:**#"));
    }

    /**
     * The daemon line's {@code since} is when the process started, not when its {@code /proc} entry
     * was first looked up (device phase 6: 22:11:23 for a daemon started at 22:08:15): a daemon
     * whose comm is {@code awdld) (x y} (spaces and parentheses, as a comm may have), looked up four
     * seconds after it started, is said to have started then.
     */
    @Test
    public void theDaemonsSinceIsWhenItStarted() throws Exception {
        org.junit.Assume.assumeTrue("needs Linux /proc", new File("/proc/stat").isFile() && new File("/proc/self/stat").isFile());
        File root = Files.createTempDirectory("opairdrop-since").toFile();
        try {
            File kernel = new File(root, "kernel");
            File bin = new File(root, "bin");
            assertTrue(kernel.mkdirs() && bin.mkdirs());
            File running = new File(root, "awdld) (x y");
            Files.copy(new File("/bin/sh").toPath(), running.toPath());
            assertTrue(running.setExecutable(true));
            Files.copy(new File("/bin/sh").toPath(), new File(kernel, "awdld").toPath());
            write(new File(bin, "pidof"), "#!/bin/sh\ncat '" + root + "/pid'\n");
            assertTrue(new File(bin, "pidof").setExecutable(true));
            String script = "T0=$(date +%s); '" + running + "' -c 'while :; do /bin/sleep 1; done' x --ctl >/dev/null 2>&1 &"
                    + " echo $! > '" + root + "/pid'; /bin/sleep 4; "
                    + "grep -q ') (x y) ' /proc/$(cat '" + root + "/pid')/stat || echo COMM_NOT_SET; "
                    + DiagBundle.daemonLineScript(kernel.getPath())
                    + "for d in -2 -1 0 1 2; do echo \"want=$(date -d \"@$((T0 + d))\" +%Y-%m-%dT%H:%M:%S)\"; done; "
                    + "kill $(cat '" + root + "/pid')";
            String out = runWithBin(script, bin);
            assertFalse(out, out.contains("COMM_NOT_SET"));
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("since=(\\S+)").matcher(out);
            assertTrue(out, m.find());
            assertTrue(out, out.contains("want=" + m.group(1) + "\n"));
            assertTrue(out, out.contains("binary=packaged"));
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    /** The snapshot says whether the running daemon is the packaged binary (device phase 5). */
    @Test
    public void theSnapshotSaysWhichDaemonBuildIsRunning() throws Exception {
        File root = Files.createTempDirectory("opairdrop-daemon").toFile();
        try {
            File kernel = new File(root, "kernel");
            File bin = new File(root, "bin");
            assertTrue(kernel.mkdirs() && bin.mkdirs());
            // The running image: a copy of sh in a loop, `--ctl` in its arguments as awdld's are.
            File running = new File(root, "awdld-previous");
            Files.copy(new File("/bin/sh").toPath(), running.toPath());
            assertTrue(running.setExecutable(true));
            Files.copy(new File("/bin/true").toPath(), new File(kernel, "awdld").toPath());
            // pidof: the one process started below, by its pid file.
            write(new File(bin, "pidof"), "#!/bin/sh\ncat '" + root + "/pid'\n");
            assertTrue(new File(bin, "pidof").setExecutable(true));
            String start = "'" + running + "' -c 'while :; do /bin/sleep 1; done' x --ctl >/dev/null 2>&1 & echo $! > '"
                    + root + "/pid'; /bin/sleep 0.3; ";
            String line = runWithBin(start + DiagBundle.daemonLineScript(kernel.getPath()) + "kill $(cat '" + root + "/pid')", bin);
            assertTrue(line, line.trim().matches("守护进程: pid=\\d+ binary=previous \\(running [0-9a-f]{12}, packaged [0-9a-f]{12}\\)"
                    + " since=\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d"));
            Files.copy(new File("/bin/sh").toPath(), new File(kernel, "awdld").toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            line = runWithBin(start + DiagBundle.daemonLineScript(kernel.getPath()) + "kill $(cat '" + root + "/pid')", bin);
            assertTrue(line, line.trim().matches("守护进程: pid=\\d+ binary=packaged since=.*"));
            write(new File(root, "pid"), "");
            assertEquals("守护进程: none", runWithBin(DiagBundle.daemonLineScript(kernel.getPath()), bin).trim());
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    /** The run tokens out, so that what a line masks to can be compared. */
    private static String untokened(String s) {
        return s.replaceAll("#[0-9a-f]{4}", "#t");
    }

    /**
     * Device phase 4: a bundle line carried the associated network's BSSID in the driver's half
     * masked form ({@code MAC:<oui>:**:**:<last>}, four of six octets). Every form qcacld prints
     * (QDF_MAC_ADDR_FMT {@code %02x:%02x:%02x:**:**:%02x} after a key, after a word with no space,
     * run into the next word; the older {@code %02x:**:**:**:%02x:%02x}), and full MACs right after
     * a key, are masked as full MACs are (phase 5): a global address keeps its OUI, a locally
     * administered one ({@code 12}, {@code 66}, {@code 8e}: bit 1 set) shows no octet; each carries
     * its run's token. The lines are the phone's, with made-up addresses.
     */
    @Test
    public void halfMaskedMacsAreMaskedLikeFullOnes() {
        String local = "**:**:**:**:**:**#t";
        String[][] lines = {
                {"[38968.388125] [ip][0xae40a48c71][20:46:21.492261] peach_v2: [25627:I:HDD] wlan_hdd_wondertap_init:"
                        + " Self MAC:12:34:56:**:**:a6 freq:5745 bandwidth:2",
                        "Self MAC:" + local + " freq:5745"},
                {"[38966.259331] [soft_i][0xae3e34e0df][20:46:19.363467] peach_v2: [0:I:WMA] wma_wow_parse_data_pkt:"
                        + " Src_mac: 12:34:56:**:**:a6, Dst_mac: 8c:8b:5b:**:**:a7",
                        "Src_mac: " + local + ", Dst_mac: 8c:8b:5b:**:**:**#t"},
                {"[38974.966336] [schedu][0xae482bc248][20:46:28.070472] peach_v2: [19308:I:PE] Deauth TX: vdev 2 seq_num"
                        + " 2078 reason 3 waitForAck 1 to 12:34:56:**:**:a6 from 66:55:44:**:**:a7",
                        "to " + local + " from " + local},
                {"[38975.055971] [schedu][0xae484604c9][20:46:28.160106] peach_v2: [19308:I:OSIF] wlan0(vdevid-2):"
                        + " 8c:8b:5b:**:**:a6 locally-generated disconnect 66:55:44:**:**:a7 cmid 0xd020002 src 5 reason:3",
                        "wlan0(vdevid-2): 8c:8b:5b:**:**:**#t locally-generated disconnect " + local + " cmid"},
                {"[38975.159717] [schedu][0xae486469c7][20:46:28.263852] peach_v2: [19308:E:IPA] wlan_ipa_cleanup_iface:"
                        + " net:0000000000000000 mode:0 MAC:8e:8b:5b:**:**:a6 id:2",
                        "mode:0 MAC:" + local + " id:2"},
                {"[39349.950555] peach_v2: [0:I:QDF] EAPOL-4 TX: SA:12:34:56:**:**:a6 DA:8c:8b:5b:**:**:a7 seq 4",
                        "SA:" + local + " DA:8c:8b:5b:**:**:**#t seq 4"},
                {"peach_v2: wlan_mlo_peer_create: MLD ID 0 ML Peer 8c:34:56:**:**:a6Assoc req received on non-assoc"
                        + " peer66:55:44:**:**:a7",
                        "ML Peer 8c:34:56:**:**:**#tAssoc req received on non-assoc peer" + local},
                {"peach_v2: dp_peer_find: peer:12:34:56:**:**:a6doesn't exist", "peer:" + local + "doesn't exist"},
                {"peach_v2: lim_delete_sta: Delete STA with RC:5 subtype:0 MAC::12:34:56:**:**:a6", "MAC::" + local},
                {"peach_v2: old QDF form peer 12:**:**:**:56:a6 left", "peer " + local + " left"},
                {"peach_v2: old QDF form peer a4:**:**:**:56:a6 left", "peer a4:**:**:**:**:**#t left"},
                {"peach_v2: hdd_softap: Modify ACL mac:12:34:56:78:9a:bc type: 1 cmd: 2", "mac:" + local + " type: 1"},
                {"peach_v2: hdd_softap: Modify ACL mac:a4:34:56:78:9a:bc type: 1 cmd: 2", "mac:a4:34:56:**:**:**#t type: 1"},
                {"wonder: peer 12:34:56:78:9a:bc: added", "peer " + local + ": added"}};
        for (String[] l : lines) {
            String out = untokened(DiagSanitizer.sanitizeText(l[0]));
            assertTrue(out, out.contains(l[1]));
            assertFalse(out, out.contains(":a6") || out.contains(":a7") || out.contains("78:9a") || out.contains("12:34")
                    || out.contains("66:55") || out.contains("8e:8b"));
            // The same rules in an automatic report.
            assertTrue(l[0], untokened(com.oshare.airdrop.crash.Scrub.text(l[0])).contains(l[1]));
        }
        // What is not an address stays: timestamps, the AWDL BSSID, broadcast, a longer hex run's head.
        String keep = "[20:46:21.492261] addr 00:25:00:ff:94:73 dst ff:ff:ff:ff:ff:ff seq=12:34:56";
        assertEquals(keep, DiagSanitizer.sanitizeText(keep));
        // What this class masked stays as it is; a local address that still shows octets does not.
        assertEquals("already a4:83:e7:**:**:**#1f2e masked", DiagSanitizer.sanitizeText("already a4:83:e7:**:**:**#1f2e masked"));
        assertEquals("already **:**:**:**:**:**#1f2e masked", DiagSanitizer.sanitizeText("already **:**:**:**:**:**#1f2e masked"));
        assertEquals("old " + local + " shape", untokened(DiagSanitizer.sanitizeText("old 12:34:56:**:**:** shape")));
    }

    /**
     * Phase 5: a locally administered address -- the phone's randomised wlan MAC, a private BSSID --
     * has no vendor in its first three octets, only half of a random identifier: it shows no octet.
     * A global one keeps its OUI. Each masked address carries a token that is the same for the
     * same address within one run (one bundle: every entry of it) and unrelated across runs.
     */
    @Test
    public void localAddressesShowNothingAndATokenTellsTheSamePeerWithinARun() throws Exception {
        String text = "peer=a4:83:e7:11:22:33 join\nself=da:a1:19:44:55:66 bssid 02:11:22:33:44:55\n"
                + "peer=a4:83:e7:11:22:33 leave\nother=8e:8b:5b:**:**:a6 again=8e:8b:5b:**:**:a6\n";
        String out = DiagSanitizer.sanitizeText(text);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\*\\*|[0-9a-f]{2}):(\\*\\*|[0-9a-f]{2}):"
                + "(\\*\\*|[0-9a-f]{2}):\\*\\*:\\*\\*:\\*\\*#([0-9a-f]{4})").matcher(out);
        java.util.List<String> masks = new java.util.ArrayList<>();
        while (m.find()) {
            masks.add(m.group());
        }
        assertEquals(out, 6, masks.size());
        assertTrue(out, masks.get(0).startsWith("a4:83:e7:**:**:**#"));
        assertTrue(out, masks.get(1).startsWith("**:**:**:**:**:**#") && masks.get(2).startsWith("**:**:**:**:**:**#"));
        assertEquals("the same peer, the same token", masks.get(0), masks.get(3));
        assertEquals(masks.get(4), masks.get(5));
        assertTrue(out, masks.get(4).startsWith("**:**:**:**:**:**#"));
        java.util.Set<String> distinct = new java.util.HashSet<>(Arrays.asList(masks.get(0), masks.get(1), masks.get(2), masks.get(4)));
        assertTrue(out, distinct.size() >= 3);
        assertFalse(out, out.contains("da:a1") || out.contains("02:11") || out.contains("8e:8b"));
        // Another run: another token for the same peer (four runs never all agree).
        java.util.Set<String> across = new java.util.HashSet<>();
        for (int i = 0; i < 4; i++) {
            across.add(DiagSanitizer.sanitizeText("peer=a4:83:e7:11:22:33"));
        }
        assertTrue(across.toString(), across.size() > 1);
        // One bundle is one run: its entries agree.
        byte[] zip = DiagBundle.buildZipBytes("snap peer=a4:83:e7:11:22:33\n", "dmesg peer=a4:83:e7:11:22:33\n", "",
                Arrays.asList(), new LinkedHashMap<>(), "", "");
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        String inSnap = entries.get("snapshot.txt").replaceAll("(?s).*peer=(\\S+).*", "$1");
        String inDmesg = entries.get("dmesg.log").replaceAll("(?s).*peer=(\\S+).*", "$1");
        assertTrue(inSnap, inSnap.startsWith("a4:83:e7:**:**:**#"));
        assertEquals(inSnap, inDmesg);
    }

    /**
     * Two qcacld lines name the network with no key (seen in the device phase 4 logs): the SSID,
     * spaces and all, is redacted like any other; what follows it stays.
     */
    @Test
    public void theNetworkNameInQcacldsConnectLinesIsRedacted() {
        String connecting = "[39349.950555] [schedu][0xaff54e6a84][20:52:43.054689] peach_v2: [19308:I:CMN_MLME] vdev 1"
                + " cm_id 0xc010001: Connecting to My Home Wi-Fi 5G 12:34:56:**:**:a6 rssi -49 freq 5180 phymode 39 akm 0x400";
        String out = DiagSanitizer.sanitizeText(connecting);
        assertTrue(out, untokened(out).contains("Connecting to <REDACTED> **:**:**:**:**:**#t rssi -49 freq 5180"));
        assertFalse(out, out.contains("Home") || out.contains(":a6"));
        String req = "peach_v2: [2890:I:OSIF] connect req for wlan0(vdevid-1) freq 5180 SSID My Home Wi-Fi auth type 0"
                + " WPA ver 2 n_akm 1";
        out = DiagSanitizer.sanitizeText(req);
        assertTrue(out, out.contains("freq 5180 SSID <REDACTED> auth type 0 WPA ver 2"));
        assertFalse(out, out.contains("Home"));
        assertTrue(com.oshare.airdrop.crash.Scrub.text(connecting).contains("Connecting to <REDACTED> "));
        // Our own lines that say "connecting to" without a BSSID after are left alone.
        assertEquals("awdld: connecting to peer over awdltun0", DiagSanitizer.sanitizeText("awdld: connecting to peer over awdltun0"));
    }

    /**
     * Runs {@code script} in the test shell with {@code bin} first on the PATH, from a UTF-8 file:
     * as an argument it would be encoded in this JVM's locale (C under Gradle), which has no
     * Chinese -- Android's JVM, which hands it to {@code su -c}, encodes arguments in UTF-8.
     */
    private static String runWithBin(String script, File bin) throws Exception {
        String sh = System.getenv("TEST_SH");
        File file = new File(bin.getParentFile(), "probe.sh");
        Files.write(file.toPath(), script.getBytes(StandardCharsets.UTF_8));
        ProcessBuilder pb = new ProcessBuilder(sh == null || sh.isEmpty() ? "sh" : sh, file.getPath())
                .redirectErrorStream(true);
        pb.environment().put("PATH", bin.getPath() + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(out, 0, p.waitFor());
        return out;
    }

    /**
     * The firmware-restart line every report and the bundle carry: this boot's Wi-Fi ramdumps by
     * name and time (never the files), and the kernel lines that prove a restart -- with, for each
     * assert, the link lines of the two seconds before it -- redacted as kernel lines are.
     */
    @Test
    public void aFirmwareRestartIsCountedAndItsLinesAreKept() throws Exception {
        File root = Files.createTempDirectory("opairdrop-fw").toFile();
        try {
            File dumps = new File(root, "ramdump");
            File bin = new File(root, "bin");
            assertTrue(dumps.mkdirs() && bin.mkdirs());
            String summary = DiagBundle.fwRestartSummaryScript(dumps.getPath());
            assertEquals("固件重启: fw_restarts=0 last=none", runWithBin(summary, bin).trim());
            long now = System.currentTimeMillis();
            String[][] files = {{"wlan_driver_20261220_071201.elf", "-20000"}, {"ramdump_wlan.elf", "-5000"},
                    {"wlan_driver_20261219_220000.elf", "old"}, {"cnss_other.elf", "-1000"}};
            for (String[] f : files) {
                File d = new File(dumps, f[0]);
                write(d, "\u0001dump");
                assertTrue(d.setLastModified("old".equals(f[1]) ? 1_000_000L : now + Long.parseLong(f[1])));
            }
            String line = runWithBin(summary, bin).trim();
            String last = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").format(new java.util.Date(now - 5000));
            assertTrue(line, line.startsWith("固件重启: fw_restarts=2 last=" + last + " files=[wlan_driver_20261220_071201.elf@"));
            assertTrue(line, line.contains(" ramdump_wlan.elf@") && line.endsWith("]"));
            assertFalse(line, line.contains("20261219") || line.contains("cnss_other") || line.contains("dump\u0001"));

            String restart = "[   90.000000][T1] OPAIRSHARETARGET: create peer=02:11:22:33:44:01 peer_he=1\n"
                    + "[  100.000000][T1] OPAIRSHARETARGET: create peer=02:11:22:33:44:55 peer_he=1 vdev=2\n"
                    + "[  101.500000][T1] OPAIRSHARETARGETASSOC: peer=02:11:22:33:44:55 aid=1\n"
                    + "[  101.900000][T1] OPAIRSHARETDLS: state=CONNECTED peer=02:11:22:33:44:66\n"
                    + "[  102.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n"
                    + "[  102.100000][T1] icnss: Received firmware hang event\n"
                    + "[  102.200000][T1] peach_v2: hdd_wlan_shutdown: Invoking packetdump deregistration API\n"
                    + "[  102.300000][T1] [wonder][ssr] Physical device wlan0 is down. Triggering recovery.\n"
                    + "[  102.400000][T1] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n"
                    + "[  103.000000][T1] OPAIRSHARESTABSS: remove vdev=1 no_fw=1 status=0\n"
                    + "[  103.500000][T1] OPAIRSHARESTABSS: remove vdev=1 no_fw=0 status=0\n"
                    + "[  104.000000][T1] OPAIRSHAREABANDON: vdev=2 pending=3 still_held=1 puts=4\n"
                    + "[  105.000000][T1] OPAIRSHAREINIT: start failed stage=sta-connection-in-progress rc=-114\n"
                    + "[  106.000000][T1] wlan: unrelated\n";
            write(new File(root, "dmesg.txt"), restart);
            write(new File(bin, "dmesg"), "#!/bin/sh\ncat '" + root + "/dmesg.txt'\n");
            assertTrue(new File(bin, "dmesg").setExecutable(true));
            String kernelScript = DiagBundle.fwRestartKernelScript(dumps.getPath());
            String head = "# 本次开机的固件重启（以断言 / SSR 行为准；断言前 2 秒的建链行标 before-assert）:\n";
            String kernel = runWithBin(kernelScript, bin);
            assertEquals(kernel, head
                    + "# restart 1 at [102.000000]\n"
                    + "before-assert [  100.000000][T1] OPAIRSHARETARGET: create peer=02:11:22:33:44:55 peer_he=1 vdev=2\n"
                    + "before-assert [  101.500000][T1] OPAIRSHARETARGETASSOC: peer=02:11:22:33:44:55 aid=1\n"
                    + "before-assert [  101.900000][T1] OPAIRSHARETDLS: state=CONNECTED peer=02:11:22:33:44:66\n"
                    + "[  102.000000][T1] cnss: fatal: Asserted in wlan_fw.c:1234\n"
                    + "[  102.100000][T1] icnss: Received firmware hang event\n"
                    + "[  102.200000][T1] peach_v2: hdd_wlan_shutdown: Invoking packetdump deregistration API\n"
                    + "[  102.300000][T1] [wonder][ssr] Physical device wlan0 is down. Triggering recovery.\n"
                    + "[  102.400000][T1] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n"
                    + "[  103.000000][T1] OPAIRSHARESTABSS: remove vdev=1 no_fw=1 status=0\n"
                    + "[  104.000000][T1] OPAIRSHAREABANDON: vdev=2 pending=3 still_held=1 puts=4\n"
                    + "[  105.000000][T1] OPAIRSHAREINIT: start failed stage=sta-connection-in-progress rc=-114\n"
                    + "# 1 more counted from the dumps are no longer in the kernel log (it begins at [90.000000])\n", kernel);

            // Device phase 4: the asserts had left the kernel log, and what was left of the kind
            // was an ordinary stop and unload (the de-init's QMI disconnect, an abandon with
            // nothing pending). Not one of those is a restart's; one line says where they went.
            String unload = "[39417.531257] OPAIRSHAREABANDON: vdev=255 pending=0 still_held=0 puts=25\n"
                    + "[39418.234810] qca_cld3_peach_v2: Driver De-initialized\n"
                    + "[39418.381534] msm_pcie_disable: PCIe: Assert the reset of endpoint of RC0.\n"
                    + "[39418.384185] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n"
                    + "[39443.331247] cnss: QMI WLFW service disconnected, state: 0x32fa6000\n";
            write(new File(root, "dmesg.txt"), "[39400.000000][T1] wlan: the oldest line left\n" + unload);
            for (int i = 0; i < 2; i++) {
                File d = new File(dumps, "wlan_driver_2026122007192" + i + ".elf");
                write(d, "dump");
                assertTrue(d.setLastModified(now - 3000));
            }
            assertEquals(head + "# the 4 firmware restart(s) counted from this boot's dumps are no longer in the kernel"
                    + " log (it begins at [39400.000000])\n", runWithBin(kernelScript, bin));
            // No dump, nothing of a restart in the log: said, and still none of the unload's lines.
            File noDumps = new File(root, "none");
            assertTrue(noDumps.mkdirs());
            assertEquals(head + "# no firmware restart in this boot's kernel log\n",
                    runWithBin(DiagBundle.fwRestartKernelScript(noDumps.getPath()), bin));
            // A restart, and an unload long after it: the restart's lines, not the unload's.
            write(new File(root, "dmesg.txt"), "[39300.000000][T1] cnss: fatal: Asserted in wlan_fw.c:77\n"
                    + "[39301.000000][T1] cnss: QMI WLFW service disconnected, state: 0x1\n" + unload);
            assertEquals(head + "# restart 1 at [39300.000000]\n[39300.000000][T1] cnss: fatal: Asserted in wlan_fw.c:77\n"
                    + "[39301.000000][T1] cnss: QMI WLFW service disconnected, state: 0x1\n"
                    + "# 3 more counted from the dumps are no longer in the kernel log (it begins at [39300.000000])\n",
                    runWithBin(kernelScript, bin));
            // What leaves the phone: the addresses masked, peer_he kept.
            write(new File(root, "dmesg.txt"), restart);
            kernel = runWithBin(kernelScript, bin);
            String sent = com.oshare.airdrop.crash.Scrub.tail(kernel, 6 * 1024);
            assertFalse(sent, sent.contains("33:44:55") || sent.contains("33:44:66"));
            assertTrue(sent, sent.contains("peer_he=1"));
            String bundled = DiagSanitizer.sanitizeText(kernel);
            assertFalse(bundled, bundled.contains("33:44:55"));
            assertTrue(bundled, bundled.contains("peer_he=1"));
            // Both are in the root probe the reports and the bundle run: the line in its snapshot,
            // the kernel block at the end of its dmesg section.
            String probe = read(new File(System.getProperty("user.dir"),
                    "src/main/java/com/oshare/airdrop/DiagBundle.java"));
            assertTrue(probe.contains("+ fwRestartSummaryScript(RAMDUMP_DIR)")
                    && probe.indexOf("+ fwRestartKernelScript(RAMDUMP_DIR)") < probe.indexOf("+ \"echo '\" + MARKER_AWDLD + \"'; \""));
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
                walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
            }
        }
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void write(File file, String text) throws IOException {
        Files.write(file.toPath(), text.getBytes(StandardCharsets.ISO_8859_1));
    }
}
