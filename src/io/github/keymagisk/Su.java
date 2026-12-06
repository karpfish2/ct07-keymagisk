package io.github.keymagisk;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Один постоянный root-шелл. Команды выполняются по очереди: после каждой пишем маркер с кодом выхода
 * и читаем вывод (stdout и stderr слиты) до маркера. Вызывать только из рабочего потока.
 */
final class Su {
    interface Lines {
        void line(String s);
    }

    private Process p;
    private OutputStream in;
    private BufferedReader out;
    private final String marker = "__KM_" + Long.toHexString(System.nanoTime());
    String error;

    /** Запускает su и проверяет, что шелл действительно под uid 0. */
    synchronized boolean open() {
        if (p != null && alive()) return true;
        close();
        for (String bin : new String[]{"su", "/sbin/su", "/system/xbin/su"}) {
            try {
                ProcessBuilder pb = new ProcessBuilder(bin);
                pb.redirectErrorStream(true);
                p = pb.start();
                in = p.getOutputStream();
                out = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
                List<String> r = new ArrayList<>();
                int code = exec("id -u", r, null);
                if (code == 0 && !r.isEmpty() && r.get(r.size() - 1).trim().equals("0")) {
                    error = null;
                    return true;
                }
                error = r.isEmpty() ? "доступ запрещён" : r.get(0);
            } catch (IOException e) {
                if (error == null) error = "su не найден";
            }
            close();
        }
        return false;
    }

    private boolean alive() {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    synchronized void close() {
        if (p != null) p.destroy();
        p = null;
        in = null;
        out = null;
    }

    /** Код выхода команды; -1 — шелл умер. Вывод построчно в {@code sink} и/или в {@code each}. */
    synchronized int exec(String cmd, List<String> sink, Lines each) {
        if (p == null) return -1;
        try {
            String script = "(" + cmd + "\n) </dev/null 2>&1\necho \"" + marker + " $?\"\n";
            in.write(script.getBytes("UTF-8"));
            in.flush();
            String line;
            while ((line = out.readLine()) != null) {
                int i = line.indexOf(marker);
                if (i >= 0) {
                    if (i > 0) emit(line.substring(0, i), sink, each);
                    try {
                        return Integer.parseInt(line.substring(i + marker.length()).trim());
                    } catch (NumberFormatException e) {
                        return 1;
                    }
                }
                emit(line, sink, each);
            }
        } catch (IOException e) {
            // шелл закрылся
        }
        close();
        return -1;
    }

    private static void emit(String s, List<String> sink, Lines each) {
        if (sink != null) sink.add(s);
        if (each != null) each.line(s);
    }

    List<String> lines(String cmd) {
        List<String> r = new ArrayList<>();
        exec(cmd, r, null);
        return r;
    }

    String first(String cmd) {
        List<String> r = lines(cmd);
        return r.isEmpty() ? "" : r.get(0).trim();
    }

    /** Строка в одинарных кавычках для sh. */
    static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
