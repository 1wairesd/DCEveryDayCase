package com.wairesd.dceverydaycase;

import com.wairesd.dceverydaycase.service.DailyCaseService;
import com.wairesd.dceverydaycase.testsupport.ConfigYaml;
import com.wairesd.dceverydaycase.testsupport.DonateCaseStubs;
import com.wairesd.dceverydaycase.testsupport.FakeBukkit;
import com.wairesd.dceverydaycase.testsupport.TestMain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Shared wiring for the plugin tests: a real plugin core over the DonateCase stubs, a fake server whose
 * thread is watched, and a handful of helpers for driving ticks while background work is outstanding.
 *
 * <p>The helpers all assert through {@link #tick()}, so any test written with them fails the moment the
 * plugin keeps the server thread busy instead of returning from a pass.
 */
abstract class PluginTestBase {

    /** Upper bound for one server-thread pass; a tick is 50 ms, the watchdog fired at 61 s. */
    protected static final long SERVER_THREAD_BUDGET_MS = 250;

    protected TestMain main;
    protected FakeBukkit bukkit;
    protected DailyCaseService service;

    @BeforeEach
    void setUpHarness() throws IOException {
        main = TestMain.create(getClass().getSimpleName());
        bukkit = FakeBukkit.install();
    }

    @AfterEach
    void tearDownHarness() {
        // A parked "Server thread" is a daemon thread, but releasing the stub stops it from waking up
        // inside a later test.
        if (main != null) {
            main.releaseDonateCase();
        }
        if (service != null) {
            service.shutdown();
        }
        if (main != null) {
            main.close();
        }
        if (bukkit != null) {
            bukkit.close();
        }
    }

    /** Builds the orchestrator the way {@code MainPlugin} and {@code MainAddon} do and starts the check. */
    protected void startService() {
        service = new DailyCaseService(main, main.getDCAPI(), new ConcurrentHashMap<String, Long>(),
                main.config().getClaimCooldown() * 1000L, main.config().getCaseName(),
                main.config().getKeysAmount(), main.config().isDebug());
        main.setService(service);
        service.startScheduler();
    }

    /** Same, from a rewritten {@code config.yml}: the values are read by the real configuration loader. */
    protected void startService(ConfigYaml config) throws IOException {
        main.writeConfig(config.build());
        startService();
    }

    /** Plays one server tick, failing if the plugin keeps the server thread busy. */
    protected Throwable tick() {
        DonateCaseStubs.RecordingScheduler.Registered pass = main.scheduler().lastRepeating();
        org.junit.jupiter.api.Assertions.assertNotNull(pass, "the daily check must be scheduled");
        return bukkit.run(() -> main.scheduler().tick(), SERVER_THREAD_BUDGET_MS);
    }

    /** Plays ticks until the plugin has its stored claim timers in memory, then one more. */
    protected void awaitReady() {
        for (int i = 0; i < 40 && !service.isReady(); i++) {
            sleepQuietly(25L);
            tick();
        }
        org.junit.jupiter.api.Assertions.assertTrue(service.isReady(),
                "the stored timers must arrive without blocking the server thread");
        // The pass that ran before the load callback landed did nothing; let one more dispatch work.
        tick();
    }

    /** Plays ticks until DonateCase has been asked about {@code expected} players. */
    protected int awaitReads(int expected) {
        for (int i = 0; i < 40 && main.keyManager().readCount() < expected; i++) {
            sleepQuietly(25L);
            tick();
        }
        return main.keyManager().readCount();
    }

    /** Plays ticks until the dependency is considered unhealthy, or gives up. */
    protected void awaitCoolingDown() {
        for (int i = 0; i < 60 && !service.isDependencyCoolingDown(); i++) {
            sleepQuietly(25L);
            tick();
        }
        org.junit.jupiter.api.Assertions.assertTrue(service.isDependencyCoolingDown(),
                "an abandoned request must pause further requests instead of piling them up");
    }

    protected boolean hasLogContaining(String needle) {
        for (String message : main.logMessages(Level.WARNING)) {
            if (message.contains(needle)) return true;
        }
        return false;
    }

    /** Live plugin worker threads; the pools are bounded, so this number must not creep up. */
    protected static int liveThreads(String prefix) {
        return liveThreadNames(prefix).size();
    }

    /** Names of the live threads the plugin started, for a failure message that says what is left. */
    protected static java.util.List<String> liveThreadNames(String prefix) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith(prefix) && thread.isAlive()) names.add(thread.getName());
        }
        return names;
    }

    /** Live threads with their state, so a leaked worker can be identified without a debugger. */
    protected static String describeThreads(String prefix) {
        StringBuilder out = new StringBuilder();
        for (java.util.Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            if (!thread.getName().startsWith(prefix) || !thread.isAlive()) continue;
            if (out.length() > 0) out.append(", ");
            out.append(thread.getName()).append(':').append(thread.getState());
        }
        return out.toString();
    }

    protected static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
