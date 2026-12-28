package com.wairesd.dceverydaycase.db;

import com.jodexindustries.donatecase.api.addon.Addon;
import com.jodexindustries.donatecase.api.scheduler.Scheduler;
import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.tools.ThrottledLogger;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Stores the daily-case timers and the per-player notification switch in the plugin's own SQLite file.
 *
 * <p><b>Threading.</b> Every method queues its work and hands the result back on the server thread, so no
 * caller ever waits: that is what a locked file or a slow disk must not be allowed to do to the tick loop.
 * One worker thread owns the one {@link Connection} - the previous version handed that same connection to
 * several Bukkit worker threads and opened yet another one for every save, so statements could interleave
 * on it. A single FIFO queue also orders the work: a reload always runs behind the saves that were issued
 * before it, and a save never overwrites a newer one.
 *
 * <p>The queue is unbounded on purpose. Submissions come from a once-a-second pass, one save per change and
 * one statement per command, so there is nothing to pile up, and a job that cannot be started yet is worse
 * than a job that waits: dropping it would lose a player's timer.
 */
public class DatabaseManager {

    private static final String JDBC_PREFIX = "jdbc:sqlite:";

    private final Scheduler scheduler;
    private final Addon owner;
    private final Logger logger;
    private final ThrottledLogger log;
    private final File dbFile;
    private final ExecutorService io;

    /** Owned by the "dcedc-db" thread; the server thread only ever reads the field itself. */
    private volatile Connection connection;
    private volatile boolean stopped;

    public DatabaseManager(Main addon) {
        this.logger = addon.getDCAPI().getPlatform().getLogger();
        this.scheduler = addon.getDCAPI().getPlatform().getScheduler();
        this.owner = addon.getAddon();
        this.log = new ThrottledLogger(logger, addon.getConfigManager().getLogThrottleMillis());
        this.dbFile = new File(new File(addon.getPlugin().getDataFolder(), "databases"), "DCEveryDayCase.db");
        this.io = Executors.newSingleThreadExecutor(new DaemonThreadFactory());
    }

    /** Opens the file and creates the schema. Nothing here waits for the result. */
    public void init() {
        submit(() -> {
            try {
                open();
            } catch (Exception e) {
                log.severe("db.init", "Error initializing database", e);
            }
            return null;
        }, null, null);
    }

    /** Reads every stored timer; the callback gets {@code null} when the read failed. */
    public void loadNextClaimTimes(Consumer<Map<String, Long>> onMainThread) {
        submit(() -> run(this::selectAllClaimTimes, null, "load"), null, onMainThread);
    }

    /**
     * Rewrites the whole timer table from a snapshot taken here, on the calling thread, so the worker can
     * never observe the map while the server thread is mutating it.
     *
     * @param onDone may be {@code null}; gets {@code true} only once the batch is committed
     */
    public void saveNextClaimTimes(Map<String, Long> times, Consumer<Boolean> onDone) {
        if (times == null || times.isEmpty()) {
            if (onDone != null) onDone.accept(Boolean.TRUE);
            return;
        }
        final Map<String, Long> snapshot = new HashMap<>(times);
        submit(() -> run(connection -> {
            saveAll(connection, snapshot);
            return Boolean.TRUE;
        }, Boolean.FALSE, "save"), Boolean.FALSE, onDone);
    }

    /**
     * Reads one notification switch. A failure is reported as {@code false}, which is also the state of a
     * player who never asked for notifications, so a broken database cannot spam anybody.
     */
    public void getNotificationStatus(String playerName, Consumer<Boolean> onMainThread) {
        submit(() -> run(connection -> selectNotification(connection, playerName), Boolean.FALSE, "read"),
                Boolean.FALSE, onMainThread);
    }

    /**
     * Flips one notification switch in a single job: reading the old value and storing the new one on the
     * worker back to back, because two separate jobs would let two quick commands read the same old value
     * and both write the same new one.
     *
     * @param onMainThread {@code null} when nothing could be stored
     */
    public void toggleNotification(String playerName, Consumer<Boolean> onMainThread) {
        submit(() -> run(connection -> {
            boolean next = !selectNotification(connection, playerName);
            updateNotification(connection, playerName, next);
            return next;
        }, (Boolean) null, "toggle"), (Boolean) null, onMainThread);
    }

    /** Drops and reopens the connection behind the work that is already queued. */
    public void reload() {
        submit(() -> {
            try {
                closeQuietly();
                open();
                logger.info("Database reloaded successfully.");
            } catch (Exception e) {
                log.severe("db.reload", "Error reloading database", e);
            }
            return null;
        }, null, null);
    }

    /**
     * Refuses new work, then closes the connection on the worker thread behind the saves that are already
     * queued. The method never waits: the addon is disabled from the server thread, and parking that thread
     * on a disk is the failure this plugin exists to avoid. The worker is a daemon and holds no resource
     * besides the JDBC connection, which its queued close releases.
     */
    public void close() {
        if (stopped) return;
        stopped = true;
        io.execute(this::closeQuietly);
        io.shutdown();
    }

    // ---------------------------------------------------------------------------------------------
    // Queueing
    // ---------------------------------------------------------------------------------------------

    /** Runs {@code work} on the worker thread and delivers its value to {@code onMainThread}. */
    private <T> void submit(Callable<T> work, T fallback, Consumer<T> onMainThread) {
        if (stopped) return;
        io.execute(() -> {
            T value = fallback;
            try {
                T produced = work.call();
                if (produced != null) value = produced;
            } catch (Throwable t) {
                logger.log(Level.WARNING, "The database worker failed", t);
            }
            if (onMainThread != null) postValue(onMainThread, value);
        });
    }

    /** Hands a finished value to the server thread; work queued during a shutdown is dropped. */
    private <T> void postValue(Consumer<T> onMainThread, T value) {
        try {
            scheduler.run(owner, () -> {
                if (!stopped) onMainThread.accept(value);
            }, 0L);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "A database result could not be handed to the server thread", t);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Worker-thread internals: everything below runs on the single "dcedc-db" thread.
    // ---------------------------------------------------------------------------------------------

    private void open() throws Exception {
        Class.forName("org.sqlite.JDBC");
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new SQLException("Could not create " + parent.getAbsolutePath());
        }
        boolean created = !dbFile.exists();
        connection = DriverManager.getConnection(JDBC_PREFIX + dbFile.getAbsolutePath());
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS next_claim_times "
                    + "(player_name TEXT PRIMARY KEY, next_claim_time LONG)");
            stmt.execute("CREATE TABLE IF NOT EXISTS notification_status "
                    + "(player_name TEXT PRIMARY KEY, status INTEGER)");
        }
        if (created) logger.info("Database created: " + dbFile.getAbsolutePath());
    }

    /** Runs the work, reconnecting once when the connection went away or was invalidated. */
    private <T> T run(SqlFunction<T> work, T fallback, String what) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (connection == null || connection.isClosed()) open();
                return work.apply(connection);
            } catch (SQLException e) {
                closeQuietly();
                if (attempt == 0) {
                    log.warn("db." + what, "Database " + what + " failed, reconnecting: " + e.getMessage());
                } else {
                    log.severe("db." + what, "Database " + what + " failed after reconnecting", e);
                }
            } catch (Exception e) {
                closeQuietly();
                log.severe("db." + what, "Database " + what + " failed, the driver cannot be prepared", e);
                break;
            }
        }
        return fallback;
    }

    private Map<String, Long> selectAllClaimTimes(Connection connection) throws SQLException {
        Map<String, Long> times = new HashMap<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT player_name, next_claim_time FROM next_claim_times")) {
            while (rs.next()) times.put(rs.getString("player_name"), rs.getLong("next_claim_time"));
        }
        return times;
    }

    private void saveAll(Connection connection, Map<String, Long> snapshot) throws SQLException {
        // The connection is shared by every statement, so auto-commit goes back on whatever happens:
        // leaving it off would silently strand the next notification write in an open transaction.
        connection.setAutoCommit(false);
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO next_claim_times (player_name, next_claim_time) VALUES (?, ?)")) {
            for (Map.Entry<String, Long> entry : snapshot.entrySet()) {
                ps.setString(1, entry.getKey());
                ps.setLong(2, entry.getValue());
                ps.addBatch();
            }
            ps.executeBatch();
            connection.commit();
        } catch (SQLException e) {
            rollback(connection);
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private boolean selectNotification(Connection connection, String playerName) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT status FROM notification_status WHERE player_name = ?")) {
            ps.setString(1, playerName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt("status") == 1;
            }
        }
    }

    private void updateNotification(Connection connection, String playerName, boolean status)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO notification_status (player_name, status) VALUES (?, ?)")) {
            ps.setString(1, playerName);
            ps.setInt(2, status ? 1 : 0);
            ps.executeUpdate();
        }
    }

    private void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // The connection is discarded by the caller anyway.
        }
    }

    private void closeQuietly() {
        Connection current = connection;
        connection = null;
        if (current == null) return;
        try {
            current.close();
        } catch (SQLException e) {
            logger.log(Level.WARNING, "Error closing database connection", e);
        }
    }

    /** JDBC work that may fail; {@link #run} turns the failure into the caller's fallback value. */
    private interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    /** Idle plugins must not keep a thread alive between two saves. */
    private static final class DaemonThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "dcedc-db");
            thread.setDaemon(true);
            return thread;
        }
    }
}
