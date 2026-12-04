package dev.aioperator.obvilion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.regex.Pattern;

/**
 * Helpers for treating everything that arrives from the network (Core, server plugin) as untrusted:
 * text is stripped of Minecraft formatting codes / control characters and length-capped, numbers must be
 * finite and in range.
 */
public final class RemoteInput {

    /** Max accumulated WebSocket message size accepted from the Core (matches the Core's limit). */
    public static final int MAX_WS_MESSAGE_CHARS = 64 * 1024;
    public static final int MAX_TEXT = 256;
    public static final int MAX_COORD = 30_000_000;

    private static final Pattern FORMAT_AND_CONTROL = Pattern.compile("[\\x{00A7}\\x00-\\x1f\\x7f-\\x9f]");
    /** Iris shaderpack file names: no path separators, no traversal. */
    private static final Pattern SHADERPACK = Pattern.compile("^[A-Za-z0-9 ._()+\\-]{1,64}$");

    private RemoteInput() {}

    /** Removes section-sign formatting codes and control characters, trims and caps the length. */
    public static String text(String raw, int maxLen) {
        if (raw == null) return "";
        String s = FORMAT_AND_CONTROL.matcher(raw).replaceAll("").trim();
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    public static String text(String raw) {
        return text(raw, MAX_TEXT);
    }

    public static boolean validShaderpack(String name) {
        if (name == null) return false;
        if ("none".equalsIgnoreCase(name)) return true;
        return SHADERPACK.matcher(name).matches() && !name.contains("..");
    }

    public static boolean inRange(double v, double lo, double hi) {
        return Double.isFinite(v) && v >= lo && v <= hi;
    }

    /** Reads a finite double in [lo, hi] from a JSON element, or returns NaN if absent/invalid. */
    public static double number(JsonElement e, double lo, double hi) {
        try {
            if (e == null || !e.isJsonPrimitive()) return Double.NaN;
            double v = e.getAsDouble();
            return inRange(v, lo, hi) ? v : Double.NaN;
        } catch (RuntimeException ex) {
            return Double.NaN;
        }
    }

    public static double number(JsonObject o, String key, double lo, double hi) {
        return o.has(key) ? number(o.get(key), lo, hi) : Double.NaN;
    }
}
