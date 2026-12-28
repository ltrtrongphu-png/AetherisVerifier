package dev.trongphu.verifier.bot;

import com.google.gson.JsonObject;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Owns the Node.js process, the bots and the test world. The blocking methods must be called from a
 * AetherisVerifier worker thread, never from a server thread.
 */
public final class BotManager {
    private static final String WORLD_PREFIX = "verifier_test_";
    private static final String MARKER = "pluginverifier-test-world";

    public static final class Bot {
        public final String name;
        public final UUID id;
        public final Player player;
        public final ConcurrentLinkedDeque<String> chat = new ConcurrentLinkedDeque<>();
        private PermissionAttachment attachment;
        private volatile long permUntil = Long.MAX_VALUE;
        private volatile long opUntil;
        public volatile String group = "default";

        private Bot(Player player) {
            this.name = player.getName();
            this.id = player.getUniqueId();
            this.player = player;
        }
    }

    private static final java.util.concurrent.ExecutorService WORKERS =
            java.util.concurrent.Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("AetherisVerifier-bot-", 0).factory());

    private final SessionManager manager;
    private final Map<String, Bot> bots = new ConcurrentHashMap<>();
    private final String run = Integer.toString(ThreadLocalRandom.current().nextInt(1296, 46655), 36);
    private int counter;
    private int lowTps;
    private ControlServer control;
    private volatile Process process;
    private final Object worldLock = new Object();
    private volatile World world;
    private boolean ownWorld;
    private ScheduledTask watchdog;

    public BotManager(SessionManager manager) { this.manager = manager; }

    public List<Bot> bots() { return bots.values().stream().sorted(Comparator.comparing(b -> b.name)).toList(); }
    public Bot bot(String name) { return bots.get(name); }
    private Settings.Bots settings() { return manager.settings().bots(); }

    public List<String> problems() {
        Settings.Bots s = settings();
        String ip = await(manager.schedulers().globalGet(Bukkit::getIp), 10);
        boolean onlineMode = await(manager.schedulers().globalGet(Bukkit::getOnlineMode), 10);
        List<String> problems = SafetyGuard.check(s.enabled(), s.testServer(), ip, onlineMode);
        if (manager.schedulers().folia() && s.foliaWorld().isEmpty()) {
            problems.add("Folia không tạo được world lúc chạy: tạo sẵn world test và ghi tên vào bots.folia-world");
        }
        return problems;
    }

    public static <T> T await(java.util.concurrent.Future<T> future, int seconds) {
        try {
            return future.get(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Đã dừng");
        } catch (ExecutionException e) {
            throw new IllegalStateException(String.valueOf(e.getCause().getMessage()), e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("Hết thời gian chờ");
        }
    }

    private synchronized ControlServer ensureStarted() throws IOException {
        List<String> problems = problems();
        if (!problems.isEmpty()) throw new IllegalStateException(String.join("; ", problems));
        if (control != null && process != null && process.isAlive()) return control;
        closeProcess();
        Path dir = manager.plugin().getDataFolder().toPath().resolve("bots");
        Files.createDirectories(dir);
        for (String file : List.of("bot.js", "lib.js", "package.json", "package-lock.json")) {
            try (InputStream in = BotManager.class.getResourceAsStream("/bots/" + file)) {
                if (in == null) throw new IOException("Thiếu /bots/" + file + " trong JAR");
                Files.copy(in, dir.resolve(file), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (!Files.isDirectory(dir.resolve("node_modules/mineflayer"))) {
            throw new IOException("Chưa cài Mineflayer: chạy 'npm ci' trong " + dir);
        }
        ControlServer server = new ControlServer(this::onEvent);
        ProcessBuilder builder = new ProcessBuilder(settings().nodeCommand(), "bot.js").directory(dir.toFile())
                .redirectErrorStream(true).redirectOutput(dir.resolve("bot.log").toFile());
        builder.environment().put("PV_PORT", String.valueOf(server.port()));
        builder.environment().put("PV_TOKEN", server.token());
        int serverPort = await(manager.schedulers().globalGet(Bukkit::getPort), 10);
        String minecraftVersion = await(manager.schedulers().globalGet(Bukkit::getMinecraftVersion), 10);
        builder.environment().put("PV_SERVER_PORT", String.valueOf(serverPort));
        builder.environment().put("PV_VERSION", minecraftVersion);
        try {
            process = builder.start();
            await(server.ready(), 20);
        } catch (IOException | RuntimeException e) {
            server.close();
            closeProcess();
            throw new IOException("Không khởi động được tiến trình bot (cần Node.js 22+, xem bots/bot.log): "
                    + e.getMessage(), e);
        }
        control = server;
        if (watchdog == null) watchdog = manager.schedulers().globalRepeating(this::watch, 20L);
        return control;
    }

    /** Emergency stop when the server falls behind. */
    private void watch() {
        if (bots.isEmpty()) return;
        expireGrants(System.currentTimeMillis());
        double tps = manager.schedulers().folia() ? 20 : Bukkit.getTPS()[0];
        double mspt = manager.schedulers().folia() ? 0 : Bukkit.getAverageTickTime();
        double estimate = mspt > 50 ? Math.min(tps, 1000 / mspt) : tps;
        lowTps = estimate < settings().minTps() ? lowTps + 1 : 0;
        if (lowTps >= 5) {
            manager.plugin().getLogger().warning("TPS thấp, dừng toàn bộ bot");
            manager.schedulers().async(this::stopAll);
            lowTps = 0;
        }
    }

    private void onEvent(JsonObject event) {
        String name = event.has("bot") ? event.get("bot").getAsString() : null;
        Bot bot = name == null ? null : bots.get(name);
        switch (event.get("type").getAsString()) {
            case "chat" -> {
                if (bot == null) return;
                String text = event.get("text").getAsString();
                bot.chat.add(text);
                // staff alerts usually name the suspect
                // player chat ("<name> ...") is not an alert
                if (!text.startsWith("<")) {
                    manager.observedText(text, dev.trongphu.verifier.api.v3.ReactionType.ALERT_CHAT, "inferred");
                }
                while (bot.chat.size() > 200) bot.chat.pollFirst();
            }
            case "stimulus" -> {
                if (bot != null) manager.stimulate(bot.id, bot.name, event.get("name").getAsString());
            }
            case "left" -> {
                if (bot != null) {
                    String reason = event.has("reason") ? event.get("reason").getAsString() : "connection closed";
                    manager.botDisconnected(bot.id, bot.name, reason);
                    bots.remove(name, bot);
                }
            }
            case "error" -> manager.plugin().getLogger().warning("Bot: " + event.get("error").getAsString());
            default -> {}
        }
    }

    private static JsonObject message(String type, String bot) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        if (bot != null) o.addProperty("bot", bot);
        return o;
    }

    public JsonObject request(String type, String bot, int timeoutSeconds, Object... pairs) {
        ControlServer server;
        synchronized (this) {
            server = control;
        }
        if (server == null) throw new IllegalStateException("Chưa có bot nào");
        JsonObject o = message(type, bot);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Number n) o.addProperty((String) pairs[i], n);
            else if (value instanceof Boolean b) o.addProperty((String) pairs[i], b);
            else o.addProperty((String) pairs[i], String.valueOf(value));
        }
        return await(server.request(o, timeoutSeconds * 1000L), timeoutSeconds + 2);
    }

    public Bot spawn(String profile) throws IOException {
        String tag = profile == null || profile.isEmpty() ? "bot" : profile.replaceAll("[^a-zA-Z]", "");
        String name;
        synchronized (this) {
            name = "PV_" + tag.substring(0, Math.min(5, tag.length())) + run + counter++;
        }
        return join(name);
    }

    /** Leaves and joins again with the same name, so inventory and player data are comparable. */
    public Bot rejoin(Bot bot) throws IOException {
        quit(bot.name);
        sleep(1500);
        return join(bot.name);
    }

    private Bot join(String name) throws IOException {
        ensureStarted();
        if (bots.size() >= settings().maxBots()) throw new IllegalStateException("Đã đạt tối đa " + settings().maxBots() + " bot");
        World target = world();
        request("spawn", name, 30);
        try {
            Player player = null;
            for (int i = 0; i < 50 && player == null; i++) {
                player = await(manager.schedulers().globalGet(() -> Bukkit.getPlayerExact(name)), 10);
                if (player == null) sleep(100);
            }
            if (player == null) throw new IllegalStateException("Bot không xuất hiện trên server");
            Bot bot = new Bot(player);
            boolean op = await(manager.schedulers().entityGet(player, bot.player::isOp), 10);
            if (op) throw new IllegalStateException("Bot " + name + " đang là OP, từ chối chạy");
            bots.put(name, bot);
            Location spawn = await(manager.schedulers().globalGet(target::getSpawnLocation), 10);
            teleport(bot, spawn.add(0.5, 0, 0.5));
            sleep(500);
            return bot;
        } catch (RuntimeException e) {
            quit(name);
            throw e;
        }
    }

    /** teleportAsync has to be started on the thread that owns the player. */
    public void teleport(Bot bot, Location to) {
        await(await(manager.schedulers().entityGet(bot.player, () -> bot.player.teleportAsync(to)), 10), 30);
    }

    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Đã dừng");
        }
    }

    private World world() {
        synchronized (worldLock) {
            return createWorld();
        }
    }

    private World createWorld() {
        if (world != null) return world;
        if (manager.schedulers().folia()) {
            world = await(manager.schedulers().globalGet(() -> Bukkit.getWorld(settings().foliaWorld())), 10);
            if (world == null) throw new IllegalStateException("Không có world " + settings().foliaWorld());
            return world;
        }
        String name = WORLD_PREFIX + System.currentTimeMillis();
        world = await(manager.schedulers().globalGet(() ->
                new WorldCreator(name).type(WorldType.FLAT).generateStructures(false).createWorld()), 60);
        if (world == null) throw new IllegalStateException("Không tạo được world test");
        ownWorld = true;
        try {
            Files.writeString(world.getWorldFolder().toPath().resolve(MARKER), name);
        } catch (IOException e) {
            manager.plugin().getLogger().warning("Không ghi được dấu world test: " + e.getMessage());
        }
        return world;
    }

    /** Builds the terrain a profile needs, then puts the bot on it. On Folia the premade world is used as is. */
    public void place(Bot bot, String profile, int lane, double forward, boolean protect) {
        World w = world();
        Location spawn = await(manager.schedulers().globalGet(w::getSpawnLocation), 10);
        int y = spawn.getBlockY(), x = spawn.getBlockX() + lane * 4, z = spawn.getBlockZ() + 8;
        if (ownWorld) {
            Material floor = switch (profile) {
                case "ice" -> Material.PACKED_ICE;
                case "slime" -> Material.SLIME_BLOCK;
                case "water" -> Material.WATER;
                default -> Material.STONE;
            };
            await(manager.schedulers().globalGet(() -> {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = 0; dz < 24; dz++) w.getBlockAt(x + dx, y - 1, z + dz).setType(floor, false);
                }
                return null;
            }), 20);
        }
        boolean high = profile.equals("elytra");
        // pvp and knockback bots share a lane so they can reach each other
        Location at = new Location(w, x + 0.5, high ? y + 40 : y, z + 2.5 + forward);
        teleport(bot, at);
        if (protect) {
            // Combat profiles must not kill the target and send it back to another world.
            await(manager.schedulers().entityGet(bot.player, () -> bot.player.addPotionEffect(
                    new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.RESISTANCE, 20 * 3700, 4))), 10);
        }
        if (high) {
            await(manager.schedulers().entityGet(bot.player, () -> bot.player.getInventory()
                    .addItem(org.bukkit.inventory.ItemStack.of(Material.ELYTRA))), 10);
        }
        sleep(1500); // let teleport related flags pass before a label opens
    }

    public void grant(Bot bot, java.util.Collection<String> permissions) {
        await(manager.schedulers().entityGet(bot.player, () -> {
            if (bot.attachment == null) bot.attachment = bot.player.addAttachment(manager.plugin());
            for (String p : permissions) {
                if (!p.contains("*") && !p.startsWith("pluginverifier") && !p.startsWith("minecraft.command.op")) {
                    bot.attachment.setPermission(p, true);
                }
            }
            bot.player.updateCommands();
            return null;
        }), 10);
    }

    public void revoke(Bot bot) {
        if (bot.attachment == null) return;
        await(manager.schedulers().entityGet(bot.player, () -> {
            bot.attachment.remove();
            bot.attachment = null;
            return null;
        }), 10);
    }

    /** Throws when the command is on the blocklist, whatever alias or namespace it is written with. */
    public void checkCommand(String text) {
        if (!text.startsWith("/")) return;
        String label = text.substring(1).split("\\s+", 2)[0];
        Command command = await(manager.schedulers().globalGet(
                () -> Bukkit.getCommandMap().getCommand(label.toLowerCase(java.util.Locale.ROOT))), 10);
        List<String> aliases = new ArrayList<>();
        if (command != null) {
            aliases.add(command.getName());
            aliases.addAll(command.getAliases());
        }
        if (CommandBlocklist.blocked(text, aliases)) throw new IllegalStateException("Lệnh bị cấm: " + text);
    }

    /** The only way a bot sends chat or commands: the blocklist is checked here. */
    public void chat(Bot bot, String text) {
        checkCommand(text);
        request("chat", bot.name, 10, "text", text);
    }

    /** Every bot sends the same command at the same wall-clock instant, to provoke races. */
    public void burst(List<Bot> team, java.util.function.Function<Bot, String> text, long at) {
        List<java.util.concurrent.CompletableFuture<?>> sent = new ArrayList<>();
        for (Bot bot : team) {
            String line = text.apply(bot);
            checkCommand(line);
            sent.add(java.util.concurrent.CompletableFuture.runAsync(
                    () -> request("burst", bot.name, 30, "text", line, "at", at), WORKERS));
        }
        sent.forEach(f -> await(f, 40));
    }

    /** Bots selected by group name, bot name or "all". */
    public List<Bot> select(String target) {
        return bots().stream().filter(b -> target.equals("all") || b.name.equals(target) || b.group.equals(target)).toList();
    }

    public record Wave(int joined, int failed, String firstError) {}

    /** Joins count bots, starting one every rampMillis so the login phase is not flooded. Worker thread. */
    public Wave spawnWave(int count, String group, int rampMillis) throws IOException {
        ensureStarted();
        int room = settings().maxBots() - bots.size();
        if (count > room) throw new IllegalStateException("Chỉ còn chỗ cho " + room + " bot (bots.max-bots)");
        List<java.util.concurrent.CompletableFuture<String>> joins = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            joins.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    spawn(group).group = group;
                    return null;
                } catch (IOException | RuntimeException e) {
                    return String.valueOf(e.getMessage());
                }
            }, WORKERS));
            if (i + 1 < count) sleep(rampMillis);
        }
        int failed = 0;
        String first = "";
        for (var join : joins) {
            String error = await(join, 120);
            if (error != null && failed++ == 0) first = error;
        }
        return new Wave(count - failed, failed, first);
    }

    /** OP for a limited time, only when bots.allow-op is on. The name is written down first so a crash cannot keep it. */
    public void grantOp(Bot bot, int ttlSeconds) throws IOException {
        if (!settings().allowOp()) throw new IllegalStateException("bots.allow-op đang tắt");
        List<String> problems = problems();
        if (!problems.isEmpty()) throw new IllegalStateException(String.join("; ", problems));
        Files.writeString(opJournal(), bot.name + "\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        bot.opUntil = System.currentTimeMillis() + ttlSeconds * 1000L;
        await(manager.schedulers().entityGet(bot.player, () -> {
            bot.player.setOp(true);
            return null;
        }), 10);
    }

    public void grantFor(Bot bot, String permission, int ttlSeconds) {
        grant(bot, List.of(permission));
        bot.permUntil = System.currentTimeMillis() + ttlSeconds * 1000L;
    }

    private Path opJournal() { return manager.plugin().getDataFolder().toPath().resolve("bot-ops.txt"); }

    private void expireGrants(long now) {
        for (Bot bot : bots.values()) {
            if (bot.opUntil > 0 && now >= bot.opUntil) {
                bot.opUntil = 0;
                manager.schedulers().entity(bot.player, () -> bot.player.setOp(false));
            }
            if (bot.attachment != null && now >= bot.permUntil) {
                bot.permUntil = Long.MAX_VALUE;
                manager.schedulers().entity(bot.player, () -> {
                    if (bot.attachment != null) bot.attachment.remove();
                    bot.attachment = null;
                });
            }
        }
    }

    /** Removes OP from every bot name ever granted it. Global thread, or onDisable. */
    private void deopJournal() {
        Path journal = opJournal();
        if (!Files.isRegularFile(journal)) return;
        try {
            for (String name : new java.util.LinkedHashSet<>(Files.readAllLines(journal))) {
                if (name.startsWith("PV_")) Bukkit.getOfflinePlayer(name).setOp(false);
            }
            Files.delete(journal);
        } catch (IOException e) {
            manager.plugin().getLogger().severe("Không thu hồi được OP của bot, xem " + journal + ": " + e);
        }
    }

    public void quit(String name) {
        Bot bot = bots.remove(name);
        if (bot != null) {
            manager.discardLabel(bot.id);
            try {
                if (bot.opUntil > 0) {
                    await(manager.schedulers().entityGet(bot.player, () -> {
                        bot.player.setOp(false);
                        return null;
                    }), 10);
                }
                revoke(bot);
            } catch (RuntimeException ignored) {
                // the player already left
            }
        }
        try {
            request("quit", name, 10);
        } catch (RuntimeException ignored) {
            // process or bot already gone
        }
    }

    /** Stops bots and the process and removes the test world. Worker thread. */
    public void stopAll() {
        new ArrayList<>(bots.keySet()).forEach(this::quit);
        closeProcess();
        deleteWorld();
    }

    private synchronized void closeProcess() {
        if (control != null) control.close(); // the Node process exits when the socket closes
        control = null;
        Process p = process;
        process = null;
        if (p == null) return;
        try {
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private void deleteWorld() {
        synchronized (worldLock) {
            removeWorld();
        }
    }

    private void removeWorld() {
        World w = world;
        world = null;
        if (w == null || !ownWorld) return;
        ownWorld = false;
        try {
            sleep(1000);
            Path folder = await(manager.schedulers().globalGet(w::getWorldFolder), 10).toPath();
            Location out = await(manager.schedulers().globalGet(
                    () -> Bukkit.getWorlds().getFirst().getSpawnLocation()), 10);
            List<Player> occupants = await(manager.schedulers().globalGet(() -> List.copyOf(w.getPlayers())), 10);
            for (Player player : occupants) {
                try {
                    java.util.concurrent.CompletableFuture<Boolean> teleport = await(
                            manager.schedulers().entityGet(player, () -> player.teleportAsync(out)), 10);
                    await(teleport, 30);
                } catch (RuntimeException e) {
                    manager.plugin().getLogger().warning("Không chuyển được bot khỏi world test: " + e.getMessage());
                }
            }
            boolean unloaded = await(manager.schedulers().globalGet(() -> Bukkit.unloadWorld(w, false)), 30);
            if (unloaded) deleteMarked(folder);
        } catch (RuntimeException e) {
            manager.plugin().getLogger().warning("Chưa xoá được world test, sẽ xoá lần khởi động sau: " + e.getMessage());
        }
    }

    /** Only folders carrying our marker file are ever deleted. */
    static void deleteMarked(Path folder) {
        if (!Files.isRegularFile(folder.resolve(MARKER))) return;
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        } catch (IOException e) {
            java.util.logging.Logger.getLogger("AetherisVerifier").warning("Không xoá được " + folder + ": " + e);
        }
    }

    /** Removes worlds left behind by a crash. Call from a worker thread: filesystem access is blocking. */
    public void cleanupLeftovers() {
        Path journal = opJournal();
        if (Files.isRegularFile(journal)) {
            try {
                List<String> names = Files.readAllLines(journal);
                await(manager.schedulers().globalGet(() -> {
                    revokeOfflineOps(names);
                    return null;
                }), 10);
                Files.deleteIfExists(journal);
            } catch (IOException | RuntimeException e) {
                manager.plugin().getLogger().severe("Không thu hồi được OP của bot từ journal, xem " + journal + ": " + e);
            }
        }
        try {
            Path container = await(manager.schedulers().globalGet(Bukkit::getWorldContainer), 10).toPath();
            List<Path> children;
            try (Stream<Path> stream = Files.list(container)) {
                children = stream.filter(p -> p.getFileName().toString().startsWith(WORLD_PREFIX)).toList();
            }
            for (Path child : children) {
                String name = child.getFileName().toString();
                boolean loaded = await(manager.schedulers().globalGet(() -> Bukkit.getWorld(name) != null), 10);
                if (!loaded) deleteMarked(child);
            }
        } catch (IOException | RuntimeException e) {
            manager.plugin().getLogger().warning("Không quét được world cũ: " + e.getMessage());
        }
    }

    private void revokeOfflineOps(List<String> names) {
        for (String name : new java.util.LinkedHashSet<>(names)) {
            if (name.startsWith("PV_")) Bukkit.getOfflinePlayer(name).setOp(false);
        }
    }

    /** onDisable: synchronously revoke journalled OP before the server stops accepting changes. */
    private void deopJournalOnDisable() {
        Path journal = opJournal();
        if (!Files.isRegularFile(journal)) return;
        try {
            revokeOfflineOps(Files.readAllLines(journal));
            Files.deleteIfExists(journal);
        } catch (IOException | RuntimeException e) {
            manager.plugin().getLogger().severe("Không thu hồi được OP của bot, xem " + journal + ": " + e);
        }
    }

    /** onDisable: only closes the process; no scheduling is possible any more. */
    public void shutdown() {
        deopJournalOnDisable();
        bots.clear();
        closeProcess();
    }
}
