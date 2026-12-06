package io.github.keymagisk;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * KeyMagisk — управление Magisk кнопками: суперпользователь, модули, DenyList, журнал и настройки демона.
 * Все клавиши приходят сюда (View нефокусируемый); фоновые операции идут в одном рабочем потоке с root-шеллом.
 */
public final class MagiskActivity extends Activity {

    // экраны
    static final int S_HOME = 0, S_SU = 1, S_MOD = 2, S_DENY = 3, S_LOG = 4, S_SET = 5, S_ADD = 6, S_OUT = 7,
            S_NOROOT = 8;
    private static final String[] NAMES = {"Magisk", "Суперпользователь", "Модули", "DenyList", "Журнал",
            "Настройки", "Выдать root", "", "Magisk"};

    // что перечитать
    private static final int L_STATUS = 1, L_SU = 2, L_MOD = 4, L_DENY = 8, L_APPS = 16, L_LOG = 32,
            L_ALL = L_STATUS | L_SU | L_MOD | L_DENY;

    // панели
    private static final int K_MENU = 1, K_ACT = 2, K_CONFIRM = 3;
    private static final int P_ALLOW = 1, P_10 = 2, P_30 = 3, P_60 = 4, P_DENY = 5, P_REVOKE = 6,
            M_TOGGLE = 11, M_REMOVE = 12, M_ACTION = 13, M_INFO = 14,
            X_ADD = 21, X_INSTALL = 22, X_REBOOT = 23, X_REFRESH = 24, X_SYSTEM = 25, X_SAVE = 26, X_TOP = 27,
            X_END = 28, X_EXIT = 29,
            R_NORMAL = 31, R_RECOVERY = 32, R_BOOTLOADER = 33,
            C_YES = 41, C_NO = 42;

    // строки настроек
    private static final int SET_ZYGISK = 0, SET_DENY = 1, SET_ROOT = 2, SET_MULTI = 3, SET_MNT = 4,
            SET_HOSTS = 5, SET_THEME = 6, SET_COLOR = 7, SET_FONT = 8;
    private static final String[] ROOT_ACCESS = {"Отключён", "Только приложения", "Только adb",
            "Приложения и adb"};
    private static final String[] MULTIUSER = {"Только владелец", "Управляет владелец", "Независимо"};
    private static final String[] MNT_NS = {"Общее", "Как у запросившего", "Изолированное"};

    private static final int REQ_ZIP = 1;

    private Store st;
    private MagiskView view;
    private final Handler ui = new Handler();
    private HandlerThread worker;
    private Handler wh;
    private final Su su = new Su();
    private final Magisk mg = new Magisk(su);
    private Apps apps;

    private int screen = S_HOME;
    private final int[] selOf = new int[9];

    // данные (меняются только в главном потоке)
    private boolean loaded, rooted, reboot, hosts;
    private Magisk.Status status = new Magisk.Status();
    private List<Magisk.Policy> policies = new ArrayList<>();
    private Map<Integer, String[]> who = new HashMap<>();
    private List<Magisk.Module> modules = new ArrayList<>();
    private Map<String, Set<String>> deny = new HashMap<>();
    private List<Apps.App> appList;
    private List<String> logRaw = new ArrayList<>();

    // экран вывода
    private int outBack = S_HOME;
    private String outTitle = "";
    private boolean outRunning, outFailed, outDone;

    // панели
    private Runnable confirmYes;
    private Object target;

    // клавиши
    private int downCode = -1;
    private boolean okMain;

    private final ContentObserver mouseObserver = new ContentObserver(new Handler()) {
        @Override
        public void onChange(boolean self) {
            MouseMode.removeSelf(MagiskActivity.this);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        MouseMode.removeSelf(this);
        super.onCreate(b);
        st = new Store(this);
        apps = new Apps(this, ui);
        apps.onIcon = new Runnable() {
            @Override
            public void run() {
                view.invalidate();
            }
        };
        view = new MagiskView(this);
        view.apps = apps;
        view.setFocusable(false); // все клавиши приходят в onKeyDown активити
        view.setFontScale(Store.FONT[st.font]);
        setContentView(view);
        worker = new HandlerThread("su");
        worker.start();
        wh = new Handler(worker.getLooper());
        applyTheme();
        view.loading = true;
        show(S_HOME);
    }

    @Override
    protected void onResume() {
        super.onResume();
        MouseMode.removeSelf(this);
        getContentResolver().registerContentObserver(MouseMode.URI, false, mouseObserver);
        if (!outRunning) load(L_ALL | (screen == S_LOG ? L_LOG : 0));
    }

    @Override
    protected void onPause() {
        super.onPause();
        getContentResolver().unregisterContentObserver(mouseObserver);
        st.save();
    }

    @Override
    protected void onDestroy() {
        wh.post(new Runnable() {
            @Override
            public void run() {
                su.close();
            }
        });
        worker.quitSafely();
        apps.quit();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        apps.trim();
        if (level >= TRIM_MEMORY_BACKGROUND && screen != S_DENY && screen != S_ADD) appList = null;
    }

    private void applyTheme() {
        ThemeColors t = ThemeColors.from(ThemeColors.SEEDS[st.seed], st.dark);
        view.t = t;
        Window w = getWindow();
        w.setStatusBarColor(t.surface);
        w.setNavigationBarColor(t.surface);
        w.getDecorView().setSystemUiVisibility(st.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        view.invalidate();
    }

    // ---------------- фон ----------------

    private void bg(final Runnable work, final Runnable done) {
        wh.post(new Runnable() {
            @Override
            public void run() {
                work.run();
                if (done != null) ui.post(done);
            }
        });
    }

    /** Перечитать данные в рабочем потоке и перестроить экран. */
    private void load(final int what) {
        wh.post(new Runnable() {
            @Override
            public void run() {
                final boolean ok = su.open();
                final String err = su.error;
                Magisk.Status s = null;
                List<Magisk.Policy> pol = null;
                Map<Integer, String[]> w = null;
                List<Magisk.Module> mods = null;
                Map<String, Set<String>> dl = null;
                List<Apps.App> al = null;
                List<String> lg = null;
                boolean h = false;
                if (ok) {
                    if ((what & L_STATUS) != 0) {
                        s = mg.status();
                        h = mg.hasHosts();
                    }
                    if ((what & L_SU) != 0) {
                        pol = mg.policies();
                        w = new HashMap<>();
                        for (Magisk.Policy p : pol) w.put(p.uid, apps.describe(p.uid));
                    }
                    if ((what & L_MOD) != 0) mods = mg.modules();
                    if ((what & L_DENY) != 0) dl = mg.denylist();
                    if ((what & L_LOG) != 0) lg = mg.log();
                }
                if ((what & L_APPS) != 0) al = apps.all();
                final Magisk.Status fs = s;
                final List<Magisk.Policy> fpol = pol;
                final Map<Integer, String[]> fw = w;
                final List<Magisk.Module> fmods = mods;
                final Map<String, Set<String>> fdl = dl;
                final List<Apps.App> fal = al;
                final List<String> flg = lg;
                final boolean fh = h;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        loaded = true;
                        rooted = ok;
                        view.loading = false;
                        if (fs != null) {
                            status = fs;
                            hosts = fh;
                        }
                        if (fpol != null) {
                            policies = fpol;
                            who = fw;
                        }
                        if (fmods != null) modules = fmods;
                        if (fdl != null) deny = fdl;
                        if (fal != null) appList = fal;
                        if (flg != null) logRaw = flg;
                        if (!ok) {
                            noRootError = err;
                            if (screen != S_NOROOT) show(S_NOROOT);
                            else rebuild();
                            return;
                        }
                        if (screen == S_NOROOT) {
                            show(S_HOME);
                            return;
                        }
                        if (flg != null && screen == S_LOG) fillLog(false);
                        rebuild();
                    }
                });
            }
        });
    }

    private String noRootError;

    // ---------------- экраны ----------------

    private boolean isSection(int s) {
        return s >= S_HOME && s <= S_SET;
    }

    private void show(int s) {
        if (screen != s) {
            selOf[screen] = view.sel;
            view.sel = selOf[s];
        }
        screen = s;
        view.sheet = null;
        view.textMode = s == S_LOG || s == S_OUT;
        if (s == S_LOG) {
            view.lines.clear();
            view.loading = true;
            view.empty = "Журнал пуст";
            load(L_LOG);
        }
        if ((s == S_DENY || s == S_ADD) && appList == null) {
            view.loading = true;
            load(L_APPS);
        }
        rebuild();
    }

    private void switchSection(int dir) {
        int s = (screen + dir + 6) % 6;
        show(s);
    }

    private void rebuild() {
        MagiskView.Row cur = view.current();
        String keep = cur == null ? null : cur.key;
        List<MagiskView.Row> rows = new ArrayList<>();
        view.card = false;
        view.chip = null;
        view.title = NAMES[screen];
        view.empty = "Пусто";
        String left = "Меню", center = "", right = "Назад";
        switch (screen) {
            case S_HOME:
                buildHome(rows);
                center = "Открыть";
                right = "Выход";
                if (reboot) view.chip = "Перезагрузка";
                break;
            case S_SU:
                buildSu(rows);
                center = "Действия";
                view.chip = String.valueOf(policies.size());
                view.empty = "Пусто · Меню → Добавить";
                break;
            case S_MOD:
                buildModules(rows);
                center = "Действия";
                view.chip = reboot ? "Перезагрузка" : String.valueOf(modules.size());
                view.empty = "Модулей нет";
                break;
            case S_DENY:
                buildDeny(rows);
                center = "Отметить";
                view.chip = String.valueOf(deny.size());
                break;
            case S_LOG:
                center = "";
                view.chip = view.lines.isEmpty() ? null : view.percent() + " %";
                break;
            case S_SET:
                buildSettings(rows);
                center = "Изменить";
                if (reboot) view.chip = "Перезагрузка";
                break;
            case S_ADD:
                buildAdd(rows);
                center = "Выдать";
                view.empty = "Все приложения уже в списке";
                break;
            case S_OUT:
                view.title = outTitle;
                view.chip = outRunning ? "…" : outDone ? (outFailed ? "Ошибка" : "Готово") : null;
                left = !outRunning && outDone && !outFailed && reboot ? "Перезагрузка" : "";
                center = outRunning ? "" : "Готово";
                right = outRunning ? "" : "Назад";
                break;
            case S_NOROOT:
                buildNoRoot(rows);
                left = "";
                center = "Повторить";
                right = "Выход";
                break;
        }
        view.rows = rows;
        int sel = view.sel;
        String want = pendingKey != null ? pendingKey : keep;
        if (want != null) {
            for (int k = 0; k < rows.size(); k++) {
                if (rows.get(k).key.equals(want)) {
                    sel = k;
                    if (want.equals(pendingKey)) pendingKey = null;
                    break;
                }
            }
        }
        view.sel = Math.max(0, Math.min(sel, rows.size() - 1));
        view.softLeft = left;
        view.softCenter = center;
        view.softRight = right;
        view.invalidate();
    }

    private String versionName() {
        String v = status.version;
        int i = v.indexOf(':');
        return i > 0 ? v.substring(0, i) : v;
    }

    private void buildHome(List<MagiskView.Row> rows) {
        view.card = true;
        view.cardOk = rooted;
        if (!loaded) {
            view.cardTitle = "Magisk";
            view.cardSub = "Проверка root…";
        } else {
            view.cardTitle = "Magisk " + versionName() + (status.code > 0 ? " (" + status.code + ")" : "");
            view.cardSub = "Root работает · Zygisk " + (status.setting(Magisk.ZYGISK) == 1 ? "вкл" : "выкл");
        }
        int allowed = 0;
        for (Magisk.Policy p : policies) if (p.policy == Magisk.ALLOW) allowed++;
        int on = 0;
        for (Magisk.Module m : modules) if (!m.disabled && !m.remove) on++;
        MagiskView.Row r;
        r = row(rows, "h1", "Суперпользователь", allowed + " " + Store.plural(allowed, "приложение", "приложения",
                "приложений") + " с root");
        r.glyph = MagiskView.G_SU;
        r = row(rows, "h2", "Модули", modules.size() + " " + Store.plural(modules.size(), "модуль", "модуля",
                "модулей") + ", включено " + on);
        r.glyph = MagiskView.G_MOD;
        r = row(rows, "h3", "DenyList", (status.deny ? "Применяется" : "Не применяется") + " · " + deny.size()
                + " " + Store.plural(deny.size(), "приложение", "приложения", "приложений"));
        r.glyph = MagiskView.G_DENY;
        r = row(rows, "h4", "Журнал", "magisk.log");
        r.glyph = MagiskView.G_LOG;
        r = row(rows, "h5", "Настройки", "Zygisk, доступ к root, вид");
        r.glyph = MagiskView.G_SET;
    }

    private void buildNoRoot(List<MagiskView.Row> rows) {
        view.card = true;
        view.cardOk = false;
        view.cardTitle = "Нет доступа к root";
        view.cardSub = noRootError == null ? "su не ответил" : noRootError;
        view.title = "Magisk";
        row(rows, "retry", "Повторить", "Проверить доступ ещё раз");
        row(rows, "help", "Как выдать доступ", "На компьютере: apps/magisk/install.sh");
    }

    private void buildSu(List<MagiskView.Row> rows) {
        List<Magisk.Policy> list = new ArrayList<>(policies);
        Collections.sort(list, new Comparator<Magisk.Policy>() {
            @Override
            public int compare(Magisk.Policy a, Magisk.Policy b) {
                return label(a.uid).compareToIgnoreCase(label(b.uid));
            }
        });
        int me = Process.myUid();
        for (Magisk.Policy p : list) {
            String[] w = who.get(p.uid);
            if (w == null) w = new String[]{"uid " + p.uid, "", null};
            MagiskView.Row r = row(rows, "uid:" + p.uid, w[0], p.uid == me ? "это приложение" : w[1]);
            r.pkg = w[2];
            if (p.policy == Magisk.ALLOW) {
                r.value = p.until > 0 ? "до " + Store.time(p.until) : "Разрешён";
                r.tone = MagiskView.TONE_GOOD;
            } else {
                r.value = "Запрещён";
                r.tone = MagiskView.TONE_BAD;
            }
        }
    }

    private String label(int uid) {
        String[] w = who.get(uid);
        return w == null ? "" : w[0];
    }

    private Magisk.Policy policyOf(int uid) {
        for (Magisk.Policy p : policies) if (p.uid == uid) return p;
        return null;
    }

    private void buildModules(List<MagiskView.Row> rows) {
        for (Magisk.Module m : modules) {
            String sub = (m.version.isEmpty() ? "" : m.version) + (m.author.isEmpty() ? "" : (m.version.isEmpty()
                    ? "" : " · ") + m.author);
            MagiskView.Row r = row(rows, "mod:" + m.id, m.name, sub.isEmpty() ? m.id : sub);
            if (m.remove) {
                r.value = "Удалится";
                r.tone = MagiskView.TONE_BAD;
            } else if (m.update) {
                r.value = "Обновится";
                r.tone = MagiskView.TONE_NONE;
            } else if (m.disabled) {
                r.value = "Выкл";
                r.tone = MagiskView.TONE_MUTED;
            } else {
                r.value = "Вкл";
                r.tone = MagiskView.TONE_GOOD;
            }
        }
    }

    private Magisk.Module moduleOf(String key) {
        for (Magisk.Module m : modules) if (("mod:" + m.id).equals(key)) return m;
        return null;
    }

    private void buildDeny(List<MagiskView.Row> rows) {
        MagiskView.Row top = row(rows, "enforce", "Применять DenyList", status.deny ? "Включено" : "Выключено");
        top.adjust = true;
        if (appList == null) return;
        List<Apps.App> on = new ArrayList<>(), off = new ArrayList<>();
        for (Apps.App a : appList) {
            if (deny.containsKey(a.pkg)) on.add(a);
            else if (st.system || !a.system) off.add(a);
        }
        on.addAll(off);
        for (Apps.App a : on) {
            MagiskView.Row r = row(rows, "pkg:" + a.pkg, a.label, a.pkg);
            r.check = true;
            r.checked = deny.containsKey(a.pkg);
            r.pkg = a.pkg;
        }
    }

    private void buildAdd(List<MagiskView.Row> rows) {
        if (appList == null) return;
        Set<Integer> have = new HashSet<>();
        for (Magisk.Policy p : policies) have.add(p.uid);
        Set<Integer> seen = new HashSet<>();
        int me = Process.myUid();
        for (Apps.App a : appList) {
            if (have.contains(a.uid) || a.uid == me || (a.system && !st.system) || !seen.add(a.uid)) continue;
            MagiskView.Row r = row(rows, "add:" + a.uid, a.label, a.pkg);
            r.pkg = a.pkg;
        }
    }

    private void buildSettings(List<MagiskView.Row> rows) {
        set(rows, SET_ZYGISK, "Zygisk", status.setting(Magisk.ZYGISK) == 1 ? "Включён" : "Выключен", true);
        set(rows, SET_DENY, "DenyList", status.deny ? "Применяется" : "Не применяется", true);
        set(rows, SET_ROOT, "Доступ к root", pick(ROOT_ACCESS, status.setting(Magisk.ROOT_ACCESS)), true);
        set(rows, SET_MULTI, "Несколько пользователей", pick(MULTIUSER, status.setting(Magisk.MULTIUSER)), true);
        set(rows, SET_MNT, "Монтирование для su", pick(MNT_NS, status.setting(Magisk.MNT_NS)), true);
        set(rows, SET_HOSTS, "Systemless hosts", hosts ? "Модуль есть" : "Создать модуль", false);
        set(rows, SET_THEME, "Тема", st.dark ? "Тёмная" : "Светлая", true);
        set(rows, SET_COLOR, "Цвет", ThemeColors.SEED_NAMES[st.seed], true);
        set(rows, SET_FONT, "Размер шрифта", Math.round(Store.FONT[st.font] * 100) + " %", true);
    }

    private static String pick(String[] a, int i) {
        return i >= 0 && i < a.length ? a[i] : String.valueOf(i);
    }

    private void set(List<MagiskView.Row> rows, int id, String title, String value, boolean adjust) {
        MagiskView.Row r = row(rows, "set:" + id, title, value);
        r.adjust = adjust;
    }

    private static MagiskView.Row row(List<MagiskView.Row> rows, String key, String title, String sub) {
        MagiskView.Row r = new MagiskView.Row(key, title, sub);
        rows.add(r);
        return r;
    }

    // ---------------- журнал и вывод ----------------

    /** «12-06 08:01:55.638   266   266 I : текст» → «08:01:55 текст» (ошибки и предупреждения с «!»). */
    private static final java.util.regex.Pattern LOG_LINE = java.util.regex.Pattern.compile(
            "^\\d\\d-\\d\\d (\\d\\d:\\d\\d:\\d\\d)\\.\\d+\\s+\\d+\\s+\\d+ ([VDIWEF]) : ?(.*)$");

    private void fillLog(boolean toEnd) {
        view.lines.clear();
        for (String s : logRaw) {
            java.util.regex.Matcher m = LOG_LINE.matcher(s);
            if (m.matches()) {
                char lvl = m.group(2).charAt(0);
                s = (lvl == 'E' || lvl == 'W' || lvl == 'F' ? "! " : "") + m.group(1) + " " + m.group(3);
            }
            view.addWrapped(s);
        }
        view.follow = false;
        view.textTop = toEnd ? Integer.MAX_VALUE : view.textTop;
        view.loading = false;
        view.clampText();
    }

    private void startOutput(String title, int back) {
        if (screen != S_OUT) selOf[screen] = view.sel;
        outTitle = title;
        outBack = back;
        outRunning = true;
        outDone = false;
        outFailed = false;
        screen = S_OUT;
        view.sheet = null;
        view.textMode = true;
        view.lines.clear();
        view.textTop = 0;
        view.follow = true;
        view.empty = "Ожидание вывода…";
        rebuild();
    }

    private final Su.Lines outLines = new Su.Lines() {
        @Override
        public void line(final String s) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (screen != S_OUT) return;
                    view.addWrapped(s);
                    view.invalidate();
                }
            });
        }
    };

    private void finishOutput(final int code, final boolean needReboot) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                outRunning = false;
                outDone = true;
                outFailed = code != 0;
                if (!outFailed && needReboot) reboot = true;
                if (screen == S_OUT) {
                    view.addWrapped("");
                    view.addWrapped(outFailed ? "! Ошибка, код " + code : needReboot
                            ? "Готово. Изменения вступят в силу после перезагрузки." : "Готово.");
                }
                load(L_MOD | L_STATUS);
            }
        });
    }

    /** Текст без выполнения: сведения о модуле. */
    private void showText(String title, List<String> text, int back) {
        startOutput(title, back);
        outRunning = false;
        outDone = false;
        view.follow = false;
        for (String s : text) view.addWrapped(s);
        rebuild();
    }

    // ---------------- клавиши ----------------

    private static boolean isDigit(int code) {
        return code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9;
    }

    private static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        if (first) {
            downCode = code;
            okMain = false;
        }
        boolean handled = view.sheet != null ? sheetDown(code, e) : screenDown(code, e);
        if (handled) {
            if (screen == S_LOG) view.chip = view.lines.isEmpty() ? null : view.percent() + " %";
            view.invalidate();
        }
        return handled || super.onKeyDown(code, e);
    }

    private boolean commonDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
            case KeyEvent.KEYCODE_CALL:
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (e.getRepeatCount() == 0) {
                    okMain = true;
                    e.startTracking();
                }
                return true;
        }
        return isDigit(code) || code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_POUND;
    }

    private boolean screenDown(int code, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        if (view.textMode) {
            int page = Math.max(1, view.visibleLines() - 1);
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    view.follow = false;
                    view.textTop = Math.max(0, view.textTop - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    view.textTop++;
                    view.clampText();
                    return true;
                case KeyEvent.KEYCODE_STAR:
                    view.follow = false;
                    view.textTop = Math.max(0, view.textTop - page);
                    return true;
                case KeyEvent.KEYCODE_POUND:
                    view.textTop += page;
                    view.clampText();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (first && screen == S_LOG) switchSection(code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    return true;
            }
            if (isDigit(code) && first && screen == S_LOG) {
                digit(code);
                return true;
            }
            return commonDown(code, e);
        }
        int n = view.rows.size();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (n > 0) view.sel = first ? (view.sel + n - 1) % n : Math.max(0, view.sel - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (n > 0) view.sel = first ? (view.sel + 1) % n : Math.min(n - 1, view.sel + 1);
                return true;
            case KeyEvent.KEYCODE_STAR:
                if (n > 0) view.sel = Math.max(0, view.sel - view.pageRows());
                return true;
            case KeyEvent.KEYCODE_POUND:
                if (n > 0) view.sel = Math.min(n - 1, view.sel + view.pageRows());
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                if (!first) return true;
                int dir = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1;
                MagiskView.Row r = view.current();
                if (screen == S_SET && r != null && r.adjust) adjustSetting(r, dir);
                else if (screen == S_DENY && r != null && r.adjust) toggleEnforce();
                else if (isSection(screen)) switchSection(dir);
                return true;
            }
        }
        if (isDigit(code) && first && isSection(screen)) {
            digit(code);
            return true;
        }
        return commonDown(code, e);
    }

    /** 0 — Главная, 1–5 — разделы в порядке строк Главной. */
    private void digit(int code) {
        int k = code - KeyEvent.KEYCODE_0;
        if (k <= 5) show(k);
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        return true;
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        boolean mine = code == downCode; // нажатие началось у нас, а не в другом окне
        if (mine) downCode = -1;
        boolean longPress = e.isCanceled() || (e.getFlags() & KeyEvent.FLAG_CANCELED_LONG_PRESS) != 0;
        boolean act = mine && !longPress;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
                if (act) back();
                break;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
                if (act) menu();
                break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (act && okMain && view.sheet == null) ok();
                okMain = false;
                break;
            case KeyEvent.KEYCODE_CALL:
                if (act && view.sheet == null) quick();
                break; // иначе PhoneWindow откроет звонилку
            default:
                return super.onKeyUp(code, e);
        }
        view.invalidate();
        return true;
    }

    private void back() {
        if (view.sheet != null) {
            view.sheet = null;
            return;
        }
        switch (screen) {
            case S_HOME:
            case S_NOROOT:
                finish();
                break;
            case S_OUT:
                if (!outRunning) show(outBack);
                break;
            case S_ADD:
                show(S_SU);
                break;
            default:
                show(S_HOME);
        }
    }

    private void ok() {
        MagiskView.Row r = view.current();
        switch (screen) {
            case S_HOME:
                if (r != null) show(r.key.charAt(1) - '0');
                break;
            case S_NOROOT:
                if (r != null && r.key.equals("retry")) {
                    view.loading = true;
                    load(L_ALL);
                }
                break;
            case S_SU:
                if (r != null) policySheet(Integer.parseInt(r.key.substring(4)));
                break;
            case S_MOD:
                if (r != null) moduleSheet(moduleOf(r.key));
                break;
            case S_DENY:
                if (r != null) {
                    if (r.adjust) toggleEnforce();
                    else toggleDeny(r.key.substring(4));
                }
                break;
            case S_SET:
                if (r != null) {
                    if (r.key.equals("set:" + SET_HOSTS)) createHosts();
                    else adjustSetting(r, 1);
                }
                break;
            case S_ADD:
                if (r != null) grant(Integer.parseInt(r.key.substring(4)), r.title);
                break;
            case S_OUT:
                if (!outRunning) show(outBack);
                break;
        }
    }

    /** Зелёная: быстро переключить текущий пункт. */
    private void quick() {
        MagiskView.Row r = view.current();
        if (r == null) return;
        switch (screen) {
            case S_SU: {
                Magisk.Policy p = policyOf(Integer.parseInt(r.key.substring(4)));
                if (p != null) {
                    target = p;
                    policyAction(p.policy == Magisk.ALLOW ? P_DENY : P_ALLOW);
                }
                break;
            }
            case S_MOD: {
                Magisk.Module m = moduleOf(r.key);
                if (m != null && !m.remove) toggleModule(m);
                break;
            }
            case S_DENY:
            case S_SET:
            case S_ADD:
                ok();
                break;
        }
    }

    // ---------------- панели ----------------

    private void sheet(int kind, String title, List<String> main, List<String> value, List<Integer> ids,
                       List<Boolean> adjust, int selId) {
        BaseView.Sheet s = new BaseView.Sheet();
        s.kind = kind;
        s.title = title;
        int n = main.size();
        s.main = main.toArray(new String[0]);
        s.value = value == null ? null : value.toArray(new String[0]);
        s.ids = new int[n];
        s.adjust = adjust == null ? null : new boolean[n];
        for (int k = 0; k < n; k++) {
            s.ids[k] = ids.get(k);
            if (adjust != null) s.adjust[k] = adjust.get(k);
            if (s.ids[k] == selId) s.sel = k;
        }
        view.sheet = s;
    }

    private void menu() {
        if (view.sheet != null) {
            view.sheet = null;
            return;
        }
        if (screen == S_OUT) {
            if (!outRunning && outDone && !outFailed && reboot) rebootSheet();
            return;
        }
        if (screen == S_NOROOT) return;
        openMenu(-1);
    }

    private void openMenu(int selId) {
        List<String> main = new ArrayList<>(), value = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        List<Boolean> adj = new ArrayList<>();
        switch (screen) {
            case S_SU:
                item(main, value, ids, adj, X_ADD, "Добавить приложение", null);
                break;
            case S_MOD:
                item(main, value, ids, adj, X_INSTALL, "Установить из zip", null);
                item(main, value, ids, adj, X_REBOOT, "Перезагрузка", null);
                break;
            case S_DENY:
            case S_ADD:
                item(main, value, ids, adj, X_SYSTEM, "Системные", st.system ? "Показать" : "Скрыть");
                adj.set(adj.size() - 1, true);
                break;
            case S_LOG:
                item(main, value, ids, adj, X_SAVE, "Сохранить в Download", null);
                item(main, value, ids, adj, X_TOP, "В начало", null);
                item(main, value, ids, adj, X_END, "В конец", null);
                break;
            case S_HOME:
                item(main, value, ids, adj, X_REBOOT, "Перезагрузка", null);
                break;
        }
        item(main, value, ids, adj, X_REFRESH, "Обновить", null);
        if (screen == S_HOME) item(main, value, ids, adj, X_EXIT, "Выход", null);
        sheet(K_MENU, NAMES[screen], main, value, ids, adj, selId);
    }

    private static void item(List<String> main, List<String> value, List<Integer> ids, List<Boolean> adj, int id,
                             String title, String val) {
        main.add(title);
        value.add(val);
        ids.add(id);
        adj.add(false);
    }

    private void policySheet(int uid) {
        Magisk.Policy p = policyOf(uid);
        if (p == null) return;
        target = p;
        List<String> main = new ArrayList<>(), value = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        boolean allow = p.policy == Magisk.ALLOW;
        item(main, value, ids, new ArrayList<Boolean>(), P_ALLOW, "Разрешить навсегда",
                allow && p.until == 0 ? "сейчас" : null);
        item(main, value, ids, new ArrayList<Boolean>(), P_10, "Разрешить на 10 мин", null);
        item(main, value, ids, new ArrayList<Boolean>(), P_30, "Разрешить на 30 мин", null);
        item(main, value, ids, new ArrayList<Boolean>(), P_60, "Разрешить на 60 мин", null);
        item(main, value, ids, new ArrayList<Boolean>(), P_DENY, "Запретить", allow ? null : "сейчас");
        item(main, value, ids, new ArrayList<Boolean>(), P_REVOKE, "Убрать из списка", null);
        sheet(K_ACT, label(uid), main, value, ids, null, allow ? P_DENY : P_ALLOW);
    }

    private void moduleSheet(Magisk.Module m) {
        if (m == null) return;
        target = m;
        List<String> main = new ArrayList<>(), value = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        List<Boolean> adj = new ArrayList<>();
        if (!m.remove) item(main, value, ids, adj, M_TOGGLE, m.disabled ? "Включить" : "Выключить", null);
        item(main, value, ids, adj, M_REMOVE, m.remove ? "Отменить удаление" : "Удалить", null);
        if (m.action && !m.disabled && !m.remove) item(main, value, ids, adj, M_ACTION, "Выполнить действие", null);
        item(main, value, ids, adj, M_INFO, "Сведения", null);
        sheet(K_ACT, m.name, main, value, ids, null, -1);
    }

    private void rebootSheet() {
        List<String> main = new ArrayList<>(), value = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        List<Boolean> adj = new ArrayList<>();
        item(main, value, ids, adj, R_NORMAL, "Перезагрузить", null);
        item(main, value, ids, adj, R_RECOVERY, "В Recovery", null);
        item(main, value, ids, adj, R_BOOTLOADER, "В Bootloader", null);
        item(main, value, ids, adj, C_NO, "Отмена", null);
        sheet(K_ACT, "Перезагрузка телефона", main, value, ids, null, R_NORMAL);
    }

    private void confirm(String title, String yes, Runnable onYes) {
        confirmYes = onYes;
        List<String> main = new ArrayList<>(), value = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        List<Boolean> adj = new ArrayList<>();
        item(main, value, ids, adj, C_NO, "Отмена", null);
        item(main, value, ids, adj, C_YES, yes, null);
        sheet(K_CONFIRM, title, main, value, ids, null, C_NO);
    }

    private boolean sheetDown(int code, KeyEvent e) {
        BaseView.Sheet s = view.sheet;
        int n = s.size();
        boolean first = e.getRepeatCount() == 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (n > 0) s.sel = (s.sel + (code == KeyEvent.KEYCODE_DPAD_UP ? n - 1 : 1)) % n;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (first && s.adjust != null && s.adjust[s.sel]) menuAdjust(s.ids[s.sel]);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (first && n > 0) select(s); // okMain не ставим: отпускание OK не сработает на экране
                return true;
        }
        if (isDigit(code) && first && code != KeyEvent.KEYCODE_0 && code - KeyEvent.KEYCODE_1 < n) {
            s.sel = code - KeyEvent.KEYCODE_1; // цифра = номер пункта
            select(s);
            return true;
        }
        return commonDown(code, e) || true;
    }

    private void select(BaseView.Sheet s) {
        int id = s.ids[s.sel];
        if (s.adjust != null && s.adjust[s.sel]) {
            menuAdjust(id);
            return;
        }
        view.sheet = null;
        switch (id) {
            case C_YES:
                if (confirmYes != null) confirmYes.run();
                confirmYes = null;
                break;
            case C_NO:
                confirmYes = null;
                break;
            case X_ADD: show(S_ADD); break;
            case X_INSTALL: pickZip(); break;
            case X_REBOOT: rebootSheet(); break;
            case X_REFRESH:
                if (screen == S_DENY || screen == S_ADD) appList = null;
                show(screen);
                load(L_ALL | (screen == S_DENY || screen == S_ADD ? L_APPS : 0));
                break;
            case X_SAVE: saveLog(); break;
            case X_TOP:
                view.follow = false;
                view.textTop = 0;
                rebuild();
                break;
            case X_END:
                view.textTop = Integer.MAX_VALUE;
                view.clampText();
                rebuild();
                break;
            case X_EXIT: finish(); break;
            case R_NORMAL: doReboot(null); break;
            case R_RECOVERY: doReboot("recovery"); break;
            case R_BOOTLOADER: doReboot("bootloader"); break;
            case P_ALLOW:
            case P_10:
            case P_30:
            case P_60:
            case P_DENY:
            case P_REVOKE:
                policyAction(id);
                break;
            case M_TOGGLE:
            case M_REMOVE:
            case M_ACTION:
            case M_INFO:
                moduleAction(id);
                break;
        }
        if (view.sheet == null) rebuild();
    }

    private void menuAdjust(int id) {
        if (id == X_SYSTEM) {
            st.system = !st.system;
            st.save();
            rebuild();
            openMenu(id);
        }
    }

    // ---------------- действия: суперпользователь ----------------

    private void policyAction(int id) {
        if (!(target instanceof Magisk.Policy)) return;
        final Magisk.Policy p = (Magisk.Policy) target;
        long now = System.currentTimeMillis() / 1000;
        switch (id) {
            case P_ALLOW: setPolicy(p.uid, Magisk.ALLOW, 0); break;
            case P_10: setPolicy(p.uid, Magisk.ALLOW, now + 600); break;
            case P_30: setPolicy(p.uid, Magisk.ALLOW, now + 1800); break;
            case P_60: setPolicy(p.uid, Magisk.ALLOW, now + 3600); break;
            case P_DENY:
                if (p.uid == Process.myUid()) {
                    confirm("KeyMagisk потеряет root", "Запретить себе", new Runnable() {
                        @Override
                        public void run() {
                            setPolicy(p.uid, Magisk.DENY, 0);
                        }
                    });
                } else setPolicy(p.uid, Magisk.DENY, 0);
                break;
            case P_REVOKE:
                confirm(p.uid == Process.myUid() ? "KeyMagisk потеряет root" : "Убрать «" + label(p.uid) + "»?",
                        "Убрать", new Runnable() {
                            @Override
                            public void run() {
                                bg(new Runnable() {
                                    @Override
                                    public void run() {
                                        mg.revoke(p.uid);
                                    }
                                }, reloadAfter(L_SU, "Убрано: без окна запроса root будет запрещён"));
                            }
                        });
                break;
        }
    }

    private void setPolicy(final int uid, final int policy, final long until) {
        Magisk.Policy p = policyOf(uid); // сразу на экране, чтобы не ждать демона
        if (p != null) {
            p.policy = policy;
            p.until = until;
            rebuild();
        }
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setPolicy(uid, policy, until);
            }
        }, reloadAfter(L_SU, policy == Magisk.ALLOW ? "Root разрешён" : "Root запрещён"));
    }

    private void grant(final int uid, final String name) {
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setPolicy(uid, Magisk.ALLOW, 0);
            }
        }, new Runnable() {
            @Override
            public void run() {
                pendingKey = "uid:" + uid; // выделить новую строку, когда список придёт
                show(S_SU);
                load(L_SU);
                view.showSnack("Root выдан: " + name);
            }
        });
    }

    private String pendingKey;

    private Runnable reloadAfter(final int what, final String snack) {
        return new Runnable() {
            @Override
            public void run() {
                if (snack != null) view.showSnack(snack);
                load(what);
            }
        };
    }

    // ---------------- действия: модули ----------------

    private void moduleAction(int id) {
        if (!(target instanceof Magisk.Module)) return;
        final Magisk.Module m = (Magisk.Module) target;
        switch (id) {
            case M_TOGGLE:
                toggleModule(m);
                break;
            case M_REMOVE:
                if (m.remove) {
                    setRemove(m, false);
                } else {
                    confirm("Удалить «" + m.name + "»?", "Удалить при перезагрузке", new Runnable() {
                        @Override
                        public void run() {
                            setRemove(m, true);
                        }
                    });
                }
                break;
            case M_ACTION:
                startOutput(m.name, S_MOD);
                bg(new Runnable() {
                    @Override
                    public void run() {
                        int code = mg.action(m, outLines);
                        finishOutput(code, false);
                    }
                }, null);
                break;
            case M_INFO: {
                List<String> t = new ArrayList<>();
                t.add(m.name);
                if (!m.version.isEmpty()) t.add("Версия: " + m.version);
                if (!m.author.isEmpty()) t.add("Автор: " + m.author);
                t.add("ID: " + m.id);
                t.add("Папка: " + Magisk.MODULES + "/" + m.id);
                t.add("Состояние: " + (m.remove ? "удалится" : m.disabled ? "выключен" : "включён")
                        + (m.update ? ", обновится" : "") + (m.skipMount ? ", без монтирования" : ""));
                t.add("");
                if (!m.description.isEmpty()) t.add(m.description);
                showText(m.name, t, S_MOD);
                break;
            }
        }
    }

    private void toggleModule(final Magisk.Module m) {
        final boolean off = !m.disabled;
        m.disabled = off;
        reboot = true;
        rebuild();
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setDisabled(m, off);
            }
        }, reloadAfter(L_MOD, (off ? "Выключится" : "Включится") + " после перезагрузки"));
    }

    private void setRemove(final Magisk.Module m, final boolean rm) {
        m.remove = rm;
        reboot = true;
        rebuild();
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setRemove(m, rm);
            }
        }, reloadAfter(L_MOD, rm ? "Удалится после перезагрузки" : "Удаление отменено"));
    }

    private void pickZip() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("application/zip")
                .addCategory(Intent.CATEGORY_OPENABLE);
        Intent keyFiles = new Intent(i).setComponent(new ComponentName("io.github.keyfiles",
                "io.github.keyfiles.PickActivity"));
        try {
            startActivityForResult(keyFiles, REQ_ZIP);
        } catch (Exception e) {
            try {
                startActivityForResult(i, REQ_ZIP);
            } catch (Exception e2) {
                view.showSnack("Нет приложения для выбора файла");
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_ZIP || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        String name = uri.getLastPathSegment();
        startOutput("Установка", S_MOD);
        outLines.line("- Файл: " + (name == null ? uri : name));
        final File tmp = new File(getCacheDir(), "module.zip");
        bg(new Runnable() {
            @Override
            public void run() {
                // Копия в свою папку: root-шелл может не видеть /sdcard в пространстве имён приложения.
                try {
                    InputStream in = getContentResolver().openInputStream(uri);
                    OutputStream out = new FileOutputStream(tmp);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.close();
                    in.close();
                } catch (Exception e) {
                    outLines.line("! Не удалось прочитать файл: " + e.getMessage());
                    finishOutput(1, false);
                    return;
                }
                int code = mg.install(tmp.getAbsolutePath(), outLines);
                tmp.delete();
                finishOutput(code, true);
            }
        }, null);
    }

    // ---------------- действия: DenyList ----------------

    private void toggleEnforce() {
        final boolean on = !status.deny;
        status.deny = on;
        rebuild();
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setDenyEnforced(on);
            }
        }, reloadAfter(L_STATUS | L_DENY, on ? "DenyList применяется" : "DenyList выключен"));
    }

    private void toggleDeny(final String pkg) {
        final boolean add = !deny.containsKey(pkg);
        if (add) deny.put(pkg, new HashSet<String>());
        else deny.remove(pkg);
        rebuild();
        bg(new Runnable() {
            @Override
            public void run() {
                if (add) mg.denyAdd(pkg, apps.processes(pkg));
                else mg.denyRemove(pkg);
            }
        }, reloadAfter(L_DENY, null));
    }

    // ---------------- действия: настройки ----------------

    private void adjustSetting(MagiskView.Row r, int dir) {
        int id = Integer.parseInt(r.key.substring(4));
        switch (id) {
            case SET_ZYGISK: {
                int v = status.setting(Magisk.ZYGISK) == 1 ? 0 : 1;
                writeSetting(Magisk.ZYGISK, v, true);
                break;
            }
            case SET_DENY:
                toggleEnforce();
                break;
            case SET_ROOT: {
                final int v = (status.setting(Magisk.ROOT_ACCESS) + dir + 4) % 4;
                if (v == 0 || v == 2) {
                    confirm(v == 0 ? "Root отключится для всех, вернёт только открытый KeyMagisk"
                                    : "Приложения, включая KeyMagisk, потеряют root",
                            ROOT_ACCESS[v], new Runnable() {
                                @Override
                                public void run() {
                                    writeSetting(Magisk.ROOT_ACCESS, v, false);
                                }
                            });
                } else writeSetting(Magisk.ROOT_ACCESS, v, false);
                break;
            }
            case SET_MULTI:
                writeSetting(Magisk.MULTIUSER, (status.setting(Magisk.MULTIUSER) + dir + 3) % 3, false);
                break;
            case SET_MNT:
                writeSetting(Magisk.MNT_NS, (status.setting(Magisk.MNT_NS) + dir + 3) % 3, false);
                break;
            case SET_THEME:
                st.dark = !st.dark;
                st.save();
                applyTheme();
                break;
            case SET_COLOR:
                st.seed = (st.seed + dir + ThemeColors.SEEDS.length) % ThemeColors.SEEDS.length;
                st.save();
                applyTheme();
                break;
            case SET_FONT:
                st.font = Math.max(0, Math.min(Store.FONT.length - 1, st.font + dir));
                st.save();
                view.setFontScale(Store.FONT[st.font]);
                break;
        }
        rebuild();
    }

    private void writeSetting(final String key, final int v, final boolean needReboot) {
        status.settings.put(key, v);
        if (needReboot) reboot = true;
        rebuild();
        bg(new Runnable() {
            @Override
            public void run() {
                mg.setSetting(key, v);
            }
        }, reloadAfter(L_STATUS, needReboot ? "Применится после перезагрузки" : null));
    }

    private void createHosts() {
        if (hosts) {
            view.showSnack("Модуль hosts уже есть — см. Модули");
            return;
        }
        bg(new Runnable() {
            @Override
            public void run() {
                mg.createHosts();
            }
        }, new Runnable() {
            @Override
            public void run() {
                reboot = true;
                view.showSnack("Модуль hosts создан, нужна перезагрузка");
                load(L_STATUS | L_MOD);
            }
        });
    }

    // ---------------- разное ----------------

    private void saveLog() {
        final List<String> lines = new ArrayList<>(logRaw);
        final File out = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "magisk_" + Store.stamp() + ".log");
        final String[] err = new String[1];
        bg(new Runnable() {
            @Override
            public void run() {
                try {
                    out.getParentFile().mkdirs();
                    OutputStream os = new FileOutputStream(out);
                    for (String s : lines) os.write((s + "\n").getBytes("UTF-8"));
                    os.close();
                } catch (Exception e) {
                    err[0] = e.getMessage();
                }
            }
        }, new Runnable() {
            @Override
            public void run() {
                view.showSnack(err[0] == null ? "Сохранено: Download/" + out.getName() : "Ошибка: " + err[0]);
            }
        });
    }

    private void doReboot(final String mode) {
        view.showSnack("Перезагрузка…");
        bg(new Runnable() {
            @Override
            public void run() {
                mg.reboot(mode);
            }
        }, null);
    }
}
