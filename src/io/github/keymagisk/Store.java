package io.github.keymagisk;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Собственные настройки KeyMagisk и форматирование. */
final class Store {
    static final float[] FONT = {0.88f, 1f, 1.12f, 1.25f, 1.3f};

    int seed, font;
    boolean dark, system;

    private final SharedPreferences p;

    Store(Context c) {
        p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        seed = clamp(p.getInt("seed", ThemeColors.defaultSeed(c, 3)), ThemeColors.SEEDS.length);
        dark = p.getBoolean("dark", true);
        font = clamp(p.getInt("font", 1), FONT.length);
        system = p.getBoolean("system", false);
    }

    private static int clamp(int v, int n) {
        return Math.max(0, Math.min(n - 1, v));
    }

    void save() {
        p.edit().putInt("seed", seed).putBoolean("dark", dark).putInt("font", font).putBoolean("system", system)
                .apply();
    }

    static String time(long sec) {
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(sec * 1000));
    }

    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    static String plural(int n, String one, String few, String many) {
        int m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return one;
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) return few;
        return many;
    }
}
