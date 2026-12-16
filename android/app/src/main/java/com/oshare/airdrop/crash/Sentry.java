package com.oshare.airdrop.crash;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * 线上那一半：DSN 指向哪、怎么把一条事件交给 GlitchTip。
 *
 * <p>GlitchTip 说的是 Sentry 的协议，所以这里实现的是 Sentry 协议里最老、最小的一个子集：
 * {@code POST /api/<project>/store/}，正文是一条事件的 JSON，身份放在 {@code X-Sentry-Auth}。
 * 没有会话、没有性能采样、没有 client report、没有任何「顺便」发出去的东西——这一层只会在
 * 调用方手里已经有一条崩溃或严重故障时才联网。
 *
 * <p>纯 Java，没有 Android 类型：桌面 JVM 上的单测和真机走的是同一段代码。
 */
final class Sentry {

    private Sentry() {}

    /** 解析后的 DSN：{@code https://<key>@<host>[/<path>]/<project>}。 */
    static final class Dsn {
        final String key;
        final String storeUrl;

        private Dsn(String key, String storeUrl) {
            this.key = key;
            this.storeUrl = storeUrl;
        }

        /** 解析不了（空、没有 key、没有项目号）时返回 null：上报就此关掉，而不是崩在启动里。 */
        static Dsn parse(String dsn) {
            if (dsn == null || dsn.trim().isEmpty()) {
                return null;
            }
            try {
                URI uri = new URI(dsn.trim());
                String scheme = uri.getScheme();
                String key = uri.getUserInfo();
                String host = uri.getHost();
                String path = uri.getPath();
                if (scheme == null || key == null || key.isEmpty() || host == null
                        || path == null || path.length() < 2) {
                    return null;
                }
                int colon = key.indexOf(':');
                if (colon >= 0) {
                    key = key.substring(0, colon);
                }
                int slash = path.lastIndexOf('/');
                String project = path.substring(slash + 1);
                String prefix = path.substring(0, slash);
                if (project.isEmpty() || !project.chars().allMatch(Character::isDigit)) {
                    return null;
                }
                String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
                String store = scheme + "://" + host + port + prefix + "/api/" + project + "/store/";
                return new Dsn(key, store);
            } catch (Exception malformed) {
                return null;
            }
        }

        String authHeader(String client) {
            return "Sentry sentry_version=7, sentry_client=" + client + ", sentry_key=" + key;
        }
    }

    /**
     * 发一条事件，返回 HTTP 状态码。网络本身失败（没网、超时、TLS）时抛 {@link IOException}：
     * 那种失败值得留着下次再发，而 4xx 不值得——调用方据此决定删不删。
     */
    static byte[] gzip(byte[] raw) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.max(256, raw.length / 6));
        try (java.util.zip.GZIPOutputStream z = new java.util.zip.GZIPOutputStream(out)) {
            z.write(raw);
        }
        return out.toByteArray();
    }

    static Response post(Dsn dsn, String eventJson, String client, int timeoutMs, boolean compress)
            throws IOException {
        // An event with its log tails is 100-200 KB of text and gzips ~10x; GlitchTip takes
        // Content-Encoding: gzip on /store/ (measured 2026-12-16).
        byte[] raw = eventJson.getBytes(StandardCharsets.UTF_8);
        byte[] body = compress ? gzip(raw) : raw;
        HttpURLConnection conn = (HttpURLConnection) URI.create(dsn.storeUrl).toURL().openConnection();
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setFixedLengthStreamingMode(body.length);
            conn.setRequestProperty("Content-Type", "application/json");
            if (compress) {
                conn.setRequestProperty("Content-Encoding", "gzip");
            }
            conn.setRequestProperty("User-Agent", client);
            conn.setRequestProperty("X-Sentry-Auth", dsn.authHeader(client));
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int code = conn.getResponseCode();
            long retryAfterMs = 0L;
            String retryAfter = conn.getHeaderField("Retry-After");
            if (retryAfter != null) {
                try {
                    retryAfterMs = (long) (Double.parseDouble(retryAfter.trim()) * 1000L);
                } catch (NumberFormatException ignored) {
                    retryAfterMs = 60_000L;
                }
            }
            drain(code < 400 ? conn.getInputStream() : conn.getErrorStream());
            return new Response(code, retryAfterMs);
        } finally {
            conn.disconnect();
        }
    }

    private static void drain(InputStream in) {
        if (in == null) {
            return;
        }
        try (InputStream stream = in) {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) > 0 && total < 64 * 1024) {
                total += n;
            }
        } catch (IOException ignored) {
            // 回包内容没人读，读不完也不影响结果。
        }
    }

    /** 状态码与服务端要求的退避时间（{@code Retry-After}，没有时为 0）。 */
    static final class Response {
        final int code;
        final long retryAfterMs;

        Response(int code, long retryAfterMs) {
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }

        boolean accepted() {
            return code >= 200 && code < 300;
        }

        /** 服务端说「这条我永远不收」：格式错、太大、DSN 不对。留着重试只会每次启动都再被拒一次。 */
        boolean rejectedForGood() {
            return code >= 400 && code < 500 && code != 429 && code != 408;
        }
    }
}
