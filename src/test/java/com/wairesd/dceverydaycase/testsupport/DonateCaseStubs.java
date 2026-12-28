package com.wairesd.dceverydaycase.testsupport;

import com.jodexindustries.donatecase.api.DCAPI;
import com.jodexindustries.donatecase.api.data.database.DatabaseStatus;
import com.jodexindustries.donatecase.api.data.database.DatabaseType;
import com.jodexindustries.donatecase.api.database.CaseDatabase;
import com.jodexindustries.donatecase.api.manager.CaseKeyManager;
import com.jodexindustries.donatecase.api.platform.Platform;
import com.jodexindustries.donatecase.api.scheduler.DCFuture;
import com.jodexindustries.donatecase.api.scheduler.Scheduler;
import com.jodexindustries.donatecase.api.scheduler.SchedulerTask;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Hand-written stand-ins for the DonateCase API surface used by DCEveryDayCase.
 *
 * <p>Fidelity matters for the blocking behaviour, not for the data model. The shipped
 * {@code CaseKeyManagerImpl.getCache(String)} falls back to {@code get(player)}, which is
 * {@code getAsync(player).join()} (see {@code CaseKeyManagerImpl} lines 99-109 of DonateCase
 * 2.3.0.2). A cold cache entry therefore blocks the calling thread on a database future, and
 * that is the behaviour under audit. {@link #keyManager()} reproduces exactly that: the
 * inherited {@code get(String)} implementation is used untouched, and reads are answered by a
 * separate "database" thread, so any thread that joins on them parks just like the production
 * server thread did.
 */
public final class DonateCaseStubs {

    private DonateCaseStubs() {
    }

    /** {@code CaseKeyManager} whose database can stall, answer slowly, or fail. */
    public static final class HangingKeyManager extends CaseKeyManager implements AutoCloseable {

        /** Stand-in for the PostgreSQL server: answers (or never answers) outside the caller. */
        private final ExecutorService database = Executors.newSingleThreadExecutor(runnable ->
                daemonThread(runnable, "fake-postgresql"));

        private final Map<String, Integer> keys = new java.util.concurrent.ConcurrentHashMap<>();
        private final Set<String> hangingPlayers = new HashSet<>();
        private final Set<String> failingPlayers = new HashSet<>();
        private final Deque<DCFuture<DatabaseStatus>> pendingWrites = new ArrayDeque<>();
        /** Lookups handed out and never answered, tracked so teardown can release parked threads. */
        private final Deque<DCFuture<Map<String, Integer>>> pendingReads = new ArrayDeque<>();
        private final Deque<DCFuture<Integer>> pendingCounts = new ArrayDeque<>();

        private final AtomicInteger reads = new AtomicInteger();
        private final AtomicInteger writes = new AtomicInteger();

        private volatile boolean stalled;
        private volatile boolean writesStalled;
        private volatile boolean writesFail;
        private volatile long readDelayMillis;

        /** Any lookup for this player never completes: the stalled-database case. */
        public HangingKeyManager hang(String player) {
            synchronized (hangingPlayers) {
                hangingPlayers.add(player);
            }
            return this;
        }

        /**
         * Any lookup for this player completes exceptionally: connection reset.
         *
         * <p>Deliberately stronger than the shipped dependency. {@code CaseDatabaseImpl.getKeys(name, player)}
         * catches its {@code SQLException}, logs a warning and returns the local {@code keys}, which stayed
         * {@code 0} - so a production database error reaches us as a successful "no keys" answer, never as an
         * exception, and no test can assert the opposite through this stub. {@code fail} therefore covers the
         * exceptional branch of {@code UNKNOWN} (transport reset, dependency throwing); the lying-zero branch
         * is covered by {@link #withKeys(String, int)} at zero plus {@link #failWrites(boolean)}.
         */
        public HangingKeyManager fail(String player) {
            synchronized (failingPlayers) {
                failingPlayers.add(player);
            }
            return this;
        }

        /** Every lookup hangs, the whole-database outage case. */
        public HangingKeyManager stall(boolean value) {
            this.stalled = value;
            return this;
        }

        /** Every grant hangs; the write future is never completed. */
        public HangingKeyManager stallWrites(boolean value) {
            this.writesStalled = value;
            return this;
        }

        /** Every grant reports failure, the way {@code CaseDatabaseImpl} does on SQLException. */
        public HangingKeyManager failWrites(boolean value) {
            this.writesFail = value;
            return this;
        }

        /** Answers lookups after the given delay: a slow but reachable database. */
        public HangingKeyManager delay(long millis) {
            this.readDelayMillis = millis;
            return this;
        }

        /** Key count the database holds for a player; {@code 0} means "no row". */
        public HangingKeyManager withKeys(String player, int amount) {
            keys.put(player, amount);
            return this;
        }

        public int keyCount(String player) {
            return keys.getOrDefault(player, 0);
        }

        public int readCount() {
            return reads.get();
        }

        public int writeCount() {
            return writes.get();
        }

        /** Lookups the stub never answered, i.e. the ones a caller could park on. */
        public int pendingCountTotal() {
            synchronized (pendingCounts) {
                return pendingCounts.size();
            }
        }

        /** Releases everything parked on a lookup, so a stuck thread can finish at teardown. */
        public void releaseAll() {
            stalled = false;
            writesStalled = false;
            synchronized (hangingPlayers) {
                hangingPlayers.clear();
            }
            List<DCFuture<Map<String, Integer>>> maps;
            synchronized (pendingReads) {
                maps = new ArrayList<>(pendingReads);
                pendingReads.clear();
            }
            for (DCFuture<Map<String, Integer>> future : maps) {
                future.complete(new HashMap<String, Integer>());
            }
            List<DCFuture<Integer>> counts;
            synchronized (pendingCounts) {
                counts = new ArrayList<>(pendingCounts);
                pendingCounts.clear();
            }
            for (DCFuture<Integer> future : counts) {
                future.complete(0);
            }
            synchronized (pendingWrites) {
                for (DCFuture<DatabaseStatus> future : pendingWrites) {
                    future.complete(DatabaseStatus.COMPLETE);
                }
                pendingWrites.clear();
            }
        }

        @Override
        public void close() {
            releaseAll();
            database.shutdownNow();
        }

        @Override
        public Map<String, Integer> getCache(String player) {
            // Same shape as the shipped implementation: no cache hit falls through to get().
            return get(player);
        }

        @Override
        public int getCache(String caseType, String player) {
            return getCache(player).getOrDefault(caseType, 0);
        }

        // get(String) and get(String, String) are deliberately NOT overridden: the inherited
        // CaseKeyManager implementation is `getAsync(...).join()`, which is the defect surface.

        @Override
        public DCFuture<Integer> getAsync(String caseType, String player) {
            reads.incrementAndGet();
            DCFuture<Integer> future = new DCFuture<>();
            if (isHanging(player)) {
                synchronized (pendingCounts) {
                    pendingCounts.addLast(future);
                }
                return future;
            }
            if (isFailing(player)) {
                future.completeExceptionally(new IllegalStateException("connection reset by peer"));
                return future;
            }
            answer(future, () -> keys.getOrDefault(player, 0));
            return future;
        }

        @Override
        public DCFuture<Map<String, Integer>> getAsync(String player) {
            reads.incrementAndGet();
            DCFuture<Map<String, Integer>> future = new DCFuture<>();
            if (isHanging(player)) {
                synchronized (pendingReads) {
                    pendingReads.addLast(future);
                }
                return future;
            }
            if (isFailing(player)) {
                future.completeExceptionally(new IllegalStateException("connection reset by peer"));
                return future;
            }
            answer(future, () -> {
                Map<String, Integer> map = new HashMap<>();
                int amount = keys.getOrDefault(player, 0);
                if (amount > 0) {
                    map.put("DCEveryDayCase", amount);
                }
                return map;
            });
            return future;
        }

        @Override
        public DCFuture<DatabaseStatus> add(String caseType, String player, int keys) {
            writes.incrementAndGet();
            DCFuture<DatabaseStatus> future = new DCFuture<>();
            if (writesStalled) {
                synchronized (pendingWrites) {
                    pendingWrites.addLast(future);
                }
                return future;
            }
            if (writesFail) {
                answer(future, () -> DatabaseStatus.FAIL);
                return future;
            }
            answer(future, () -> {
                this.keys.merge(player, keys, Integer::sum);
                return DatabaseStatus.COMPLETE;
            });
            return future;
        }

        @Override
        public DCFuture<DatabaseStatus> set(String caseType, String player, int keys) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DCFuture<DatabaseStatus> modify(String caseType, String player, int keys) {
            return add(caseType, player, keys);
        }

        @Override
        public DCFuture<DatabaseStatus> delete() {
            throw new UnsupportedOperationException();
        }

        @Override
        public DCFuture<DatabaseStatus> delete(String caseType) {
            throw new UnsupportedOperationException();
        }

        /** Runs the query on the fake database thread, modelling DonateCase's own async submit. */
        private <V> void answer(DCFuture<V> future, java.util.function.Supplier<V> query) {
            database.execute(() -> {
                long delay = readDelayMillis;
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        future.completeExceptionally(e);
                        return;
                    }
                }
                try {
                    future.complete(query.get());
                } catch (RuntimeException e) {
                    future.completeExceptionally(e);
                }
            });
        }

        private boolean isHanging(String player) {
            if (stalled) {
                return true;
            }
            synchronized (hangingPlayers) {
                return hangingPlayers.contains(player);
            }
        }

        private boolean isFailing(String player) {
            synchronized (failingPlayers) {
                return failingPlayers.contains(player);
            }
        }
    }

    /**
     * Records registered tasks instead of running them, so a test controls the ticks.
     *
     * <p>{@link #tick()} plays one server tick: it runs the repeating tasks plus the one-shot
     * tasks queued so far, exactly like {@code CraftScheduler.mainThreadHeartbeat} would.
     */
    public static final class RecordingScheduler implements Scheduler {

        private final List<Registered> syncTasks = new ArrayList<>();
        private final List<Registered> asyncTasks = new ArrayList<>();
        private final AtomicInteger idGenerator = new AtomicInteger();

        public List<Registered> syncTasks() {
            return syncTasks;
        }

        public List<Registered> asyncTasks() {
            return asyncTasks;
        }

        /** The most recent repeating sync task, i.e. the periodic daily-case check. */
        public Registered lastRepeating() {
            for (int i = syncTasks.size() - 1; i >= 0; i--) {
                if (syncTasks.get(i).period > 0) {
                    return syncTasks.get(i);
                }
            }
            return null;
        }

        public int repeatingCount() {
            int count = 0;
            for (Registered registered : syncTasks) {
                if (registered.period > 0 && !registered.cancelled) {
                    count++;
                }
            }
            return count;
        }

        public int pendingSyncCount() {
            int count = 0;
            for (Registered registered : syncTasks) {
                if (!registered.cancelled) {
                    count++;
                }
            }
            return count;
        }

        /** Runs every live sync task once on the calling thread; one-shot tasks are dropped. */
        public void tick() {
            for (Registered registered : new ArrayList<>(syncTasks)) {
                if (registered.cancelled) {
                    continue;
                }
                registered.body.run();
                if (registered.period <= 0) {
                    registered.cancelled = true;
                }
            }
        }

        /** Runs queued async tasks once, on the calling thread. */
        public void runAsyncTasks() {
            for (Registered registered : new ArrayList<>(asyncTasks)) {
                if (registered.cancelled) {
                    continue;
                }
                registered.body.run();
                if (registered.period <= 0) {
                    registered.cancelled = true;
                }
            }
        }

        @Override
        public SchedulerTask run(com.jodexindustries.donatecase.api.addon.Addon addon, Runnable task) {
            return register(syncTasks, task, 0L, 0L);
        }

        @Override
        public SchedulerTask run(com.jodexindustries.donatecase.api.addon.Addon addon, Runnable task, long delay) {
            return register(syncTasks, task, delay, 0L);
        }

        @Override
        public SchedulerTask run(com.jodexindustries.donatecase.api.addon.Addon addon, Runnable task,
                                long delay, long period) {
            return register(syncTasks, task, delay, period);
        }

        @Override
        public void run(com.jodexindustries.donatecase.api.addon.Addon addon,
                        java.util.function.Consumer<SchedulerTask> task) {
            register(syncTasks, () -> task.accept(null), 0L, 0L);
        }

        @Override
        public void run(com.jodexindustries.donatecase.api.addon.Addon addon,
                        java.util.function.Consumer<SchedulerTask> task, long delay) {
            register(syncTasks, () -> task.accept(null), delay, 0L);
        }

        @Override
        public void run(com.jodexindustries.donatecase.api.addon.Addon addon,
                        java.util.function.Consumer<SchedulerTask> task, long delay, long period) {
            register(syncTasks, () -> task.accept(null), delay, period);
        }

        @Override
        public SchedulerTask async(com.jodexindustries.donatecase.api.addon.Addon addon, Runnable task, long delay) {
            return register(asyncTasks, task, delay, 0L);
        }

        @Override
        public SchedulerTask async(com.jodexindustries.donatecase.api.addon.Addon addon, Runnable task,
                                   long delay, long period) {
            return register(asyncTasks, task, delay, period);
        }

        @Override
        public void async(com.jodexindustries.donatecase.api.addon.Addon addon,
                          java.util.function.Consumer<SchedulerTask> task, long delay) {
            register(asyncTasks, () -> task.accept(null), delay, 0L);
        }

        @Override
        public void async(com.jodexindustries.donatecase.api.addon.Addon addon,
                          java.util.function.Consumer<SchedulerTask> task, long delay, long period) {
            register(asyncTasks, () -> task.accept(null), delay, period);
        }

        @Override
        public void cancel(int taskId) {
            for (Registered registered : syncTasks) {
                if (registered.id == taskId) {
                    registered.cancelled = true;
                }
            }
            for (Registered registered : asyncTasks) {
                if (registered.id == taskId) {
                    registered.cancelled = true;
                }
            }
        }

        @Override
        public void shutdown() {
            for (Registered registered : syncTasks) {
                registered.cancelled = true;
            }
            for (Registered registered : asyncTasks) {
                registered.cancelled = true;
            }
        }

        private SchedulerTask register(List<Registered> sink, Runnable body, long delay, long period) {
            Registered registered = new Registered(body, delay, period, idGenerator.incrementAndGet());
            sink.add(registered);
            return registered;
        }

        /** One registered task, runnable on demand by the test. */
        public static final class Registered implements SchedulerTask {
            private final Runnable body;
            private final long delay;
            private final long period;
            private final int id;
            private volatile boolean cancelled;

            Registered(Runnable body, long delay, long period, int id) {
                this.body = body;
                this.delay = delay;
                this.period = period;
                this.id = id;
            }

            public long delay() {
                return delay;
            }

            public long period() {
                return period;
            }

            public int id() {
                return id;
            }

            public boolean isCancelled() {
                return cancelled;
            }

            public void runBody() {
                body.run();
            }

            @Override
            public boolean isSync() {
                return true;
            }

            @Override
            public com.jodexindustries.donatecase.api.addon.Addon getOwner() {
                return null;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }
    }

    /** Database layer stub: POSTGRESQL means "cached", so getCache has to consult the store. */
    public static final class StubDatabase extends CaseDatabase {

        @Override
        public void connect() {
        }

        @Override
        public void connect(String path) {
        }

        @Override
        public void connect(String database, int port, String host, String user, String password) {
        }

        @Override
        public DCFuture<Map<String, Integer>> getKeys(String player) {
            return DCFuture.completedFuture(new HashMap<String, Integer>());
        }

        @Override
        public DCFuture<Integer> getKeys(String name, String player) {
            return DCFuture.completedFuture(0);
        }

        @Override
        public DCFuture<DatabaseStatus> setKeys(String name, String player, int keys) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> delAllKeys() {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> delKeys(String caseType) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<Integer> getOpenCount(String player, String caseType) {
            return DCFuture.completedFuture(0);
        }

        @Override
        public DCFuture<Map<String, Integer>> getOpenCount(String player) {
            return DCFuture.completedFuture(new HashMap<String, Integer>());
        }

        @Override
        public DCFuture<Map<String, Map<String, Integer>>> getGlobalOpenCount() {
            return DCFuture.completedFuture(new HashMap<String, Map<String, Integer>>());
        }

        @Override
        public DCFuture<Map<String, Integer>> getGlobalOpenCount(String caseType) {
            return DCFuture.completedFuture(new HashMap<String, Integer>());
        }

        @Override
        public DCFuture<DatabaseStatus> setCount(String caseType, String player, int count) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> addHistory(String caseType,
                                                   com.jodexindustries.donatecase.api.data.casedata.CaseData.History newEntry,
                                                   int maxSize) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> setHistoryData(String caseType, int index,
                                                       com.jodexindustries.donatecase.api.data.casedata.CaseData.History data) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> removeHistoryData(String caseType) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<DatabaseStatus> removeHistoryData(String caseType, int index) {
            return DCFuture.completedFuture(DatabaseStatus.COMPLETE);
        }

        @Override
        public DCFuture<List<com.jodexindustries.donatecase.api.data.casedata.CaseData.History>> getHistoryData() {
            return DCFuture.completedFuture(new ArrayList<com.jodexindustries.donatecase.api.data.casedata.CaseData.History>());
        }

        @Override
        public DCFuture<List<com.jodexindustries.donatecase.api.data.casedata.CaseData.History>> getHistoryData(String caseType) {
            return DCFuture.completedFuture(new ArrayList<com.jodexindustries.donatecase.api.data.casedata.CaseData.History>());
        }

        @Override
        public List<com.jodexindustries.donatecase.api.data.casedata.CaseData.History> getCache() {
            return new ArrayList<>();
        }

        @Override
        public List<com.jodexindustries.donatecase.api.data.casedata.CaseData.History> getCache(String caseType) {
            return new ArrayList<>();
        }

        @Override
        public void close() {
        }

        @Override
        public DatabaseType getType() {
            return DatabaseType.POSTGRESQL;
        }
    }

    /** {@code DCAPI} with only the accessors the plugin is allowed to call. */
    public static final class StubAPI extends DCAPI {

        private final List<com.jodexindustries.donatecase.api.data.subcommand.SubCommand> subCommands =
                new ArrayList<>();
        private final CaseKeyManager caseKeyManager;
        private final Platform platform;
        private final CaseDatabase database;
        private final com.jodexindustries.donatecase.api.event.EventBus eventBus =
                Proxies.of(com.jodexindustries.donatecase.api.event.EventBus.class, method -> null);
        private final com.jodexindustries.donatecase.api.manager.SubCommandManager subCommandManager =
                Proxies.withArgs(com.jodexindustries.donatecase.api.manager.SubCommandManager.class,
                        (method, args) -> {
                            if ("register".equals(method.getName()) && args != null && args.length == 1) {
                                subCommands.add((com.jodexindustries.donatecase.api.data.subcommand.SubCommand) args[0]);
                            }
                            return null;
                        });

        public StubAPI(CaseKeyManager caseKeyManager, Platform platform, CaseDatabase database) {
            this.caseKeyManager = caseKeyManager;
            this.platform = platform;
            this.database = database;
        }

        /** Subcommands the plugin registered through {@code /donatecase edc}. */
        public List<com.jodexindustries.donatecase.api.data.subcommand.SubCommand> subCommands() {
            return new ArrayList<>(subCommands);
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.CaseKeyManager getCaseKeyManager() {
            return caseKeyManager;
        }

        @Override
        public Platform getPlatform() {
            return platform;
        }

        @Override
        public CaseDatabase getDatabase() {
            return database;
        }

        @Override
        public com.jodexindustries.donatecase.api.event.EventBus getEventBus() {
            return eventBus;
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.ActionManager getActionManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.AddonManager getAddonManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.AnimationManager getAnimationManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.CaseManager getCaseManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.CaseOpenManager getCaseOpenManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.GUIManager getGUIManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.GUITypedItemManager getGuiTypedItemManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.MaterialManager getMaterialManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.SubCommandManager getSubCommandManager() {
            return subCommandManager;
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.HologramManager getHologramManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.manager.ConfigManager getConfigManager() {
            throw unsupported();
        }

        @Override
        public com.jodexindustries.donatecase.api.config.Loadable getCaseLoader() {
            throw unsupported();
        }

        @Override
        public void clear() {
            // No-op: the plugin never calls it.
        }

        private static AssertionError unsupported() {
            return new AssertionError("DCEveryDayCase must not touch this part of the DonateCase API");
        }
    }

    /** Platform providing the scheduler and logger the plugin uses. */
    public static Platform platform(Scheduler scheduler) {
        return platform(scheduler, Logger.getLogger("dcedc-test"));
    }

    /** Platform providing the scheduler and the logger the plugin is expected to write to. */
    public static Platform platform(Scheduler scheduler, Logger logger) {
        return Proxies.of(Platform.class, method -> {
            switch (method.getName()) {
                case "getScheduler":
                    return scheduler;
                case "getLogger":
                    return logger;
                case "getName":
                    return "DonateCase";
                case "getIdentifier":
                    return "DonateCase";
                case "getVersion":
                    return "test";
                default:
                    throw new AssertionError("Unexpected Platform call: " + method.getName());
            }
        });
    }

    static Thread daemonThread(Runnable body, String name) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        return thread;
    }
}
