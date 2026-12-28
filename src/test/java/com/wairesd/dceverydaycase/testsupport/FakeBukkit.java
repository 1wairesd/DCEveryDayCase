package com.wairesd.dceverydaycase.testsupport;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal {@code org.bukkit.Server} plus player stand-ins, installed through
 * {@link Bukkit#setServer(Server)}.
 *
 * <p>Two things are measured rather than mocked away:
 * <ul>
 *   <li>how long a unit of work occupies the server thread - the plugin must never park there,
 *       so {@link #run(Runnable, long)} fails with the stack of the stuck thread, which is what
 *       a watchdog dump shows on a real server;</li>
 *   <li>whether Bukkit API that requires the server thread is touched from another thread -
 *       such calls are recorded instead of thrown, so a test decides what counts as a defect.</li>
 * </ul>
 */
public final class FakeBukkit implements AutoCloseable {

    /** The players currently online. */
    private final List<FakePlayer> players = new CopyOnWriteArrayList<>();
    private final List<String> offThreadAccess = new CopyOnWriteArrayList<>();
    private final AtomicInteger uuidCounter = new AtomicInteger();

    private final Server server = Proxies.withArgs(Server.class, this::handleServer);
    /** PlaceholderAPI is not installed in the tests; only {@code isPluginEnabled} is answered. */
    private final org.bukkit.plugin.PluginManager pluginManager = Proxies.withArgs(
            org.bukkit.plugin.PluginManager.class, (method, args) -> {
                if ("isPluginEnabled".equals(method.getName())) return Boolean.FALSE;
                throw new AssertionError("Unexpected PluginManager call: " + method.getName());
            });
    private volatile Thread serverThread;

    private FakeBukkit() {
        // Bukkit.setServer refuses to run twice in one JVM ("Cannot redefine singleton Server"),
        // and the test suite installs a fresh server per test, so the field is set directly.
        installServer(server);
    }

    /** Installs the fake server; every test owns one and closes it afterwards. */
    public static FakeBukkit install() {
        return new FakeBukkit();
    }

    @Override
    public void close() {
        installServer(null);
    }

    private static void installServer(Server value) {
        try {
            Field field = Bukkit.class.getDeclaredField("server");
            field.setAccessible(true);
            field.set(null, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Unable to install the fake Bukkit server", e);
        }
    }

    /** Puts a player online and returns the handle the plugin will see. */
    public FakePlayer join(String name) {
        FakePlayer player = new FakePlayer(name, new UUID(0L, uuidCounter.incrementAndGet()));
        players.add(player);
        return player;
    }

    public void quit(String name) {
        players.removeIf(player -> player.name.equals(name));
    }

    public List<String> onlineNames() {
        List<String> names = new ArrayList<>();
        for (FakePlayer player : players) {
            names.add(player.name);
        }
        return names;
    }

    public FakePlayer player(String name) {
        for (FakePlayer player : players) {
            if (player.name.equals(name)) {
                return player;
            }
        }
        return null;
    }

    /** Bukkit calls that must happen on the server thread but did not. */
    public List<String> offThreadAccess() {
        return new ArrayList<>(offThreadAccess);
    }

    /**
     * Runs the task on a fresh thread that acts as the server thread while it lasts.
     *
     * @return the error thrown by the task, or {@code null}
     * @throws AssertionError if the task is still running after {@code budgetMillis}
     */
    public Throwable run(Runnable task, long budgetMillis) {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = DonateCaseStubs.daemonThread(() -> {
            try {
                task.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                done.countDown();
            }
        }, "Server thread");
        serverThread = worker;
        worker.start();
        try {
            if (!done.await(budgetMillis, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("Server thread was still busy after " + budgetMillis
                        + " ms. It is blocked at:" + System.lineSeparator() + stackOf(worker));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the server thread", e);
        } finally {
            serverThread = null;
        }
        return failure.get();
    }

    private static String stackOf(Thread thread) {
        StringBuilder out = new StringBuilder();
        out.append('"').append(thread.getName()).append("\" ").append(thread.getState().name())
                .append(System.lineSeparator());
        for (StackTraceElement element : thread.getStackTrace()) {
            out.append("\tat ").append(element).append(System.lineSeparator());
        }
        return out.toString();
    }

    private Object handleServer(Method method, Object[] args) {
        switch (method.getName()) {
            case "getOnlinePlayers": {
                requireServerThread("Server.getOnlinePlayers()");
                List<Player> copy = new ArrayList<>();
                for (FakePlayer player : players) {
                    copy.add(player.proxy());
                }
                return Collections.unmodifiableCollection(copy);
            }
            case "getPlayer": {
                requireServerThread("Server.getPlayer()");
                if (args == null || args.length == 0 || args[0] == null) {
                    return null;
                }
                Object wanted = args[0];
                for (FakePlayer player : players) {
                    boolean matches = wanted instanceof String
                            ? player.name.equals(wanted)
                            : player.uniqueId.equals(wanted);
                    if (matches) {
                        return player.proxy();
                    }
                }
                return null;
            }
            case "getName":
                return "FakePurpur";
            case "getPluginManager":
                return pluginManager;
            case "getVersion":
                return "git-FakePurpur (MC 1.16.5)";
            case "getBukkitVersion":
                return "1.16.5-R0.1-SNAPSHOT";
            case "getLogger":
                return java.util.logging.Logger.getLogger("FakePurpur");
            case "isPrimaryThread":
                return Thread.currentThread() == serverThread;
            default:
                throw new AssertionError("Unexpected Server call: " + method.getName());
        }
    }

    private void requireServerThread(String what) {
        if (Thread.currentThread() != serverThread) {
            offThreadAccess.add(what + " from thread '" + Thread.currentThread().getName() + "'");
        }
    }

    /** A player handle: records messages and flags off-thread use of the mutable API. */
    public final class FakePlayer {

        private final String name;
        private final UUID uniqueId;
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final Map<String, Boolean> permissions = new LinkedHashMap<>();
        private final Player proxy = Proxies.withArgs(Player.class, this::handlePlayer);

        FakePlayer(String name, UUID uniqueId) {
            this.name = name;
            this.uniqueId = uniqueId;
        }

        public String name() {
            return name;
        }

        public List<String> messages() {
            return new ArrayList<>(messages);
        }

        public void grantPermission(String permission) {
            permissions.put(permission, Boolean.TRUE);
        }

        /** The {@link Player} instance the plugin receives from Bukkit. */
        public Player proxy() {
            return proxy;
        }

        private Object handlePlayer(Method method, Object[] args) {
            switch (method.getName()) {
                case "getName":
                    return name;
                case "getUniqueId":
                    return uniqueId;
                case "isOnline":
                    return players.contains(this);
                case "hasPermission":
                    return args != null && args.length == 1
                            && Boolean.TRUE.equals(permissions.get((String) args[0]));
                case "sendMessage": {
                    requireServerThread("Player.sendMessage()");
                    if (args != null && args.length == 1 && args[0] instanceof String) {
                        messages.add((String) args[0]);
                    }
                    return null;
                }
                default:
                    throw new AssertionError("Unexpected Player call: " + method.getName());
            }
        }
    }
}
