package com.oshare.airdrop.crash;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 系统给的原生崩溃墓碑（tombstone），只读出上报要用的那几个字段。
 *
 * <p>Android 12 起 {@code ApplicationExitInfo.getTraceInputStream()} 对
 * {@code REASON_CRASH_NATIVE} 给的是 {@code system/core/debuggerd/proto/tombstone.proto}
 * 的 protobuf。为了读五个字段引一个 protobuf 运行时不划算，所以这里是一个只认 wire format
 * 的小读取器：认识的字段取出来，不认识的按线型跳过——proto 加字段不会让它读错。
 *
 * <p>只取：信号、abort message（Rust panic 的那句话就在这里，见 {@code crates/ffi/src/lib.rs}
 * 的 panic hook）、cause、崩溃线程的名字和回溯。<b>不取</b> {@code log_buffers}（那是进程自己的
 * logcat，里面有人名和文件名）、内存转储、寄存器和打开的 fd。
 */
public final class Tombstone {

    /** 一帧回溯。{@code relPc} 是相对所在 ELF 的偏移：剥了符号的库只能靠它和 build id 还原。 */
    public static final class Frame {
        public long relPc;
        public long pc;
        public String function = "";
        public long functionOffset;
        public String file = "";
        public String buildId = "";
    }

    public int signal;
    public String signalName = "";
    public int code;
    public String codeName = "";
    public boolean hasFaultAddress;
    public long faultAddress;
    public String abortMessage = "";
    public final List<String> causes = new ArrayList<>();
    public int pid;
    public int tid;
    public String threadName = "";
    public final List<Frame> frames = new ArrayList<>();
    public String buildFingerprint = "";
    public long processUptimeSeconds;

    /** 读入并解析；读不出（截断、不是 protobuf）时抛 {@link IOException}。 */
    public static Tombstone parse(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > maxBytes) {
                break;
            }
        }
        return parse(out.toByteArray());
    }

    public static Tombstone parse(byte[] data) throws IOException {
        Tombstone t = new Tombstone();
        Reader r = new Reader(data, 0, data.length);
        // 线程表是 map<uint32, Thread>，先全部记下，读完 tid 再挑崩溃的那一条。
        List<byte[]> threadEntries = new ArrayList<>();
        try {
            while (r.more()) {
                int tag = r.varint32();
                int field = tag >>> 3;
                int wire = tag & 7;
                switch (field) {
                    case 2: t.buildFingerprint = r.string(wire); break;
                    case 5: t.pid = (int) r.number(wire); break;
                    case 6: t.tid = (int) r.number(wire); break;
                    case 10: t.readSignal(r.bytes(wire)); break;
                    case 14: t.abortMessage = r.string(wire); break;
                    case 15: t.readCause(r.bytes(wire)); break;
                    case 16: threadEntries.add(r.bytes(wire)); break;
                    case 20: t.processUptimeSeconds = r.number(wire); break;
                    default: r.skip(wire); break;
                }
            }
        } catch (IOException truncated) {
            // 读到上限被截断时，后面通常只剩内存映射和 logcat（字段号 17、18），
            // 上报要的字段（10、14、15、16）序列化在它们前面。够用就用，一个都没有才算读不出。
            if (threadEntries.isEmpty() && t.signal == 0) {
                throw truncated;
            }
        }
        for (byte[] entry : threadEntries) {
            Reader e = new Reader(entry, 0, entry.length);
            long key = -1;
            byte[] value = null;
            while (e.more()) {
                int tag = e.varint32();
                int field = tag >>> 3;
                int wire = tag & 7;
                if (field == 1) {
                    key = e.number(wire);
                } else if (field == 2) {
                    value = e.bytes(wire);
                } else {
                    e.skip(wire);
                }
            }
            if (value != null && (key == t.tid || threadEntries.size() == 1)) {
                t.readThread(value);
                break;
            }
        }
        if (t.signal == 0 && t.frames.isEmpty() && t.abortMessage.isEmpty()) {
            throw new IOException("tombstone has none of the fields a report needs");
        }
        return t;
    }

    private void readSignal(byte[] data) throws IOException {
        Reader r = new Reader(data, 0, data.length);
        while (r.more()) {
            int tag = r.varint32();
            int wire = tag & 7;
            switch (tag >>> 3) {
                case 1: signal = (int) r.number(wire); break;
                case 2: signalName = r.string(wire); break;
                case 3: code = (int) r.number(wire); break;
                case 4: codeName = r.string(wire); break;
                case 8: hasFaultAddress = r.number(wire) != 0; break;
                case 9: faultAddress = r.number(wire); break;
                default: r.skip(wire); break;
            }
        }
    }

    private void readCause(byte[] data) throws IOException {
        Reader r = new Reader(data, 0, data.length);
        while (r.more()) {
            int tag = r.varint32();
            int wire = tag & 7;
            if ((tag >>> 3) == 1) {
                String text = r.string(wire);
                if (!text.isEmpty()) {
                    causes.add(text);
                }
            } else {
                r.skip(wire);
            }
        }
    }

    private void readThread(byte[] data) throws IOException {
        Reader r = new Reader(data, 0, data.length);
        while (r.more()) {
            int tag = r.varint32();
            int wire = tag & 7;
            switch (tag >>> 3) {
                case 2: threadName = r.string(wire); break;
                case 4: frames.add(readFrame(r.bytes(wire))); break;
                default: r.skip(wire); break;
            }
        }
    }

    private static Frame readFrame(byte[] data) throws IOException {
        Frame f = new Frame();
        Reader r = new Reader(data, 0, data.length);
        while (r.more()) {
            int tag = r.varint32();
            int wire = tag & 7;
            switch (tag >>> 3) {
                case 1: f.relPc = r.number(wire); break;
                case 2: f.pc = r.number(wire); break;
                case 4: f.function = r.string(wire); break;
                case 5: f.functionOffset = r.number(wire); break;
                case 6: f.file = r.string(wire); break;
                case 8: f.buildId = r.string(wire); break;
                default: r.skip(wire); break;
            }
        }
        return f;
    }

    /** 崩溃线程的帧，最外层（调用方）在前——Sentry 要的顺序。 */
    public List<Frame> framesOutermostFirst() {
        List<Frame> copy = new ArrayList<>(frames);
        Collections.reverse(copy);
        return copy;
    }

    /** protobuf wire format 的最小读取器。 */
    private static final class Reader {
        private final byte[] data;
        private int pos;
        private final int end;

        Reader(byte[] data, int pos, int end) {
            this.data = data;
            this.pos = pos;
            this.end = end;
        }

        boolean more() {
            return pos < end;
        }

        long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (pos >= end) {
                    throw new IOException("truncated varint");
                }
                byte b = data[pos++];
                result |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
            }
            throw new IOException("varint too long");
        }

        int varint32() throws IOException {
            return (int) varint();
        }

        /** 数值字段：varint、fixed64、fixed32 都认，别的线型报错。 */
        long number(int wire) throws IOException {
            switch (wire) {
                case 0: return varint();
                case 1: return fixed(8);
                case 5: return fixed(4);
                default: throw new IOException("wire type " + wire + " is not a number");
            }
        }

        private long fixed(int size) throws IOException {
            if (end - pos < size) {
                throw new IOException("truncated fixed" + (size * 8));
            }
            long v = 0;
            for (int i = 0; i < size; i++) {
                v |= (long) (data[pos + i] & 0xff) << (8 * i);
            }
            pos += size;
            return v;
        }

        byte[] bytes(int wire) throws IOException {
            if (wire != 2) {
                throw new IOException("wire type " + wire + " is not length-delimited");
            }
            long len = varint();
            if (len < 0 || len > end - pos) {
                throw new IOException("truncated field");
            }
            byte[] out = new byte[(int) len];
            System.arraycopy(data, pos, out, 0, (int) len);
            pos += (int) len;
            return out;
        }

        String string(int wire) throws IOException {
            return new String(bytes(wire), StandardCharsets.UTF_8);
        }

        void skip(int wire) throws IOException {
            switch (wire) {
                case 0: varint(); break;
                case 1: fixed(8); break;
                case 2: bytes(2); break;
                case 5: fixed(4); break;
                default: throw new IOException("unsupported wire type " + wire);
            }
        }
    }
}
