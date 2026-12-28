package com.wairesd.dceverydaycase;

import com.wairesd.dceverydaycase.service.DailyCaseService;
import com.wairesd.dceverydaycase.testsupport.DonateCaseStubs;
import com.wairesd.dceverydaycase.testsupport.FakeBukkit;
import com.wairesd.dceverydaycase.testsupport.TestMain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;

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
 * <p>Every test runs the plugin's periodic check the way the server does - on the server thread -
 * and refuses to wait longer than a small budget for it. {@link FakeBukkit#run} reports the stack
 * of the still-blocked thread, so a failure here reproduces the incident directly.
 */
class MainThreadRegressionTest {

    /** Upper bound for one server-thread pass; a tick is 50 ms, the watchdog fired at 61 s. */
    private static final long SERVER_THREAD_BUDGET_MS = 250;

    private TestMain main;
    private FakeBukkit bukkit;
    private DailyCaseService service;

    @BeforeEach
    void setUp() throws IOException {
        main = TestMain.create("main-thread");
        bukkit = FakeBukkit.install();
        service = new DailyCaseService(main, main.getDCAPI(), new HashMap<String, Long>(),
                main.config().getClaimCooldown() * 1000L, main.config().getCaseName(),
                main.config().getKeysAmount(), main.config().isDebug());
        main.setService(service);
        service.startScheduler();
    }

    @AfterEach
    void tearDown() {
        // A parked "Server thread" is a daemon thread, but releasing the stub stops it from
        // waking up inside a later test.
        main.releaseDonateCase();
        service.cancelScheduler();
        main.close();
        bukkit.close();
    }

    @Test
    @DisplayName("the daily check runs as a repeating task on the server thread")
    void dailyCheckIsRepeatingTask() {
        DonateCaseStubs.RecordingScheduler.Registered pass = main.scheduler().lastRepeating();
        assertNotNull(pass, "startScheduler must register a repeating task");
        assertTrue(pass.period() > 0, "the daily check must repeat");
        assertEquals(1, main.scheduler().repeatingCount(), "only one periodic check may be registered");
    }

    @Test
    @DisplayName("a cold DonateCase key lookup never parks the server thread")
    void coldKeyLookupDoesNotHoldServerThread() {
        bukkit.join("xVortex01");
        // Cold DonateCase cache: getCache() falls through to get() == getAsync().join(), and the
        // database is unreachable, so that join never returns. This is the incident.
        main.keyManager().hang("xVortex01");

        assertNull(tick());
    }

    @Test
    @DisplayName("a slow DonateCase key lookup never parks the server thread")
    void slowKeyLookupDoesNotHoldServerThread() {
        bukkit.join("xVortex01");
        main.keyManager().delay(3_000);

        assertNull(tick());
        // The pass must stay cheap even when another player needs a fresh answer.
        bukkit.join("SecondPlayer");
        assertNull(tick());
    }

    @Test
    @DisplayName("one unreachable player does not abort the rest of the pass")
    void failingLookupKeepsServingOtherPlayers() {
        bukkit.join("Broken");
        bukkit.join("Healthy");
        main.keyManager().fail("Broken");
        main.keyManager().withKeys("Healthy", 0);

        assertNull(tick(), "an exception from DonateCase must not escape the scheduled task");
        assertEquals(2, main.keyManager().readCount(), "both players must be evaluated");
    }

    @Test
    @DisplayName("waiting for DonateCase happens off the server thread")
    void databaseWaitHappensOffTheServerThread() throws InterruptedException {
        bukkit.join("xVortex01");
        main.keyManager().delay(300);

        assertNull(tick());
        // Let the asynchronous part finish and post its result back to the server thread.
        for (int i = 0; i < 5; i++) {
            Thread.sleep(100L);
            assertNull(tick(), "tick " + i + " must not block the server thread");
        }

        assertTrue(main.keyManager().readCount() >= 1, "the key lookup must still be performed");
        assertEquals(0, bukkit.offThreadAccess().size(),
                "Bukkit API that needs the server thread was used off it: " + bukkit.offThreadAccess());
    }

    /** Plays one server tick, failing if the plugin keeps the server thread busy. */
    private Throwable tick() {
        assertNotNull(main.scheduler().lastRepeating(), "the daily check must be scheduled");
        return bukkit.run(() -> main.scheduler().tick(), SERVER_THREAD_BUDGET_MS);
    }
}
