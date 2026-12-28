package com.wairesd.dceverydaycase;

import com.jodexindustries.donatecase.api.platform.DCPlayer;
import com.wairesd.dceverydaycase.api.DCEDCAPIImpl;
import com.wairesd.dceverydaycase.commands.EdcCommand;
import com.wairesd.dceverydaycase.testsupport.ConfigYaml;
import com.wairesd.dceverydaycase.testsupport.FakeBukkit;
import com.wairesd.dceverydaycase.testsupport.Proxies;
import com.wairesd.dceverydaycase.tools.DCEveryDayCaseExpansion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The plugin must still do its job: one key per cooldown, nothing granted to a player who already holds
 * keys, the configured cooldown respected, the join path intact, and the public API answering from
 * memory. Every test here runs against a healthy DonateCase, so it is the guard that the asynchronous
 * rewrite did not quietly change the economics of the feature.
 */
class BehaviourPreservationTest extends PluginTestBase {

    @Test
    @DisplayName("a healthy dependency grants one case per cooldown")
    void aHealthyDependencyGrantsExactlyOneCasePerCooldown() {
        startService();
        long now = System.currentTimeMillis();
        bukkit.join("Vortex");
        awaitReady();
        awaitReads(1);
        for (int i = 0; i < 4; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }

        assertEquals(1, main.keyManager().writeCount(), "the key must be written once");
        assertEquals(1, main.keyManager().keyCount("Vortex"), "keys_amount from the shipped config is 1");
        Long nextClaim = service.getNextClaimTimes().get("Vortex");
        assertNotNull(nextClaim, "the cooldown must be registered");
        assertTrue(nextClaim >= now + 86_400_000L, "claim_cooldown must stay a day, was " + nextClaim);
        assertTrue(service.pendingKeys.contains("Vortex"), "the key is pending until the case is opened");

        for (int i = 0; i < 6; i++) {
            sleepQuietly(50L);
            assertNull(tick());
        }
        assertEquals(1, main.keyManager().writeCount(), "the cooldown must prevent a second key");
    }

    @Test
    @DisplayName("a player who already holds keys is left alone")
    void keysAlreadyInDonateCaseStopTheGrant() {
        startService();
        main.keyManager().withKeys("Holder", 3);
        bukkit.join("Holder");
        awaitReady();
        assertTrue(awaitReads(1) >= 1, "the count must be checked");
        for (int i = 0; i < 4; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }

        assertEquals(0, main.keyManager().writeCount(), "nobody gets keys on top of the ones they hold");
        assertEquals(3, service.getCachedKeyCount("Holder").intValue());
        assertFalse(service.pendingKeys.contains("Holder"),
                "a player who was not granted anything is not pending either");

        for (int i = 0; i < 4; i++) {
            sleepQuietly(50L);
            assertNull(tick());
        }
        assertEquals(0, main.keyManager().writeCount(), "holding keys must not start a cooldown churn");
    }

    @Test
    @DisplayName("the placeholder answers from memory and never waits on DonateCase")
    void thePlaceholderNeverTouchesDonateCase() throws IOException {
        // Short deadlines, so the lookup that the stalled dependency never answers is released quickly.
        startService(ConfigYaml.config().fastFail());
        FakeBukkit.FakePlayer player = bukkit.join("Vortex");
        awaitReady();
        DCEveryDayCaseExpansion expansion = new DCEveryDayCaseExpansion(main);

        // A scoreboard refresh during a total DonateCase outage must still return in microseconds.
        main.keyManager().stall(true);
        int reads = main.keyManager().readCount();
        long begin = System.currentTimeMillis();
        String whileStalled = expansion.onPlaceholderRequest(player.proxy(), "remaining_time");
        long elapsed = System.currentTimeMillis() - begin;

        assertTrue(elapsed < 250L, "the placeholder waited " + elapsed + " ms on a stalled dependency");
        assertEquals(reads, main.keyManager().readCount(), "the placeholder must not query DonateCase");
        assertNotNull(whileStalled);

        // Once the check has confirmed a key, the placeholder reports it without asking again.
        main.keyManager().stall(false);
        awaitReads(reads + 1);
        for (int i = 0; i < 10; i++) {
            sleepQuietly(50L);
            assertNull(tick());
        }
        assertEquals(main.config().getAvailable(), expansion.onPlaceholderRequest(player.proxy(), "remaining_time"));
        assertNull(expansion.onPlaceholderRequest(player.proxy(), "unknown_param"),
                "an unknown parameter keeps PlaceholderAPI's own fallback");
        assertEquals(0, bukkit.offThreadAccess().size());
    }

    @Test
    @DisplayName("the shipped configuration keeps its meaning, unknown keys included")
    void theShippedConfigurationKeepsItsMeaning() {
        // config.yml as it ships has no async_settings block at all: an existing file must load as is.
        assertEquals("DCEveryDayCase", main.config().getCaseName());
        assertEquals(1, main.config().getKeysAmount());
        assertEquals(86_400L, main.config().getClaimCooldown());
        assertEquals("case", main.config().getNewPlayerChoice());
        assertFalse(main.config().isTurnOffDailyCaseLogic());
        assertEquals(1_000L, main.config().getKeyCacheTtlMillis());
        assertEquals(5_000L, main.config().getRequestTimeoutMillis());
        assertEquals(5_000L, main.config().getRetryBackoffMillis());
        assertEquals(60_000L, main.config().getLogThrottleMillis());
    }

    @Test
    @DisplayName("an unrecognised config key does not stop the plugin from loading")
    void unknownConfigurationKeysAreIgnored() throws IOException {
        main.writeConfig(ConfigYaml.config().keysAmount(5).build()
                .replace("    keys_amount: 5", "    keys_amount: 5\n    a_key_from_the_future: true")
                + "\nsome_other_section:\n  still_works: yes\n");

        assertEquals(5, main.config().getKeysAmount(), "the known keys must still be mapped");
        assertEquals(86_400L, main.config().getClaimCooldown());
        startService();
        assertEquals(5, service.getKeysAmount());
    }

    @Test
    @DisplayName("new_player_choice timer registers the cooldown without a key")
    void newPlayerChoiceTimerRegistersTheCooldownWithoutAKey() throws IOException {
        startService(ConfigYaml.config().newPlayerChoice("timer"));
        long now = System.currentTimeMillis();
        bukkit.join("Patient");
        awaitReady();
        awaitReads(1);
        for (int i = 0; i < 4; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }

        assertEquals(0, main.keyManager().writeCount(), "timer mode must not hand out a key");
        Long nextClaim = service.getNextClaimTimes().get("Patient");
        assertNotNull(nextClaim, "the cooldown still starts on first contact");
        assertTrue(nextClaim > now);
    }

    @Test
    @DisplayName("turning the daily logic off still serves new players on join and saves the timers")
    void turningOffTheDailyLogicStillGrantsOnJoinAndPersistsTimers() throws IOException {
        startService(ConfigYaml.config().turnOffDailyCaseLogic(true).claimCooldownSeconds(86_400));
        bukkit.join("Newbie");
        // The join arrives before the stored timers are readable: it has to wait, not guess.
        service.handlePlayerJoin("Newbie");
        assertFalse(service.isReady(), "the check is not ready yet in this scenario");

        awaitReady();
        for (int i = 0; i < 4; i++) {
            sleepQuietly(40L);
            assertNull(tick());
        }

        assertEquals(0, main.keyManager().readCount(), "with the logic off, no player is looked up");
        assertEquals(1, main.keyManager().writeCount(), "the join itself hands out the key, as before");
        assertEquals(-1L, service.getNextClaimTimes().get("Newbie").longValue(),
                "the legacy -1 marker keeps the join path in charge");

        final AtomicReference<Map<String, Long>> loaded = new AtomicReference<>();
        main.getDatabaseManager().loadNextClaimTimes(loaded::set);
        for (int i = 0; i < 40 && loaded.get() == null; i++) {
            sleepQuietly(25L);
            assertNull(tick());
        }
        assertNotNull(loaded.get(), "the stored timers must arrive from SQLite");
        assertTrue(loaded.get().containsKey("Newbie"),
                "the join timer has to reach the database without a save task: " + loaded.get());
    }

    @Test
    @DisplayName("the notification switch round-trips through SQLite off the server thread")
    void theNotificationSwitchIsStoredOffTheServerThread() {
        startService();
        FakeBukkit.FakePlayer player = bukkit.join("Vortex");
        awaitReady();

        final List<String> replies = new ArrayList<>();
        DCPlayer sender = Proxies.withArgs(DCPlayer.class, (method, args) -> {
            switch (method.getName()) {
                case "getName":
                    return "Vortex";
                case "hasPermission":
                    return Boolean.TRUE;
                case "sendMessage":
                    replies.add(args != null && args.length > 0 ? String.valueOf(args[0]) : "");
                    return null;
                default:
                    throw new AssertionError("Unexpected DCCommandSender call: " + method.getName());
            }
        });
        EdcCommand command = new EdcCommand(main);

        AtomicBoolean handled = new AtomicBoolean();
        assertNull(bukkit.run(() -> handled.set(command.execute(sender, "edc", new String[]{"granted"})),
                SERVER_THREAD_BUDGET_MS));
        assertTrue(handled.get(), "the subcommand must report that it consumed the input");
        assertEquals(0, replies.size(), "the answer waits for the database, the server thread does not");

        for (int i = 0; i < 4; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertEquals(1, replies.size(), "the reply must be posted back to the server thread");
        assertTrue(replies.get(0).contains("Notifications enabled"), replies.toString());

        // The second call reads the stored value again, which proves the write landed.
        assertNull(bukkit.run(() -> command.execute(sender, "edc", new String[]{"granted"}),
                SERVER_THREAD_BUDGET_MS));
        for (int i = 0; i < 4; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertEquals(2, replies.size());
        assertTrue(replies.get(1).contains("Notifications disabled"), replies.toString());

        // With the switch on, a granted case messages the player.
        assertNull(bukkit.run(() -> command.execute(sender, "edc", new String[]{"granted"}),
                SERVER_THREAD_BUDGET_MS));
        for (int i = 0; i < 4; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        replies.clear();
        assertNull(bukkit.run(() -> service.giveGift("Vortex"), SERVER_THREAD_BUDGET_MS));
        for (int i = 0; i < 4; i++) {
            sleepQuietly(30L);
            assertNull(tick());
        }
        assertTrue(player.messages().stream().anyMatch(text -> text.contains("daily case is ready")),
                "the notification switch has to reach the running check: " + player.messages());
        assertEquals(0, bukkit.offThreadAccess().size());
    }

    @Test
    @DisplayName("the public API answers from memory and hands out no live state")
    void thePublicApiAnswersFromMemoryAndCannotBeRewrittenByCallers() {
        startService();
        service.getNextClaimTimes().put("Vortex", 1L);
        service.pendingKeys.add("Vortex");
        DCEDCAPIImpl api = new DCEDCAPIImpl(service);

        assertEquals("DCEveryDayCase", api.getCaseName());
        assertEquals(1, api.getKeysAmount());
        assertEquals(86_400_000L, api.getClaimCooldown());
        assertEquals(1L, api.getNextClaimTime("Vortex"));
        assertEquals(0L, api.getNextClaimTime("Nobody"), "an unknown player has no stored timer");
        assertTrue(api.isPending("Vortex"));
        assertFalse(api.isPending("Nobody"));

        Map<String, Long> copy = api.getAllNextClaimTimes();
        copy.put("Injected", 1L);
        assertFalse(service.getNextClaimTimes().containsKey("Injected"),
                "a caller must not be able to rewrite the grant ledger");

        // A caller on its own thread may not mutate plugin state either: the change happens on a tick.
        Thread caller = new Thread(() -> api.resetTimer("Vortex"), "other-plugin-thread");
        caller.start();
        try {
            caller.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(1L, service.getNextClaimTimes().get("Vortex").longValue(),
                "the API call must be handed to the server thread, not applied on the caller's");
        assertNull(tick());
        assertTrue(service.getNextClaimTimes().get("Vortex") > System.currentTimeMillis(),
                "resetTimer has to restart the cooldown once it runs on the server thread");
        assertFalse(service.pendingKeys.contains("Vortex"));
        assertEquals(0, bukkit.offThreadAccess().size(),
                "the API must not touch Bukkit from the caller's thread: " + bukkit.offThreadAccess());
    }
}
