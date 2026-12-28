package com.wairesd.dceverydaycase;

import com.wairesd.dceverydaycase.testsupport.ConfigYaml;
import com.wairesd.dceverydaycase.testsupport.DonateCaseStubs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the 2026-12-28 watchdog kill.
 *
 * <p>Production stack (server log 2026-12-28-4, thirteen identical dumps):
 * <pre>
 *   java.util.concurrent.CompletableFuture.join(CompletableFuture.java:2138)
 *   com.jodexindustries.donatecase.api.manager.CaseKeyManager.get(CaseKeyManager.java:84)
 *   com.jodexindustries.donatecase.common.managers.CaseKeyManagerImpl.getCache(CaseKeyManagerImpl.java:86)
 *   com.jodexindustries.donatecase.common.managers.CaseKeyManagerImpl.getCache(CaseKeyManagerImpl.java:72)
 *   com.wairesd.dceverydaycase.service.DailyCaseService.checkPlayer(DailyCaseService.java:66)
 *   com.wairesd.dceverydaycase.service.DailyCaseService.lambda$startScheduler$0(DailyCaseService.java:50)
 *   org.bukkit.craftbukkit.CraftScheduler.mainThreadHeartbeat(...)
 * </pre>
 *
 * <p>Every test runs the plugin's periodic check the way the server does - on the server thread - and
 * refuses to wait longer than a small budget for it. {@link FakeBukkit#run} reports the stack of the
 * still-blocked thread, so a failure here reproduces the incident directly. Against the version that
 * shipped as 2.3 these tests fail with exactly that stack; see the {@code 0d10b4a} commit record.
 */
class MainThreadRegressionTest extends PluginTestBase {

    @Test
    @DisplayName("the daily check runs as a repeating task on the server thread")
    void dailyCheckIsRepeatingTask() {
        startService();

        DonateCaseStubs.RecordingScheduler.Registered pass = main.scheduler().lastRepeating();
        assertNotNull(pass, "startScheduler must register a repeating task");
        assertTrue(pass.period() > 0, "the daily check must repeat");
        assertEquals(20L, pass.period(), "the shipped configuration checks once per second");
        assertEquals(1, main.scheduler().repeatingCount(), "only one periodic check may be registered");
    }

    @Test
    @DisplayName("a DonateCase future that never completes cannot park the server thread")
    void coldKeyLookupDoesNotHoldServerThread() {
        startService();
        bukkit.join("xVortex01");
        // Cold DonateCase cache: getCache() falls through to get() == getAsync().join(), and the
        // database is unreachable, so that join never returns. This is the incident. The fault has to be
        // armed before the first lookup, or the test would watch a healthy round instead.
        main.keyManager().hang("xVortex01");
        awaitReady();

        assertTrue(awaitReads(1) >= 1, "the key lookup must still be attempted");
        assertNull(tick(), "the server thread must not wait for the outstanding lookup");
        assertEquals(0, main.keyManager().writeCount(), "an unanswered lookup must not grant keys");
    }

    @Test
    @DisplayName("a database that answers after seconds cannot park the server thread")
    void slowKeyLookupDoesNotHoldServerThread() throws IOException {
        startService(ConfigYaml.config().fastFail());
        bukkit.join("xVortex01");
        main.keyManager().delay(3_000);
        awaitReady();

        assertTrue(awaitReads(1) >= 1, "the key lookup must still be attempted");
        // The pass keeps running while the answer is outstanding.
        assertNull(tick());
        assertNull(tick());
        awaitCoolingDown();
        assertEquals(0, main.keyManager().writeCount(), "a slow answer must not become a duplicate grant");

        // The pass has to stay cheap for the next player as well, and it must not queue more work.
        bukkit.join("SecondPlayer");
        assertNull(tick());
        int reads = main.keyManager().readCount();
        assertNull(tick());
        assertEquals(reads, main.keyManager().readCount(),
                "no new lookup may start while the dependency is cooling off");
    }

    @Test
    @DisplayName("an exception from DonateCase does not escape the scheduled task")
    void failingLookupKeepsServingOtherPlayers() throws IOException {
        startService(ConfigYaml.config().fastFail());
        bukkit.join("Broken");
        // Arm the fault before the first lookup, otherwise a healthy round grants the key and the test
        // would watch a success instead of the failure it is about.
        main.keyManager().fail("Broken");
        awaitReady();

        assertTrue(awaitReads(1) >= 1, "the key lookup must still be attempted");
        assertNull(tick(), "an exception from DonateCase must not escape the scheduled task");
        assertNull(tick(), "the check must survive the failure and keep running");
        assertEquals(0, main.keyManager().writeCount(),
                "a failed lookup must not be read as 'the player has no keys'");
        assertTrue(hasLogContaining("key lookup"), "the failure has to be visible in the log");
    }

    @Test
    @DisplayName("waiting for DonateCase happens off the server thread")
    void databaseWaitHappensOffTheServerThread() {
        startService();
        bukkit.join("xVortex01");
        awaitReady();
        main.keyManager().delay(300);

        for (int i = 0; i < 6; i++) {
            sleepQuietly(100L);
            assertNull(tick(), "tick " + i + " must not block the server thread");
        }

        assertTrue(main.keyManager().readCount() >= 1, "the key lookup must still be performed");
        assertEquals(0, bukkit.offThreadAccess().size(),
                "Bukkit API that needs the server thread was used off it: " + bukkit.offThreadAccess());
    }
}
