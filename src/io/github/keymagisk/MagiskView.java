package io.github.keymagisk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

import java.util.ArrayList;
import java.util.List;

/** Все экраны KeyMagisk: карточка состояния, списки строк и просмотр текста (журнал, вывод установки). */
final class MagiskView extends BaseView {

    static final int G_SU = 0, G_MOD = 1, G_DENY = 2, G_LOG = 3, G_SET = 4, G_ROOT = 5;
    static final int TONE_NONE = 0, TONE_GOOD = 1, TONE_BAD = 2, TONE_MUTED = 3;

    static final class Row {
        String key, title, sub, value;
        String pkg;          // иконка приложения
        int glyph = -1;      // значок раздела
        int tone;            // цвет чипа value
        boolean check, checked, adjust;

        Row(String key, String title, String sub) {
            this.key = key;
            this.title = title;
            this.sub = sub;
        }
    }

    Apps apps;
    String title = "", chip;
    List<Row> rows = new ArrayList<>();
    int sel;
    private int listTop;
    String empty = "Пусто";
    boolean loading;

    // карточка «Главной»
    boolean card;
    String cardTitle = "", cardSub = "";
    boolean cardOk;

    // текст
    boolean textMode;
    List<String> lines = new ArrayList<>();
    int textTop;
    boolean follow; // держать низ (идёт вывод)

    MagiskView(Context c) {
        super(c);
    }

    Row current() {
        return sel >= 0 && sel < rows.size() ? rows.get(sel) : null;
    }

    float rowH() {
        return (16 + 13) * sp * 1.4f + 10 * d;
    }

    private float cardH() {
        return 18 * sp * 1.3f + 14 * sp * 1.4f + 22 * d;
    }

    float listTopY() {
        return headH() + (card ? cardH() + 6 * d : 0);
    }

    int pageRows() {
        return Math.max(1, (int) ((getHeight() - softH() - listTopY()) / rowH()));
    }

    // ---------------- текст ----------------

    float lineH() {
        return 13 * sp * 1.35f;
    }

    float textWidth() {
        return getWidth() - 16 * d;
    }

    int visibleLines() {
        return Math.max(1, (int) ((getHeight() - softH() - headH() - 4 * d) / lineH()));
    }

    void clampText() {
        int max = Math.max(0, lines.size() - visibleLines());
        if (follow) textTop = max;
        textTop = Math.max(0, Math.min(textTop, max));
    }

    /** Разбивает строку по ширине экрана и добавляет в текст. */
    void addWrapped(String s) {
        set(regular, 13 * sp, 0);
        float w = textWidth();
        if (w <= 0) w = 220 * d;
        if (s.isEmpty()) {
            lines.add("");
            return;
        }
        int i = 0;
        while (i < s.length()) {
            int n = text.breakText(s, i, s.length(), true, w, null);
            if (n <= 0) n = 1;
            int end = i + n;
            if (end < s.length()) { // по пробелу, если он есть в строке
                int sp2 = s.lastIndexOf(' ', end);
                if (sp2 > i) end = sp2 + 1;
            }
            lines.add(s.substring(i, end));
            i = end;
        }
    }

    int percent() {
        int vis = visibleLines();
        if (lines.size() <= vis) return 100;
        return Math.round(100f * Math.min(lines.size(), textTop + vis) / lines.size());
    }

    // ---------------- отрисовка ----------------

    @Override
    void drawContent(Canvas c, int w, float bottom) {
        drawHeader(c, w, title, chip);
        if (textMode) {
            drawText(c, w, bottom);
            return;
        }
        float top = headH();
        if (card) {
            drawCard(c, w, top);
            top += cardH() + 6 * d;
        }
        int n = rows.size();
        if (n == 0) {
            set(regular, 15 * sp, t.onSurfaceVariant);
            center(c, loading ? "Загрузка…" : empty, w / 2f, mid(top + (bottom - top) * 0.4f));
            return;
        }
        float rh = rowH();
        int vis = Math.max(1, (int) ((bottom - top) / rh));
        if (sel < listTop) listTop = sel;
        if (sel >= listTop + vis) listTop = sel - vis + 1;
        if (listTop > Math.max(0, n - vis)) listTop = Math.max(0, n - vis);
        if (listTop < 0) listTop = 0;
        float icon = Math.min(rh - 12 * d, 26 * d * Math.min(fontScale, 1.15f));
        if (apps != null) apps.setIconSize(Math.round(icon));
        float y = top;
        for (int k = listTop; k < Math.min(n, listTop + vis); k++, y += rh) {
            drawRow(c, w, rows.get(k), k == sel, y, rh, icon);
        }
        drawScrollbar(c, w, top, bottom, listTop, vis, n);
    }

    private void drawCard(Canvas c, int w, float top) {
        float h = cardH();
        fill.setColor(cardOk ? t.primaryContainer : t.surfaceContainerHigh);
        r.set(8 * d, top + 2 * d, w - 8 * d, top + h);
        c.drawRoundRect(r, 18 * d, 18 * d, fill);
        float gx = 8 * d + 14 * d + 14 * d, gy = top + 2 * d + (h - 2 * d) / 2;
        int fg = cardOk ? t.onPrimaryContainer : t.onSurface;
        fill.setColor(cardOk ? t.primary : t.error);
        c.drawCircle(gx, gy, 14 * d, fill);
        glyph(c, G_ROOT, gx, gy, 16 * d, cardOk ? t.onPrimary : t.surface);
        float left = gx + 14 * d + 10 * d, right = w - 18 * d;
        set(medium, 18 * sp, fg);
        float b1 = top + 2 * d + 10 * d + 18 * sp;
        c.drawText(fit(cardTitle, right - left), left, b1, text);
        set(regular, 14 * sp, cardOk ? t.onPrimaryContainer : t.onSurfaceVariant);
        c.drawText(fit(cardSub, right - left), left, b1 + 14 * sp * 1.4f, text);
    }

    private void drawRow(Canvas c, int w, Row e, boolean on, float y, float rh, float icon) {
        if (on) {
            fill.setColor(t.primaryContainer);
            r.set(4 * d, y + 2 * d, w - 6 * d, y + rh - 2 * d);
            c.drawRoundRect(r, 14 * d, 14 * d, fill);
        }
        int fg = on ? t.onPrimaryContainer : t.onSurface;
        int fg2 = on ? t.onPrimaryContainer : t.onSurfaceVariant;
        float left = 12 * d, cy = y + rh / 2;
        if (e.check) {
            float s = icon * 0.62f, cx = 10 * d + icon / 2;
            r.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2);
            if (e.checked) {
                fill.setColor(on ? t.onPrimaryContainer : t.primary);
                c.drawRoundRect(r, 3 * d, 3 * d, fill);
                stroke.setColor(on ? t.primaryContainer : t.onPrimary);
                stroke.setStrokeWidth(2 * d);
                path.reset();
                path.moveTo(cx - s * 0.28f, cy);
                path.lineTo(cx - s * 0.06f, cy + s * 0.22f);
                path.lineTo(cx + s * 0.3f, cy - s * 0.22f);
                c.drawPath(path, stroke);
            } else {
                stroke.setColor(fg2);
                stroke.setStrokeWidth(2 * d);
                c.drawRoundRect(r, 3 * d, 3 * d, stroke);
            }
            left = 10 * d + icon + 8 * d;
        }
        if (e.pkg != null) {
            float x0 = left - 2 * d;
            Bitmap b = apps == null ? null : apps.icon(e.pkg);
            if (b != null) {
                c.drawBitmap(b, x0, cy - b.getHeight() / 2f, null);
            } else {
                fill.setColor(on ? t.surfaceContainerHigh : t.secondaryContainer);
                c.drawCircle(x0 + icon / 2, cy, icon / 2, fill);
                set(medium, icon * 0.5f, t.onSecondaryContainer);
                String ch = e.title.isEmpty() ? "?" : e.title.substring(0, 1).toUpperCase();
                center(c, ch, x0 + icon / 2, mid(cy));
            }
            left = x0 + icon + 8 * d;
        } else if (e.glyph >= 0) {
            float gx = left + icon / 2 - 2 * d;
            fill.setColor(on ? t.primary : t.secondaryContainer);
            c.drawCircle(gx, cy, icon / 2, fill);
            glyph(c, e.glyph, gx, cy, icon * 0.56f, on ? t.onPrimary : t.onSecondaryContainer);
            left = gx + icon / 2 + 8 * d;
        }
        float right = w - 12 * d;
        float b1 = e.sub != null ? y + 5 * d + 16 * sp * 1.1f : mid(cy);
        if (e.value != null) {
            set(medium, 12 * sp, 0);
            float tw = text.measureText(e.value);
            float ch = 12 * sp * 1.9f, cw = tw + 14 * d;
            float cyv = e.sub != null ? b1 - 16 * sp * 0.35f : cy;
            r.set(right - cw, cyv - ch / 2, right, cyv + ch / 2);
            int bg, tc;
            switch (e.tone) {
                case TONE_GOOD: bg = t.primary; tc = t.onPrimary; break;
                case TONE_BAD: bg = t.error; tc = t.surface; break;
                case TONE_MUTED: bg = on ? t.surfaceContainerHigh : t.surfaceContainerHighest; tc = t.onSurfaceVariant; break;
                default: bg = on ? t.surfaceContainerHigh : t.secondaryContainer; tc = t.onSecondaryContainer;
            }
            fill.setColor(bg);
            c.drawRoundRect(r, ch / 2, ch / 2, fill);
            text.setColor(tc);
            c.drawText(e.value, r.left + 7 * d, mid(cyv), text);
            right -= cw + 6 * d;
        }
        set(on ? medium : regular, 16 * sp, fg);
        c.drawText(fit(e.title, right - left), left, b1, text);
        if (e.sub != null) {
            String sub = e.adjust && on ? "‹ " + e.sub + " ›" : e.sub;
            set(e.adjust ? medium : regular, 13 * sp, e.adjust && !on ? t.primary : fg2);
            c.drawText(fit(sub, w - 12 * d - left), left, b1 + 13 * sp * 1.45f, text);
        }
    }

    private void drawText(Canvas c, int w, float bottom) {
        float y0 = headH() + 2 * d;
        if (lines.isEmpty()) {
            set(regular, 15 * sp, t.onSurfaceVariant);
            center(c, loading ? "Загрузка…" : empty, w / 2f, mid(y0 + (bottom - y0) * 0.4f));
            return;
        }
        clampText();
        set(regular, 13 * sp, t.onSurface);
        float lh = lineH();
        int vis = visibleLines();
        float base = y0 - text.ascent() + (lh - (text.descent() - text.ascent())) / 2;
        for (int k = textTop; k < Math.min(lines.size(), textTop + vis); k++, base += lh) {
            String s = lines.get(k);
            text.setColor(s.startsWith("!") || s.startsWith("E/") ? t.error : t.onSurface);
            c.drawText(s, 8 * d, base, text);
        }
        drawScrollbar(c, w, y0, bottom, textTop, vis, lines.size());
    }

    // ---------------- значки ----------------

    /** Простые линейные значки разделов, размер s — сторона квадрата. */
    void glyph(Canvas c, int g, float cx, float cy, float s, int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(Math.max(1.5f * d, s * 0.11f));
        fill.setColor(color);
        float h = s / 2;
        path.reset();
        switch (g) {
            case G_SU: // щит
            case G_ROOT:
                path.moveTo(cx, cy - h);
                path.lineTo(cx + h * 0.85f, cy - h * 0.6f);
                path.lineTo(cx + h * 0.85f, cy);
                path.quadTo(cx + h * 0.8f, cy + h * 0.7f, cx, cy + h);
                path.quadTo(cx - h * 0.8f, cy + h * 0.7f, cx - h * 0.85f, cy);
                path.lineTo(cx - h * 0.85f, cy - h * 0.6f);
                path.close();
                c.drawPath(path, stroke);
                if (g == G_ROOT) {
                    path.reset();
                    path.moveTo(cx - h * 0.38f, cy);
                    path.lineTo(cx - h * 0.08f, cy + h * 0.3f);
                    path.lineTo(cx + h * 0.42f, cy - h * 0.25f);
                    c.drawPath(path, stroke);
                }
                break;
            case G_MOD: { // четыре плитки
                float q = h * 0.42f, gap = h * 0.12f;
                for (int i = 0; i < 4; i++) {
                    float x = cx + (i % 2 == 0 ? -gap - q * 2 : gap), y = cy + (i < 2 ? -gap - q * 2 : gap);
                    r.set(x, y, x + q * 2, y + q * 2);
                    c.drawRoundRect(r, q * 0.5f, q * 0.5f, i == 3 ? fill : stroke);
                }
                break;
            }
            case G_DENY: // перечёркнутый круг
                c.drawCircle(cx, cy, h * 0.85f, stroke);
                c.drawLine(cx - h * 0.6f, cy + h * 0.6f, cx + h * 0.6f, cy - h * 0.6f, stroke);
                break;
            case G_LOG: // строки
                for (int i = -1; i <= 1; i++) {
                    float y = cy + i * h * 0.6f;
                    c.drawLine(cx - h * 0.8f, y, cx + (i == 1 ? h * 0.2f : h * 0.8f), y, stroke);
                }
                break;
            case G_SET: { // шестерёнка
                c.drawCircle(cx, cy, h * 0.32f, stroke);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    float cs = (float) Math.cos(a), sn = (float) Math.sin(a);
                    c.drawLine(cx + cs * h * 0.6f, cy + sn * h * 0.6f, cx + cs * h * 0.92f, cy + sn * h * 0.92f, stroke);
                }
                stroke.setStyle(Paint.Style.STROKE);
                break;
            }
        }
    }
}
