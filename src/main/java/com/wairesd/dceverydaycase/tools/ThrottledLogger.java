package com.wairesd.dceverydaycase.tools;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Logger that repeats an identical message at most once per window.
 *
 * <p>A dependency outage makes every player check fail, which without throttling would write one stack
 * trace per player per second. The first occurrence is logged immediately, later ones are counted and the
 * count is reported when the window opens again.
 *
 * <p>A window belongs to one key and one level. A warning and the failure it warns about often share a key,
 * and a window taken by the first would otherwise swallow the report that carries the stack trace.
 */
public final class ThrottledLogger {

    private final Logger logger;
    private final long windowMillis;
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();

    public ThrottledLogger(Logger logger, long windowMillis) {
        this.logger = logger;
        this.windowMillis = Math.max(1_000L, windowMillis);
    }

    public void info(String key, String message) {
        report(key, message, null, Level.INFO);
    }

    public void warn(String key, String message) {
        report(key, message, null, Level.WARNING);
    }

    public void warn(String key, String message, Throwable cause) {
        report(key, message, cause, Level.WARNING);
    }

    public void severe(String key, String message, Throwable cause) {
        report(key, message, cause, Level.SEVERE);
    }

    /** Logs the message when the window of its key and level is free, and counts it otherwise. */
    public void report(String key, String message, Throwable cause, Level level) {
        long now = System.currentTimeMillis();
        slots.compute(windowOf(key, level), (ignored, slot) -> {
            if (slot == null || now >= slot.until) {
                long suppressed = slot == null ? 0L : slot.suppressed.getAndSet(0L);
                String text = suppressed > 0
                        ? message + " (" + suppressed + " similar messages were suppressed in the last "
                        + (windowMillis / 1000L) + "s)"
                        : message;
                if (cause == null) {
                    logger.log(level, text);
                } else {
                    logger.log(level, text, cause);
                }
                return new Slot(now + windowMillis);
            }
            slot.suppressed.incrementAndGet();
            return slot;
        });
    }

    private static String windowOf(String key, Level level) {
        return key + '#' + level.getName();
    }

    private static final class Slot {
        private final long until;
        private final AtomicLong suppressed = new AtomicLong();

        Slot(long until) {
            this.until = until;
        }
    }
}
