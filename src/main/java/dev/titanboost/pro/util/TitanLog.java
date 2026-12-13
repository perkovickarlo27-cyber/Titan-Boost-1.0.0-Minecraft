package dev.titanboost.pro.util;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Controlled error reporting. Never swallows exceptions: every warning/error is logged
 * through SLF4J (routed to the Fabric/game log when available) and retained in a bounded
 * in-memory ring buffer that the Diagnostics screen and export can display.
 */
public final class TitanLog {

    public enum Level {
        DEBUG, INFO, WARN, ERROR
    }

    public record Entry(Level level, String category, String message, String throwableSummary, long timestampMillis) {
        @Override
        public String toString() {
            String t = DateTimeFormatter.ofPattern("HH:mm:ss").format(LocalTime.ofSecondOfDay(timestampMillis / 1000 % 86400));
            return "[" + t + "] [" + level + "/" + category + "] " + message
                    + (throwableSummary == null ? "" : " :: " + throwableSummary);
        }
    }

    private static final int MAX_ENTRIES = 500;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private static Logger backend;
    private static final Deque<Entry> RING = new ArrayDeque<>();

    private TitanLog() {
    }

    /** Attempts to bind to the game logger; falls back to a self-contained console logger. */
    public static synchronized void bindLogger() {
        if (backend != null) {
            return;
        }
        try {
            backend = LoggerFactory.getLogger("TitanBoostPro");
        } catch (Throwable ignored) {
            // SLF4J not on the classpath (unit tests): keep backend null, console fallback below.
            backend = null;
        }
    }

    /** Test hook: clears bound backend and entries. */
    public static synchronized void resetForTests() {
        backend = null;
        RING.clear();
    }

    public static void debug(String category, String message) {
        log(Level.DEBUG, category, message, null);
    }

    public static void info(String category, String message) {
        log(Level.INFO, category, message, null);
    }

    public static void warn(String category, String message, Throwable t) {
        log(Level.WARN, category, message, t);
    }

    public static void error(String category, String message, Throwable t) {
        log(Level.ERROR, category, message, t);
    }

    public static synchronized void log(Level level, String category, String message, Throwable t) {
        String summary = null;
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            String full = sw.toString();
            summary = full.length() > 400 ? full.substring(0, 400) + "..." : full.replace('\n', ' ');
        }
        Entry entry = new Entry(level, category, message, summary, System.currentTimeMillis());
        RING.addLast(entry);
        while (RING.size() > MAX_ENTRIES) {
            RING.pollFirst();
        }
        String line = "[TitanBoost][" + level + "][" + category + "] " + message + (summary == null ? "" : " | " + summary);
        if (backend != null) {
            switch (level) {
                case DEBUG -> backend.debug(line);
                case INFO -> backend.info(line);
                case WARN -> backend.warn(line);
                case ERROR -> backend.error(line);
            }
        } else {
            // Console fallback so errors are never invisible.
            System.err.println(DateTimeFormatter.ISO_LOCAL_TIME.format(LocalTime.now()) + " " + line);
        }
    }

    public static synchronized List<Entry> recent(int count) {
        List<Entry> all = new ArrayList<>(RING);
        return all.subList(Math.max(0, all.size() - count), all.size());
    }

    public static synchronized int errorCount() {
        int n = 0;
        for (Entry e : RING) {
            if (e.level() == Level.ERROR) {
                n++;
            }
        }
        return n;
    }
}
