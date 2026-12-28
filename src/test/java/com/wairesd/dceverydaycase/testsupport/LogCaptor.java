package com.wairesd.dceverydaycase.testsupport;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Collects what the plugin logs, so error-rate limiting and recovery can be asserted. */
public final class LogCaptor implements AutoCloseable {

    private final Logger logger;
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    private LogCaptor(String name) {
        this.logger = Logger.getLogger(name);
        this.logger.setLevel(Level.ALL);
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Collector());
    }

    /** Each captor owns a distinct logger name, so parallel tests cannot read each other's output. */
    public static LogCaptor create(String prefix) {
        return new LogCaptor(prefix + "-" + System.nanoTime());
    }

    public Logger logger() {
        return logger;
    }

    public List<LogRecord> records() {
        return new ArrayList<>(records);
    }

    public List<String> messages() {
        List<String> out = new ArrayList<>();
        for (LogRecord record : records) {
            out.add(record.getMessage());
        }
        return out;
    }

    /** Number of logged messages containing {@code needle}, at or above {@code level}. */
    public long count(String needle, Level level) {
        long count = 0;
        for (LogRecord record : records) {
            if (record.getLevel().intValue() >= level.intValue()
                    && record.getMessage() != null && record.getMessage().contains(needle)) {
                count++;
            }
        }
        return count;
    }

    public void clear() {
        records.clear();
    }

    @Override
    public void close() {
        for (Handler handler : logger.getHandlers()) {
            logger.removeHandler(handler);
        }
    }

    private final class Collector extends Handler {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
