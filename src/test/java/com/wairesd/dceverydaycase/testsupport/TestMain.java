package com.wairesd.dceverydaycase.testsupport;

import com.jodexindustries.donatecase.api.DCAPI;
import com.jodexindustries.donatecase.api.addon.Addon;
import com.wairesd.dceverydaycase.DCEveryDayCase;
import com.wairesd.dceverydaycase.bootstrap.Main;
import com.wairesd.dceverydaycase.config.ConfigManager;
import com.wairesd.dceverydaycase.db.DatabaseManager;
import com.wairesd.dceverydaycase.service.DailyCaseService;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.LogRecord;

/**
 * Wiring for the plugin core against the DonateCase stubs, backed by a throwaway data folder.
 *
 * <p>The real {@link ConfigManager} and {@link DatabaseManager} are used on purpose: the tests
 * then exercise the shipped configuration model (and therefore its defaults) and a real SQLite
 * file instead of a mocked approximation of them.
 */
public final class TestMain implements Main, AutoCloseable {

    private final Path dataFolder;
    private final LogCaptor logs;
    private final ConfigManager configManager;
    private final DatabaseManager databaseManager;
    private final DonateCaseStubs.RecordingScheduler scheduler;
    private final DonateCaseStubs.HangingKeyManager keyManager;
    private final DonateCaseStubs.StubDatabase database;
    private final DonateCaseStubs.StubAPI api;
    private final Addon addon;
    private final Plugin plugin;
    private DCEveryDayCase core;
    private DailyCaseService service;

    private TestMain(String name) throws IOException {
        this.dataFolder = Files.createTempDirectory("dcedc-" + name);
        this.logs = LogCaptor.create("dcedc-" + name);
        this.scheduler = new DonateCaseStubs.RecordingScheduler();
        this.keyManager = new DonateCaseStubs.HangingKeyManager();
        this.database = new DonateCaseStubs.StubDatabase();
        this.api = new DonateCaseStubs.StubAPI(keyManager,
                DonateCaseStubs.platform(scheduler, logs.logger()), database);
        this.addon = Proxies.unused(Addon.class);
        this.plugin = Proxies.of(Plugin.class, method -> {
            switch (method.getName()) {
                case "getName":
                    return "DCEveryDayCase";
                case "isEnabled":
                    return Boolean.TRUE;
                case "getDataFolder":
                    return dataFolder.toFile();
                case "getLogger":
                    return logs.logger();
                case "getDescription":
                    return null;
                default:
                    throw new AssertionError("Unexpected Plugin call: " + method.getName());
            }
        });
        seedResources();
        this.configManager = new ConfigManager(new File(dataFolder.toFile(), "config.yml"), this);
        this.configManager.load();
        this.databaseManager = new DatabaseManager(this);
        this.databaseManager.init();
    }

    /**
     * Creates a data folder seeded with the resources the plugin ships, so configuration and
     * language loading follow exactly the production code path.
     */
    public static TestMain create(String name) throws IOException {
        return new TestMain(name);
    }

    private void seedResources() throws IOException {
        Path lang = dataFolder.resolve("lang");
        Files.createDirectories(lang);
        copyResource("config.yml", dataFolder.resolve("config.yml"));
        copyResource("lang/en_US.yml", lang.resolve("en_US.yml"));
        copyResource("lang/ru_RU.yml", lang.resolve("ru_RU.yml"));
        copyResource("lang/uk_UA.yml", lang.resolve("uk_UA.yml"));
    }

    private static void copyResource(String resource, Path target) throws IOException {
        try (InputStream in = TestMain.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Missing test resource " + resource);
            }
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public void close() {
        if (core != null) {
            core.unload();
        }
        keyManager.close();
        databaseManager.close();
        logs.close();
    }

    /** Rewrites {@code config.yml} and reloads it; used to prove configuration compatibility. */
    public void writeConfig(String yaml) throws IOException {
        Files.write(dataFolder.resolve("config.yml"), yaml.getBytes(StandardCharsets.UTF_8));
        configManager.reload();
    }

    /** Builds the orchestrator exactly the way {@code MainPlugin} and {@code MainAddon} do. */
    public DCEveryDayCase startCore() {
        core = new DCEveryDayCase(this);
        core.load();
        core.enable();
        service = core.getDailyCaseService();
        return core;
    }

    public DCEveryDayCase core() {
        return core;
    }

    public Path dataFolder() {
        return dataFolder;
    }

    public LogCaptor logs() {
        return logs;
    }

    /** Log records at {@code level} or above, as plain strings. */
    public java.util.List<String> logMessages(Level level) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (LogRecord record : logs.records()) {
            if (record.getLevel().intValue() >= level.intValue()) {
                out.add(record.getMessage());
            }
        }
        return out;
    }

    public ConfigManager config() {
        return configManager;
    }

    public DonateCaseStubs.RecordingScheduler scheduler() {
        return scheduler;
    }

    public DonateCaseStubs.HangingKeyManager keyManager() {
        return keyManager;
    }

    public DonateCaseStubs.StubDatabase database() {
        return database;
    }

    public DonateCaseStubs.StubAPI api() {
        return api;
    }

    public void setService(DailyCaseService service) {
        this.service = service;
    }

    /** Releases the stub database so that no parked thread is left behind by a failing test. */
    public void releaseDonateCase() {
        keyManager.releaseAll();
    }

    @Override
    public Plugin getPlugin() {
        return plugin;
    }

    @Override
    public ConfigManager getConfigManager() {
        return configManager;
    }

    @Override
    public DatabaseManager getDatabaseManager() {
        return databaseManager;
    }

    @Override
    public DCAPI getDCAPI() {
        return api;
    }

    @Override
    public Addon getAddon() {
        return addon;
    }

    @Override
    public DailyCaseService getDailyCaseService() {
        return service;
    }
}
