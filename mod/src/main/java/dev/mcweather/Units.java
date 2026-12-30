package dev.mcweather;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Celsius or Fahrenheit, for everything the mod shows. It reckons in C and K throughout; only texts, scales and typed
 * values change.
 */
public final class Units {
    private Units() {}

    /** The player's setting; the server of a singleplayer world shares it (commands). */
    public static volatile boolean fahrenheit = false;

    public static double t(double c) { return fahrenheit ? c * 1.8 + 32 : c; }
    public static float t(float c) { return fahrenheit ? c * 1.8f + 32 : c; }
    /** A difference. */
    public static double d(double k) { return fahrenheit ? k * 1.8 : k; }
    /** Typed in by the player, back to C. */
    public static float in(float v) { return fahrenheit ? (v - 32) / 1.8f : v; }
    public static String unit() { return fahrenheit ? "°F" : "°C"; }

    /** A value of a map or graph whose unit is "°C", "K" (a difference) or "K/km"; any other stays. */
    public static float of(String unit, float v) {
        return !fahrenheit ? v : unit.equals("°C") ? t(v) : unit.equals("K") || unit.equals("K/km") ? v * 1.8f : v;
    }
    public static String name(String unit) { return !fahrenheit ? unit : unit.equals("°C") || unit.equals("K") ? "°F" : unit.equals("K/km") ? "°F/km" : unit; }

    private static final Pattern NUM = Pattern.compile("([-+]?)(\\d+)(?:([.,])(\\d+))? (°?)([CK])\\b");
    /** Every "12.3 C" (temperature) and "4.5 K" (difference) in a finished text. */
    public static String text(String s) {
        if (!fahrenheit) return s;
        Matcher m = NUM.matcher(s); StringBuilder b = new StringBuilder();
        while (m.find()) {
            String frac = m.group(4), sep = m.group(3) == null ? "." : m.group(3);
            double v = Double.parseDouble(m.group(1) + m.group(2) + (frac == null ? "" : "." + frac)); v = m.group(6).equals("C") ? t(v) : d(v);
            String n = String.format(java.util.Locale.ROOT, (m.group(1).equals("+") ? "%+." : "%.") + (frac == null ? 0 : frac.length()) + "f", v);
            m.appendReplacement(b, Matcher.quoteReplacement(n.replace(".", sep) + " " + m.group(5) + "F"));
        }
        return m.appendTail(b).toString();
    }
}
