package com.wairesd.dceverydaycase.service;

import com.jodexindustries.donatecase.api.DCAPI;
import com.jodexindustries.donatecase.api.scheduler.Scheduler;
import com.jodexindustries.donatecase.api.scheduler.SchedulerTask;
import com.jodexindustries.donatecase.api.tools.DCTools;
import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.config.ConfigManager;
import com.wairesd.dceverydaycase.db.DatabaseManager;
import com.wairesd.dceverydaycase.tools.ThrottledLogger;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Hands out the free daily case key to every online player once per cooldown.
 *
 * <p><b>Execution model.</b> The server thread runs {@link #runPass()} and the entry points at the bottom
 * of this class; it never waits for a database, a future or a thread. Version 2.3 called
 * {@code CaseKeyManager.getCache} from the periodic check, whose cold entry is {@code getAsync(...).join()},
 * and that is what froze the tick loop on 2026-12-28. Every answer - from DonateCase through
 * {@link DonateCaseBridge} and from SQLite through {@link DatabaseManager} - now arrives as a one-shot task
 * back on the server thread, so Bukkit and the fields below are only touched from there.
 *
 * <pre>
 *   server thread   runPass, decide, apply answers          (no waiting, no I/O)
 *   DonateCase      getAsync / add, answered by its own pool
 *   dcedc-db        SQLite reads and writes, one thread, FIFO
 * </pre>
 *
 * <p><b>Unknown is not zero.</b> A lookup that ends in an exception or never arrives yields
 * {@link DonateCaseBridge#UNKNOWN_COUNT}, and nothing is granted on the strength of such an answer: the
 * request is released after a deadline, and enough of them pause the whole feature for a window that
 * doubles until the dependency answers again - so a dependency that is silent is queried less and less
 * often, and recovers without a restart. What the answer cannot say is why it is zero: DonateCase reports
 * a failed key read as zero keys, so an outage that answers with errors is invisible to the read path and
 * only the write status exposes it. That limitation and its bounds are in {@code docs/donatecase-limits.md}.
 */
public class DailyCaseService {

    /** Version 2.3 checked the roster once a second; that rhythm is kept on purpose. */
    private static final long CHECK_PERIOD_TICKS = 20L;
    /** Shortest spacing between two attempts to read the stored timers. */
    private static final long LOAD_RETRY_MILLIS = 1_000L;
    /** Timer writes are batched; this is the shortest interval between two full saves. */
    private static final long SAVE_FLUSH_MIN_MILLIS = 1_000L;
    /** Longest the whole feature stays quiet while the dependency looks unhealthy. */
    private static final long PAUSE_MAX_MILLIS = 300_000L;

    /**
     * One player's decision state. Entries exist only for online players: {@link #runPass()} reconciles the
     * key set with the roster, so a long-running server does not accumulate names here.
     */
    private static final class PlayerState {
        private volatile boolean requestPending;
        private volatile long requestedAt;
        /** Bumped per dispatch, so an answer that arrives after its deadline is thrown away. */
        private volatile long generation;
        private volatile long nextCheckAt;
        private volatile long keysAnsweredAt;
        private volatile int keys;
    }

    private final Main addon;
    private final DCAPI dcapi;
    private final DatabaseManager database;
    private final Scheduler scheduler;
    private final Logger logger;
    private volatile ThrottledLogger log;
    private volatile DonateCaseBridge bridge;
    private final Map<String, Long> nextClaimTimes;
    private final Map<String, PlayerState> states = new ConcurrentHashMap<>();
    /** Last known key counts, read by PlaceholderAPI instead of a synchronous DonateCase cache call. */
    private final Map<String, Integer> keySnapshot = new ConcurrentHashMap<>();
    private final Map<String, Boolean> notificationCache = new ConcurrentHashMap<>();
    /** Joins that arrived before the stored timers were readable, replayed once they are. */
    private final Set<String> deferredJoins = ConcurrentHashMap.newKeySet();
    /**
     * Players granted a key they have not opened yet. Public field, as in version 2.3, because the
     * {@code DCEDCAPI.isPending} contract and other addons already read it; cleared when the case opens.
     */
    public final Set<String> pendingKeys = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean claimTimesLoading = new AtomicBoolean();
    private volatile SchedulerTask schedulerTask;
    /** Set by {@link #shutdown()}: work that arrives afterwards is refused, not replayed. */
    private volatile boolean stopped;
    private volatile boolean claimTimesLoaded;
    private volatile long nextLoadAttempt;
    private volatile boolean saveDirty;
    /** Counts ledger changes, so an acknowledged save cannot clear a newer one. */
    private volatile long saveRevision;
    private volatile long lastSaveFlush;
    private volatile long pauseWindowMillis;
    private volatile long pauseUntilMillis;
    private volatile long claimCooldown;
    private volatile long keyCacheTtlMillis;
    private volatile long retryBackoffMillis;
    private volatile long requestTimeoutMillis;
    private volatile String caseName;
    private volatile int keysAmount;
    private volatile boolean debug;

    public DailyCaseService(Main addon, DCAPI dcapi, Map<String, Long> nextClaimTimes,
                            long claimCooldown, String caseName, int keysAmount, boolean debug) {
        this.addon = addon;
        this.dcapi = dcapi;
        // The ledger is written by the periodic check and read by events and the placeholder, so a plain
        // HashMap will not do; a caller that hands over a concurrent map keeps its identity.
        this.nextClaimTimes = nextClaimTimes instanceof ConcurrentHashMap
                ? nextClaimTimes : new ConcurrentHashMap<>(nextClaimTimes);
        this.database = addon.getDatabaseManager();
        this.logger = dcapi.getPlatform().getLogger();
        this.scheduler = dcapi.getPlatform().getScheduler();
        ConfigManager config = addon.getConfigManager();
        this.log = new ThrottledLogger(logger, config.getLogThrottleMillis());
        this.bridge = new DonateCaseBridge(dcapi, addon.getAddon(), log);
        this.pauseWindowMillis = config.getRetryBackoffMillis();
        applySettings(claimCooldown, caseName, keysAmount, debug);
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    /** Registers the periodic check. Idempotent: a second call replaces the first task. */
    public void startScheduler() {
        if (stopped) return;
        cancelScheduler();
        schedulerTask = scheduler.run(addon.getAddon(), this::runPass, 0L, CHECK_PERIOD_TICKS);
    }

    public void cancelScheduler() {
        SchedulerTask task = schedulerTask;
        schedulerTask = null;
        if (task == null) return;
        try {
            task.cancel();
        } catch (Throwable t) {
            // DonateCase may already be gone, in which case its tasks died with it.
            log.warn("cancel", "The daily check task could not be cancelled: " + t);
        }
    }

    /** Cancels the check and hands the timers to the database thread, which still has to drain them. */
    public void shutdown() {
        // Anything still on its way here - a join, a reset, an answer from DonateCase - belongs to a
        // session that is over: it must not rebuild state that has just been saved and cleared.
        stopped = true;
        cancelScheduler();
        database.saveNextClaimTimes(nextClaimTimes, null);
        states.clear();
        keySnapshot.clear();
        notificationCache.clear();
        deferredJoins.clear();
    }

    /** Applies a fresh configuration; the stored timers are read again in the background. */
    public void reload() {
        ConfigManager config = addon.getConfigManager();
        applySettings(config.getClaimCooldown() * 1000L, config.getCaseName(),
                config.getKeysAmount(), config.isDebug());
        this.keyCacheTtlMillis = config.getKeyCacheTtlMillis();
        this.retryBackoffMillis = config.getRetryBackoffMillis();
        this.requestTimeoutMillis = config.getRequestTimeoutMillis();
        this.pauseWindowMillis = retryBackoffMillis;
        this.pauseUntilMillis = 0L;
        // The log window and the DonateCase deadlines both come from the configuration, so the objects that
        // read them are rebuilt instead of being patched in place.
        this.log = new ThrottledLogger(logger, config.getLogThrottleMillis());
        this.bridge = new DonateCaseBridge(dcapi, addon.getAddon(), log);

        // Answers produced under the previous configuration must not outlive it: a late callback no longer
        // finds its state in the map, so it is dropped and the next pass asks about the case that is
        // configured now.
        states.clear();
        keySnapshot.clear();
        notificationCache.clear();
        claimTimesLoaded = false;
        claimTimesLoading.set(false);
        nextLoadAttempt = 0L;

        cancelScheduler();
        startScheduler();
        logger.info("DailyCaseService reloaded successfully.");
    }

    private void applySettings(long claimCooldown, String caseName, int keysAmount, boolean debug) {
        ConfigManager config = addon.getConfigManager();
        this.claimCooldown = claimCooldown;
        this.caseName = caseName;
        this.keysAmount = keysAmount;
        this.debug = debug;
        this.keyCacheTtlMillis = config.getKeyCacheTtlMillis();
        this.retryBackoffMillis = config.getRetryBackoffMillis();
        this.requestTimeoutMillis = config.getRequestTimeoutMillis();
    }

    // ---------------------------------------------------------------------------------------------
    // The periodic pass: everything below runs on the server thread and must not block.
    // ---------------------------------------------------------------------------------------------

    private void runPass() {
        try {
            long now = System.currentTimeMillis();
            forgetPlayersWhoLeft();
            if (!claimTimesLoaded) {
                // Until the stored timers are readable, "no row" does not mean "never seen": a grant here
                // would hand a key to every returning player, so nothing else runs.
                loadClaimTimes(now);
                return;
            }
            flushDirtyTimers(now);
            drainDeferredJoins();
            if (addon.getConfigManager().isTurnOffDailyCaseLogic()) return;
            if (now < pauseUntilMillis) return;
            for (Player player : Bukkit.getOnlinePlayers()) checkPlayerOnMain(player, now);
        } catch (Throwable t) {
            // A scheduled task that throws is never rescheduled: one surprise would end the feature.
            log.severe("pass", "The daily case check failed unexpectedly", t);
        }
    }

    private void checkPlayerOnMain(Player player, long now) {
        String name = player.getName();
        PlayerState state = states.computeIfAbsent(name, unused -> new PlayerState());

        // A result that never arrives - DonateCase disabled while a request was in flight, say - must not
        // reserve this player for the rest of the session.
        if (state.requestPending && now - state.requestedAt > requestTimeoutMillis) {
            abandonRequest(name, state, now);
            return;
        }
        if (state.requestPending || now < state.nextCheckAt) return;

        // A count that was confirmed moments ago is still the answer; asking again would only add queries.
        if (state.keysAnsweredAt != 0L && now - state.keysAnsweredAt <= keyCacheTtlMillis) {
            decide(player, state, state.keys, now);
            return;
        }

        final long generation = ++state.generation;
        state.requestPending = true;
        state.requestedAt = now;
        bridge.readKeyCount(caseName, name, count -> onKeyCount(name, state, generation, count, now));
    }

    /** Delivered on the server thread; {@code count} is unknown when DonateCase could not answer. */
    private void onKeyCount(String name, PlayerState state, long generation, int count, long dispatchedAt) {
        if (!isAnswerCurrent(name, state, generation)) return;
        state.requestPending = false;
        state.requestedAt = 0L;

        if (count == DonateCaseBridge.UNKNOWN_COUNT) {
            trip(System.currentTimeMillis());
            return;
        }
        recover();
        long now = System.currentTimeMillis();
        state.keys = count;
        state.keysAnsweredAt = now;
        keySnapshot.put(name, count);
        if (debug && now - dispatchedAt > requestTimeoutMillis / 2L) {
            logger.info("Daily key lookup for " + name + " took " + (now - dispatchedAt) + " ms.");
        }

        Player player = Bukkit.getPlayer(name);
        if (player != null) decide(player, state, count, now);
    }

    /** The single rule of when a key is handed out, used by the pass, the join and the API alike. */
    private void decide(Player player, PlayerState state, int keys, long now) {
        if (keys > 0) return;
        String name = player.getName();
        Long nextClaim = nextClaimTimes.get(name);

        if (nextClaim == null && !"case".equalsIgnoreCase(addon.getConfigManager().getNewPlayerChoice())) {
            // A new player in "timer" mode is only registered; nothing is handed out.
            nextClaimTimes.put(name, now + claimCooldown);
            markDirty();
            return;
        }
        if (nextClaim == null || now >= nextClaim) grant(name, state, now + claimCooldown);
    }

    /**
     * Moves the cooldown forward and hands the write over, in the order version 2.3 used. The claim time is
     * the caller's business: the join of a switched-off check keeps the legacy {@code -1} marker, because in
     * that mode the join itself is the whole grant.
     */
    private void grant(String name, PlayerState state, long claimTime) {
        long now = System.currentTimeMillis();
        state.requestPending = true;
        state.requestedAt = now;
        state.generation++;
        // The cached count is about to change, and the next one has to come from the database.
        state.keysAnsweredAt = 0L;
        keySnapshot.remove(name);
        nextClaimTimes.put(name, claimTime);
        pendingKeys.add(name);
        markDirty();

        final long generation = state.generation;
        final String grantedCase = caseName;
        bridge.grantKeys(grantedCase, name, keysAmount,
                outcome -> onGrant(name, state, generation, grantedCase, claimTime, outcome));
    }

    /** Delivered on the server thread. */
    private void onGrant(String name, PlayerState state, long generation, String grantedCase,
                         long grantedClaimTime, DonateCaseBridge.Grant outcome) {
        if (!isAnswerCurrent(name, state, generation)) return;
        state.requestPending = false;
        state.requestedAt = 0L;
        long now = System.currentTimeMillis();

        if (outcome == DonateCaseBridge.Grant.WRITTEN) {
            recover();
            state.keys = keysAmount;
            state.keysAnsweredAt = now;
            keySnapshot.put(name, keysAmount);
            // The announcement follows the confirmed write: during an outage the attempt is repeated, and
            // a player must not be told each time that a key is ready which never arrived.
            notifyPlayer(name);
            if (debug) {
                logger.info(addon.getConfigManager().getLogConsoleGiveKey()
                        .replace("{key}", String.valueOf(keysAmount))
                        .replace("{player}", name)
                        .replace("{case}", grantedCase));
            }
            return;
        }

        state.keysAnsweredAt = 0L;
        keySnapshot.remove(name);
        state.nextCheckAt = now + retryBackoffMillis;
        if (outcome == DonateCaseBridge.Grant.REFUSED) {
            log.warn("grant.refused", "DonateCase refused to give " + keysAmount + " " + grantedCase
                    + " key(s) to " + name + "; the next attempt is after the cooldown");
            return;
        }
        trip(now);
        if (outcome == DonateCaseBridge.Grant.FAILED) {
            // Nothing was written, so the player is due again as soon as the dependency is trusted again
            // instead of losing a day to a failure that never reached the ledger. Only the timer this grant
            // installed is rewound: an opening player may already have started a newer cooldown.
            if (nextClaimTimes.replace(name, grantedClaimTime, now)) {
                pendingKeys.remove(name);
                markDirty();
            }
            log.warn("grant.dberror", "The database rejected the key grant for " + name
                    + ", the attempt is repeated once DonateCase answers reliably again");
            return;
        }
        // The timer stays where it is: repeating the grant could duplicate keys that were already written,
        // so the player waits for the next cooldown instead. The keys may be theirs, so they are told,
        // exactly as version 2.3 told them on an answer it had not looked at.
        notifyPlayer(name);
        log.warn("grant.unknown", "The key grant for " + name + " has no confirmed result and is not"
                + " repeated, because the keys may already have been written");
    }

    /** Releases a player whose request will never be answered, and treats it as a dependency failure. */
    private void abandonRequest(String name, PlayerState state, long now) {
        state.requestPending = false;
        state.requestedAt = 0L;
        state.generation++;
        state.keysAnsweredAt = 0L;
        state.nextCheckAt = now + retryBackoffMillis;
        trip(now);
        // The cooldown the grant installed stays: repeating an unconfirmed write could double the keys.
        log.warn("request.stale", "The request outstanding for " + name + " never came back and was dropped;"
                + " an unconfirmed grant is not repeated, the player waits for the next cooldown");
    }

    /** {@code true} while the answer still belongs to the request that is outstanding right now. */
    private boolean isAnswerCurrent(String name, PlayerState state, long generation) {
        return states.get(name) == state && state.requestPending && state.generation == generation;
    }

    /** Doubles the pause, so a long outage produces fewer and fewer abandoned requests. */
    private void trip(long now) {
        pauseWindowMillis = Math.min(PAUSE_MAX_MILLIS, Math.max(retryBackoffMillis, pauseWindowMillis * 2L));
        pauseUntilMillis = now + pauseWindowMillis;
    }

    /** A trustworthy answer ends the pause immediately: recovery needs no restart. */
    private void recover() {
        if (pauseUntilMillis != 0L) {
            // Only the read resuming is claimed here: DonateCase answers a broken database with zero keys,
            // so a reply proves the query path works, not that a write will.
            log.info("dependency.recovered", "DonateCase answers key lookups again; key checks resume.");
            pauseWindowMillis = retryBackoffMillis;
            pauseUntilMillis = 0L;
        }
    }

    /** {@code true} while DonateCase is considered unhealthy and the pass holds back. */
    public boolean isDependencyCoolingDown() {
        return System.currentTimeMillis() < pauseUntilMillis;
    }

    // ---------------------------------------------------------------------------------------------
    // Notifications
    // ---------------------------------------------------------------------------------------------

    /**
     * Resolves the per-player switch from SQLite without blocking, then messages the player. A missing
     * answer means "off", which is also the state of a new account.
     */
    private void notifyPlayer(String name) {
        Boolean cached = notificationCache.get(name);
        if (cached != null) {
            if (cached) messagePlayer(name);
            return;
        }
        database.getNotificationStatus(name, stored -> {
            // A choice the player made with /donatecase edc granted while this read was queued is newer
            // than an answer about the state before it, so it must not be overwritten.
            notificationCache.putIfAbsent(name, stored);
            if (Boolean.TRUE.equals(notificationCache.get(name))) messagePlayer(name);
        });
    }

    private void messagePlayer(String name) {
        Player player = Bukkit.getPlayer(name);
        if (player == null) return;
        player.sendMessage(DCTools.rc(addon.getConfigManager().getCaseReadyMessage()));
    }

    /** Remembers a notification switch the player just chose, so the next grant uses it at once. */
    public void applyNotificationStatus(String playerName, boolean enabled) {
        notificationCache.put(playerName, enabled);
    }

    // ---------------------------------------------------------------------------------------------
    // Stored timers
    // ---------------------------------------------------------------------------------------------

    /** Starts the background read of the timers when it is due; no thread is ever waited on. */
    private void loadClaimTimes(long now) {
        if (now < nextLoadAttempt || !claimTimesLoading.compareAndSet(false, true)) return;
        nextLoadAttempt = now + LOAD_RETRY_MILLIS;
        database.loadNextClaimTimes(this::onClaimTimesLoaded);
    }

    /** Delivered on the server thread; {@code loaded} is null when the read failed. */
    private void onClaimTimesLoaded(Map<String, Long> loaded) {
        claimTimesLoading.set(false);
        if (loaded == null) {
            nextLoadAttempt = System.currentTimeMillis() + Math.max(LOAD_RETRY_MILLIS, retryBackoffMillis);
            log.severe("load.error", "The stored daily case timers could not be read; the check stays"
                    + " paused so that nobody is treated as a new player by mistake", null);
            return;
        }
        // Never lower a timer the plugin set more recently than the stored row: doing so would turn a
        // grant that had not been written yet into a second grant.
        for (Map.Entry<String, Long> entry : loaded.entrySet()) {
            nextClaimTimes.merge(entry.getKey(), entry.getValue(), Math::max);
        }
        if (!claimTimesLoaded) {
            claimTimesLoaded = true;
            logger.info("Loaded " + loaded.size() + " daily case timer(s), the check is active.");
        }
    }

    /** Marks the ledger dirty and saves it at most once a second; a failed save is tried again. */
    private void markDirty() {
        saveDirty = true;
        saveRevision++;
        long now = System.currentTimeMillis();
        if (now - lastSaveFlush < SAVE_FLUSH_MIN_MILLIS) return;
        lastSaveFlush = now;
        flushDirtyTimers(now);
    }

    private void flushDirtyTimers(long now) {
        if (!saveDirty) return;
        lastSaveFlush = now;
        saveDirty = false;
        // The snapshot travels on its own schedule, so the acknowledgment may arrive after newer ledger
        // changes. Those have to stay dirty; only a save that covered the newest revision is complete.
        final long revision = saveRevision;
        database.saveNextClaimTimes(nextClaimTimes, stored -> {
            if (!Boolean.TRUE.equals(stored) || revision != saveRevision) saveDirty = true;
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Entry points used by listeners, commands and the plugin API
    // ---------------------------------------------------------------------------------------------

    /** Checks one player. Safe to call from an asynchronous event handler. */
    public void checkPlayer(Player player) {
        onMainThread(() -> checkPlayerOnMain(player, System.currentTimeMillis()));
    }

    /**
     * Registers a player who has never been seen before: the cooldown starts now, and in "case" mode the
     * keys go out as soon as the count is confirmed. Safe to call from any thread.
     */
    public void handleNewPlayerCase(Player player, long now) {
        onMainThread(() -> {
            PlayerState state = stateOf(player.getName());
            // A fresh session must not inherit an answer that was confirmed for the old one.
            state.keysAnsweredAt = 0L;
            checkPlayerOnMain(player, now);
        });
    }

    /**
     * Handles a player joining.
     *
     * <p>Version 2.3 handed the key out straight away, trusting that a name missing from the timer table
     * had never been seen before. A database error breaks that trust: an empty table then means "everybody
     * is new", and each reconnect writes another key. The decision is still taken from the timer table, but
     * the key count is confirmed by DonateCase first, and the confirmation starts on the spot so a new
     * player is served no later than before.
     */
    public void handlePlayerJoin(String name) {
        onMainThread(() -> joinOnMain(name));
    }

    private void joinOnMain(String name) {
        ConfigManager config = addon.getConfigManager();
        if (!"case".equalsIgnoreCase(config.getNewPlayerChoice())) return;
        if (!claimTimesLoaded) {
            deferredJoins.add(name);
            return;
        }
        if (config.isTurnOffDailyCaseLogic()) {
            // With the check switched off the join is the only chance to serve this player, so it keeps the
            // legacy behaviour: one key per name that has no row, marked with the -1 "always due" timer.
            if (nextClaimTimes.containsKey(name)) return;
            grant(name, stateOf(name), -1L);
            return;
        }
        Player player = Bukkit.getPlayer(name);
        if (player == null) return;
        // Neither a cached answer from before the reconnect nor the next pass may decide this session.
        PlayerState state = stateOf(name);
        state.keysAnsweredAt = 0L;
        state.nextCheckAt = 0L;
        checkPlayerOnMain(player, System.currentTimeMillis());
    }

    /** Drops joins whose player left again before the stored timers became readable. */
    private void forgetPlayersWhoLeft() {
        if (states.isEmpty() && deferredJoins.isEmpty() && keySnapshot.isEmpty()) return;
        Set<String> present = new HashSet<>(Math.max(16, Bukkit.getOnlinePlayers().size() * 2));
        for (Player player : Bukkit.getOnlinePlayers()) present.add(player.getName());
        states.keySet().retainAll(present);
        keySnapshot.keySet().retainAll(present);
        notificationCache.keySet().retainAll(present);
        deferredJoins.retainAll(present);
        // A key that was granted but never spent belongs to a player who is still entitled to it, and the
        // ledger is the place that survives a reconnect, so pendingKeys is not pruned here.
    }

    private void drainDeferredJoins() {
        if (deferredJoins.isEmpty()) return;
        for (String name : new ArrayList<>(deferredJoins)) {
            deferredJoins.remove(name);
            // Someone who left again before the timers arrived is handled by their next join.
            if (Bukkit.getPlayer(name) != null) joinOnMain(name);
        }
    }

    /** Gives {@code playerName} the configured keys without waiting for the next pass. */
    public void giveGift(String playerName) {
        onMainThread(() -> {
            long now = System.currentTimeMillis();
            grant(playerName, stateOf(playerName), now + claimCooldown);
        });
    }

    /** Called when the player spends the keys: the cooldown restarts and the grant is no longer pending. */
    public void resetTimer(String playerName) {
        onMainThread(() -> {
            long now = System.currentTimeMillis();
            nextClaimTimes.put(playerName, now + claimCooldown);
            pendingKeys.remove(playerName);
            keySnapshot.remove(playerName);
            markDirty();
            PlayerState state = states.get(playerName);
            if (state != null) {
                state.keysAnsweredAt = 0L;
                state.nextCheckAt = now;
            }
        });
    }

    private PlayerState stateOf(String name) {
        return states.computeIfAbsent(name, unused -> new PlayerState());
    }

    /**
     * Runs the task on the server thread, which Bukkit and the fields above both require. A task that is
     * still queued when the addon shuts down is dropped rather than run: by then the state it works on has
     * been saved and cleared, so executing it would resurrect it.
     */
    private void onMainThread(Runnable task) {
        if (stopped) return;
        Runnable guarded = () -> {
            if (!stopped) task.run();
        };
        try {
            if (Bukkit.isPrimaryThread()) {
                guarded.run();
                return;
            }
        } catch (Throwable ignored) {
            // No server installed yet: fall through to the DonateCase scheduler.
        }
        try {
            scheduler.run(addon.getAddon(), guarded, 0L);
        } catch (Throwable t) {
            log.warn("post", "Work could not be handed to the server thread: " + t);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors
    // ---------------------------------------------------------------------------------------------

    /** Last confirmed key count for a player, or {@code null} when it is not known. Never blocks. */
    public Integer getCachedKeyCount(String playerName) {
        return keySnapshot.get(playerName);
    }

    /** {@code true} once the stored timers are in memory and granting may start. */
    public boolean isReady() {
        return claimTimesLoaded;
    }

    public Map<String, Long> getNextClaimTimes() {
        return nextClaimTimes;
    }

    public long getClaimCooldown() {
        return claimCooldown;
    }

    public String getCaseName() {
        return caseName;
    }

    public int getKeysAmount() {
        return keysAmount;
    }
}
