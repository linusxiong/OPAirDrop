package com.oshare.airdrop;

import com.oshare.airdrop.net.BootModuleManager;
import com.oshare.airdrop.net.RootInfo;
import com.oshare.airdrop.net.Su;
import com.oshare.airdrop.ui.SettingsFile;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 日志压缩导出与一键导出脱敏诊断包。
 *
 * <p>脱敏诊断包（{@code opairdrop-diag-YYYYMMDD-HHmmss.zip}）包含：
 * <ul>
 *   <li>{@code snapshot.txt}：脱敏设备/ROM/内核/Root/LSPosed/射频拓扑/驱动参数与模块状态</li>
 *   <li>{@code dmesg.log}：过滤并脱敏后的无线/驱动内核日志（无 Root 时记录明确提示，不阻断导出）</li>
 *   <li>{@code pstore.log}：上次异常重启的 {@code /sys/fs/pstore/} 内核崩溃日志（存在时自动附带，已脱敏）</li>
 *   <li>{@code kernel-crash.log}：ColorOS 把内核崩溃留在 pstore 以外的地方（上次内核日志、minidump、
 *       dropbox），这里是它们的目录清单和摘录（存在时附带，已脱敏；只进诊断包，不进崩溃报告）</li>
 *   <li>{@code daemon/awdld.log}、{@code daemon/guard.log}（及可选 {@code boot-module.log}/{@code hans.log}/{@code netfix.log}/{@code 5g-blind.log}）：脱敏后的守护、开机模块与保活日志</li>
 *   <li>{@code settings.conf}：脱敏后的应用配置文件</li>
 *   <li>{@code logs/airdrop-YYYY-MM-DD.log}：全部留存运行日志（纯 {@code .log} 后缀，已脱敏）</li>
 * </ul>
 */
public final class DiagBundle {

    public static final String MIME_ZIP = "application/zip";
    private static final String MARKER_DMESG = "===OPAIRDROP_DMESG_BEGIN===";
    private static final String MARKER_AWDLD = "===OPAIRDROP_AWDLD_LOG_BEGIN===";
    private static final String MARKER_GUARD = "===OPAIRDROP_GUARD_LOG_BEGIN===";
    private static final String MARKER_HANS = "===OPAIRDROP_HANS_LOG_BEGIN===";
    private static final String MARKER_NETFIX = "===OPAIRDROP_NETFIX_LOG_BEGIN===";
    private static final String MARKER_BLIND5G = "===OPAIRDROP_BLIND5G_LOG_BEGIN===";
    private static final String MARKER_BOOTMOD = "===OPAIRDROP_BOOT_MODULE_LOG_BEGIN===";
    private static final String MARKER_PSTORE = "===OPAIRDROP_PSTORE_BEGIN===";

    /** {@link #crashLogScript} 的总时限：解压 minidump 最慢，超时只丢这一段，已读到的照样打包。 */
    private static final long CRASH_LOG_TIMEOUT_MS = 20_000L;
    static final String CRASH_LOG_ENTRY = "kernel-crash.log";

    /** 单份待打包日志。 */
    public static final class LogEntry {
        public final String name;
        public final byte[] content;

        public LogEntry(String name, byte[] content) {
            this.name = name;
            this.content = content != null ? content : new byte[0];
        }
    }

    /** 诊断包 / 日志压缩包导出结果。 */
    public static final class BundleResult {
        public final String fileName;
        public final String displayPath;
        public final Uri contentUri;
        public final int logCount;
        public final int daemonLogCount;
        public final long totalBytes;
        public final boolean rootOk;
        public final boolean hasDmesg;

        public BundleResult(String fileName, String displayPath, Uri contentUri,
                            int logCount, int daemonLogCount, long totalBytes,
                            boolean rootOk, boolean hasDmesg) {
            this.fileName = fileName;
            this.displayPath = displayPath;
            this.contentUri = contentUri;
            this.logCount = logCount;
            this.daemonLogCount = daemonLogCount;
            this.totalBytes = totalBytes;
            this.rootOk = rootOk;
            this.hasDmesg = hasDmesg;
        }
    }

    private DiagBundle() {}

    /**
     * 将私有目录中全部留存运行日志（最多 7 天）压缩为单个 {@code opairdrop-logs-YYYYMMDD-HHmmss.zip}
     * 导出到 {@code /sdcard/Documents/AirDrop/}；包内每个日志文件均保持纯 {@code .log} 后缀。
     */
    public static BundleResult exportLogsZip(Context ctx) throws IOException {
        Context app = ctx.getApplicationContext();
        Diagnostics.flush();

        File[] logFiles = Diagnostics.listLogFiles(app);
        List<LogEntry> logs = new ArrayList<>(logFiles.length);
        for (File file : logFiles) {
            byte[] data = Diagnostics.readAll(file);
            if (data.length > 0) {
                logs.add(new LogEntry(file.getName(), data));
            }
        }
        if (logs.isEmpty()) {
            return new BundleResult("", "", null, 0, 0, 0L, false, false);
        }

        byte[] zipBytes = buildRawLogsZipBytes(logs);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String fileName = "opairdrop-logs-" + stamp + ".zip";
        Uri uri = Diagnostics.writeToMediaStore(app.getContentResolver(), fileName, MIME_ZIP, zipBytes);
        return new BundleResult(
                fileName,
                Diagnostics.PATH + "/" + fileName,
                uri,
                logs.size(),
                0,
                zipBytes.length,
                false,
                false);
    }

    /**
     * 采集并导出完整脱敏诊断包到 {@code /sdcard/Documents/AirDrop/}（后台线程调用）。
     */
    public static BundleResult export(Context ctx) throws IOException {
        Context app = ctx.getApplicationContext();
        Diagnostics.flush();

        StringBuilder snapshot = new StringBuilder(Diagnostics.buildBaseSnapshot(app));
        RootInfo.Snapshot rootInfo = RootInfo.get();
        snapshot.append("Root 管理器: ");
        if (!rootInfo.checked) {
            snapshot.append("尚未探测");
        } else if (rootInfo.granted) {
            snapshot.append("已授权");
            if (!rootInfo.manager.isEmpty()) {
                snapshot.append(" (").append(rootInfo.manager);
                if (!rootInfo.version.isEmpty()) {
                    snapshot.append(' ').append(rootInfo.version);
                }
                snapshot.append(')');
            }
        } else {
            snapshot.append("未授权");
            if (!rootInfo.manager.isEmpty()) {
                snapshot.append(" (").append(rootInfo.manager).append(')');
            }
        }
        snapshot.append(" | su=").append(Su.suBinary()).append('\n');

        // Root 探测（Su.sh）与本地日志读取互相独立，并行执行以缩短总导出耗时。
        ExecutorService probePool = Executors.newSingleThreadExecutor();
        // The crash-log scan runs only after the root probe got through: a second su without a
        // grant would put a second root prompt in front of the person.
        Future<RootProbe> probeFuture = probePool.submit(() -> {
            RootProbe p = probeRootDetails(app);
            return p.rootOk ? p.withCrashLogs(probeCrashLogs()) : p;
        });

        String settingsText = readTextIfExists(SettingsFile.of(app));

        File[] logFiles = Diagnostics.listLogFiles(app);
        List<LogEntry> logs = new ArrayList<>(logFiles.length);
        for (File file : logFiles) {
            byte[] data = Diagnostics.readAll(file);
            if (data.length > 0) {
                logs.add(new LogEntry(file.getName(), data));
            }
        }

        RootProbe probe;
        try {
            probe = probeFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            probe = new RootProbe(false, false, "Root 探测: 已中断\n",
                    "# Root 探测被中断\n", Collections.emptyMap(), "");
        } catch (ExecutionException e) {
            probe = new RootProbe(false, false, "Root 探测: 异常 (" + e.getCause() + ")\n",
                    "# Root 探测异常\n", Collections.emptyMap(), "");
        } finally {
            probePool.shutdown();
        }
        snapshot.append(probe.snapshotSection);
        // How the factory Wi-Fi stack looks to each driver pack: factory driver version,
        // every pack's modcheck verdict with all mismatched symbols, and the ABI table that
        // `tools/abi-check.py` checks a new pack against. Read-only; only with root granted.
        if (probe.rootOk) {
            String survey = com.oshare.airdrop.net.DriverSetup.survey(app);
            snapshot.append("===== 驱动包比对 (awdl-stack.sh survey) =====\n")
                    .append(survey == null ? "未能运行\n" : survey);
        }

        byte[] zipBytes = buildZipBytes(
                snapshot.toString(),
                probe.dmesgSection,
                settingsText,
                logs,
                probe.daemonLogs,
                probe.pstoreSection,
                probe.crashLogsSection);

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String fileName = "opairdrop-diag-" + stamp + ".zip";
        ContentResolver resolver = app.getContentResolver();
        Uri uri = Diagnostics.writeToMediaStore(resolver, fileName, MIME_ZIP, zipBytes);
        return new BundleResult(
                fileName,
                Diagnostics.PATH + "/" + fileName,
                uri,
                logs.size(),
                probe.daemonLogs.size(),
                zipBytes.length,
                probe.rootOk,
                probe.hasDmesg);
    }

    /** 纯内存将多日运行日志压缩为 ZIP（保留纯 {@code .log} 后缀，不做脱敏）。 */
    public static byte[] buildRawLogsZipBytes(List<LogEntry> logs) throws IOException {
        int estRaw = 0;
        if (logs != null) {
            for (LogEntry entry : logs) {
                if (entry != null) {
                    estRaw += entry.content.length;
                }
            }
        }
        int initCap = Math.min(4 * 1024 * 1024, Math.max(64 * 1024, estRaw / 4));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        Set<String> usedNames = new LinkedHashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.setLevel(Deflater.BEST_SPEED);
            if (logs != null) {
                for (LogEntry entry : logs) {
                    if (entry == null || entry.content.length == 0) {
                        continue;
                    }
                    String normalized = DiagSanitizer.normalizeLogFileName(entry.name);
                    if (!usedNames.add(normalized)) {
                        continue;
                    }
                    ZipEntry ze = new ZipEntry(normalized);
                    zos.putNextEntry(ze);
                    zos.write(entry.content);
                    zos.closeEntry();
                }
            }
        }
        return baos.toByteArray();
    }

    /** 兼容四参重载（无额外守护日志）。 */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs) throws IOException {
        return buildZipBytes(snapshotText, dmesgText, settingsText, logs, Collections.emptyMap());
    }

    /** 兼容五参重载（无 pstore 崩溃日志）。 */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs,
            Map<String, String> daemonLogs) throws IOException {
        return buildZipBytes(snapshotText, dmesgText, settingsText, logs, daemonLogs, "");
    }

    /** 兼容六参重载（无 pstore 以外的内核崩溃日志）。 */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs,
            Map<String, String> daemonLogs,
            String pstoreText) throws IOException {
        return buildZipBytes(snapshotText, dmesgText, settingsText, logs, daemonLogs, pstoreText, "");
    }

    /**
     * 纯内存组装脱敏诊断 ZIP（无 Android 依赖，供单测直接验证结构与脱敏效果）。
     */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs,
            Map<String, String> daemonLogs,
            String pstoreText,
            String crashLogsText) throws IOException {
        // 预先过滤并去重待脱敏的运行日志，多文件时并行脱敏以充分利用多核 CPU
        List<String> logPaths = new ArrayList<>();
        List<byte[]> logRawContents = new ArrayList<>();
        Set<String> usedNames = new LinkedHashSet<>();
        int totalLogBytes = 0;
        if (logs != null) {
            for (LogEntry entry : logs) {
                if (entry == null || entry.content.length == 0) {
                    continue;
                }
                String normalized = DiagSanitizer.normalizeLogFileName(entry.name);
                String path = "logs/" + normalized;
                if (!usedNames.add(path)) {
                    continue;
                }
                logPaths.add(path);
                logRawContents.add(entry.content);
                totalLogBytes += entry.content.length;
            }
        }

        // One sanitizer run for the whole bundle: an address has one token in every entry of it.
        DiagSanitizer.Run run = DiagSanitizer.newRun();
        byte[][] sanitizedLogBytes = sanitizeLogsParallel(logRawContents, totalLogBytes, run);

        int initCap = Math.min(4 * 1024 * 1024, Math.max(64 * 1024, totalLogBytes / 4));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.setLevel(Deflater.BEST_SPEED);
            writeUtf8Entry(zos, "snapshot.txt",
                    DiagSanitizer.sanitizeText(snapshotText != null ? snapshotText : "", run));
            writeUtf8Entry(zos, "dmesg.log",
                    DiagSanitizer.sanitizeText(dmesgText != null ? dmesgText : "", run));
            if (pstoreText != null && !pstoreText.isEmpty()) {
                writeUtf8Entry(zos, "pstore.log", DiagSanitizer.sanitizeText(pstoreText, run));
            }
            if (crashLogsText != null && !crashLogsText.isEmpty()) {
                writeUtf8Entry(zos, CRASH_LOG_ENTRY, DiagSanitizer.sanitizeText(crashLogsText, run));
            }
            if (settingsText != null && !settingsText.isEmpty()) {
                writeUtf8Entry(zos, "settings.conf",
                        DiagSanitizer.sanitizeSettingsConf(settingsText));
            }
            if (daemonLogs != null) {
                for (Map.Entry<String, String> item : daemonLogs.entrySet()) {
                    String content = item.getValue();
                    if (content == null || content.isEmpty()) {
                        continue;
                    }
                    String normalized = DiagSanitizer.normalizeLogFileName(item.getKey());
                    String path = "daemon/" + normalized;
                    if (!usedNames.add(path)) {
                        continue;
                    }
                    writeUtf8Entry(zos, path, DiagSanitizer.sanitizeText(content, run));
                }
            }
            for (int i = 0; i < logPaths.size(); i++) {
                ZipEntry ze = new ZipEntry(logPaths.get(i));
                zos.putNextEntry(ze);
                zos.write(sanitizedLogBytes[i]);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[][] sanitizeLogsParallel(List<byte[]> rawContents, int totalBytes, DiagSanitizer.Run run) {
        int n = rawContents.size();
        byte[][] out = new byte[n][];
        if (n == 0) {
            return out;
        }
        int threads = (n >= 2 && totalBytes >= 64 * 1024)
                ? Math.min(n, Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors())))
                : 1;
        if (threads <= 1) {
            for (int i = 0; i < n; i++) {
                String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                out[i] = DiagSanitizer.sanitizeText(raw, run).getBytes(StandardCharsets.UTF_8);
            }
            return out;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<byte[]>> futures = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final byte[] rawBytes = rawContents.get(i);
            futures.add(pool.submit(() -> {
                String raw = new String(rawBytes, StandardCharsets.UTF_8);
                return DiagSanitizer.sanitizeText(raw, run).getBytes(StandardCharsets.UTF_8);
            }));
        }
        try {
            for (int i = 0; i < n; i++) {
                try {
                    out[i] = futures.get(i).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                    out[i] = DiagSanitizer.sanitizeText(raw, run).getBytes(StandardCharsets.UTF_8);
                } catch (ExecutionException e) {
                    String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                    out[i] = DiagSanitizer.sanitizeText(raw, run).getBytes(StandardCharsets.UTF_8);
                }
            }
        } finally {
            pool.shutdown();
        }
        return out;
    }

    private static void writeUtf8Entry(ZipOutputStream zos, String entryName, String content)
            throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        zos.putNextEntry(entry);
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String readTextIfExists(File file) {
        if (file == null || !file.isFile()) {
            return "";
        }
        try {
            byte[] data = Diagnostics.readAll(file);
            return data.length == 0 ? "" : new String(data, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    /**
     * What a crash report carries besides its own log tail: the same pieces the exported
     * bundle is made of (snapshot, filtered dmesg, daemon logs, pstore, settings), collected
     * once with root. Unsanitized here; {@code CrashReporter} scrubs and trims each piece.
     */
    public static final class ReportContext {
        public final boolean rootOk;
        public final String snapshot;
        public final String dmesg;
        public final Map<String, String> daemonLogs;
        public final String pstore;
        public final String settings;

        ReportContext(boolean rootOk, String snapshot, String dmesg, Map<String, String> daemonLogs,
                      String pstore, String settings) {
            this.rootOk = rootOk;
            this.snapshot = snapshot;
            this.dmesg = dmesg;
            this.daemonLogs = daemonLogs;
            this.pstore = pstore;
            this.settings = settings;
        }
    }

    /**
     * The exported bundle lists every root module by name; a crash report is sent without
     * anyone looking, so it keeps only how many there are and the ones that conflict
     * (those ship their own qca/wonder and are what a driver failure needs to know).
     */
    static String summarizeRootModules(String section) {
        StringBuilder out = new StringBuilder(section.length());
        for (String line : section.split("\n", -1)) {
            if (line.startsWith("Root模块: ")) {
                String body = line.substring("Root模块: ".length()).trim();
                if (body.isEmpty() || "none".equals(body)) {
                    out.append(line).append('\n');
                    continue;
                }
                int count = 0;
                StringBuilder conflicts = new StringBuilder();
                for (String m : body.split("\\s+")) {
                    if (m.isEmpty()) {
                        continue;
                    }
                    count++;
                    if (m.contains("[CONFLICT:ko]")) {
                        conflicts.append(conflicts.length() == 0 ? "" : " ").append(m);
                    }
                }
                out.append("Root模块: ").append(count).append(" 个")
                        .append(conflicts.length() == 0 ? "" : "，冲突: " + conflicts).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        // split(-1) keeps the trailing empty piece; drop the newline it added.
        return out.length() > 0 ? out.substring(0, out.length() - 1) : "";
    }

    /**
     * The snapshot's daemon line: the running {@code awdld} (the one with {@code --ctl}), whether
     * it runs the packaged binary in {@code kernelDir} -- by content, as the script's daemon_stale
     * -- and since when. {@code 守护进程: pid=N binary=packaged|previous (running <sha12>, packaged
     * <sha12>) since=<time>}, or {@code 守护进程: none}. An app update leaves the previous build's
     * daemon running until it is replaced (DaemonRefresh).
     *
     * <p>{@code since} is when the process started: field 22 of {@code /proc/<pid>/stat} (clock
     * ticks after boot), read after the last {@code ") "} -- a comm may hold spaces and
     * parentheses -- over {@code CLK_TCK}, plus {@code btime} of {@code /proc/stat}. Not {@code
     * stat -c %Y /proc/<pid>}: that is when the {@code /proc} entry was first looked up (it said
     * 22:11:23 for a daemon started at 22:08:15). The sum is awk's: mksh's arithmetic is 32 bits,
     * and the ticks pass 2^31 after 248 days up at 100 Hz.
     */
    public static String daemonLineScript(String kernelDir) {
        return "DP=''; for p in $(pidof awdld 2>/dev/null); do "
                // cat, then tr: toybox tr retries a failed read of a gone process for ever (proc_cmdline).
                + "  cat /proc/$p/cmdline 2>/dev/null | tr '\\000' ' ' | grep -q -- '--ctl' && { DP=$p; break; }; "
                + "done; "
                + "if [ -n \"$DP\" ]; then "
                + "  DR=$(sha256sum /proc/$DP/exe 2>/dev/null | cut -c1-12); DK=$(sha256sum '" + kernelDir + "/awdld' 2>/dev/null | cut -c1-12); "
                + "  if [ -n \"$DR\" ] && [ \"$DR\" = \"$DK\" ]; then DB=packaged; else DB=\"previous (running ${DR:-?}, packaged ${DK:-?})\"; fi; "
                + "  DT=$(sed 's/.*) //' /proc/$DP/stat 2>/dev/null | awk '{ print $20 }'); "
                + "  DHZ=$(getconf CLK_TCK 2>/dev/null); "
                + "  DS=$(awk -v t=\"$DT\" -v hz=\"${DHZ:-100}\" '/^btime / { if (t ~ /^[0-9]+$/ && hz + 0 > 0) printf \"%d\", $2 + t / hz }' /proc/stat 2>/dev/null); "
                + "  if [ -n \"$DS\" ]; then DS=$(date -d \"@$DS\" +%Y-%m-%dT%H:%M:%S 2>/dev/null || echo \"$DS\"); else DS='?'; fi; "
                + "  echo \"守护进程: pid=$DP binary=$DB since=$DS\"; "
                + "else echo '守护进程: none'; fi; ";
    }

    /** Where the Wi-Fi firmware's crash dumps land on these phones. */
    static final String RAMDUMP_DIR = "/data/vendor/ramdump";

    /**
     * This boot's Wi-Fi ramdumps under {@code dir} ({@code wlan_driver_*.elf}, {@code
     * ramdump_wlan.elf} written since the boot), into the shell: {@code FN} how many, {@code FL}
     * the newest one's mtime, {@code FW} up to ten {@code name@HH:MM:SS}. Names and times only.
     */
    static String dumpCountScript(String dir) {
        return "FBT=$(( $(date +%s) - $(cut -d. -f1 /proc/uptime) )); FN=0; FL=0; FW=''; "
                + "for f in '" + dir + "'/wlan_driver_*.elf '" + dir + "'/ramdump_wlan.elf; do "
                + "  [ -f \"$f\" ] || continue; "
                + "  m=$(stat -c %Y \"$f\" 2>/dev/null) || continue; "
                + "  [ \"$m\" -ge \"$FBT\" ] 2>/dev/null || continue; "
                + "  FN=$((FN + 1)); [ \"$m\" -gt \"$FL\" ] && FL=$m; "
                + "  [ \"$FN\" -le 10 ] && FW=\"$FW $(basename \"$f\")@$(date -d \"@$m\" +%H:%M:%S 2>/dev/null || echo \"$m\")\"; "
                + "done; ";
    }

    /**
     * The snapshot's firmware-restart line for this boot, from the dumps ({@link
     * #dumpCountScript}): {@code 固件重启: fw_restarts=N last=<time|none> [files=[name@HH:MM:SS
     * ...]]}. The dumps themselves never leave the phone.
     */
    public static String fwRestartSummaryScript(String dir) {
        return dumpCountScript(dir)
                + "if [ \"$FL\" -gt 0 ]; then FLT=$(date -d \"@$FL\" +%Y-%m-%dT%H:%M:%S 2>/dev/null || echo \"$FL\"); else FLT=none; fi; "
                + "echo \"固件重启: fw_restarts=$FN last=$FLT${FW:+ files=[${FW# }]}\"; ";
    }

    /**
     * This boot's firmware restarts in the kernel log, anchored on the lines only a restart prints:
     * the cnss assert, the hang event, {@code hdd_wlan_shutdown} (the SSR shutdown, not the unload)
     * and the wonder SSR hook. Each restart (anchors within {@value #FW_GROUP_S} s of each other) is
     * headed {@code # restart N at [t]}, with the {@code OPAIRSHARETARGET: create}, {@code
     * OPAIRSHARETARGETASSOC} and {@code OPAIRSHARETDLS: state=CONNECTED} lines of the 2 s before it
     * marked {@code before-assert}; what follows a restart -- the QMI service going away, a station
     * removed for want of firmware, our abandon and init-failure lines -- is shown only within
     * {@value #FW_FOLLOW_S} s after its last anchor. Our own stop and install print those too (the
     * QMI disconnect after the driver's de-init, an abandon with nothing pending): outside a
     * restart they are not shown. When the dumps count restarts the kernel log no longer holds, one
     * line says so, with where the log now begins. Peer addresses go through the redaction as
     * every kernel line does; {@code peer_he=} is no address and stays.
     */
    public static String fwRestartKernelScript(String dumpDir) {
        return dumpCountScript(dumpDir)
                + "echo '# 本次开机的固件重启（以断言 / SSR 行为准；断言前 2 秒的建链行标 before-assert）:'; "
                + "dmesg 2>/dev/null | awk -v dumps=\"$FN\" -v grp=" + FW_GROUP_S + " -v follow=" + FW_FOLLOW_S + " '"
                + "function ts(l, s) { s = l; sub(/^\\[ */, \"\", s); sub(/\\].*/, \"\", s); return s + 0 } "
                + "BEGIN { last = -1; first = -1 } "
                + "{ t = ts($0); if (first < 0) first = t } "
                + "/OPAIRSHARETARGET: create|OPAIRSHARETARGETASSOC|OPAIRSHARETDLS: state=CONNECTED/ "
                + "  { n++; k = n % 64; bt[k] = t; bl[k] = $0; next } "
                + "/cnss: .*Asserted in|Received firmware hang event|hdd_wlan_shutdown|\\[wonder\\]\\[ssr\\]/ { "
                + "  if (last < 0 || t - last > grp) { "
                + "    g++; printf \"# restart %d at [%.6f]\\n\", g, t; "
                + "    for (i = (n > 63 ? n - 63 : 1); i <= n; i++) { k = i % 64; "
                + "      if (bt[k] >= t - 2 && bt[k] <= t) print \"before-assert \" bl[k] } } "
                + "  last = t; print; next } "
                + "/QMI WLFW service disconnected|OPAIRSHARESTABSS: remove .* no_fw=1|OPAIRSHAREABANDON|OPAIRSHAREINIT: (start )?failed stage=/ "
                + "  { if (last >= 0 && t - last <= follow) print } "
                + "END { "
                + "  if (g == 0 && dumps > 0) "
                + "    printf \"# the %d firmware restart(s) counted from this boot\\047s dumps are no longer in the kernel log (it begins at [%.6f])\\n\", dumps, first; "
                + "  else if (g == 0) print \"# no firmware restart in this boot\\047s kernel log\"; "
                + "  else if (dumps > g) "
                + "    printf \"# %d more counted from the dumps are no longer in the kernel log (it begins at [%.6f])\\n\", dumps - g, first }"
                + "' | tail -n 150; ";
    }

    /** Anchors of one restart lie within this many seconds of each other. */
    static final int FW_GROUP_S = 10;
    /** What follows a restart (QMI gone, stations removed, our abandon) is its own within this many seconds. */
    static final int FW_FOLLOW_S = 60;

    /** Collects a {@link ReportContext}. Runs {@code su}; call on a background thread. */
    public static ReportContext reportContext(Context ctx) {
        Context app = ctx.getApplicationContext();
        StringBuilder snapshot = new StringBuilder(Diagnostics.buildBaseSnapshot(app, true));
        RootInfo.Snapshot rootInfo = RootInfo.get();
        snapshot.append("Root 管理器: ").append(rootInfo.granted ? "已授权" : "未授权");
        if (!rootInfo.manager.isEmpty()) {
            snapshot.append(" (").append(rootInfo.manager).append(')');
        }
        snapshot.append('\n');
        String settings = readTextIfExists(SettingsFile.of(app));
        String settingsText = settings.isEmpty() ? "" : DiagSanitizer.sanitizeSettingsConf(settings);
        // No su without a grant: on a manager set to "ask" it would put a root prompt in front
        // of the user for every report, and a refusal would do it again on every flush.
        if (!rootInfo.granted) {
            return new ReportContext(false, snapshot.toString(), "", Collections.emptyMap(), "",
                    settingsText);
        }
        RootProbe probe = probeRootDetails(app);
        snapshot.append(summarizeRootModules(probe.snapshotSection));
        return new ReportContext(probe.rootOk, snapshot.toString(), probe.dmesgSection,
                probe.daemonLogs, probe.pstoreSection, settingsText);
    }

    /** A survey without its {@code ABIDUMP} block: ~20 KB that a driver failure report does not need. */
    public static String withoutAbiTable(String survey) {
        if (survey == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(survey.length(), 16 * 1024));
        boolean inTable = false;
        for (String line : survey.split("\n", -1)) {
            if (line.startsWith("ABIDUMP 1 ")) {
                inTable = true;
                out.append("ABIDUMP (table omitted)\n");
                continue;
            }
            if (inTable) {
                inTable = !line.startsWith("ABIDUMP end");
                continue;
            }
            if (!line.isEmpty()) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static final class RootProbe {
        final boolean rootOk;
        final boolean hasDmesg;
        final String snapshotSection;
        final String dmesgSection;
        final Map<String, String> daemonLogs;
        final String pstoreSection;
        final String crashLogsSection;

        RootProbe(boolean rootOk, boolean hasDmesg, String snapshotSection,
                  String dmesgSection, Map<String, String> daemonLogs, String pstoreSection) {
            this(rootOk, hasDmesg, snapshotSection, dmesgSection, daemonLogs, pstoreSection, "");
        }

        private RootProbe(boolean rootOk, boolean hasDmesg, String snapshotSection,
                          String dmesgSection, Map<String, String> daemonLogs, String pstoreSection,
                          String crashLogsSection) {
            this.rootOk = rootOk;
            this.hasDmesg = hasDmesg;
            this.snapshotSection = snapshotSection;
            this.dmesgSection = dmesgSection;
            this.daemonLogs = daemonLogs;
            this.pstoreSection = pstoreSection != null ? pstoreSection : "";
            this.crashLogsSection = crashLogsSection != null ? crashLogsSection : "";
        }

        RootProbe withCrashLogs(String crashLogs) {
            return new RootProbe(rootOk, hasDmesg, snapshotSection, dmesgSection, daemonLogs,
                    pstoreSection, crashLogs);
        }
    }

    /**
     * pstore 以外的内核崩溃现场，单独一次 {@code su}（{@link #CRASH_LOG_TIMEOUT_MS}），超时只丢这一段。
     * 只给诊断包用：崩溃报告自己读上次内核日志（{@code CrashReporter}），不必每次发报告都解压 minidump。
     */
    private static String probeCrashLogs() {
        Su.Result r = Su.sh(crashLogScript(""), CRASH_LOG_TIMEOUT_MS);
        if (!r.started) {
            return "";
        }
        String out = r.output == null ? "" : r.output.trim();
        if (r.timedOut) {
            out += "\n# 超过 " + (CRASH_LOG_TIMEOUT_MS / 1000) + " 秒没读完，以上是已经读到的部分\n";
        }
        return out.isEmpty() ? "" : out + "\n";
    }

    /**
     * 列出并摘录 ColorOS 存内核崩溃的几处地方（upstream fe80535 / 0187e55 的做法，加上 15T 上实测的位置）。
     *
     * <p>15T（ColorOS 16）内核崩溃后 {@code /sys/fs/pstore} 是空的，开机原因只写 {@code reboot}；真正的
     * 现场在 {@code /data/persist_log/backup/SYSTEM_LAST_KMSG.txt}（上次内核日志的最后 256 KB）和
     * {@code /mnt/vendor/oplusreserve/media/log/minidump/SYSTEM_LAST_KMSG@…dat.gz}（内含
     * {@code minidump.bin} 的 tar.gz）。其余目录来自上游，本分支没有实测。
     *
     * <p>每处只取最新的一份，解压量有上限（文本成员 8 MiB、minidump 128 MiB），输出只留可打印字符，
     * minidump 只摘崩溃相关的行。{@code root} 是测试用的路径前缀，真机为空串。
     */
    static String crashLogScript(String root) {
        return "R='" + root.replace("'", "") + "'\n"
                + "printable() { tr -cd '\\11\\12\\15\\40-\\176'; }\n"
                + "show() {\n"
                + "  f=$1; [ -f \"$f\" ] && [ -r \"$f\" ] || return 0\n"
                + "  echo \"===== ${f#$R} ($(wc -c < \"$f\" 2>/dev/null | tr -d ' ') bytes,"
                + " modified $(date -r \"$f\" '+%Y-%m-%d %H:%M:%S' 2>/dev/null)) =====\"\n"
                + "  case \"$f\" in\n"
                + "    *.tar.gz|*.tgz|*.gz)\n"
                + "      list=$(tar -tzf \"$f\" 2>/dev/null | head -n 30)\n"
                + "      if [ -n \"$list\" ]; then\n"
                + "        echo \"$list\"\n"
                + "        for m in $(printf '%s\\n' \"$list\" | grep -iE 'kmsg|dmesg|summary|panic|crash|\\.txt$|\\.log$' | head -n 3); do\n"
                + "          echo \"--- $m ---\"\n"
                + "          tar -xzOf \"$f\" \"$m\" 2>/dev/null | head -c 8388608 | printable | tail -c 131072; echo\n"
                + "        done\n"
                + "        for m in $(printf '%s\\n' \"$list\" | grep -iE 'minidump|ramdump|\\.bin$' | head -n 1); do\n"
                + "          echo \"--- $m (crash lines) ---\"\n"
                + "          tar -xzOf \"$f\" \"$m\" 2>/dev/null | head -c 134217728 | printable"
                + " | grep -E -C 8 'Kernel panic|kernel BUG|Oops|Call trace:|Unable to handle|KCFI|netdev_run_todo|OPAIRSHARE|wonder'"
                + " | tail -c 65536; echo\n"
                + "        done\n"
                + "      else\n"
                + "        gzip -dc < \"$f\" 2>/dev/null | head -c 8388608 | printable | tail -c 262144; echo\n"
                + "      fi ;;\n"
                + "    *.bin|*.elf|*.img|*.raw|*.dmp|*.zip) echo '(binary, not read)' ;;\n"
                + "    *) cat \"$f\" 2>/dev/null | printable | tail -c 262144; echo ;;\n"
                + "  esac\n"
                + "}\n"
                + "echo \"abnormal reboot props: $(getprop 2>/dev/null | grep -i abnormalreboot | tr '\\n' ' ')\"\n"
                + "for d in \"$R/data/system/shutdown-checkpoints\"; do\n"
                + "  [ -d \"$d\" ] && { echo \"===== ls ${d#$R} =====\"; ls -lt \"$d\" 2>/dev/null | head -n 5; }\n"
                + "done\n"
                + "show \"$R/data/persist_log/backup/SYSTEM_LAST_KMSG.txt\"\n"
                + "for d in \"$R/mnt/vendor/oplusreserve/media/log/minidump\" \"$R/data/oplus/log/DCS/de/minidump\""
                + " \"$R/data/persist_log/DCS/de/minidump\" \"$R/data/persist_log/TMP/kernel\""
                + " \"$R/data/persist_log/kernel\" \"$R/data/oplus/log/minidump\" \"$R/data/vendor/ramdump\"; do\n"
                + "  [ -d \"$d\" ] || continue\n"
                + "  echo \"===== ls ${d#$R} =====\"; ls -lt \"$d\" 2>/dev/null | head -n 20\n"
                + "  newest=$(ls -t \"$d\" 2>/dev/null | head -n 1)\n"
                + "  [ -n \"$newest\" ] && show \"$d/$newest\"\n"
                + "done\n"
                + "DB=\"$R/data/system/dropbox\"\n"
                + "if [ -d \"$DB\" ]; then\n"
                + "  hits=$(ls -t \"$DB\" 2>/dev/null | grep -E '^SYSTEM_LAST_KMSG|panic|minidump' | head -n 15)\n"
                + "  if [ -n \"$hits\" ]; then\n"
                + "    echo \"===== dropbox (kernel) =====\"; echo \"$hits\"\n"
                + "    for n in $(echo \"$hits\" | head -n 2); do show \"$DB/$n\"; done\n"
                + "  fi\n"
                + "fi\n"
                + "true\n";
    }

    /**
     * The bundle's "守护/路由" line: the daemon, its power-state file, the receipt -- and next to the
     * receipt whether the link is asleep, by the script's own mark ({@code kernel/state/
     * stack-sleeping}, root's). The receipt says "stack up" through a sleep on purpose (see
     * StackState.State#up), and power-state is awdld's own, left at its last word when a sleep
     * through su stopped the daemon; the mark is the one that knows. {@code filesDir} is the
     * app's files directory, {@code moduleDir} the boot module's.
     */
    public static String stackLineScript(String filesDir, String moduleDir) {
        String kState = filesDir + "/kernel/state";
        return "echo -n '守护/路由: '; "
                + "APID=$(pidof awdld 2>/dev/null || echo -); "
                + "PSTATE=$(cat '" + filesDir + "/power-state' 2>/dev/null | tr '\\n' ' ' || echo -); "
                + "SSTATE=$(cat '" + filesDir + "/stack-state' 2>/dev/null | tr '\\n' ' ' || echo -); "
                + "if [ -e '" + kState + "/stack-sleeping' ]; then LINK=\"asleep since $(cat '" + kState
                + "/stack-sleeping' 2>/dev/null | head -n 1)\"; else LINK=awake; fi; "
                + "T1087=$(ip -6 rule show 2>/dev/null | grep -c 'lookup 1087'); "
                + "TUN=$(ip -6 addr show dev awdltun0 2>/dev/null | grep -c 'inet6'); "
                + "KOSHA=$(head -c 12 '" + filesDir + "/stack-ko-sha' 2>/dev/null || echo -); "
                + "BMOD='none'; [ -d " + moduleDir + " ] && { [ -f " + moduleDir + "/disable ] && BMOD='disabled' || BMOD='enabled'; }; "
                + "echo \"awdld_pid=$APID power_state=[$PSTATE] stack_state=[${SSTATE:-none}] link=[$LINK] ko_sha=$KOSHA"
                + " boot_mod=$BMOD rule_1087=$T1087 awdltun0_v6=$TUN\"; ";
    }

    private static RootProbe probeRootDetails(Context app) {
        String filesDir = app.getFilesDir().getAbsolutePath();
        String kState = filesDir + "/kernel/state";
        String cmd = "echo -n '平台/硬件: '; "
                + "echo -n \"platform=$(getprop ro.board.platform 2>/dev/null || echo -) \"; "
                + "PCI=$(for d in /sys/bus/pci/devices/*; do "
                + "  [ -r \"$d/vendor\" ] && [ -r \"$d/device\" ] || continue; "
                + "  v=$(cat \"$d/vendor\" 2>/dev/null); p=$(cat \"$d/device\" 2>/dev/null); "
                + "  case \"$v:$p\" in *17cb:*|*168c:*) echo -n \"${v#0x}:${p#0x} \" ;; esac; "
                + "done); echo \"wlan_pci=${PCI:-none}\"; "
                + "echo -n '已加载模块: '; "
                + "lsmod 2>/dev/null | awk 'NR>1 && $1 ~ /^(qca_cld3|mac80211|wonder|opairshare|cfg80211)/ {h=($4!=\"\"?\":\"$4:\"\"); printf \"%s(%s%s) \", $1, $3, h}'; echo ''; "
                + "echo -n '权限/内核门禁: '; "
                + "UID_INFO=$(id -u 2>/dev/null || echo -); "
                + "SE=$(getenforce 2>/dev/null || echo -); "
                + "MD=$(cat /proc/sys/kernel/modules_disabled 2>/dev/null || echo -); "
                + "CAP=$(awk '/^(CapEff|NoNewPrivs):/{printf \"%s%s \", $1, $2}' /proc/self/status 2>/dev/null); "
                + "echo \"uid=$UID_INFO selinux=$SE modules_disabled=$MD ${CAP}\"; "
                + "echo -n 'Root模块: '; "
                + "MODS=''; "
                + "if [ -d /data/adb/modules ]; then "
                + "  for d in /data/adb/modules/*; do "
                + "    [ -d \"$d\" ] || continue; "
                + "    bn=$(basename \"$d\"); "
                + "    if [ -f \"$d/remove\" ]; then st='remove'; "
                + "    elif [ -f \"$d/disable\" ]; then st='disabled'; "
                + "    else st='active'; fi; "
                + "    cf=''; "
                + "    if [ \"$st\" = 'active' ] && [ \"$bn\" != '" + BootModuleManager.MODULE_ID + "' ]; then "
                + "      if find \"$d\" -maxdepth 5 -type f \\( -name 'qca_cld3_peach_v2.ko*' -o -name 'wonder.ko*' \\) 2>/dev/null | grep -q .; then "
                + "        cf='[CONFLICT:ko]'; "
                + "      fi; "
                + "    fi; "
                + "    MODS=\"$MODS$bn($st)$cf \"; "
                + "  done; "
                + "fi; echo \"${MODS:-none}\"; "
                + "echo -n '射频拓扑: '; "
                + "iw dev 2>/dev/null | awk '"
                + "/^[[:space:]]*Interface / { iface=$2; type=\"\"; next } "
                + "/^[[:space:]]*type / { type=$2; next } "
                + "/^[[:space:]]*channel / { "
                + "  ch=$2; freq=\"\"; width=\"\"; "
                + "  for (i=1; i<=NF; i++) { "
                + "    if ($i ~ /^\\([0-9]+$/) { gsub(/^\\(/, \"\", $i); freq=$i } "
                + "    if ($i == \"width:\" && (i+1)<=NF) { width=$(i+1) } "
                + "  } "
                + "  if (type == \"managed\" || type == \"AP\" || type == \"IBSS\") "
                + "    printf \"%s(%s:ch%s/%sMHz/%sMHz) \", iface, type, ch, freq, width "
                + "}'; echo ''; "
                + "echo -n '驱动参数: '; "
                + "for p in passthru_sta_coexist passthru_sta_149_wide passthru_coex_modem_mode passthru_mcc_quota "
                + "  passthru_fwtype passthru_tx_encap passthru_awdl_dp_tx passthru_awdl_ackfilter passthru_awdl_auto_rate "
                + "  passthru_awdl_tx_he passthru_awdl_tx_ampdu_size passthru_awdl_tid passthru_awdl_fw_addba "
                + "  passthru_awdl_ba_auto_reneg passthru_awdl_ba_amsdu; do "
                + "  v=$(cat /sys/module/qca_cld3_peach_v2/parameters/$p 2>/dev/null || echo -); "
                + "  echo -n \"$p=$v \"; "
                + "done; echo ''; "
                + "echo -n 'RX/BA统计: '; "
                + "PDIR=/sys/module/qca_cld3_peach_v2/parameters; "
                + "for p in opairshare_native_raw_seen opairshare_native_raw_admitted "
                + "  opairshare_native_raw_ampdu opairshare_native_raw_delivered "
                + "  opairshare_native_raw_to_stack opairshare_native_raw_incomplete "
                + "  opairshare_native_raw_wrong_vdev opairshare_native_raw_bad_headroom "
                + "  opairshare_pas_null_unauthorized opairshare_pas_null_raw_delivered "
                + "  opairshare_aux_seen opairshare_aux_forwarded opairshare_aux_dropped; do "
                + "  v=$(cat \"$PDIR/$p\" 2>/dev/null || echo -); "
                + "  echo -n \"${p#opairshare_}=$v \"; "
                + "done; echo ''; "
                + "echo \"BA统计: $(cat \"$PDIR/opairshare_ba_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"RX乱序统计: $(cat \"$PDIR/opairshare_rx_order_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"DP_RX统计: $(cat \"$PDIR/opairshare_dp_rx_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"DP_TX统计: $(cat \"$PDIR/opairshare_dp_tx_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"聚合/转发统计: agg=[$(cat \"$PDIR/opairshare_agg_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)] wmi_action_fwd=$(cat \"$PDIR/opairshare_wmi_action_fwd\" 2>/dev/null || echo -)\"; "
                + "echo \"SNMP6错误: $(grep -E '^(Ip6In|Ip6Out|TcpIn|TcpOut)' /proc/net/snmp6 2>/dev/null | grep -iE 'Err|Drop|Discard|Trunc|Fail' | tr '\\n' ' ' || echo -)\"; "
                + "echo \"WCNSS_INI: $(grep -iE 'dp_rx_buffer_recycle|gEnableRxThread|gEnableNAPI|gEnableLRO|gEnableGRO' /vendor/etc/wifi/WCNSS_qcom_cfg.ini /odm/etc/wifi/WCNSS_qcom_cfg.ini 2>/dev/null | head -n 10 | tr '\\n' ' ' || echo -)\"; "
                + stackLineScript(filesDir, BootModuleManager.MODULE_DIR)
                + "echo -n '原厂模块: '; "
                + "ls /vendor/lib/modules/qca_cld3*.ko /vendor_dlkm/lib/modules/qca_cld3*.ko 2>/dev/null | tr '\\n' ' '; echo ''; "
                + "echo \"上次重启原因: $(cat /proc/last_boot_reason 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + fwRestartSummaryScript(RAMDUMP_DIR)
                + daemonLineScript(filesDir + "/kernel")
                + "echo -n '上次崩溃日志(pstore): '; "
                + "PSLIST=$(ls /sys/fs/pstore 2>/dev/null | tr '\\n' ' '); echo \"${PSLIST:-none}\"; "
                + "echo '" + MARKER_DMESG + "'; "
                + "dmesg 2>/dev/null | grep -E 'OPAIRSHARE|wonder_probe|wonder:|wondertap|opairshare_wonder_provider|qca_cld3_peach|cnss|ueventd: firmware:|wlan:.*:[EF]:|peach_v2:.*:[EF]:|WARNING:|BUG:|Oops|Kernel panic|Unable to handle kernel|KCFI|Call trace:|pc :|lr :|disagrees about version|Unknown symbol|invalid module format|vermagic|hung_task|soft lockup|mac80211:.*(fail|err|rate)' "
                + "  | grep -vE 'OPAIRSHAREBRIDGE(SEND|COMP)|Modules linked in:' | tail -n 600; "
                // Last in the section: a report keeps the section's tail, and a restart early in the
                // boot would otherwise be cut from it.
                + fwRestartKernelScript(RAMDUMP_DIR)
                + "echo '" + MARKER_AWDLD + "'; "
                + "tail -c 524288 '" + kState + "/awdld.log' 2>/dev/null; "
                + "echo ''; echo '" + MARKER_GUARD + "'; "
                + "tail -c 262144 '" + kState + "/guard.log' 2>/dev/null; "
                + "echo ''; echo '" + MARKER_HANS + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-hans.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_NETFIX + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-netfix.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_BLIND5G + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-5g-blind.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_BOOTMOD + "'; "
                + "tail -c 131072 " + BootModuleManager.MODULE_DIR + "/boot.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_PSTORE + "'; "
                + "for f in /sys/fs/pstore/*; do "
                + "  [ -f \"$f\" ] && [ -r \"$f\" ] || continue; "
                + "  echo \"===== $(basename \"$f\") =====\"; "
                + "  tail -c 262144 \"$f\" 2>/dev/null; "
                + "  echo ''; "
                + "done; true";

        Su.Result r = Su.sh(cmd, 10_000);
        if (!r.ok()) {
            String reason = "Root 探测: 失败 (su=" + Su.suBinary()
                    + ", started=" + r.started + ", timedOut=" + r.timedOut
                    + ", exit=" + r.exit
                    + (r.error.isEmpty() ? "" : ", err=" + r.error) + ")\n";
            String noDmesg = "# Root 不可用，未能采集内核 dmesg 与守护日志（awdld.log / guard.log）\n# " + reason;
            return new RootProbe(false, false, reason, noDmesg, Collections.emptyMap(), "");
        }

        String out = r.output;
        String snapPart = sliceBefore(out, MARKER_DMESG).trim() + "\n";
        String dmesgPart = sliceBetween(out, MARKER_DMESG, MARKER_AWDLD).trim();
        String awdldPart = sliceBetween(out, MARKER_AWDLD, MARKER_GUARD).trim();
        String guardPart = sliceBetween(out, MARKER_GUARD, MARKER_HANS).trim();
        String hansPart = sliceBetween(out, MARKER_HANS, MARKER_NETFIX).trim();
        String netfixPart = sliceBetween(out, MARKER_NETFIX, MARKER_BLIND5G).trim();
        String blind5gPart = sliceBetween(out, MARKER_BLIND5G, MARKER_BOOTMOD).trim();
        String bootModPart = sliceBetween(out, MARKER_BOOTMOD, MARKER_PSTORE).trim();
        String pstorePart = sliceAfter(out, MARKER_PSTORE).trim();

        boolean hasDmesg = !dmesgPart.isEmpty();
        dmesgPart = hasDmesg ? (dmesgPart + "\n") : "# dmesg 中暂无 OPAirDrop / 驱动相关记录\n";

        Map<String, String> daemonLogs = new LinkedHashMap<>();
        if (!awdldPart.isEmpty()) daemonLogs.put("awdld.log", awdldPart + "\n");
        if (!guardPart.isEmpty()) daemonLogs.put("guard.log", guardPart + "\n");
        if (!bootModPart.isEmpty()) daemonLogs.put("boot-module.log", bootModPart + "\n");
        if (!hansPart.isEmpty()) daemonLogs.put("hans.log", hansPart + "\n");
        if (!netfixPart.isEmpty()) daemonLogs.put("netfix.log", netfixPart + "\n");
        if (!blind5gPart.isEmpty()) daemonLogs.put("5g-blind.log", blind5gPart + "\n");

        return new RootProbe(true, hasDmesg, snapPart, dmesgPart, daemonLogs,
                pstorePart.isEmpty() ? "" : (pstorePart + "\n"));
    }

    private static String sliceBefore(String text, String marker) {
        int idx = text.indexOf(marker);
        return idx >= 0 ? text.substring(0, idx) : text;
    }

    private static String sliceBetween(String text, String startMarker, String endMarker) {
        int start = text.indexOf(startMarker);
        if (start < 0) {
            return "";
        }
        int contentStart = start + startMarker.length();
        int end = text.indexOf(endMarker, contentStart);
        return end >= 0 ? text.substring(contentStart, end) : text.substring(contentStart);
    }

    private static String sliceAfter(String text, String marker) {
        int start = text.indexOf(marker);
        return start >= 0 ? text.substring(start + marker.length()) : "";
    }
}
