package com.oshare.airdrop;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 诊断文本与配置脱敏工具（纯 Java，无 Android 依赖，便于单元测试直接覆盖）。
 *
 * <p>目标：去除个人标识（设备 MAC、IPv4/IPv6、Wi-Fi SSID/BSSID、邮箱、序列号、自定义设备名/路径），
 * 同时保留排错必需的协议常量（AWDL BSSID {@code 00:25:00:ff:94:73}、mDNS 组播 {@code ff02::fb}、
 * 网卡 OUI 前 3 字节、接口作用域 {@code %awdltun0}、时间戳与版本号）。
 *
 * <p>性能策略：对多 MB 日志按行做一次线性字符预筛，仅对命中的行触发对应正则；无匹配行零拷贝跳过，
 * 避免对海量时间戳行执行回溯正则（如 IPv6/Email/KV）。
 */
public final class DiagSanitizer {

    /**
     * A MAC in full: six hex octets, not inside a longer run of them. After a key the address
     * follows a colon -- qcacld's {@code MAC:}, {@code MAC::}, {@code mac:}, {@code DA:} -- so a
     * colon before it is no reason to skip it: what stops a match is a hex digit before it, or
     * another {@code :octet} after it (then the run's last six are the address). A trailing colon
     * or a word after it does not.
     */
    private static final Pattern MAC_PATTERN = Pattern.compile(
            "(?<![0-9A-Fa-f])([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}):"
                    + "([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2})(?![0-9A-Fa-f])(?!:[0-9A-Fa-f*])");

    /**
     * A MAC the driver has already half masked: six octets, each two hex digits or {@code **}, at
     * least one of them {@code **} -- qcacld's {@code QDF_MAC_ADDR_FMT}
     * ({@code %02x:%02x:%02x:**:**:%02x}, which still shows four of six) and the older
     * {@code %02x:**:**:**:%02x:%02x}. It is printed after a key or a word with no space
     * ({@code peer%02x...}) and run into the next word ({@code ...%02xand freq},
     * {@code ...%02xdoesn't}), so a letter on either side does not stop it; another
     * {@code :octet} after it does.
     */
    private static final Pattern PART_MAC_PATTERN = Pattern.compile(
            "(?<![0-9A-Fa-f*])((?:[0-9A-Fa-f]{2}|\\*\\*)(?::(?:[0-9A-Fa-f]{2}|\\*\\*)){2}):"
                    + "((?:[0-9A-Fa-f]{2}|\\*\\*)(?::(?:[0-9A-Fa-f]{2}|\\*\\*)){2})(?!:(?:[0-9A-Fa-f]{2}|\\*\\*))");

    /** 仅匹配含 {@code ::} 的压缩 IPv6 或 >=4 段的完整 IPv6，避免误伤 {@code HH:MM:SS} 时间戳。 */
    private static final Pattern IPV6_PATTERN = Pattern.compile(
            "(?<![0-9A-Fa-f:])("
                    + "(?:[0-9A-Fa-f]{1,4}:){1,7}:[0-9A-Fa-f:]*"
                    + "|::(?:[0-9A-Fa-f]{1,4}:){0,6}[0-9A-Fa-f]{1,4}"
                    + "|(?:[0-9A-Fa-f]{1,4}:){4,7}[0-9A-Fa-f]{1,4}"
                    + ")(%[A-Za-z0-9_.-]+)?(?![0-9A-Fa-f:])");

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_.-])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![A-Za-z0-9_.-])");

    /**
     * An unquoted SSID runs to the next field, not the next space: qcacld prints
     * {@code SSID:My Home WiFi BSSID:...}, and stopping at the first space left "Home WiFi".
     */
    private static final Pattern SSID_SPAN_PATTERN = Pattern.compile(
            "(?im)\\b(ssid)(\\s*[=:]\\s*)(?![\"'])(.*?)"
                    + "(?=\\s+(?:bssid|freq|chan(?:nel)?|rssi|bw|mode)\\b|[,;]|$)");

    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(ssid|bssid|serialno|ro\\.serialno|androidboot\\.serialno|imei|imsi|iccid)"
                    + "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;\\]\\)]+)");

    /**
     * {@code cmd wifi status} 首行的写法 {@code Wifi is connected to "<SSID>"} 没有 ssid 键名，
     * {@link #KV_SECRET_PATTERN} 抓不到；旧版脚本的 DIAG_STA 把这一行原样写进过日志。
     * 只认带引号的值，免得把「connected to awdltun0」这类普通日志也抹掉。
     */
    private static final Pattern CONNECTED_TO_PATTERN = Pattern.compile(
            "(?i)(\\bconnected to\\s+)(\"[^\"]*\")");

    /**
     * qcacld names the network with no key in two lines the bundle carries: {@code Connecting to
     * <ssid> <bssid> rssi ...} (CMN_MLME, the BSSID full or half masked) and {@code connect req for
     * ... SSID <ssid> auth type ...} (OSIF). An SSID may hold spaces, so it runs to what follows it.
     */
    private static final Pattern QCA_SSID_PATTERN = Pattern.compile(
            "(\\bConnecting to )(.+?)(?= (?:[0-9A-Fa-f]{2}|\\*\\*)(?::(?:[0-9A-Fa-f]{2}|\\*\\*)){5} rssi\\b)"
                    + "|(\\bSSID )(.+?)(?= auth type\\b)");

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(?![A-Za-z0-9.-])");

    private static final Pattern MAC_EXACT_PATTERN = Pattern.compile(
            "^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$");

    private DiagSanitizer() {}

    /**
     * One sanitizer run: the salt of the tokens masked addresses carry. The same address gets the
     * same token within a run -- "the same peer on two lines" stays readable -- and an unrelated
     * one in another run (every bundle, every report field), so tokens say nothing across them.
     */
    public static final class Run {
        final byte[] salt;

        private Run(byte[] salt) {
            this.salt = salt;
        }
    }

    public static Run newRun() {
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        return new Run(salt);
    }

    /** 对任意日志、dmesg 或快照文本执行脱敏，自成一次 run。 */
    public static String sanitizeText(String raw) {
        return sanitizeText(raw, null);
    }

    /** As {@link #sanitizeText(String)}, its address tokens from {@code run} (null: a run of its own). */
    public static String sanitizeText(String raw, Run run) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        StringBuilder out = null;
        int unchangedStart = 0;
        int lineStart = 0;

        while (lineStart < len) {
            int nl = raw.indexOf('\n', lineStart);
            int lineEnd = (nl >= 0) ? nl : len;

            int colonCount = 0;
            boolean hasDoubleColon = false;
            int dotCount = 0;
            boolean hasAt = false;
            int quoteCount = 0;
            boolean hasEq = false;
            int digitCount = 0;
            char prev = 0;

            for (int i = lineStart; i < lineEnd; i++) {
                char c = raw.charAt(i);
                if (c == ':') {
                    colonCount++;
                    if (prev == ':') {
                        hasDoubleColon = true;
                    }
                } else if (c == '.') {
                    dotCount++;
                } else if (c == '@') {
                    hasAt = true;
                } else if (c == '"') {
                    quoteCount++;
                } else if (c == '=') {
                    hasEq = true;
                } else if (c >= '0' && c <= '9') {
                    digitCount++;
                }
                prev = c;
            }

            boolean needKv = (hasEq || colonCount > 0) && hasKvSecretKeyword(raw, lineStart, lineEnd);
            boolean needConnectedTo = quoteCount >= 2 && containsIgnoreCase(raw, lineStart, lineEnd, "connected to");
            boolean needQcaSsid = containsIgnoreCase(raw, lineStart, lineEnd, "connecting to ")
                    || containsIgnoreCase(raw, lineStart, lineEnd, " auth type");
            boolean needConfigKey = quoteCount >= 2;
            boolean needEmail = hasAt && dotCount > 0;
            boolean needMac = colonCount >= 5;
            boolean needIpv6 = hasDoubleColon || colonCount >= 4;
            boolean needIpv4 = dotCount >= 3 && digitCount >= 4;

            if (needKv || needConnectedTo || needQcaSsid || needConfigKey
                    || needEmail || needMac || needIpv6 || needIpv4) {
                String origLine = raw.substring(lineStart, lineEnd);
                String s = origLine;
                if (needKv) {
                    s = maskKvSecrets(s);
                }
                if (needConnectedTo) {
                    s = maskConnectedTo(s);
                }
                if (needQcaSsid) {
                    s = maskQcaSsid(s);
                }
                if (needConfigKey) {
                    s = maskConfigKeys(s);
                }
                if (needEmail) {
                    s = maskEmails(s);
                }
                if (needMac) {
                    if (run == null) {
                        run = newRun();
                    }
                    s = maskMacs(s, run);
                }
                if (needIpv6) {
                    s = maskIpv6(s);
                }
                if (needIpv4) {
                    s = maskIpv4(s);
                }
                if (s != origLine) {
                    if (out == null) {
                        out = new StringBuilder(len);
                    }
                    out.append(raw, unchangedStart, lineStart);
                    out.append(s);
                    unchangedStart = lineEnd;
                }
            }

            lineStart = (nl >= 0) ? (nl + 1) : len;
        }

        if (out == null) {
            return raw;
        }
        if (unchangedStart < len) {
            out.append(raw, unchangedStart, len);
        }
        return out.toString();
    }

    /**
     * 对 {@code settings.conf} 执行脱敏：隐藏个人设备名与自定义存储目录，
     * 保留日志级别、省电策略、共存策略与调试参数以便定位问题。
     */
    public static String sanitizeSettingsConf(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String[] lines = raw.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.append(sanitizeText(line));
            } else {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String key = line.substring(0, eq).trim();
                    String val = line.substring(eq + 1).trim();
                    if (isSensitiveSettingKey(key)) {
                        out.append(key).append('=').append(val.isEmpty() ? "" : "<REDACTED>");
                    } else {
                        out.append(sanitizeText(line));
                    }
                } else {
                    out.append(sanitizeText(line));
                }
            }
            if (i + 1 < lines.length) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /** 规范化单日志文件名为纯 {@code .log} 后缀，杜绝 {@code .log.txt} 双重后缀。 */
    public static String normalizeLogFileName(String name) {
        if (name == null || name.isEmpty()) {
            return "airdrop.log";
        }
        String base = name;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        String lower = base.toLowerCase(Locale.US);
        if (lower.endsWith(".log.txt")) {
            base = base.substring(0, base.length() - 4);
        } else if (!lower.endsWith(".log")) {
            base = base + ".log";
        }
        return base;
    }

    private static boolean isSensitiveSettingKey(String key) {
        String k = key.toLowerCase(Locale.US);
        // Anything a person typed: names, and where received files go (receive.directory may
        // be "Download/Alice private stuff"). device.model is editable too.
        return k.contains("name")
                || k.endsWith(".dir")
                || k.endsWith(".directory")
                || k.endsWith(".path")
                || "device.model".equals(k)
                || k.contains("apple.id")
                || k.contains("account")
                || k.contains("token")
                || k.contains("cert");
    }

    private static boolean hasKvSecretKeyword(String s, int start, int end) {
        return containsIgnoreCase(s, start, end, "ssid")
                || containsIgnoreCase(s, start, end, "serialno")
                || containsIgnoreCase(s, start, end, "imei")
                || containsIgnoreCase(s, start, end, "imsi")
                || containsIgnoreCase(s, start, end, "iccid");
    }

    /** ASCII 大小写不敏感子串检查（零分配，{@code needleLower} 必须为小写 ASCII）。 */
    private static boolean containsIgnoreCase(String s, int start, int end, String needleLower) {
        int nLen = needleLower.length();
        int limit = end - nLen;
        if (limit < start) {
            return false;
        }
        char firstLower = needleLower.charAt(0);
        char firstUpper = (firstLower >= 'a' && firstLower <= 'z')
                ? (char) (firstLower - 32) : firstLower;
        for (int i = start; i <= limit; i++) {
            char c = s.charAt(i);
            if (c == firstLower || c == firstUpper) {
                int j = 1;
                while (j < nLen) {
                    char sc = s.charAt(i + j);
                    if (sc >= 'A' && sc <= 'Z') {
                        sc = (char) (sc + 32);
                    }
                    if (sc != needleLower.charAt(j)) {
                        break;
                    }
                    j++;
                }
                if (j == nLen) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String maskKvSecrets(String input) {
        Matcher span = SSID_SPAN_PATTERN.matcher(input);
        if (span.find()) {
            StringBuilder sb = new StringBuilder(input.length());
            int last = 0;
            do {
                sb.append(input, last, span.start());
                sb.append(span.group(1)).append(span.group(2)).append("<REDACTED>");
                last = span.end();
            } while (span.find());
            sb.append(input, last, input.length());
            input = sb.toString();
        }
        Matcher m = KV_SECRET_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int last = 0;
        do {
            sb.append(input, last, m.start());
            sb.append(m.group(1)).append(m.group(2)).append("<REDACTED>");
            last = m.end();
        } while (m.find());
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static String maskQcaSsid(String input) {
        Matcher m = QCA_SSID_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int last = 0;
        do {
            int g = m.group(1) != null ? 1 : 3;
            sb.append(input, last, m.start());
            sb.append(m.group(g)).append("<REDACTED>");
            last = m.end();
        } while (m.find());
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static String maskConnectedTo(String input) {
        Matcher c = CONNECTED_TO_PATTERN.matcher(input);
        if (!c.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int last = 0;
        do {
            sb.append(input, last, c.start());
            sb.append(c.group(1)).append("\"<REDACTED>\"");
            last = c.end();
        } while (c.find());
        sb.append(input, last, input.length());
        return sb.toString();
    }

    /**
     * 把紧跟字母的引号串（config key 里的 SSID）换成 {@code "<REDACTED>"}。
     * 按出现顺序成对扫描（同原 {@code QUOTED_PATTERN}），避免错配引号。
     */
    private static String maskConfigKeys(String input) {
        int len = input.length();
        int open = input.indexOf('"');
        if (open < 0) {
            return input;
        }
        StringBuilder sb = null;
        int last = 0;
        while (open >= 0) {
            int close = input.indexOf('"', open + 1);
            if (close < 0) {
                break;
            }
            int end = close + 1;
            if (end < len && isAsciiLetter(input.charAt(end))) {
                if (sb == null) {
                    sb = new StringBuilder(len);
                }
                sb.append(input, last, open);
                sb.append("\"<REDACTED>\"");
                last = end;
            }
            open = input.indexOf('"', end);
        }
        if (sb == null) {
            return input;
        }
        sb.append(input, last, len);
        return sb.toString();
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    private static String maskEmails(String input) {
        Matcher m = EMAIL_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int last = 0;
        do {
            sb.append(input, last, m.start());
            sb.append("<EMAIL>");
            last = m.end();
        } while (m.find());
        sb.append(input, last, input.length());
        return sb.toString();
    }

    /**
     * Full MACs, then the driver's half-masked ones. A globally administered address keeps its
     * OUI -- the vendor helps a diagnosis and names no one -- as {@code aa:bb:cc:**:**:**#t}; a
     * locally administered one (bit 1 of the first octet: randomised, a virtual interface, a
     * private BSSID) has no vendor in those octets, only half of a random identifier, and shows
     * none: {@code **:**:**:**:**:**#t}. {@code #t} is the run's token for the address.
     */
    private static String maskMacs(String input, Run run) {
        String s = maskFullMacs(input, run);
        return s.indexOf("**") >= 0 ? maskPartMacs(s, run) : s;
    }

    /** {@code mac} masked as {@link #maskMacs} says; its first octet decides, and it must show it. */
    static String maskAddress(String mac, Run run) {
        String first = mac.substring(0, 2);
        boolean local = "**".equals(first) || (Integer.parseInt(first, 16) & 0x02) != 0;
        String token = "#" + token(mac.toLowerCase(java.util.Locale.ROOT), run);
        return (local ? "**:**:**" : mac.substring(0, 8)) + ":**:**:**" + token;
    }

    /** Four hex digits of HMAC-SHA256(run's salt, address). */
    private static String token(String address, Run run) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(run.salt, "HmacSHA256"));
            byte[] h = mac.doFinal(address.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return String.format(java.util.Locale.ROOT, "%02x%02x", h[0] & 0xff, h[1] & 0xff);
        } catch (java.security.GeneralSecurityException noHmac) {
            return "??";
        }
    }

    private static String maskPartMacs(String input, Run run) {
        Matcher m = PART_MAC_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = null;
        int last = 0;
        do {
            String tail = m.group(2);
            String first = m.group(0).substring(0, 2);
            // Already masked as this class masks: a global address's OUI, or nothing at all. A
            // local one that still shows octets is masked again.
            boolean done = "**:**:**".equals(tail)
                    && ("**".equals(first) || (Integer.parseInt(first, 16) & 0x02) == 0);
            if (m.group(0).indexOf("**") < 0 || done) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(input.length());
            }
            sb.append(input, last, m.start());
            sb.append(maskAddress(m.group(0), run));
            last = m.end();
        } while (m.find());
        if (sb == null) {
            return input;
        }
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static String maskFullMacs(String input, Run run) {
        Matcher m = MAC_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = null;
        int last = 0;
        do {
            String full = m.group(0);
            if (isPreservedMac(full)) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(input.length());
            }
            sb.append(input, last, m.start());
            sb.append(maskAddress(full, run));
            last = m.end();
        } while (m.find());
        if (sb == null) {
            return input;
        }
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static boolean isPreservedMac(String mac) {
        return "00:25:00:ff:94:73".equalsIgnoreCase(mac)
                || "00:00:00:00:00:00".equals(mac)
                || "ff:ff:ff:ff:ff:ff".equalsIgnoreCase(mac);
    }

    private static String maskIpv6(String input) {
        Matcher m = IPV6_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = null;
        int last = 0;
        do {
            String addr = m.group(1);
            String zone = m.group(2) != null ? m.group(2) : "";
            // The head of a MAC masked above (`MAC::12:34:56:**:**:**` reads as `AC::12:34:56:`).
            boolean intoMaskedMac = m.end() < input.length() && input.charAt(m.end()) == '*';
            if (intoMaskedMac || MAC_EXACT_PATTERN.matcher(addr).matches()
                    || "ff02::fb".equalsIgnoreCase(addr)
                    || "::1".equals(addr)
                    || "::".equals(addr)) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(input.length());
            }
            sb.append(input, last, m.start());
            if (addr.length() >= 5 && addr.regionMatches(true, 0, "fe80:", 0, 5)) {
                sb.append("fe80::****").append(zone);
            } else {
                sb.append("<IPv6>").append(zone);
            }
            last = m.end();
        } while (m.find());
        if (sb == null) {
            return input;
        }
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static String maskIpv4(String input) {
        Matcher m = IPV4_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = null;
        int last = 0;
        do {
            int a = parseOctet(m.group(1));
            int b = parseOctet(m.group(2));
            int c = parseOctet(m.group(3));
            int d = parseOctet(m.group(4));
            if (a < 0 || b < 0 || c < 0 || d < 0) {
                continue;
            }
            if ((a == 127 && b == 0 && c == 0 && d == 1)
                    || (a == 0 && b == 0 && c == 0 && d == 0)
                    || (a == 224 && b == 0 && c == 0 && d == 251)) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(input.length());
            }
            sb.append(input, last, m.start());
            if (a == 192 && b == 168) {
                sb.append("192.168.*.*");
            } else if (a == 10) {
                sb.append("10.*.*.*");
            } else if (a == 172 && b >= 16 && b <= 31) {
                sb.append("172.").append(b).append(".*.*");
            } else {
                sb.append("<IPv4>");
            }
            last = m.end();
        } while (m.find());
        if (sb == null) {
            return input;
        }
        sb.append(input, last, input.length());
        return sb.toString();
    }

    private static int parseOctet(String s) {
        int len = s.length();
        if (len == 0 || len > 3) {
            return -1;
        }
        int v = 0;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            v = v * 10 + (ch - '0');
        }
        return (v >= 0 && v <= 255) ? v : -1;
    }
}
