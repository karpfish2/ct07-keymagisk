package io.github.keymagisk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Всё, что делает с Magisk оригинальное приложение, — через CLI демона и файлы модулей.
 * Методы блокирующие: вызывать из рабочего потока.
 */
final class Magisk {
    static final String MODULES = "/data/adb/modules";
    static final String BUSYBOX = "/data/adb/magisk/busybox";
    static final String LOG = "/cache/magisk.log";

    static final int DENY = 1, ALLOW = 2;

    // Ключи таблицы settings и их значения по умолчанию (как в демоне Magisk 30).
    static final String ROOT_ACCESS = "root_access", MULTIUSER = "multiuser_mode", MNT_NS = "mnt_ns",
            ZYGISK = "zygisk";

    static final class Status {
        String version = "";
        int code;
        boolean deny;
        final Map<String, Integer> settings = new HashMap<>();

        int setting(String key) {
            Integer v = settings.get(key);
            if (v != null) return v;
            switch (key) {
                case ROOT_ACCESS: return 3;
                case MNT_NS: return 1;
                default: return 0;
            }
        }
    }

    static final class Policy {
        int uid, policy;
        long until; // секунды эпохи, 0 — навсегда
        int logging = 1, notification = 1;
    }

    static final class Module {
        String id, name, version = "", author = "", description = "";
        boolean disabled, remove, update, action, skipMount;
    }

    final Su su;

    Magisk(Su su) {
        this.su = su;
    }

    // ---------------- sqlite ----------------

    /** Строки вида «key=a|value=1» → карты. */
    private List<Map<String, String>> query(String sql) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : su.lines("magisk --sqlite " + Su.q(sql))) {
            if (line.indexOf('=') < 0) continue;
            Map<String, String> m = new LinkedHashMap<>();
            for (String part : line.split("\\|")) {
                int i = part.indexOf('=');
                if (i > 0) m.put(part.substring(0, i), part.substring(i + 1));
            }
            rows.add(m);
        }
        return rows;
    }

    private boolean exec(String sql) {
        return su.exec("magisk --sqlite " + Su.q(sql), null, null) == 0;
    }

    private static int num(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static long lnum(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------------- состояние ----------------

    Status status() {
        Status s = new Status();
        s.version = su.first("magisk -v");
        s.code = num(su.first("magisk -V"), 0);
        s.deny = su.first("magisk --denylist status").contains("is enforced");
        for (Map<String, String> r : query("SELECT key, value FROM settings")) {
            String k = r.get("key");
            if (k != null) s.settings.put(k, num(r.get("value"), 0));
        }
        return s;
    }

    boolean setSetting(String key, int value) {
        return exec("REPLACE INTO settings (key,value) VALUES('" + key + "'," + value + ")");
    }

    // ---------------- суперпользователь ----------------

    List<Policy> policies() {
        List<Policy> out = new ArrayList<>();
        long now = System.currentTimeMillis() / 1000;
        for (Map<String, String> r : query("SELECT * FROM policies")) {
            Policy p = new Policy();
            p.uid = num(r.get("uid"), -1);
            p.policy = num(r.get("policy"), 0);
            p.until = lnum(r.get("until"));
            p.logging = num(r.get("logging"), 1);
            p.notification = num(r.get("notification"), 1);
            if (p.uid < 0) continue;
            if (p.until > 0 && p.until <= now) continue; // истекло — демон считает «спросить»
            out.add(p);
        }
        return out;
    }

    boolean setPolicy(int uid, int policy, long until) {
        return exec("REPLACE INTO policies (uid,policy,until,logging,notification) VALUES("
                + uid + "," + policy + "," + until + ",1,1)");
    }

    boolean revoke(int uid) {
        return exec("DELETE FROM policies WHERE uid=" + uid);
    }

    // ---------------- модули ----------------

    List<Module> modules() {
        List<Module> out = new ArrayList<>();
        String script = "for d in " + MODULES + "/*; do [ -d \"$d\" ] || continue; echo \"@@${d##*/}\";"
                + " cat \"$d/module.prop\" 2>/dev/null; echo;"
                + " for f in disable remove update action.sh skip_mount; do [ -e \"$d/$f\" ] && echo \"@!$f\"; done;"
                + " done";
        Module m = null;
        for (String line : su.lines(script)) {
            if (line.startsWith("@@")) {
                m = new Module();
                m.id = line.substring(2);
                m.name = m.id;
                out.add(m);
                continue;
            }
            if (m == null) continue;
            if (line.startsWith("@!")) {
                switch (line.substring(2)) {
                    case "disable": m.disabled = true; break;
                    case "remove": m.remove = true; break;
                    case "update": m.update = true; break;
                    case "action.sh": m.action = true; break;
                    case "skip_mount": m.skipMount = true; break;
                }
                continue;
            }
            int i = line.indexOf('=');
            if (i <= 0) continue;
            String k = line.substring(0, i).trim(), v = line.substring(i + 1).trim();
            switch (k) {
                case "name": if (!v.isEmpty()) m.name = v; break;
                case "version": m.version = v; break;
                case "author": m.author = v; break;
                case "description": m.description = v; break;
            }
        }
        Collections.sort(out, new Comparator<Module>() {
            @Override
            public int compare(Module a, Module b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    private static String dir(Module m) {
        return Su.q(MODULES + "/" + m.id);
    }

    boolean setDisabled(Module m, boolean off) {
        return su.exec(off ? "touch " + dir(m) + "/disable" : "rm -f " + dir(m) + "/disable", null, null) == 0;
    }

    boolean setRemove(Module m, boolean rm) {
        return su.exec(rm ? "touch " + dir(m) + "/remove" : "rm -f " + dir(m) + "/remove", null, null) == 0;
    }

    int install(String zip, Su.Lines out) {
        return su.exec("magisk --install-module " + Su.q(zip), null, out);
    }

    /** action.sh модуля — в той же среде, что у оригинала (busybox ash, BOOTMODE). */
    int action(Module m, Su.Lines out) {
        return su.exec("cd " + dir(m) + " && BOOTMODE=true ASH_STANDALONE=1 " + BUSYBOX + " sh ./action.sh",
                null, out);
    }

    boolean hasHosts() {
        return su.exec("[ -d " + MODULES + "/hosts ]", null, null) == 0;
    }

    /**
     * Systemless hosts, как в оригинале: модуль «hosts» с копией /system/etc/hosts кладётся в modules_update
     * (демон перенесёт его при загрузке), а в modules — module.prop и флаг update, чтобы он был виден в списке.
     */
    boolean createHosts() {
        String upd = "/data/adb/modules_update/hosts", mod = MODULES + "/hosts";
        String prop = "printf 'id=hosts\\nname=Systemless Hosts\\nversion=1.0\\nversionCode=1\\nauthor=Magisk\\n"
                + "description=Magisk app built-in systemless hosts module\\n' > ";
        return su.exec("mkdir -p " + upd + "/system/etc " + mod
                + " && cp -af /system/etc/hosts " + upd + "/system/etc/hosts"
                + " && " + prop + upd + "/module.prop && " + prop + mod + "/module.prop"
                + " && touch " + mod + "/update", null, null) == 0;
    }

    // ---------------- DenyList ----------------

    /** Пакет → процессы. */
    Map<String, Set<String>> denylist() {
        Map<String, Set<String>> out = new HashMap<>();
        for (String line : su.lines("magisk --denylist ls")) {
            int i = line.indexOf('|');
            if (i <= 0) continue;
            String pkg = line.substring(0, i).trim();
            Set<String> s = out.get(pkg);
            if (s == null) out.put(pkg, s = new LinkedHashSet<>());
            s.add(line.substring(i + 1).trim());
        }
        return out;
    }

    boolean setDenyEnforced(boolean on) {
        return su.exec("magisk --denylist " + (on ? "enable" : "disable"), null, null) == 0;
    }

    boolean denyAdd(String pkg, Set<String> procs) {
        StringBuilder sb = new StringBuilder();
        for (String p : procs) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("magisk --denylist add ").append(Su.q(pkg)).append(' ').append(Su.q(p));
        }
        return sb.length() > 0 && su.exec(sb.toString(), null, null) == 0;
    }

    boolean denyRemove(String pkg) {
        return su.exec("magisk --denylist rm " + Su.q(pkg), null, null) == 0;
    }

    // ---------------- разное ----------------

    List<String> log() {
        return su.lines("cat " + LOG);
    }

    void reboot(String mode) {
        su.exec("/system/bin/svc power reboot" + (mode == null ? "" : " " + mode)
                + " || /system/bin/reboot" + (mode == null ? "" : " " + mode), null, null);
    }
}
