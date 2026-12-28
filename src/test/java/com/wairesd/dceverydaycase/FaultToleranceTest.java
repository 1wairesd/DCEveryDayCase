package com.wairesd.dceverydaycase;

import com.wairesd.dceverydaycase.api.DCEDCAPI;
import com.wairesd.dceverydaycase.testsupport.ConfigYaml;
import com.wairesd.dceverydaycase.testsupport.FakeBukkit;
import com.wairesd.dceverydaycase.tools.ThrottledLogger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behaviour of the plugin while its dependencies misbehave: the cases from the incident report where
 * PostgreSQL is unreachable, answers too slowly, or comes back on its own.
 *
 * <p>The timings come from {@code config.yml} (see {@link ConfigYaml#fastFail()}) so that a deadline is
 * observable inside a test; they are the same knobs an operator can turn in production.
 */
class FaultToleranceTest extends PluginTestBase {

    @Test
    @DisplayName("a big roster does not grow threads or requests without bound")
    void aFullRosterIsCheckedWithoutGrowingThreadsOrQueues() throws IOException {
        startService(ConfigYaml.config().fastFail());
        main.keyManager().stall(true);
        for (int i = 0; i < 60; i++) {
            bukkit.join("Player" + i);
        }
        awaitReady();
        assertTrue(awaitReads(1) >= 1, "the roster must still be checked");

        // 60 players x 12 passes would be 720 lookups if nothing bounded the work.
        for (int i = 0; i < 12; i++) {
            sleepQuietly(60L);
            assertNull(tick(), "pass " + i + " must not block the server thread");
        }

        // One lookup per online player is the whole budget: nobody is asked twice while an answer is
        // outstanding, and an unanswered round pauses the feature instead of repeating itself.
        assertTrue(main.keyManager().readCount() <= 66,
                "the roster may be looked up once per player, was " + main.keyManager().readCount());
        assertTrue(main.keyManager().pendingCountTotal() <= 60,
                "abandoned lookups must not pile up, reached the stub "
                        + main.keyManager().pendingCountTotal() + " times");
        assertEquals(0, liveThreads("dcedc-read-") + liveThreads("dcedc-grant-"),
                "the plugin runs no worker pools of its own: " + describeThreads("dcedc-"));
        assertTrue(liveThreads("dcedc-db") <= 1,
                "SQLite is served by one thread, live: " + describeThreads("dcedc-db"));
        assertEquals(0, main.keyManager().writeCount(), "an unanswered count must never grant");
        assertEquals(0, bukkit.offThreadAccess().size(),
                "Bukkit API that needs the server thread was used off it: " + bukkit.offThreadAccess());
    }

    @Test
    @DisplayName("starting the check again while requests are outstanding keeps a single pass")
    void restartingTheCheckWhileRequestsAreOutstandingLeavesOnePass() throws IOException {
        startService(ConfigYaml.config().fastFail());
        main.keyManager().stall(true);
        bukkit.join("A");
        bukkit.join("B");
        awaitReady();
        awaitReads(1);

        service.startScheduler();
        service.startScheduler();
        service.reload();

        assertEquals(1, main.scheduler().repeatingCount(),
                "a restart must replace the periodic pass, not stack another one");
        for (int i = 0; i < 5; i++) {
            sleepQuietly(50L);
            assertNull(tick(), "pass " + i + " must not block the server thread");
        }
        assertTrue(main.keyManager().pendingCountTotal() <= 12,
                "restarting the check must not start a stampede of duplicate lookups, reached the stub "
                        + main.keyManager().pendingCountTotal() + " times");
        assertEquals(0, main.keyManager().writeCount(), "no grant may be based on an unanswered lookup");
    }

    @Test
    @DisplayName("quitting and reconnecting during an outstanding lookup does not duplicate the grant")
    void leavingAndRejoiningDuringAnOutstandingLookupDoesNotDuplicateTheGrant() throws IOException {
        startService(ConfigYaml.config().fastFail());
        bukkit.join("Ghost");
        // The lookup has to hang from the very first pass, or a healthy round would already have granted.
        main.keyManager().hang("Ghost");
        awaitReady();
        assertTrue(awaitReads(1) >= 1, "the lookup must have started");

        bukkit.quit("Ghost");
        assertNull(tick(), "the pass must drop the state of a player who left");
        assertFalse(service.pendingKeys.contains("Ghost"));

        // The abandoned answer arrives after the session it belonged to is gone.
        main.releaseDonateCase();
        assertNull(tick());
        assertEquals(0, main.keyManager().writeCount(),
                "an answer to a lookup of a session that ended must not grant keys");

        bukkit.join("Ghost");
        awaitReads(2);
        for (int i = 0; i < 8; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(), "a reconnected player is served exactly once");
        assertEquals(1, main.keyManager().keyCount("Ghost"));

        for (int i = 0; i < 4; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(),
                "the cooldown must hold after a reconnect; the key must not be written twice");
        assertEquals(0, bukkit.offThreadAccess().size());
    }

    @Test
    @DisplayName("unloading the plugin while tasks hang finishes on a bounded schedule")
    void disablingThePluginWhileTasksHangReleasesEverything() throws IOException {
        main.writeConfig(ConfigYaml.config().fastFail().build());
        DCEveryDayCase core = main.startCore();
        service = core.getDailyCaseService();
        assertNotNull(service, "load() must produce the service");

        main.keyManager().stall(true);
        bukkit.join("A");
        for (int i = 0; i < 6; i++) {
            sleepQuietly(40L);
            assertNull(tick(), "pass " + i + " must not block the server thread");
        }

        long begin = System.currentTimeMillis();
        core.unload();
        long elapsed = System.currentTimeMillis() - begin;

        assertTrue(elapsed < 8_000L, "unload must not wait on a hung request forever, took " + elapsed + " ms");
        assertNull(core.getDailyCaseService(), "the plugin must not keep a service it shut down");
        assertEquals(0, main.scheduler().repeatingCount(), "the periodic pass must be cancelled");
        assertThrows(IllegalStateException.class, DCEDCAPI::getInstance,
                "the public API must stop answering once the plugin is gone");

        // A second unload is what a real shutdown does when DonateCase disables the addon first.
        core.unload();
    }

    @Test
    @DisplayName("the check resumes by itself once the dependency answers again")
    void theCheckRecoversByItselfWhenDonateCaseAnswersAgain() throws IOException {
        startService(ConfigYaml.config().fastFail());
        main.keyManager().stall(true);
        bukkit.join("Late");
        awaitReady();
        assertTrue(awaitReads(1) >= 1, "the lookup must have started");
        awaitCoolingDown();

        // PostgreSQL comes back. Nothing is restarted: the cooling-off window simply has to expire.
        main.keyManager().stall(false);
        for (int i = 0; i < 60 && service.isDependencyCoolingDown(); i++) {
            sleepQuietly(25L);
            assertNull(tick());
        }
        assertFalse(service.isDependencyCoolingDown(), "the pause must end without a server restart");

        awaitReads(2);
        for (int i = 0; i < 8; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(), "granting resumes on its own");
        assertEquals(1, main.keyManager().keyCount("Late"));
    }

    @Test
    @DisplayName("a grant whose result is unknown is not repeated blindly")
    void anUnconfirmedGrantIsNotRepeatedBlindly() throws IOException {
        startService(ConfigYaml.config().fastFail());
        main.keyManager().stallWrites(true);
        bukkit.join("Lucky");
        awaitReady();
        awaitReads(1);

        // The write deadline (request_timeout_ms) passes without an answer.
        for (int i = 0; i < 4; i++) {
            sleepQuietly(80L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(), "the write is issued once");
        assertTrue(service.pendingKeys.contains("Lucky"),
                "an unconfirmed grant stays pending rather than being issued again");
        assertTrue(hasLogContaining("an unconfirmed grant is not repeated"),
                "the operator has to be told the outcome is unknown");

        // Even when the dependency recovers, the ledger says the key was handled.
        main.keyManager().stallWrites(false);
        for (int i = 0; i < 12; i++) {
            sleepQuietly(60L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(),
                "a write whose outcome is unknown must not be repeated; the keys may already exist");
        assertEquals(0, bukkit.offThreadAccess().size());
    }

    @Test
    @DisplayName("a write the database rejected does not cost the player the day")
    void aRejectedWriteDoesNotCostTheDay() throws IOException {
        startService(ConfigYaml.config().fastFail());
        main.keyManager().failWrites(true);
        FakeBukkit.FakePlayer unlucky = bukkit.join("Unlucky");
        service.applyNotificationStatus("Unlucky", true);
        awaitReady();
        for (int i = 0; i < 4; i++) {
            sleepQuietly(60L);
            assertNull(tick());
        }

        assertTrue(main.keyManager().writeCount() >= 1, "the grant has to be attempted");
        assertFalse(service.pendingKeys.contains("Unlucky"),
                "a write that never landed leaves nothing pending");
        assertTrue(service.getNextClaimTimes().get("Unlucky") <= System.currentTimeMillis(),
                "a rejection that never reached the database must not consume the cooldown");

        // The retry loop keeps going while the database answers errors, and each pass reads as "no keys"
        // (CaseDatabaseImpl.getKeys swallows its SQLException). Version 2.3 announced every attempt, which
        // would spam a player for as long as the outage lasts; the announcement belongs to a landed write.
        // The attempts also have to keep the cooling-off window: the read that lies does not end the pause,
        // the failing write right after it starts a new one, so two extra rounds cannot come faster than two
        // windows of 2 x retry_backoff_ms (200 ms each under ConfigYaml.fastFail()).
        int issuedBeforeRetry = main.keyManager().writeCount();
        long retryStartedAt = System.currentTimeMillis();
        for (int i = 0; i < 200 && main.keyManager().writeCount() < issuedBeforeRetry + 2; i++) {
            sleepQuietly(25L);
            assertNull(tick());
        }
        long twoRoundsMillis = System.currentTimeMillis() - retryStartedAt;
        assertTrue(main.keyManager().writeCount() >= issuedBeforeRetry + 2,
                "a rejected write must be retried, reached " + main.keyManager().writeCount());
        assertTrue(twoRoundsMillis >= 300L,
                "retries must respect the cooling-off window, two rounds took " + twoRoundsMillis + " ms");
        assertTrue(unlucky.messages().isEmpty(),
                "no attempt may be announced as a ready case: " + unlucky.messages());

        // The database starts accepting writes; the player is served then, and served exactly once.
        main.keyManager().failWrites(false);
        for (int i = 0; i < 200 && main.keyManager().keyCount("Unlucky") == 0; i++) {
            sleepQuietly(25L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().keyCount("Unlucky"), "the retry hands out one key");
        for (int i = 0; i < 8; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().keyCount("Unlucky"), "the cooldown must hold after that");
        assertEquals(1, unlucky.messages().size(),
                "the confirmed write is announced once: " + unlucky.messages());
        assertEquals(0, bukkit.offThreadAccess().size());
    }

    @Test
    @DisplayName("work that arrives after the shutdown is refused")
    void workArrivingAfterShutdownIsRefused() throws IOException {
        startService(ConfigYaml.config().fastFail());
        bukkit.join("Late");
        awaitReady();
        awaitReads(1);
        for (int i = 0; i < 4; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }
        int writes = main.keyManager().writeCount();
        Map<String, Long> ledger = new HashMap<>(service.getNextClaimTimes());

        service.shutdown();
        assertEquals(0, main.scheduler().repeatingCount(), "the periodic pass must be cancelled");

        service.giveGift("Late");
        service.handlePlayerJoin("Late");
        service.resetTimer("Late");
        service.startScheduler();
        assertNull(tick());
        assertEquals(0, main.scheduler().repeatingCount(), "a restart after the shutdown must stay refused");
        assertEquals(writes, main.keyManager().writeCount(), "no grant may happen after the final save");
        assertEquals(ledger, service.getNextClaimTimes(), "the saved ledger must not change afterwards");
    }

    @Test
    @DisplayName("identical failures are reported once per window")
    void identicalFailuresAreReportedOncePerWindow() {
        Logger logger = main.logs().logger();
        ThrottledLogger throttled = new ThrottledLogger(logger, 0L);

        for (int i = 0; i < 30; i++) {
            throttled.warn("read.timeout", "DonateCase did not answer the key lookup");
        }
        throttled.warn("grant.timeout", "DonateCase did not answer the key lookup");
        assertEquals(2, main.logs().count("DonateCase did not answer the key lookup", Level.WARNING),
                "two different problems must be reported, not thirty identical lines");

        sleepQuietly(1_100L);
        throttled.warn("read.timeout", "DonateCase did not answer the key lookup");
        assertEquals(3, main.logs().count("DonateCase did not answer the key lookup", Level.WARNING));
        assertTrue(hasLogContaining("29 similar messages"),
                "the suppressed occurrences have to be accounted for");
    }

    @Test
    @DisplayName("a failure is not hidden behind the warning that precedes it")
    void aSevereReportSurvivesAWarningOfTheSameKey() {
        ThrottledLogger throttled = new ThrottledLogger(main.logs().logger(), 0L);

        throttled.warn("db.load", "Database load failed, reconnecting");
        throttled.severe("db.load", "Database load failed after reconnecting",
                new IllegalStateException("the retry failed as well"));

        assertEquals(1, main.logs().count("Database load failed after reconnecting", Level.SEVERE),
                "the report carrying the stack trace must not be swallowed by the warning of its own key");
    }

    @Test
    @DisplayName("a healthy dependency serves every online player")
    void aHealthyDependencyServesEveryOnlinePlayerFromTheBackground() throws IOException {
        startService(ConfigYaml.config().fastFail());
        for (int i = 0; i < 25; i++) {
            bukkit.join("P" + i);
        }
        awaitReady();
        assertTrue(awaitReads(25) >= 25, "every player must be looked up");

        for (int i = 0; i < 12; i++) {
            sleepQuietly(50L);
            assertNull(tick(), "pass " + i + " must not block the server thread");
        }

        for (int i = 0; i < 25; i++) {
            assertEquals(1, main.keyManager().keyCount("P" + i), "P" + i + " must hold exactly one key");
        }
        assertEquals(0, bukkit.offThreadAccess().size(),
                "Bukkit API that needs the server thread was used off it: " + bukkit.offThreadAccess());
    }
}
