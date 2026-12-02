package com.headtrack.pocket.core;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 极简全局日志：环形缓冲 + 一个可选的 UI 接收端。
 * 这个 App 的核心工作是"摸清协议"，所以日志本身就是一等公民功能。
 */
public final class AppLog {

    public interface Sink {
        void onLine(String line);
    }

    private static final int MAX_LINES = 600;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static volatile Sink sink;

    private AppLog() {
    }

    public static void setSink(Sink s) {
        sink = s;
    }

    public static void i(String tag, String msg) {
        emit("I", tag, msg);
    }

    public static void d(String tag, String msg) {
        emit("D", tag, msg);
    }

    public static void w(String tag, String msg) {
        emit("W", tag, msg);
    }

    public static void e(String tag, String msg) {
        emit("E", tag, msg);
    }

    public static String snapshot() {
        synchronized (LINES) {
            StringBuilder sb = new StringBuilder(LINES.size() * 64);
            for (String line : LINES) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }

    private static void emit(String level, String tag, String msg) {
        String line;
        synchronized (LINES) {
            line = FMT.format(new Date()) + " " + level + "/" + tag + ": " + msg;
            LINES.addLast(line);
            while (LINES.size() > MAX_LINES) {
                LINES.removeFirst();
            }
        }
        Sink s = sink;
        if (s != null) {
            s.onLine(line);
        }
    }
}
