package com.wairesd.dceverydaycase.commands;

import com.jodexindustries.donatecase.api.data.subcommand.SubCommandExecutor;
import com.jodexindustries.donatecase.api.data.subcommand.SubCommandTabCompleter;
import com.jodexindustries.donatecase.api.platform.DCCommandSender;
import com.jodexindustries.donatecase.api.platform.DCPlayer;
import com.jodexindustries.donatecase.api.tools.DCTools;
import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.service.DailyCaseService;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;

/**
 * {@code /donatecase edc granted} - the per-player switch for the "your case is ready" message.
 *
 * <p>The switch lives in the plugin's SQLite file. Reading the old value, inverting it and storing the
 * new one happen as one job on the database thread, so two quick commands cannot both read the same old
 * value and then both write the same new one. The command itself returns at once and the reply is posted
 * back to the server thread, which keeps a disk hiccup away from the tick loop.
 */
public class EdcCommand implements SubCommandExecutor, SubCommandTabCompleter {
    private final Main addon;

    public EdcCommand(Main addon) { this.addon = addon; }

    @Override
    public boolean execute(@NotNull DCCommandSender sender, @NotNull String label, String[] args) {
        if (!(sender instanceof DCPlayer)) {
            sender.sendMessage(addon.getConfigManager().getOnlyForPlayersMessage());
            return true;
        }
        if (!sender.hasPermission("dc.everydaycase.granted")) {
            sender.sendMessage(DCTools.rc(addon.getConfigManager().getNoPermissionMessage()));
            return true;
        }

        final String name = sender.getName();
        addon.getDatabaseManager().toggleNotification(name, next -> {
            if (next == null) {
                // SQLite could not answer, so nothing was stored and the switch keeps its old state.
                addon.getDCAPI().getPlatform().getLogger()
                        .warning("The notification switch of " + name + " could not be read or stored");
                sender.sendMessage(DCTools.rc(addon.getConfigManager().getCaseGrantedError()));
                return;
            }
            // The service may already be gone: DonateCase can unload this addon at any moment.
            DailyCaseService service = addon.getDailyCaseService();
            if (service != null) service.applyNotificationStatus(name, next);
            sender.sendMessage(DCTools.rc(next
                    ? addon.getConfigManager().getCaseGrantedOn()
                    : addon.getConfigManager().getCaseGrantedOff()));
        });
        return true;
    }

    @Override
    public List<String> getTabCompletions(@NotNull DCCommandSender sender, @NotNull String label, String[] args) {
        return args.length == 1 ? Collections.singletonList("granted") : Collections.emptyList();
    }
}
