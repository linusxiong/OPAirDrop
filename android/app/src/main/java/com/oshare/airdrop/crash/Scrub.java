package com.oshare.airdrop.crash;

import com.oshare.airdrop.DiagSanitizer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离开手机之前的最后一道筛子。
 *
 * <p>{@link DiagSanitizer} 管的是网络标识（MAC、IP、SSID、邮箱、序列号），它的类注释写明了
 * 「用户文件名不在它的范围内」——导出诊断包是人自己拿去发的，人看得见里面有什么；而崩溃报告是
 * 自动发的，没有人在中间看一眼。所以这里在它之上再加三条：
 *
 * <ul>
 *   <li>共享存储与本应用 cache / 接收暂存目录里的路径（{@code /storage/emulated/0/...}、
 *       {@code /sdcard/...}、{@code /data/user/0/<pkg>/cache/...}、{@code .../files/_staging/...}）
 *       只留到根为止，其后一直抹到行尾，只在 {@code : open failed}、{@code (Permission denied)}
 *       这类已知的错误后缀前停下——文件名里撇号、括号、空格都常见（{@code Alice's tax return (2).pdf}），
 *       按标点停就会漏半截；异常消息里最常见的个人信息就是 {@code FileNotFoundException} 带出来的文件名；</li>
 *   <li>{@code /data/app/~~<随机>/<包名>-<随机>/} 规整成 {@code /data/app/<包名>/}：那两段随机串
 *       每次安装都不同，等于一个安装 ID；</li>
 *   <li>{@code content://} 只留 authority；</li>
 *   <li>{@code name=}/{@code sender=} 之类的键值，值一律抹掉——本机名、对端名都是人起的名字。</li>
 * </ul>
 *
 * <p>纯 Java，单测直接覆盖。
 */
public final class Scrub {

    private static final Pattern SHARED_ROOT = Pattern.compile(
            "/(?:storage/emulated/\\d+|storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|sdcard|data/media/\\d+"
                    // 应用自己的 cache 与接收暂存目录（外部目录不可用时的回落）：收到的文件先落在
                    // 这里，路径里就是对方起的文件名。
                    + "|data/(?:user/\\d+|data)/[A-Za-z0-9._]+/(?:cache|files/_staging))(?=/)");

    /** Where an exception message goes on after a path: the path ends just before one of these. */
    private static final Pattern PATH_END = Pattern.compile(
            ": open failed|: No such file|: EACCES|: ENOENT"
                    + "| \\((?:Permission denied|No such file or directory|Is a directory"
                    + "|Read-only file system|Operation not permitted)\\)");

    private static final Pattern APP_INSTALL = Pattern.compile(
            "/data/app/(?:~~[A-Za-z0-9_=-]+/)?([A-Za-z][A-Za-z0-9_.]*)-[A-Za-z0-9_=-]+(?=/)");

    private static final Pattern CONTENT_URI = Pattern.compile(
            "(content://[A-Za-z0-9._-]+)(/[^\\s'\"()\\]]*)");

    private static final Pattern NAMED_VALUE = Pattern.compile(
            "(?i)\\b((?:device\\.|peer\\.|host|display|sender|file)?name|sender|from-name)(\\s*[=:]\\s*)"
                    // 人起的名字常带空格（「Linus 的 15T」），不加引号时抹到行尾：宁可多抹，不漏半截。
                    + "(\"[^\"]*\"|'[^']*'|[^\\n]+)");

    /** 一条字段最长保留多少字符；超出的部分截掉，避免一条异常消息把整份文件带上去。 */
    private static final int MAX_FIELD = 4096;

    private Scrub() {}

    /** 对一段会被上传的文本做脱敏。null 视为空串。 */
    public static String text(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return scrub(raw.length() > MAX_FIELD * 4 ? raw.substring(0, MAX_FIELD * 4) : raw);
    }

    /**
     * The rules of {@link #text} without its length cap, for text that is then split over
     * several extras ({@link CrashEvent#extraChunks}) rather than cut: scrubbing chunk by
     * chunk would miss a pattern that straddles two of them.
     */
    public static String full(String raw) {
        return raw == null || raw.isEmpty() ? "" : scrub(raw);
    }

    /** The rules of {@link #text} without its length cap. */
    private static String scrub(String raw) {
        String s = DiagSanitizer.sanitizeText(raw);
        if (s.indexOf('/') >= 0) {
            s = scrubPaths(s);
            s = CONTENT_URI.matcher(s).replaceAll("$1/<redacted>");
            s = appPath(s);
        }
        if (s.indexOf('=') >= 0 || s.indexOf(':') >= 0) {
            s = NAMED_VALUE.matcher(s).replaceAll("$1$2<redacted>");
        }
        return countryCodes(s);
    }

    /** A line that talks about a Wi-Fi country (ours, the framework's, the driver's, the tap's). */
    private static final java.util.regex.Pattern COUNTRY_LINE = java.util.regex.Pattern.compile(
            "(?i)country|regulatory|curr_cc|tap_country|OPAIRSHARECOUNTRY|force-country-code");
    private static final java.util.regex.Pattern TWO_LETTERS = java.util.regex.Pattern.compile("\\b[A-Z]{2}\\b");

    /**
     * Wi-Fi country codes out of automatic reports: they say where the phone is. Every two-letter
     * upper-case word on a line about a country becomes {@code <cc>} (the user-exported bundle keeps
     * them; it uses DiagSanitizer alone). Package-private for the test.
     */
    static String countryCodes(String s) {
        if (!COUNTRY_LINE.matcher(s).find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        for (String line : s.split("\n", -1)) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(COUNTRY_LINE.matcher(line).find() ? TWO_LETTERS.matcher(line).replaceAll("<cc>") : line);
        }
        return out.toString();
    }

    /** Each shared-storage path becomes {@code <root>/<user-file>} through to a known error suffix or the line end. */
    static String scrubPaths(String s) {
        Matcher root = SHARED_ROOT.matcher(s);
        if (!root.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int pos = 0;
        do {
            int rootEnd = root.end();
            int lineEnd = s.indexOf('\n', rootEnd);
            if (lineEnd < 0) {
                lineEnd = s.length();
            }
            Matcher end = PATH_END.matcher(s).region(rootEnd, lineEnd);
            int cut = end.find() ? end.start() : lineEnd;
            out.append(s, pos, rootEnd).append("/<user-file>");
            pos = cut;
        } while (pos < s.length() && root.find(pos));
        out.append(s, pos, s.length());
        return out.toString();
    }

    /** {@code /data/app/~~X==/<pkg>-Y==/} → {@code /data/app/<pkg>/}: the random parts identify an install. */
    public static String appPath(String s) {
        if (s == null || s.indexOf("/data/app/") < 0) {
            return s;
        }
        return APP_INSTALL.matcher(s).replaceAll("/data/app/$1");
    }

    /** 同 {@link #text}，再截到 {@code max} 个字符（保留开头）。 */
    public static String clip(String raw, int max) {
        String s = text(raw);
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /**
     * 保留结尾的版本：日志尾巴最后几行才是有用的那几行。先按行截出结尾、再脱敏——
     * {@link #text} 的长度上限留的是开头，日志一长，有用的结尾就先被它截没了。
     */
    /**
     * Scrubbed, at most {@code max} characters, keeping the start: for text whose first lines are
     * the point (the first failed attempt's kernel lines), where {@link #tail} would cut them.
     * Cut at a line break, with a trailing ellipsis line when anything was cut.
     */
    public static String head(String raw, int max) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String r = raw;
        int keep = max + max / 2;
        if (r.length() > keep) {
            int cut = r.lastIndexOf('\n', keep);
            r = cut > 0 ? r.substring(0, cut + 1) : r.substring(0, keep);
        }
        boolean cutRaw = r.length() < raw.length();
        String s = scrub(r);
        if (s.length() > max) {
            int cut = s.lastIndexOf('\n', max - 2);
            s = cut > 0 ? s.substring(0, cut + 1) : s.substring(0, max - 2);
            cutRaw = true;
        }
        if (!cutRaw) {
            return s;
        }
        return s.endsWith("\n") ? s + "…" : s + "\n…";
    }

    public static String tail(String raw, int max) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String r = raw;
        // Scrubbing only ever shortens a line by a little (or lengthens a short path into
        // `<user-file>`), so half again as much raw text is enough to fill `max`.
        int keep = max + max / 2;
        if (r.length() > keep) {
            int cut = r.indexOf('\n', r.length() - keep);
            if (cut >= 0 && cut < r.length() - 1) {
                r = r.substring(cut + 1);
            } else if (r.length() > 1024 * 1024) {
                // No line break to cut at: cutting mid-line could split a path before the
                // rules see it, so scrub the whole of it (up to its last 1 MB) and cut after.
                r = r.substring(r.length() - 1024 * 1024);
            }
        }
        boolean cutRaw = r.length() < raw.length();
        String s = scrub(r);
        if (s.length() <= max) {
            return cutRaw ? "…\n" + s : s;
        }
        int cut = s.indexOf('\n', s.length() - max);
        if (cut > 0 && cut < s.length() - 1) {
            return "…" + s.substring(cut);
        }
        return "…" + s.substring(s.length() - max);
    }
}
