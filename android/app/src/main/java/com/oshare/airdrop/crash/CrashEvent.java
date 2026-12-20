package com.oshare.airdrop.crash;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一条要发给 GlitchTip 的事件，按 Sentry 的事件格式拼。
 *
 * <p>四种来源各有一个工厂：Java 未捕获异常（{@link #fromThrowable}）、原生崩溃墓碑
 * （{@link #fromTombstone}）、ANR 时系统抓的线程转储（{@link #fromAnr}）、以及没有堆栈的严重故障
 * （{@link #message}）。共同的部分——版本、机型、系统、最近的日志——由调用方放进 {@link Env}，
 * 这里不碰 Android。
 *
 * <p>所有会出现人写的文字的字段（异常消息、abort message、日志、附加文本）都过
 * {@link Scrub#text}。字段本身也是挑过的：没有 {@code user}、没有 {@code server_name}、没有
 * 设备 ID——GlitchTip 能看到的只有「哪一版、哪种机器、哪一行代码」。
 */
public final class CrashEvent {

    /** 每条异常最多带多少帧（保留最靠近崩溃点的那些）。 */
    private static final int MAX_FRAMES = 80;
    /** 异常链最多几层。 */
    private static final int MAX_CAUSES = 6;

    /** 与设备、版本相关的公共字段。由 {@link CrashReporter} 在 Android 上填。 */
    public static final class Env {
        public String release = "";
        public String dist = "";
        public String environment = "release";
        public String appId = "";
        public String appVersion = "";
        public String osVersion = "";
        public String osBuild = "";
        public String kernel = "";
        public String manufacturer = "";
        public String brand = "";
        public String model = "";
        public String device = "";
        public String arch = "";
        public final Map<String, String> tags = new LinkedHashMap<>();
        /** 已经脱敏、过滤过的最近日志行。 */
        public final List<Breadcrumb> breadcrumbs = new ArrayList<>();
    }

    /** 一行最近的日志。 */
    public static final class Breadcrumb {
        final long timeMs;
        final String level;
        final String category;
        final String message;

        public Breadcrumb(long timeMs, String level, String category, String message) {
            this.timeMs = timeMs;
            this.level = level;
            this.category = category;
            this.message = message;
        }
    }

    private final Map<String, Object> root = new LinkedHashMap<>();
    private final Map<String, Object> extra = new LinkedHashMap<>();
    private final Map<String, String> tags = new LinkedHashMap<>();
    public final String id;

    private CrashEvent(String level, String platform, long timeMs, Env env) {
        id = UUID.randomUUID().toString().replace("-", "");
        root.put("event_id", id);
        root.put("timestamp", iso(timeMs));
        root.put("platform", platform);
        root.put("level", level);
        root.put("logger", "opairdrop");
        if (!env.release.isEmpty()) {
            root.put("release", env.release);
        }
        if (!env.dist.isEmpty()) {
            root.put("dist", env.dist);
        }
        root.put("environment", env.environment);
        tags.putAll(env.tags);

        Map<String, Object> contexts = new LinkedHashMap<>();
        Map<String, Object> os = new LinkedHashMap<>();
        os.put("type", "os");
        os.put("name", "Android");
        os.put("version", env.osVersion);
        os.put("build", env.osBuild);
        os.put("kernel_version", env.kernel);
        contexts.put("os", os);
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "device");
        device.put("manufacturer", env.manufacturer);
        device.put("brand", env.brand);
        device.put("model", env.model);
        device.put("model_id", env.device);
        device.put("arch", env.arch);
        contexts.put("device", device);
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("type", "app");
        app.put("app_identifier", env.appId);
        app.put("app_version", env.appVersion);
        app.put("app_build", env.dist);
        contexts.put("app", app);
        root.put("contexts", contexts);

        if (!env.breadcrumbs.isEmpty()) {
            List<Object> values = new ArrayList<>();
            for (Breadcrumb b : env.breadcrumbs) {
                Map<String, Object> crumb = new LinkedHashMap<>();
                crumb.put("timestamp", iso(b.timeMs));
                crumb.put("level", b.level);
                crumb.put("category", b.category);
                crumb.put("message", b.message);
                values.add(crumb);
            }
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("values", values);
            root.put("breadcrumbs", wrapper);
        }
    }

    // ------------------------------------------------------------------ 工厂

    /**
     * Java 异常。{@code fatal} 为 true 表示它杀死了进程（未捕获），否则是被捕获但不该发生的那种。
     */
    public static CrashEvent fromThrowable(Throwable error, String threadName, boolean fatal,
                                           String mechanism, long timeMs, Env env) {
        CrashEvent e = new CrashEvent(fatal ? "fatal" : "error", "java", timeMs, env);
        // 外层在前地收集，再反转：Sentry 要求最内层的 cause 排第一、最外层排最后。
        List<Throwable> chain = new ArrayList<>();
        Map<Throwable, Boolean> seen = new IdentityHashMap<>();
        for (Throwable t = error; t != null && chain.size() < MAX_CAUSES && !seen.containsKey(t); t = t.getCause()) {
            seen.put(t, Boolean.TRUE);
            chain.add(t);
        }
        Collections.reverse(chain);
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < chain.size(); i++) {
            Throwable t = chain.get(i);
            Map<String, Object> value = new LinkedHashMap<>();
            String cls = t.getClass().getName();
            int dot = cls.lastIndexOf('.');
            value.put("type", dot >= 0 ? cls.substring(dot + 1) : cls);
            if (dot > 0) {
                value.put("module", cls.substring(0, dot));
            }
            if (t.getMessage() != null) {
                value.put("value", Scrub.clip(t.getMessage(), 2048));
            }
            value.put("stacktrace", javaFrames(t.getStackTrace()));
            if (i == chain.size() - 1) {
                Map<String, Object> mech = new LinkedHashMap<>();
                mech.put("type", mechanism);
                mech.put("handled", !fatal);
                value.put("mechanism", mech);
            }
            values.add(value);
        }
        e.exceptions(values);
        e.tags.put("kind", fatal ? "java-crash" : "caught");
        if (threadName != null) {
            e.extra.put("thread", threadName);
        }
        return e;
    }

    /** 原生崩溃（含 Rust panic：abort message 里是 panic 的那句话和位置）。 */
    public static CrashEvent fromTombstone(Tombstone t, String description, long timeMs, Env env) {
        CrashEvent e = new CrashEvent("fatal", "native", timeMs, env);
        Map<String, Object> value = new LinkedHashMap<>();
        String signal = t.signalName.isEmpty() ? ("signal " + t.signal) : t.signalName;
        value.put("type", signal);
        StringBuilder what = new StringBuilder();
        if (!t.codeName.isEmpty()) {
            what.append(t.codeName);
        }
        if (t.hasFaultAddress) {
            what.append(what.length() > 0 ? " " : "").append("fault addr 0x").append(Long.toHexString(t.faultAddress));
        }
        if (!t.abortMessage.isEmpty()) {
            what.append(what.length() > 0 ? ": " : "").append(t.abortMessage.trim());
        } else if (!t.causes.isEmpty()) {
            what.append(what.length() > 0 ? ": " : "").append(t.causes.get(0));
        }
        value.put("value", Scrub.clip(what.toString(), 2048));

        List<Object> frames = new ArrayList<>();
        List<Tombstone.Frame> ordered = t.framesOutermostFirst();
        int from = Math.max(0, ordered.size() - MAX_FRAMES);
        Map<String, String> buildIds = new LinkedHashMap<>();
        for (int i = from; i < ordered.size(); i++) {
            Tombstone.Frame f = ordered.get(i);
            Map<String, Object> frame = new LinkedHashMap<>();
            String file = f.file;
            String base = file.substring(file.lastIndexOf('/') + 1);
            // 剥了符号的库没有函数名。用「库名+相对偏移」顶上：它在每次启动都一样（绝对 pc 会被
            // ASLR 打散），GlitchTip 才能把同一处崩溃归成一组；拿着 build id 和这个偏移就能用
            // 未剥符号的那份 .so 还原出函数和行号。
            String function = f.function.isEmpty()
                    ? base + "+0x" + Long.toHexString(f.relPc)
                    : f.function + (f.functionOffset > 0 ? "+" + f.functionOffset : "");
            frame.put("function", function);
            frame.put("package", Scrub.appPath(file));
            frame.put("instruction_addr", "0x" + Long.toHexString(f.relPc));
            frame.put("in_app", base.startsWith("libopairdrop") || file.contains("/com.oshare.airdrop"));
            frames.add(frame);
            if (!f.buildId.isEmpty() && base.startsWith("libopairdrop")) {
                buildIds.put(base, f.buildId);
            }
        }
        Map<String, Object> stack = new LinkedHashMap<>();
        stack.put("frames", frames);
        value.put("stacktrace", stack);
        Map<String, Object> mech = new LinkedHashMap<>();
        mech.put("type", "signalhandler");
        mech.put("handled", false);
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> sig = new LinkedHashMap<>();
        sig.put("number", t.signal);
        sig.put("name", t.signalName);
        sig.put("code", t.code);
        sig.put("code_name", t.codeName);
        meta.put("signal", sig);
        mech.put("meta", meta);
        value.put("mechanism", mech);
        List<Object> values = new ArrayList<>();
        values.add(value);
        e.exceptions(values);

        e.tags.put("kind", "native-crash");
        e.extra.put("thread", t.threadName);
        if (!t.abortMessage.isEmpty()) {
            e.extra.put("abort_message", Scrub.clip(t.abortMessage, 4096));
        }
        if (!t.causes.isEmpty()) {
            e.extra.put("causes", Scrub.clip(String.join("\n", t.causes), 2048));
        }
        if (!buildIds.isEmpty()) {
            e.extra.put("build_ids", buildIds);
        }
        e.extra.put("process_uptime_s", t.processUptimeSeconds);
        if (description != null && !description.isEmpty()) {
            e.extra.put("exit_description", Scrub.clip(description, 512));
        }
        return e;
    }

    private static final Pattern JAVA_FRAME = Pattern.compile(
            "^\\s+at ([\\w$.<>-]+)\\.([\\w$<>-]+)\\(([^)]*)\\)");
    private static final Pattern NATIVE_FRAME = Pattern.compile(
            "^\\s+native: #\\d+ pc ([0-9a-fA-F]+)\\s+(\\S+)(?:\\s+\\((.+?)\\))?");

    /**
     * ANR。{@code trace} 是系统在判 ANR 时抓的整份线程转储，这里只取主线程那一段：它是 ANR 的
     * 主角，其余线程的栈既大又多半无关。
     */
    public static CrashEvent fromAnr(String trace, String description, long timeMs, Env env) {
        CrashEvent e = new CrashEvent("fatal", "java", timeMs, env);
        String main = mainThread(trace);
        List<Object> frames = new ArrayList<>();
        for (String line : main.split("\n")) {
            Matcher j = JAVA_FRAME.matcher(line);
            if (j.find()) {
                frames.add(javaFrame(j.group(1), j.group(2), j.group(3)));
                continue;
            }
            Matcher n = NATIVE_FRAME.matcher(line);
            if (n.find()) {
                Map<String, Object> frame = new LinkedHashMap<>();
                String file = n.group(2);
                String base = file.substring(file.lastIndexOf('/') + 1);
                String fn = n.group(3) != null ? n.group(3) : base + "+0x" + n.group(1);
                frame.put("function", fn);
                frame.put("package", Scrub.appPath(file));
                frame.put("instruction_addr", "0x" + n.group(1));
                frame.put("in_app", base.startsWith("libopairdrop"));
                frames.add(frame);
            }
        }
        // 转储是最内层在前。
        Collections.reverse(frames);
        if (frames.size() > MAX_FRAMES) {
            frames = new ArrayList<>(frames.subList(frames.size() - MAX_FRAMES, frames.size()));
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("type", "ApplicationNotResponding");
        value.put("value", Scrub.clip(description == null || description.isEmpty()
                ? "main thread blocked" : description, 1024));
        Map<String, Object> stack = new LinkedHashMap<>();
        stack.put("frames", frames);
        value.put("stacktrace", stack);
        Map<String, Object> mech = new LinkedHashMap<>();
        mech.put("type", "ANR");
        mech.put("handled", false);
        value.put("mechanism", mech);
        List<Object> values = new ArrayList<>();
        values.add(value);
        e.exceptions(values);
        e.tags.put("kind", "anr");
        if (!main.isEmpty()) {
            e.extra.put("main_thread", Scrub.clip(main, 12 * 1024));
        }
        return e;
    }

    /** 没有堆栈的严重故障：驱动装不上、守护进程死了、唤醒一直失败。 */
    public static CrashEvent message(String key, String text, long timeMs, Env env) {
        CrashEvent e = new CrashEvent("error", "java", timeMs, env);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("formatted", Scrub.clip(text, 2048));
        e.root.put("message", message);
        e.tags.put("kind", "severe");
        return e;
    }

    // ------------------------------------------------------------------ 补充字段

    public CrashEvent tag(String key, String value) {
        if (key != null && value != null && !value.isEmpty()) {
            tags.put(key, value.length() > 200 ? value.substring(0, 200) : value);
        }
        return this;
    }

    /** Sentry level: {@code fatal} for a kernel panic found after the reboot it caused. */
    public CrashEvent level(String level) {
        root.put("level", level);
        return this;
    }

        /** 附加文本，先脱敏、再保留结尾 {@code max} 个字符。 */
    /** Like {@link #extraText}, keeping the start of {@code text} instead of its end. */
    public CrashEvent extraTextHead(String key, String text, int max) {
        if (text != null && !text.isEmpty()) {
            extra.put(key, Scrub.head(text, max));
        }
        return this;
    }

    public CrashEvent extraText(String key, String text, int max) {
        if (text != null && !text.isEmpty()) {
            extra.put(key, Scrub.tail(text, max));
        }
        return this;
    }

    /**
     * 一段不能截断的长文本（例如驱动接口表，截掉一截整张表就作废），先整体脱敏，再按
     * {@code chunk} 个字符切成 {@code <prefix>_1}、{@code <prefix>_2}…… 几个附加字段，尽量在换行处切。
     * 按编号顺序原样拼回就是脱敏后的全文。返回用了几个字段。
     */
    public int extraChunks(String prefix, String text, int chunk) {
        String s = Scrub.full(text);
        if (s.isEmpty() || chunk <= 0) {
            return 0;
        }
        int n = 0;
        int at = 0;
        while (at < s.length()) {
            int end = Math.min(s.length(), at + chunk);
            if (end < s.length()) {
                int nl = s.lastIndexOf('\n', end - 1);
                if (nl >= at + chunk / 2) {
                    end = nl + 1;
                }
            }
            extra.put(prefix + "_" + (++n), s.substring(at, end));
            at = end;
        }
        return n;
    }

    /** 已经放进去的附加字段（单测用）。 */
    Object extra(String key) {
        return extra.get(key);
    }

    /** 已经放进去的标签（单测用）。 */
    String tagValue(String key) {
        return tags.get(key);
    }

    /** 顶层字段，如 {@code level}、{@code fingerprint}、{@code breadcrumbs}（单测用）。 */
    Object field(String key) {
        return root.get(key);
    }

    /** 让同一类故障归成一组（不同 rc/阶段分开），而不是按每次不同的消息文本各成一组。 */
    public CrashEvent fingerprint(String... parts) {
        List<Object> list = new ArrayList<>();
        Collections.addAll(list, (Object[]) parts);
        root.put("fingerprint", list);
        return this;
    }

    public String toJson() {
        if (!tags.isEmpty()) {
            root.put("tags", tags);
        }
        if (!extra.isEmpty()) {
            root.put("extra", extra);
        }
        return Json.write(root);
    }

    // ------------------------------------------------------------------ 内部

    private void exceptions(List<Object> values) {
        Map<String, Object> exception = new LinkedHashMap<>();
        exception.put("values", values);
        root.put("exception", exception);
    }

    private static Map<String, Object> javaFrames(StackTraceElement[] trace) {
        List<Object> frames = new ArrayList<>();
        int count = Math.min(trace.length, MAX_FRAMES);
        // 堆栈是最内层在前；取最靠近崩溃点的 count 帧，再反转成外层在前。
        for (int i = count - 1; i >= 0; i--) {
            StackTraceElement el = trace[i];
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("function", el.getMethodName());
            frame.put("module", el.getClassName());
            if (el.getFileName() != null) {
                frame.put("filename", el.getFileName());
            }
            if (el.getLineNumber() > 0) {
                frame.put("lineno", el.getLineNumber());
            }
            if (el.isNativeMethod()) {
                frame.put("native", true);
            }
            frame.put("in_app", el.getClassName().startsWith("com.oshare.airdrop"));
            frames.add(frame);
        }
        Map<String, Object> stack = new LinkedHashMap<>();
        stack.put("frames", frames);
        return stack;
    }

    private static Map<String, Object> javaFrame(String cls, String method, String location) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("function", method);
        frame.put("module", cls);
        int colon = location.lastIndexOf(':');
        if (colon > 0) {
            frame.put("filename", location.substring(0, colon));
            try {
                frame.put("lineno", Integer.parseInt(location.substring(colon + 1)));
            } catch (NumberFormatException ignored) {
                // "Native method"、"Unknown Source" 之类。
            }
        } else if (!location.isEmpty()) {
            frame.put("filename", location);
        }
        frame.put("in_app", cls.startsWith("com.oshare.airdrop"));
        return frame;
    }

    /** 转储里 {@code "main"} 那一段，到下一个空行为止。 */
    static String mainThread(String trace) {
        if (trace == null) {
            return "";
        }
        int start = trace.indexOf("\n\"main\"");
        if (start < 0) {
            if (trace.startsWith("\"main\"")) {
                start = 0;
            } else {
                return "";
            }
        } else {
            start += 1;
        }
        int end = trace.indexOf("\n\n", start);
        return end < 0 ? trace.substring(start) : trace.substring(start, end);
    }

    static String iso(long timeMs) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(timeMs));
    }
}
