package dev.mcweather.link;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire format shared with sidecar/protocol.py: 4-byte BE length (type byte + payload) | 1-byte type | payload. Binary
 * payload: 4-byte BE header length | JSON header | raw big-endian arrays listed in header.arrays.
 */
public final class Frames {
    public static final int HELLO = 1, TERRAIN_REQ = 2, TERRAIN = 3, PLAYER = 4, TIME = 5,
            FIELDS = 6, STATUS = 7, BYE = 8, CONFIG = 9, PROBE = 10, PAST = 11;
    public static final int MAX_FRAME = 256 << 20;
    public static final Gson GSON = new Gson();

    private Frames() {}

    public record Frame(int type, byte[] payload) {
        public JsonObject json() {
            return GSON.fromJson(new String(payload, StandardCharsets.UTF_8), JsonObject.class);
        }
    }

    public record Binary(JsonObject head, Map<String, Array> arrays) {}

    public record Array(String dtype, int[] shape, float[] f, short[] s, byte[] b) {}

    public static Frame read(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 1 || n > MAX_FRAME) throw new IOException("bad frame length " + n);
        int type = in.readUnsignedByte();
        byte[] payload = new byte[n - 1];
        in.readFully(payload);
        return new Frame(type, payload);
    }

    public static void writeJson(DataOutputStream out, int type, Object obj) throws IOException {
        byte[] b = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        synchronized (out) {
            out.writeInt(b.length + 1);
            out.writeByte(type);
            out.write(b);
            out.flush();
        }
    }

    /** Arrays: name -> short[] (written as >i2, or >u2 when name is in unsignedNames). */
    public static void writeShorts(DataOutputStream out, int type, JsonObject head, List<String> names,
                                   List<short[]> data, List<int[]> shapes, List<Boolean> unsigned) throws IOException {
        JsonArray desc = new JsonArray();
        int bytes = 0;
        for (int i = 0; i < names.size(); i++) {
            JsonArray d = new JsonArray();
            d.add(names.get(i));
            d.add(unsigned.get(i) ? ">u2" : ">i2");
            JsonArray sh = new JsonArray();
            for (int v : shapes.get(i)) sh.add(v);
            d.add(sh);
            desc.add(d);
            bytes += data.get(i).length * 2;
        }
        head.add("arrays", desc);
        byte[] h = GSON.toJson(head).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(4 + h.length + bytes).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(h.length).put(h);
        int pos = 4 + h.length;
        for (short[] a : data) {
            buf.position(pos);
            buf.asShortBuffer().put(a);
            pos += a.length * 2;
        }
        byte[] payload = buf.array();
        synchronized (out) {
            out.writeInt(payload.length + 1);
            out.writeByte(type);
            out.write(payload);
            out.flush();
        }
    }

    public static Binary decodeBinary(byte[] p) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN);
        int hl = buf.getInt();
        JsonObject head = GSON.fromJson(new String(p, 4, hl, StandardCharsets.UTF_8), JsonObject.class);
        int off = 4 + hl;
        Map<String, Array> arrays = new LinkedHashMap<>();
        JsonArray desc = head.has("arrays") ? head.getAsJsonArray("arrays") : new JsonArray();
        for (JsonElement e : desc) {
            JsonArray d = e.getAsJsonArray();
            String name = d.get(0).getAsString(), dt = d.get(1).getAsString();
            JsonArray sh = d.get(2).getAsJsonArray();
            int[] shape = new int[sh.size()];
            int cnt = 1;
            for (int i = 0; i < shape.length; i++) { shape[i] = sh.get(i).getAsInt(); cnt *= shape[i]; }
            String code = dt.replace(">", "").replace("<", "").replace("|", "");
            ByteOrder bo = dt.startsWith("<") ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
            ByteBuffer v = ByteBuffer.wrap(p, off, p.length - off).slice().order(bo);
            switch (code) {
                case "f4" -> {
                    float[] f = new float[cnt];
                    v.asFloatBuffer().get(f);
                    arrays.put(name, new Array(dt, shape, f, null, null));
                    off += cnt * 4;
                }
                case "i2", "u2" -> {
                    short[] s = new short[cnt];
                    v.asShortBuffer().get(s);
                    arrays.put(name, new Array(dt, shape, null, s, null));
                    off += cnt * 2;
                }
                case "f8" -> {
                    float[] f = new float[cnt];
                    for (int i = 0; i < cnt; i++) f[i] = (float) v.getDouble(i * 8);
                    arrays.put(name, new Array(dt, shape, f, null, null));
                    off += cnt * 8;
                }
                case "u1", "i1" -> {
                    byte[] u = new byte[cnt];
                    v.get(u);
                    arrays.put(name, new Array(dt, shape, null, null, u));
                    off += cnt;
                }
                default -> throw new IOException("unsupported dtype " + dt + " for " + name);
            }
        }
        return new Binary(head, arrays);
    }
}
