package com.wairesd.dceverydaycase.tools;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Logger that repeats an identical message at most once per window.
 *
 * <p>A PostgreSQL outage makes every player check fail; without throttling the plugin would write
 * one stack trace per player per second, which is what turned the 2026-12-28 stall into a log flood
 * on top of the freeze. The first occurrence is logged immediately, later ones are counted and the
 * count is reported when the window opens again.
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

    public void severe(String key, String message, Throwable cause) {
        report(key, message, cause, Level.SEVERE);
    }

    /** Logs the message when the window for {@code key} is not occupied, and remembers it otherwise. */
    public void report(String key, String message, Throwable cause, Level level) {
        long now = System.currentTimeMillis();
        slots.compute(key, (ignored, slot) -> {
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

    private static final class Slot {
        private final long until;
        private final AtomicLong suppressed = new AtomicLong();

        Slot(long until) {
            this.until = until;
        }
    }
}
