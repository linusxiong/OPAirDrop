package com.oshare.airdrop.crash;

import com.oshare.airdrop.DiagSanitizer;

import java.util.regex.Pattern;

/**
 * 离开手机之前的最后一道筛子。
 *
 * <p>{@link DiagSanitizer} 管的是网络标识（MAC、IP、SSID、邮箱、序列号），它的类注释写明了
 * 「用户文件名不在它的范围内」——导出诊断包是人自己拿去发的，人看得见里面有什么；而崩溃报告是
 * 自动发的，没有人在中间看一眼。所以这里在它之上再加三条：
 *
 * <ul>
 *   <li>共享存储与本应用 cache 里的路径（{@code /storage/emulated/0/...}、{@code /sdcard/...}、
 *       {@code /data/user/0/<pkg>/cache/...}）只留到根为止——
 *       异常消息里最常见的个人信息就是 {@code FileNotFoundException} 带出来的文件名；</li>
 *   <li>{@code content://} 只留 authority；</li>
 *   <li>{@code name=}/{@code sender=} 之类的键值，值一律抹掉——本机名、对端名都是人起的名字。</li>
 * </ul>
 *
 * <p>纯 Java，单测直接覆盖。
 */
public final class Scrub {

    private static final Pattern SHARED_PATH = Pattern.compile(
            "(/(?:storage/emulated/\\d+|storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|sdcard|data/media/\\d+"
                    // 应用自己的 cache：收到的文件先落在这里，路径里就是对方起的文件名。
                    + "|data/(?:user/\\d+|data)/[A-Za-z0-9._]+/cache))"
                    // 文件名里可以有空格，所以一直抹到冒号、括号、引号或行尾（异常消息的写法是
                    // 「<路径>: open failed: …」「<路径> (Permission denied)」）。
                    + "(/[^\\n:;'\"()\\]]*)");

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
        String s = raw.length() > MAX_FIELD * 4 ? raw.substring(0, MAX_FIELD * 4) : raw;
        s = DiagSanitizer.sanitizeText(s);
        if (s.indexOf('/') >= 0) {
            s = SHARED_PATH.matcher(s).replaceAll("$1/<user-file>");
            s = CONTENT_URI.matcher(s).replaceAll("$1/<redacted>");
        }
        if (s.indexOf('=') >= 0 || s.indexOf(':') >= 0) {
            s = NAMED_VALUE.matcher(s).replaceAll("$1$2<redacted>");
        }
        return s;
    }

    /** 同 {@link #text}，再截到 {@code max} 个字符（保留开头）。 */
    public static String clip(String raw, int max) {
        String s = text(raw);
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /** 保留结尾的版本：日志尾巴最后几行才是有用的那几行。 */
    public static String tail(String raw, int max) {
        String s = text(raw);
        if (s.length() <= max) {
            return s;
        }
        int cut = s.indexOf('\n', s.length() - max);
        return "…" + (cut > 0 ? s.substring(cut) : s.substring(s.length() - max));
    }
}
