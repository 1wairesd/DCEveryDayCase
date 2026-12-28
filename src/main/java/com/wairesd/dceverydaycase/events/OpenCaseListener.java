package com.wairesd.dceverydaycase.events;

import com.jodexindustries.donatecase.api.event.Subscriber;
import com.jodexindustries.donatecase.api.event.animation.AnimationEndEvent;
import com.jodexindustries.donatecase.api.event.player.JoinEvent;
import com.jodexindustries.donatecase.api.event.player.OpenCaseEvent;
import com.jodexindustries.donatecase.api.platform.DCPlayer;
import com.jodexindustries.donatecase.spigot.tools.BukkitUtils;
import com.wairesd.dceverydaycase.service.DailyCaseService;
import net.kyori.event.method.annotation.Subscribe;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the daily timer in step with what the player does to the case.
 *
 * <p>DonateCase posts its events from the thread that finished the work behind them, so nothing here
 * touches plugin state directly: every call goes through the service, which moves it onto the server
 * thread. The configured case name is read from the service on each event rather than captured at
 * construction, because a {@code /donatecase reload} replaces the service's name and this listener
 * outlives that reload.
 */
public class OpenCaseListener implements Subscriber {
    private final DailyCaseService service;
    private final Set<String> resetByAnimation = ConcurrentHashMap.newKeySet();

    public OpenCaseListener(DailyCaseService service) {
        this.service = service;
    }

    @Subscribe
    public void onAnimationEnd(AnimationEndEvent event) {
        if (!isTargetCase(event.activeCase().caseType())) return;

        String playerName = event.activeCase().player().getName();
        resetByAnimation.add(playerName);
        service.resetTimer(playerName);
    }

    @Subscribe
    public void onCaseOpen(OpenCaseEvent event) {
        if (!isTargetCase(event.definition().settings().type())) return;

        DCPlayer dcPlayer = event.player();
        Player player = BukkitUtils.toBukkit(dcPlayer);
        if (player == null) return;
        String playerName = player.getName();

        // The animation already reset the timer; doing it twice would only shorten the cooldown.
        if (resetByAnimation.remove(playerName)) return;

        service.resetTimer(playerName);
    }

    @Subscribe
    public void onPlayerJoin(JoinEvent event) {
        Player player = BukkitUtils.toBukkit(event.player());
        if (player != null) service.handlePlayerJoin(player.getName());
    }

    private boolean isTargetCase(String caseType) {
        return caseType != null && caseType.equalsIgnoreCase(service.getCaseName());
    }
}
