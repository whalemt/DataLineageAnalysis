package com.lineage;

import java.util.ArrayDeque;
import java.util.Deque;

/** 极简 JSON 写出器（避免引入第三方依赖）。 */
public final class Json {

    private final StringBuilder sb = new StringBuilder(256);
    private final Deque<Character> stack = new ArrayDeque<>();
    private boolean needComma = false;
    private boolean afterKey = false;

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }

    public Json startObj() {
        pre();
        sb.append('{');
        stack.push('{');
        needComma = false;
        afterKey = false;
        return this;
    }

    public Json endObj() {
        sb.append('}');
        stack.pop();
        needComma = true;
        afterKey = false;
        return this;
    }

    public Json startArr() {
        pre();
        sb.append('[');
        stack.push('[');
        needComma = false;
        afterKey = false;
        return this;
    }

    public Json endArr() {
        sb.append(']');
        stack.pop();
        needComma = true;
        afterKey = false;
        return this;
    }

    public Json key(String k) {
        if (needComma) sb.append(',');
        sb.append('"').append(esc(k)).append("\":");
        afterKey = true;
        needComma = false;
        return this;
    }

    public Json value(String v) {
        if (v == null) return nullValue();
        pre();
        if (afterKey) afterKey = false;
        sb.append('"').append(esc(v)).append('"');
        needComma = true;
        return this;
    }

    public Json value(long v) {
        pre();
        if (afterKey) afterKey = false;
        sb.append(v);
        needComma = true;
        return this;
    }

    public Json value(int v) {
        return value((long) v);
    }

    public Json value(double v) {
        pre();
        if (afterKey) afterKey = false;
        if (v == Math.rint(v) && !Double.isInfinite(v)) sb.append((long) v);
        else sb.append(v);
        needComma = true;
        return this;
    }

    public Json value(boolean v) {
        pre();
        if (afterKey) afterKey = false;
        sb.append(v);
        needComma = true;
        return this;
    }

    public Json nullValue() {
        pre();
        if (afterKey) afterKey = false;
        sb.append("null");
        needComma = true;
        return this;
    }

    public Json raw(String raw) {
        pre();
        if (afterKey) afterKey = false;
        sb.append(raw == null ? "null" : raw);
        needComma = true;
        return this;
    }

    public Json kv(String k, String v) { return key(k).value(v); }

    public Json kv(String k, long v) { return key(k).value(v); }

    public Json kv(String k, double v) { return key(k).value(v); }

    public Json kv(String k, boolean v) { return key(k).value(v); }

    private void pre() {
        if (afterKey) return;
        if (needComma) sb.append(',');
    }

    @Override
    public String toString() { return sb.toString(); }
}
