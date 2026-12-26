package dev.trongphu.verifier.sched;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** The four Paper/Folia schedulers. They also work on plain Paper, so there is a single code path. */
public final class Schedulers {
    private final Plugin plugin;
    private final boolean folia;

    public Schedulers(Plugin plugin) {
        this(plugin, ServerBuildInfo.buildInfo().isBrandCompatible(Key.key("papermc", "folia")));
    }

    /** For tests, which have no ServerBuildInfo. */
    public Schedulers(Plugin plugin, boolean folia) {
        this.plugin = plugin;
        this.folia = folia;
    }

    public boolean folia() { return folia; }

    public void async(Runnable task) { Bukkit.getAsyncScheduler().runNow(plugin, t -> task.run()); }

    public ScheduledTask asyncRepeating(Runnable task, long seconds) {
        return Bukkit.getAsyncScheduler().runAtFixedRate(plugin, t -> task.run(), seconds, seconds, TimeUnit.SECONDS);
    }

    public void global(Runnable task) { Bukkit.getGlobalRegionScheduler().execute(plugin, task); }

    public ScheduledTask globalRepeating(Runnable task, long periodTicks) {
        return Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, t -> task.run(), periodTicks, periodTicks);
    }

    public ScheduledTask entityRepeating(Entity entity, Runnable task, long periodTicks) {
        return entity.getScheduler().runAtFixedRate(plugin, t -> task.run(), null, 1L, periodTicks);
    }

    /** Runs on the thread that owns the entity; does nothing if the entity is gone. */
    public void entity(Entity entity, Runnable task) { entity.getScheduler().execute(plugin, task, null, 1L); }

    public <T> CompletableFuture<T> globalGet(Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        global(() -> complete(result, task));
        return result;
    }

    /** Runs on the thread that owns the region around the location. */
    public <T> CompletableFuture<T> regionGet(org.bukkit.Location at, Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Bukkit.getRegionScheduler().execute(plugin, at, () -> complete(result, task));
        return result;
    }

    public <T> CompletableFuture<T> entityGet(Entity entity, Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        boolean scheduled = entity.getScheduler().execute(plugin, () -> complete(result, task),
                () -> result.completeExceptionally(new IllegalStateException("Entity đã rời server")), 1L);
        if (!scheduled) result.completeExceptionally(new IllegalStateException("Entity đã rời server"));
        return result;
    }

    private static <T> void complete(CompletableFuture<T> result, Supplier<T> task) {
        try {
            result.complete(task.get());
        } catch (Throwable t) {
            result.completeExceptionally(t);
        }
    }

    /** Sends a message on the thread that owns the sender. */
    public void reply(CommandSender sender, Component message) {
        if (sender instanceof Player player) player.getScheduler().execute(plugin, () -> player.sendMessage(message), null, 1L);
        else global(() -> sender.sendMessage(message));
    }

    public void cancelAll() {
        Bukkit.getGlobalRegionScheduler().cancelTasks(plugin);
        Bukkit.getAsyncScheduler().cancelTasks(plugin);
    }
}
