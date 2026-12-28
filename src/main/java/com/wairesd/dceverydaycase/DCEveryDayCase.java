package com.wairesd.dceverydaycase;

import com.jodexindustries.donatecase.api.DCAPI;
import com.jodexindustries.donatecase.api.data.subcommand.SubCommand;
import com.jodexindustries.donatecase.api.data.subcommand.SubCommandType;
import com.jodexindustries.donatecase.api.event.Subscriber;
import com.jodexindustries.donatecase.api.event.plugin.DonateCaseReloadEvent;
import com.wairesd.dceverydaycase.api.DCEDCAPI;
import com.wairesd.dceverydaycase.api.DCEDCAPIImpl;
import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.commands.EdcCommand;
import com.wairesd.dceverydaycase.config.ConfigManager;
import com.wairesd.dceverydaycase.db.DatabaseManager;
import com.wairesd.dceverydaycase.events.OpenCaseListener;
import com.wairesd.dceverydaycase.service.DailyCaseService;
import com.wairesd.dceverydaycase.tools.DCEveryDayCaseExpansion;
import lombok.Getter;
import net.kyori.event.method.annotation.Subscribe;
import org.bukkit.Bukkit;

import java.io.File;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Plugin orchestrator: wiring, lifecycle and reload.
 *
 * <p>No part of the startup path waits on a database. {@link #load()} hands the SQLite work to its own
 * worker thread and {@link DailyCaseService} keeps the daily check paused until the stored timers have
 * actually arrived, so a locked or missing file delays the feature instead of delaying the tick loop.
 */
@Getter
public class DCEveryDayCase implements Subscriber {
    private final Main plugin;
    private final DCAPI dcapi = DCAPI.getInstance();
    private final ConfigManager config;
    private final Logger logger;

    private DatabaseManager dbManager;
    private DailyCaseService dailyCaseService;
    private OpenCaseListener openCaseListener;
    private DCEveryDayCaseExpansion expansion;
    private boolean isPlaceholderRegistered = false;

    public DCEveryDayCase(Main plugin) {
        this.plugin = plugin;
        this.logger = plugin.getPlugin().getLogger();
        this.config = new ConfigManager(new File(plugin.getPlugin().getDataFolder(), "config.yml"), plugin);
    }

    public void load() {
        config.load();
        dbManager = new DatabaseManager(plugin);
        dbManager.init();
        // An empty map on purpose: the stored timers are read on the database thread and merged in by
        // the service, which does not grant anything before that read has landed.
        dailyCaseService = new DailyCaseService(plugin, dcapi, new ConcurrentHashMap<String, Long>(),
                config.getClaimCooldown() * 1000L, config.getCaseName(), config.getKeysAmount(),
                config.isDebug());
    }

    public void enable() {
        boolean offLogic = config.isTurnOffDailyCaseLogic();
        String newPlayerChoice = config.getNewPlayerChoice();

        if (offLogic && newPlayerChoice.equalsIgnoreCase("timer")) {
            logger.warning("The daily case logic is turned off while the new player choice is 'timer'! "
                    + "Nothing is registered. Abort.");
            return;
        }

        // No banner line: DonateCase logs "Enabling DCEveryDayCase addon v..." for the addon and Bukkit logs
        // "Enabling DCEveryDayCase v..." for the plugin, so a line of ours would only repeat it.

        // The case name is read through the service on every event, so a reload cannot leave a listener
        // comparing against a name from the previous configuration.
        openCaseListener = new OpenCaseListener(dailyCaseService);
        dcapi.getEventBus().register(openCaseListener);

        EdcCommand executor = new EdcCommand(plugin);
        if (plugin.getAddon() != null) {
            SubCommand command = SubCommand.builder()
                    .name("edc")
                    .addon(plugin.getAddon())
                    .permission(SubCommandType.PLAYER.permission)
                    .executor(executor)
                    .tabCompleter(executor)
                    .args(new String[]{"(granted)"})
                    .description("The team of the daily case")
                    .build();
            dcapi.getSubCommandManager().register(command);
        }

        if (!offLogic) registerPlaceholder();

        // Started in both modes: with the logic switched off the pass only keeps the stored timers and the
        // join backlog up to date.
        dailyCaseService.startScheduler();

        DCEDCAPI.setInstance(new DCEDCAPIImpl(dailyCaseService));
        dcapi.getEventBus().register(this);
    }

    public void unload() {
        // No shutdown banner either: whoever calls this method has already logged the disable.
        // Listeners first: nothing may reach the service after its tasks are cancelled.
        if (openCaseListener != null) {
            unregisterQuietly(openCaseListener);
            openCaseListener = null;
        }
        unregisterQuietly(this);
        DCEDCAPI.setInstance(null);
        unregisterPlaceholder();

        DailyCaseService service = dailyCaseService;
        dailyCaseService = null;
        if (service != null) service.shutdown();

        // Close last, so the timer save queued by shutdown() is drained before the connection goes.
        if (dbManager != null) {
            dbManager.close();
            dbManager = null;
        }
    }

    @Subscribe
    public void onReload(DonateCaseReloadEvent event) {
        if (event.type() == DonateCaseReloadEvent.Type.CONFIG) {
            reloadConfig();
            reloadData();
        }
    }

    private void reloadConfig() {
        config.load();
        if (config.isTurnOffDailyCaseLogic()) {
            unregisterPlaceholder();
        } else {
            registerPlaceholder();
        }
    }

    private void reloadData() {
        if (dbManager != null) dbManager.reload();
        if (dailyCaseService != null) dailyCaseService.reload();
    }

    private void unregisterQuietly(Subscriber listener) {
        try {
            dcapi.getEventBus().unregister(listener);
        } catch (Throwable t) {
            // DonateCase may already be tearing its event bus down.
            logger.log(Level.WARNING, "The event listener could not be unregistered", t);
        }
    }

    private void registerPlaceholder() {
        if (isPlaceholderRegistered) return;
        // A reload on a server without PlaceholderAPI must not reach the expansion at all.
        if (!placeholderApiAvailable()) return;

        DCEveryDayCaseExpansion current = expansion;
        if (current == null) {
            current = new DCEveryDayCaseExpansion(plugin);
            expansion = current;
        }
        boolean registered;
        try {
            registered = current.register();
        } catch (Throwable t) {
            // PlaceholderAPI may be mid-disable, which is not a reason to fail the reload.
            logger.log(Level.WARNING, "It was not possible to register the extension of PlaceHolder", t);
            return;
        }
        if (registered) {
            isPlaceholderRegistered = true;
            if (config.isDebug()) logger.info("Expansion Placeholder is registered.");
        } else {
            logger.warning("It was not possible to register the extension of PlaceHolder.");
        }
    }

    private boolean placeholderApiAvailable() {
        try {
            return Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
        } catch (Throwable t) {
            logger.log(Level.WARNING, "PlaceholderAPI presence could not be checked", t);
            return false;
        }
    }

    private void unregisterPlaceholder() {
        if (!isPlaceholderRegistered) return;
        DCEveryDayCaseExpansion current = expansion;
        expansion = null;
        isPlaceholderRegistered = false;
        if (current == null) return;
        try {
            if (current.unregister()) {
                if (config.isDebug()) logger.info("Expansion Placeholder is deleted.");
            } else {
                logger.warning("It was not possible to delete the extension of Placeholder.");
            }
        } catch (Throwable t) {
            // PlaceholderAPI can be gone already when DonateCase unloads its addons.
            logger.log(Level.WARNING, "The PlaceholderAPI extension could not be removed", t);
        }
    }

    public DatabaseManager getDatabaseManager() {
        return dbManager;
    }

    public ConfigManager getConfig() {
        return config;
    }

    public DailyCaseService getDailyCaseService() {
        return dailyCaseService;
    }
}
