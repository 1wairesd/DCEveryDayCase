package com.wairesd.dceverydaycase.service;

import com.jodexindustries.donatecase.api.DCAPI;
import com.jodexindustries.donatecase.api.addon.Addon;
import com.jodexindustries.donatecase.api.data.database.DatabaseStatus;
import com.jodexindustries.donatecase.api.manager.CaseKeyManager;
import com.jodexindustries.donatecase.api.scheduler.Scheduler;
import com.wairesd.dceverydaycase.tools.ThrottledLogger;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The only place in DCEveryDayCase that reads or writes the DonateCase key store.
 *
 * <p>DonateCase 2.3.0.2 offers the same data in two shapes. {@code get} and {@code getCache} wait: the
 * first is {@code getAsync(...).join()}, and the second falls through to it whenever its static
 * one-second cache holds no fresh entry - which is exactly the plugin's check period, so both reachable
 * from the periodic check are the call that froze the server thread on 2026-12-28. This class only ever
 * uses {@code getAsync} and {@code add}, and hands every answer back as a task on the server thread,
 * which is also the only thread allowed to touch Bukkit and the plugin's own state.
 *
 * <p>A call here never waits, so it can also never report a result it does not have: an answer that does
 * not arrive simply does not come back, and the caller times its own requests out. See
 * {@code docs/donatecase-limits.md} for what the third-party API makes impossible. One of those limits
 * shapes everything above this class: {@code CaseDatabaseImpl.getKeys(name, player)} catches the
 * {@code SQLException} of a broken database, logs it and returns {@code 0}, so a failed read is
 * indistinguishable from a player who genuinely holds no keys. {@link #UNKNOWN_COUNT} therefore marks an
 * exception or a missing answer only - never a database error - and the write status of
 * {@link #grantKeys} is the only place the dependency reports failure at all.
 */
public final class DonateCaseBridge {

    /** Key count to fall back on when the answer cannot be trusted; a real count is never negative. */
    public static final int UNKNOWN_COUNT = -1;

    /** What became of a key grant. */
    public enum Grant {
        /** {@code DatabaseStatus.COMPLETE}: the keys are in the database. */
        WRITTEN,
        /** {@code CANCELLED}: an addon vetoed {@code KeysTransactionEvent}, nothing was written. */
        REFUSED,
        /** {@code FAIL}: the statement was rejected by the database, so nothing was written either. */
        FAILED,
        /** No usable answer: the keys may or may not have been written. */
        UNKNOWN
    }

    private final CaseKeyManager keyManager;
    private final Scheduler scheduler;
    private final Addon owner;
    private final ThrottledLogger log;

    public DonateCaseBridge(DCAPI dcapi, Addon owner, ThrottledLogger log) {
        this.keyManager = dcapi.getCaseKeyManager();
        this.scheduler = dcapi.getPlatform().getScheduler();
        this.owner = owner;
        this.log = log;
    }

    /**
     * Asks DonateCase how many keys {@code player} holds. {@code answered} runs on the server thread
     * exactly once, with {@link #UNKNOWN_COUNT} when the call threw or never answered. A database that is
     * broken answers through the same callback as a healthy one, with a count of zero.
     */
    public void readKeyCount(String caseName, String player, Consumer<Integer> answered) {
        handOver(() -> keyManager.getAsync(caseName, player), (count, error) -> {
            if (error != null || count == null) {
                log.severe("read.error", "DonateCase could not answer the key lookup of " + player, error);
                answered.accept(UNKNOWN_COUNT);
                return;
            }
            answered.accept(count);
        });
    }

    /**
     * Adds {@code keys} to {@code player}. {@code answered} runs on the server thread exactly once; a
     * result of {@link Grant#UNKNOWN} must not be retried blindly, because the write may have landed.
     */
    public void grantKeys(String caseName, String player, int keys, Consumer<Grant> answered) {
        handOver(() -> keyManager.add(caseName, player, keys), (status, error) -> {
            if (error != null) {
                log.severe("grant.error", "DonateCase failed the key grant of " + player, error);
                answered.accept(Grant.UNKNOWN);
            } else if (status == DatabaseStatus.COMPLETE) {
                answered.accept(Grant.WRITTEN);
            } else if (status == DatabaseStatus.FAIL) {
                // The status comes out of the SQLException handler of CaseDatabaseImpl.setKeys, so the
                // statement did not complete and no keys were written. What this means for the player is
                // reported by the caller, which knows whether the attempt will be repeated.
                answered.accept(Grant.FAILED);
            } else if (status == DatabaseStatus.CANCELLED) {
                answered.accept(Grant.REFUSED);
            } else {
                log.severe("grant.empty", "DonateCase reported no status for the key grant of " + player, null);
                answered.accept(Grant.UNKNOWN);
            }
        });
    }

    /**
     * Runs a DonateCase call and passes its result to the server thread. A call that throws on the spot
     * is reported through the same handler, so a caller can rely on exactly one answer or none at all.
     */
    private <T> void handOver(Supplier<? extends CompletableFuture<T>> request,
                              BiConsumer<T, Throwable> answered) {
        CompletableFuture<T> future;
        try {
            future = request.get();
        } catch (Throwable t) {
            future = new CompletableFuture<>();
            future.completeExceptionally(t);
        }
        if (future == null) {
            answered.accept(null, null);
            return;
        }
        future.whenComplete((result, error) -> {
            try {
                scheduler.run(owner, () -> answered.accept(result, error), 0L);
            } catch (Throwable t) {
                // DonateCase is unloading; the answer has nowhere to go and no caller waits for it.
                log.warn("post", "A DonateCase answer could not be handed to the server thread: " + t);
            }
        });
    }
}
