package io.github.keymagisk;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.LruCache;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Приложения: подписи по uid, список установленных, процессы для DenyList и маленькие иконки. */
final class Apps {
    static final class App {
        String pkg, label;
        int uid;
        boolean system;
    }

    private final Context ctx;
    private final PackageManager pm;
    private final Handler ui;
    private final LruCache<String, Bitmap> icons = new LruCache<String, Bitmap>(48);
    private final Set<String> pending = new HashSet<>(), failed = new HashSet<>();
    private final HandlerThread thread;
    private final Handler ih;
    private int iconPx;
    Runnable onIcon;

    Apps(Context c, Handler ui) {
        ctx = c;
        pm = c.getPackageManager();
        this.ui = ui;
        thread = new HandlerThread("icons");
        thread.start();
        ih = new Handler(thread.getLooper());
    }

    void quit() {
        thread.quitSafely();
    }

    void trim() {
        icons.evictAll();
    }

    /** Подпись для uid: приложение, «root», «Оболочка (adb)» или сам uid. */
    String[] describe(int uid) {
        if (uid == 0) return new String[]{"root", "uid 0", null};
        if (uid == 2000) return new String[]{"Оболочка (adb)", "uid 2000", null};
        if (uid == 1000) return new String[]{"Система", "uid 1000", null};
        String[] pkgs = pm.getPackagesForUid(uid);
        if (pkgs == null || pkgs.length == 0) return new String[]{"uid " + uid, "не установлено", null};
        String label = label(pkgs[0]);
        if (pkgs.length > 1) label += " +" + (pkgs.length - 1);
        return new String[]{label, pkgs[0] + " · " + uid, pkgs[0]};
    }

    String label(String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence l = ai.loadLabel(pm);
            return l == null ? pkg : l.toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /** Все установленные приложения, по подписи. Блокирующий вызов. */
    List<App> all() {
        List<App> out = new ArrayList<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            App a = new App();
            a.pkg = ai.packageName;
            a.uid = ai.uid;
            a.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            CharSequence l = ai.loadLabel(pm);
            a.label = l == null ? a.pkg : l.toString();
            out.add(a);
        }
        final Collator col = Collator.getInstance(new Locale("ru"));
        Collections.sort(out, new Comparator<App>() {
            @Override
            public int compare(App a, App b) {
                return col.compare(a.label, b.label);
            }
        });
        return out;
    }

    /** Процессы пакета для DenyList: сам пакет и все процессы его компонентов, как в оригинале. */
    Set<String> processes(String pkg) {
        Set<String> out = new LinkedHashSet<>();
        out.add(pkg);
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
                    | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS
                    | PackageManager.GET_DISABLED_COMPONENTS);
            if (pi.applicationInfo != null && pi.applicationInfo.processName != null)
                out.add(pi.applicationInfo.processName);
            add(out, pi.activities);
            add(out, pi.services);
            add(out, pi.receivers);
            add(out, pi.providers);
        } catch (Exception e) {
            // пакет удалён — хватит имени
        }
        return out;
    }

    private static void add(Set<String> out, ComponentInfo[] list) {
        if (list == null) return;
        for (ComponentInfo ci : list) if (ci.processName != null) out.add(ci.processName);
    }

    // ---------------- иконки ----------------

    void setIconSize(int px) {
        if (px == iconPx) return;
        iconPx = px;
        icons.evictAll();
    }

    /** Иконка из кеша; если её нет — загрузка в фоне и {@link #onIcon} по готовности. */
    Bitmap icon(final String pkg) {
        if (pkg == null || iconPx <= 0) return null;
        Bitmap b = icons.get(pkg);
        if (b != null || pending.contains(pkg) || failed.contains(pkg)) return b;
        pending.add(pkg);
        final int px = iconPx;
        ih.post(new Runnable() {
            @Override
            public void run() {
                Bitmap bm = null;
                try {
                    Drawable dr = pm.getApplicationIcon(pkg);
                    bm = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(bm);
                    dr.setBounds(0, 0, px, px);
                    dr.draw(c);
                } catch (Exception e) {
                    // нет иконки
                }
                final Bitmap res = bm;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        pending.remove(pkg);
                        if (res == null) failed.add(pkg);
                        else if (px == iconPx) icons.put(pkg, res);
                        if (onIcon != null) onIcon.run();
                    }
                });
            }
        });
        return null;
    }
}
