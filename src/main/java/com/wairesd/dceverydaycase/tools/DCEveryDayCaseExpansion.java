package com.wairesd.dceverydaycase.tools;

import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.service.DailyCaseService;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/**
 * {@code %dceverydaycase_remaining_time%}.
 *
 * <p>Placeholders are requested wherever a scoreboard, a sign or a GUI is refreshed, sometimes several
 * times per tick and not always from the server thread, so this expansion only reads the snapshot the
 * periodic check maintains and never reaches DonateCase. A player who is not in the snapshot is answered
 * from the claim timer, which is what a player holding no keys used to see.
 */
public class DCEveryDayCaseExpansion extends PlaceholderExpansion {
    private final Main plugin;

    public DCEveryDayCaseExpansion(Main plugin) {
        this.plugin = plugin;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "dceverydaycase";
    }

    @Override
    public @NotNull String getAuthor() {
        return "1wairesd";
    }

    @Override
    public @NotNull String getVersion() {
        return "1.0.0";
    }

    @Override
    public String onPlaceholderRequest(Player player, @NotNull String params) {
        if (!"remaining_time".equalsIgnoreCase(params)) return null;
        if (plugin.getConfigManager().isTurnOffDailyCaseLogic()
                && plugin.getConfigManager().getNewPlayerChoice().equalsIgnoreCase("timer")) {
            return "";
        }

        DailyCaseService service = plugin.getDailyCaseService();
        if (player == null || service == null) {
            String info = plugin.getConfigManager().getInfoPlaceholder();
            return info != null ? info : "";
        }

        // Everything below reads memory; the periodic check is the only place that reaches DonateCase.
        String name = player.getName();
        long now = System.currentTimeMillis();
        Integer keys = service.getCachedKeyCount(name);
        if (keys != null && keys > 0) return availableOrEmpty();

        long nextClaim = service.getNextClaimTimes().getOrDefault(name, now + service.getClaimCooldown());
        if (now >= nextClaim) return availableOrEmpty();

        String remaining = plugin.getConfigManager().getRemaining();
        return remaining != null ? formatTime(remaining, nextClaim - now) : "";
    }

    private String availableOrEmpty() {
        String available = plugin.getConfigManager().getAvailable();
        return available != null ? available : "";
    }

    private String formatTime(String template, long millis) {
        long seconds = millis / 1000, minutes = (seconds / 60) % 60, hours = (seconds / 3600) % 24, days = seconds / 86400;
        return template.replace("$d", String.valueOf(days))
                .replace("$h", String.valueOf(hours))
                .replace("$m", String.valueOf(minutes))
                .replace("$s", String.valueOf(seconds % 60));
    }
}
