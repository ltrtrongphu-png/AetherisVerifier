package dev.trongphu.verifier.session;

import com.google.gson.Gson;
import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.adapter.VerificationAdapter;
import dev.trongphu.verifier.api.ActionTaken;
import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.probe.ReactionTracker;
import dev.trongphu.verifier.api.Flag;
import dev.trongphu.verifier.context.ContextTracker;
import dev.trongphu.verifier.errors.ErrorCollector;
import dev.trongphu.verifier.eval.Comparator;
import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.hook.ListenerHooks;
import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.model.ListenerStats;
import dev.trongphu.verifier.pipeline.EventPipeline;
import dev.trongphu.verifier.report.ReportExporter;
import dev.trongphu.verifier.report.Webhook;
import dev.trongphu.verifier.scan.StaticScanner;
import dev.trongphu.verifier.sched.Schedulers;
import dev.trongphu.verifier.storage.Repository;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Owns every active session. connect/disconnect state changes happen on the global region thread. */
public final class SessionManager {
    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final long ACTION_WINDOW = 2000;
    private static final long SAMPLE_SECONDS = 10;
    private static final int MAX_TEXT = 2000;
    private static final int MAX_CHECKS = 256;

    public record Label(String name, String label, long start, String scenario, int round) {}

    private final Plugin plugin;
    private final Schedulers schedulers;
    private final Repository repository;
    private final EventPipeline pipeline;
    private final ContextTracker context;
    private final Gson gson = new Gson();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> connecting = ConcurrentHashMap.newKeySet();
    private final Set<String> knownIds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Label> labels = new ConcurrentHashMap<>();
    /** Names of players with a behaviour under test, readable from any thread (log handlers). */
    private final Map<UUID, String> underTest = new ConcurrentHashMap<>();
    private volatile Settings settings;
    private volatile ReportExporter exporter;
    private ScheduledTask resync;
    private volatile ScheduledTask sampling;
    private volatile boolean closed;

    public SessionManager(Plugin plugin, Schedulers schedulers, Settings settings, Repository repository) {
        this.plugin = plugin;
        this.schedulers = schedulers;
        this.repository = repository;
        this.pipeline = new EventPipeline(repository, plugin.getLogger(), settings.ringCapacity(), settings.batchSize(),
                settings.shards(), settings.waitStrategy());
        this.context = new ContextTracker(plugin, schedulers, settings.packetEvents());
        apply(settings);
    }

    /** Ring capacity and batch size only change after a restart. */
    public void apply(Settings next) {
        this.settings = next;
        this.exporter = new ReportExporter(repository, evaluator(next),
                plugin.getDataFolder().toPath().resolve("reports"), next.thresholds()).gates(next.gates());
    }

    private static Evaluator evaluator(Settings s) {
        return new Evaluator(s.categories(), s.graceMillis(), s.minTrialMillis(), s.minSamples());
    }

    public Settings settings() { return settings; }
    public Repository repository() { return repository; }
    public Schedulers schedulers() { return schedulers; }
    public Plugin plugin() { return plugin; }
    public EventPipeline pipeline() { return pipeline; }
    public ContextTracker context() { return context; }
    public List<Session> sessions() { return List.copyOf(sessions.values()); }
    public Set<String> knownIds() { return knownIds; }
    public boolean busy() { return !sessions.isEmpty() || !connecting.isEmpty(); }

    private static String key(String name) { return name.toLowerCase(Locale.ROOT); }

    public void say(CommandSender to, TextColor color, String key, Object... args) {
        schedulers.reply(to, Lang.msg(color, key, args));
    }

    public void fail(CommandSender sender, String what, Exception e) {
        plugin.getLogger().log(Level.SEVERE, what, e);
        say(sender, NamedTextColor.RED, "error.generic", what, e.getMessage());
    }

    /** Startup housekeeping: interrupted sessions, retention, id suggestions. Async. */
    public void startup() {
        // Synchronous, so that a session connected right after startup can never be marked.
        try {
            int interrupted = repository.markInterrupted();
            if (interrupted > 0) plugin.getLogger().warning(interrupted + " phiên bị gián đoạn lần trước");
        } catch (java.sql.SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Startup maintenance failed", e);
        }
        schedulers.async(() -> {
            try {
                cleanup();
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Startup maintenance failed", e);
            }
        });
    }

    public void cleanup() {
        try {
            Settings s = settings;
            int removed = repository.cleanup(s.retentionDays() * 86_400_000L, s.retentionMaxMb() * 1_048_576L,
                    System.currentTimeMillis());
            if (removed > 0) plugin.getLogger().info("Đã dọn " + removed + " phiên cũ");
            refreshIds();
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Cleanup failed", e);
        }
    }

    private void refreshIds() throws java.sql.SQLException {
        List<String> ids = repository.sessionIds();
        knownIds.retainAll(Set.copyOf(ids));
        knownIds.addAll(ids);
    }

    public CompletableFuture<Session> connect(CommandSender sender, Plugin target) {
        return connect(sender, target, null);
    }

    /** profile: a capability key to force, or null to detect it from the static scan. */
    public CompletableFuture<Session> connect(CommandSender sender, Plugin target, String profile) {
        CompletableFuture<Session> result = new CompletableFuture<>();
        String key = key(target.getName());
        String refusal = target == plugin ? "connect.self" : !target.isEnabled() ? "connect.disabled"
                : sessions.containsKey(key) || !connecting.add(key) ? "connect.exists" : null;
        if (refusal != null) {
            say(sender, NamedTextColor.RED, refusal, target.getName());
            result.completeExceptionally(new IllegalStateException(Lang.t(refusal, target.getName())));
            return result;
        }
        String id = LocalDateTime.now().format(ID_TIME) + "-" + key.replaceAll("[^a-z0-9_-]", "_");
        Session session = new Session(id, target);
        session.forcedProfile = profile;
        if (profile != null) session.profiles = List.of(profile);
        String version = target.getPluginMeta().getVersion();
        schedulers.async(() -> {
            try {
                repository.createSession(id, target.getName(), session.started, version, sha256(jarOf(target)));
                schedulers.global(() -> {
                    try {
                        if (start(sender, session)) result.complete(session);
                        else result.completeExceptionally(new IllegalStateException("Plugin đã tắt"));
                    } catch (RuntimeException e) {
                        fail(sender, "connect", e);
                        result.completeExceptionally(e);
                    }
                });
            } catch (Exception e) {
                connecting.remove(key);
                fail(sender, "connect", e);
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    public static Path jarOf(Plugin target) {
        try {
            return Path.of(target.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    /** null when the file cannot be read; the session is still usable. */
    public static String sha256(Path file) {
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }

    private boolean start(CommandSender sender, Session session) {
        String key = key(session.plugin());
        connecting.remove(key);
        if (closed || !session.target.isEnabled()) return false;
        context.start();
        if (!schedulers.folia()) {
            try {
                double mspt = Bukkit.getAverageTickTime(); // before anything is wrapped
                session.baselineMspt = mspt > 0 ? mspt : -1;
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.FINE, "MSPT unavailable", e); // the gate then reports INSUFFICIENT
            }
        }
        session.hooks = new ListenerHooks(session.target, (listener, error) -> {
            session.errors.add(error);
            pipeline.publish(new Entry.Failure(session.id, System.currentTimeMillis(), listener.name(), "",
                    cut(error.toString())));
        });
        sessions.put(key, session);
        knownIds.add(session.id);
        if (!context.packetsHooked()) {
            finding(session, "packet", "INSUFFICIENT", Lang.t("finding.packet-hook-unavailable.title"),
                    settings.packetEvents() ? Lang.t("finding.packet-hook-unavailable.detail")
                            : Lang.t("finding.packet-hook-disabled.detail"));
        }
        session.hooks.observer(new SessionObserver(this, session));
        session.hooks.wrap();
        captureLogs(session);
        for (VerificationAdapter adapter : settings.adapters()) {
            if (!adapter.appliesTo(session.target)) continue;
            try {
                session.handles.add(adapter.attach(plugin, session.target,
                        (player, name, check, vl, detail, source, cancelled) ->
                                record(session, player, name, check, vl, detail, source, cancelled, "", null)));
                session.adapterIds.add(adapter.id());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                plugin.getLogger().log(Level.WARNING, "Adapter " + adapter.id() + " unavailable", e);
                say(sender, NamedTextColor.YELLOW, "connect.adapter-failed", adapter.id());
            }
        }
        if (resync == null) resync = schedulers.globalRepeating(
                () -> sessions.values().forEach(s -> s.hooks.wrap()), 100L);
        if (sampling == null) sampling = schedulers.asyncRepeating(
                () -> sessions.values().forEach(s -> checkpoint(s, false)), SAMPLE_SECONDS);
        say(sender, NamedTextColor.GREEN, "connect.ok", session.plugin(), session.id, session.adapters());
        if (session.adapterIds.isEmpty()) say(sender, NamedTextColor.YELLOW, "connect.no-adapter");
        scan(sender, session.target, session);
        return true;
    }

    /**
     * The target's own JUL logger, plus the server logger filtered by the target's package (task and
     * command exceptions). Output written only through SLF4J or System.out is not captured.
     */
    private void captureLogs(Session session) {
        Handler own = session.errors.handler(null);
        Logger targetLogger = session.target.getLogger();
        targetLogger.addHandler(own);
        session.handles.add(() -> targetLogger.removeHandler(own));
        // many plugins announce a detection only in their log: a line naming a player under test counts
        Handler alerts = new Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getThrown() == null && record.getMessage() != null) {
                    observedText(session, record.getMessage(), ReactionType.ALERT_CHAT, "log");
                }
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        targetLogger.addHandler(alerts);
        session.handles.add(() -> targetLogger.removeHandler(alerts));
        String main = session.target.getClass().getName();
        int dot = main.lastIndexOf('.');
        if (dot > 0) {
            Handler server = session.errors.handler(main.substring(0, dot + 1));
            Logger root = Logger.getLogger("");
            root.addHandler(server);
            session.handles.add(() -> root.removeHandler(server));
        }
    }

    public void scan(CommandSender sender, Plugin target, Session session) {
        scan(sender, target, session, false);
    }

    public void scan(CommandSender sender, Plugin target, Session session, boolean deep) {
        schedulers.async(() -> {
            try {
                Path jar = jarOf(target);
                if (jar == null) throw new IOException("Không xác định được JAR");
                StaticScanner.Result result = StaticScanner.withRules(plugin.getDataFolder().toPath()).deep(deep).scan(jar);
                if (session != null) {
                    repository.saveScan(session.id, gson.toJson(result));
                    if (session.forcedProfile == null) session.profiles = result.capabilityHints();
                }
                say(sender, NamedTextColor.GRAY, "scan.risk", result.riskScore(),
                        result.capabilityHints().isEmpty() ? "-" : String.join(", ", result.capabilityHints()));
                say(sender, NamedTextColor.GRAY, "scan.result", target.getName(), result.summary());
                result.findings().stream().filter(f -> f.severity().equals("high")).limit(5).forEach(f ->
                        say(sender, NamedTextColor.YELLOW, "scan.finding", f.rule(), f.message()));
            } catch (Exception e) {
                fail(sender, "scan", e);
            }
        });
    }

    public Session find(String pluginName) { return sessions.get(key(pluginName)); }

    /** The session observing exactly this plugin instance, or null. Any thread. */
    public Session observing(Plugin source) {
        if (source == null || sessions.isEmpty()) return null;
        Session session = sessions.get(key(source.getName()));
        return session != null && session.target == source ? session : null;
    }

    public CompletableFuture<Void> disconnect(CommandSender sender, String pluginName) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        schedulers.global(() -> {
            Session session = sessions.remove(key(pluginName));
            if (session == null) {
                say(sender, NamedTextColor.RED, "session.none", pluginName);
                result.complete(null);
                return;
            }
            detach(session);
            stopIfIdle();
            schedulers.async(() -> {
                persist(session);
                say(sender, NamedTextColor.GREEN, "disconnect.ok", session.id);
                result.complete(null);
            });
        });
        return result;
    }

    private void detach(Session session) {
        session.hooks.unwrap();
        int left = session.hooks.installed();
        if (left > 0) plugin.getLogger().severe("Còn " + left + " proxy chưa gỡ của " + session.plugin());
        for (AutoCloseable handle : session.handles) {
            try {
                handle.close();
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Could not detach adapter", e);
            }
        }
        long now = System.currentTimeMillis();
        labels.forEach((id, label) -> pipeline.publish(trial(session, id, label, now)));
    }

    private void stopIfIdle() {
        if (!sessions.isEmpty()) return;
        if (resync != null) resync.cancel();
        if (sampling != null) sampling.cancel();
        resync = null;
        sampling = null;
        context.stop();
        underTest.clear();
    }

    private String statsJson(Session session) {
        List<ListenerStats.Snapshot> all = new ArrayList<>(session.hooks.snapshots());
        session.checkTimings.values().forEach(s -> all.add(s.snapshot()));
        return gson.toJson(all);
    }

    /** Off the tick threads. Writes interval percentiles, error groups and current statistics. */
    private void checkpoint(Session session, boolean last) {
        synchronized (session.sampler) {
            if (session.finished) return;
            session.finished = last;
            try {
                List<ListenerStats> live = new ArrayList<>(session.checkTimings.values());
                session.hooks.liveStats().forEach(live::add);
                repository.addPerfSamples(session.id, session.sampler.sample(live, System.currentTimeMillis()));
                repository.saveErrorGroups(session.id, session.errors.snapshot());
                repository.checkpoint(session.id, statsJson(session), pipeline.dropped(session.id),
                        pipeline.failed(session.id));
                double mspt = context.mspt();
                if (mspt > 0) {
                    session.msptSum += mspt;
                    session.msptSamples++;
                }
                repository.saveMeta(session.id, new Repository.Meta(String.join(",", session.profiles),
                        session.baselineMspt, session.msptSamples == 0 ? -1 : session.msptSum / session.msptSamples,
                        session.handlerTotal.snapshot().p99Nanos(), pipeline.coalesced()));
                if (last) repository.saveStats(session.id, statsJson(session), System.currentTimeMillis());
            } catch (java.sql.SQLException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not save session " + session.id, e);
            }
        }
    }

    private void persist(Session session) {
        pipeline.flush(5000);
        checkpoint(session, true);
    }

    private static Entry.Trial trial(Session session, UUID player, Label label, long end) {
        return new Entry.Trial(session.id, player.toString(), label.name(), label.label(),
                Math.max(label.start(), session.started), end, label.scenario(), label.round());
    }

    public Label labelOf(UUID player) { return labels.get(player); }

    /**
     * A bot leaving while a labelled trial is open invalidates that trial. It must not silently
     * disappear from the denominator and make the remaining measurements look complete.
     */
    public void botDisconnected(UUID player, String name, String reason) {
        disconnectLabel(player, name, reason, true);
    }

    /** PlayerQuitEvent may arrive before Mineflayer's socket "left" event. */
    public void playerDisconnected(UUID player, String name, String reason) {
        Label active = labels.get(player);
        boolean bot = active != null && active.scenario() != null
                && active.scenario().startsWith(Evaluator.BOT_PREFIX);
        disconnectLabel(player, name, reason, bot);
    }

    private void disconnectLabel(UUID player, String name, String reason, boolean bot) {
        Label active = labels.get(player);
        if (active != null) {
            String title = Lang.t(bot ? "finding.bot-disconnected.title" : "finding.player-disconnected.title");
            String detail = Lang.t(bot ? "finding.bot-disconnected.detail" : "finding.player-disconnected.detail",
                    name, active.label(), cut(reason));
            sessions.values().forEach(session -> finding(session, bot ? "bot" : "trial", "INSUFFICIENT",
                    title, detail));
        }
        discardLabel(player);
    }

    /** label == null closes the current window. */
    public void label(Player player, String label) {
        startLabel(player.getUniqueId(), player.getName(), label, "", 0);
    }

    public void startLabel(UUID player, String name, String label, String scenario, int round) {
        unlabel(player);
        if (label == null) return;
        labels.put(player, new Label(name, label, System.currentTimeMillis(), scenario, round));
        if (!label.equals(Evaluator.LEGIT)) stimulate(player, name, label);
    }

    /** Starts the latency clock for a behaviour that is about to happen (or just did). */
    public void stimulate(UUID player, String playerName, String stimulus) {
        long now = System.currentTimeMillis();
        underTest.put(player, playerName);
        sessions.values().forEach(s -> s.tracker.stimulate(player, stimulus, now, context.tick()));
    }

    public void unlabel(UUID player) {
        Label old = labels.remove(player);
        underTest.remove(player);
        sessions.values().forEach(s -> s.tracker.close(player));
        if (old == null) return;
        long now = System.currentTimeMillis();
        sessions.values().forEach(s -> pipeline.publish(trial(s, player, old, now)));
    }

    /** Drops an open window without recording a sample. */
    public void discardLabel(UUID player) {
        labels.remove(player);
        underTest.remove(player);
        sessions.values().forEach(s -> s.tracker.close(player));
    }

    /** From a server event: causal if the target's listener is running, otherwise only while a stimulus is open. */
    public void observed(ListenerHooks running, UUID player, String name, ReactionType type, String detail) {
        for (Session s : sessions.values()) {
            if (running == s.hooks) reaction(s, player, name, type, "causal", detail);
            else if (running == null && s.tracker.pending(player)) reaction(s, player, name, type, "inferred", detail);
        }
    }

    /** A log line, console command or chat message that may name a player under test. */
    public void observedText(String text, ReactionType type, String attribution) {
        sessions.values().forEach(s -> observedText(s, text, type, attribution));
    }

    private void observedText(Session session, String text, ReactionType type, String attribution) {
        underTest.forEach((id, name) -> {
            if (session.tracker.pending(id) && text.contains(name)) reaction(session, id, name, type, attribution, cut(text));
        });
    }

    /** Records one reaction with the packets and events that led to it. Any thread. */
    public void reaction(Session session, UUID player, String name, ReactionType type, String attribution,
                         String detail) {
        if (player == null || type == null) return;
        long now = System.currentTimeMillis();
        ReactionTracker.Measured m = session.tracker.react(player, type, now, context.tick());
        if (m == null) return;
        ContextTracker.Snapshot snapshot = context.snapshot(player);
        context.trace().add(player, context.tick(), "ACTION", type.name(), cut(detail));
        pipeline.publish(new Entry.Reaction(session.id, now, context.tick(), player.toString(),
                name != null ? name : snapshot != null ? snapshot.name() : player.toString(), type.name(),
                m.stimulus(), m.latencyMillis(), m.latencyTicks(), attribution, cut(detail),
                gson.toJson(context.trace().tail(player, 24))));
    }

    public void finding(Session session, String probe, String status, String title, String detail) {
        pipeline.publish(new Entry.Finding(session.id, System.currentTimeMillis(), probe, status, cut(title), cut(detail)));
    }

    public ReportExporter exporter() { return exporter; }

    public void apiFlag(Session session, Flag flag) {
        session.usesApi = true;
        record(session, flag.playerId(), null, cut(flag.check()), flag.vl(), cut(flag.detail()), "api", false,
                cut(flag.category()).toLowerCase(Locale.ROOT), flag.flagId() == null ? null : flag.flagId().toString());
    }

    public void apiAction(Session session, ActionTaken action) {
        session.usesApi = true;
        session.reportsActions = true;
        pipeline.publish(new Entry.Action(session.id, System.currentTimeMillis(), action.playerId().toString(),
                action.type().name(), cut(action.detail()),
                action.flagId() == null ? null : action.flagId().toString(), false));
        reaction(session, action.playerId(), null, switch (action.type()) {
            case CANCEL -> ReactionType.CANCEL_EVENT;
            case SETBACK -> ReactionType.SETBACK_TELEPORT;
            case KICK -> ReactionType.KICK;
            case BAN -> ReactionType.BAN;
        }, "reported", action.detail());
    }

    public void apiTiming(Session session, String check, long nanos) {
        ListenerStats stats = session.checkTimings.get(check);
        if (stats == null) {
            if (session.checkTimings.size() >= MAX_CHECKS) return;
            stats = session.checkTimings.computeIfAbsent(check,
                    k -> new ListenerStats("check:" + cut(k), "check", "API", false));
        }
        stats.record(nanos, false, false);
    }

    static String cut(String s) {
        if (s == null) return "";
        return s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) : s;
    }

    /** Called from any thread. Reads only cached state. */
    private void record(Session session, UUID player, String name, String check, double vl, String detail,
                        String source, boolean cancelled, String category, String flagId) {
        long now = System.currentTimeMillis();
        Settings s = settings;
        ContextTracker.Snapshot snapshot = context.snapshot(player);
        int ping = snapshot == null ? -1 : snapshot.ping();
        double tps = snapshot == null ? context.tps()
                : schedulers.folia() ? snapshot.regionTps() : context.tps();
        String reason = "";
        if (ping > s.pingThreshold()) reason = "ping " + ping;
        if (tps < s.tpsThreshold()) {
            reason += (reason.isEmpty() ? "" : ", ") + "tps " + Math.round(tps * 10) / 10.0;
        }
        String resolved = name != null && !name.isEmpty() ? name : snapshot != null ? snapshot.name() : player.toString();
        String state = snapshot == null ? "no-snapshot" : snapshot.state() + " " + context.packetInfo(player);
        session.flags.increment();
        session.lastFlag.put(player, now);
        pipeline.publish(new Entry.Evidence(session.id, now, context.tick(), player.toString(), resolved,
                check == null || check.isEmpty() ? "unknown" : check, Double.isFinite(vl) ? vl : -1,
                detail == null ? "" : detail, source, cancelled, ping, tps, context.mspt(), state,
                !reason.isEmpty(), reason, category, flagId));
    }

    /** Teleports and kicks right after a flag, only for AntiCheats that do not report actions. */
    public void inferAction(UUID player, String type, String detail) {
        long now = System.currentTimeMillis();
        for (Session s : sessions.values()) {
            Long flagged = s.lastFlag.get(player);
            if (s.reportsActions || flagged == null || now - flagged > ACTION_WINDOW) continue;
            pipeline.publish(new Entry.Action(s.id, now, player.toString(), type, detail, null, true));
        }
    }

    public CompletableFuture<List<Path>> export(CommandSender sender, String sessionId, Set<String> formats) {
        CompletableFuture<List<Path>> result = new CompletableFuture<>();
        schedulers.global(() -> {
            Session live = sessions.values().stream().filter(s -> s.id.equals(sessionId)).findFirst().orElse(null);
            List<Entry.Trial> open = new ArrayList<>();
            long now = System.currentTimeMillis();
            if (live != null) labels.forEach((id, label) -> open.add(trial(live, id, label, now)));
            schedulers.async(() -> {
                pipeline.flush(5000);
                if (live != null) checkpoint(live, false);
                try {
                    List<Path> files = exporter.export(sessionId, formats, null, open);
                    for (Path file : files) {
                        say(sender, NamedTextColor.GREEN, "export.ok", "reports/" + file.getFileName());
                    }
                    result.complete(files);
                    Settings s = settings;
                    if (s.webhookEnabled()) Webhook.send(s.webhookUrl(), exporter.summaryLine(sessionId),
                            plugin.getLogger());
                } catch (IllegalArgumentException e) {
                    say(sender, NamedTextColor.RED, "session.unknown", sessionId);
                    result.completeExceptionally(e);
                } catch (Exception e) {
                    fail(sender, "export", e);
                    result.completeExceptionally(e);
                }
            });
        });
        return result;
    }

    public void compare(CommandSender sender, String first, String second) {
        schedulers.async(() -> {
            try {
                pipeline.flush(5000);
                Comparator.Comparison c = Comparator.compare(exporter.summary(first), exporter.summary(second),
                        settings.thresholds());
                say(sender, color(c.verdict()), "compare.result", first, second, c.verdict().text());
                c.items().stream().filter(i -> i.verdict() != Comparator.Verdict.PASS).limit(15).forEach(i ->
                        say(sender, color(i.verdict()), "compare.item", i.verdict().text(), i.metric(), i.before(),
                                i.after(), i.note()));
            } catch (IllegalArgumentException e) {
                say(sender, NamedTextColor.RED, "session.unknown", e.getMessage());
            } catch (Exception e) {
                fail(sender, "compare", e);
            }
        });
    }

    private static NamedTextColor color(Comparator.Verdict v) {
        return switch (v) {
            case PASS -> NamedTextColor.GREEN;
            case WARN -> NamedTextColor.YELLOW;
            case FAIL -> NamedTextColor.RED;
            case INSUFFICIENT -> NamedTextColor.GRAY;
        };
    }

    public void list(CommandSender sender, int page, String pluginName) {
        schedulers.async(() -> {
            try {
                List<Repository.SessionRow> rows = repository.sessions(pluginName, (page - 1) * 10, 10);
                if (rows.isEmpty()) { say(sender, NamedTextColor.GRAY, "sessions.empty", page); return; }
                say(sender, NamedTextColor.AQUA, "sessions.header", page);
                for (var r : rows) {
                    say(sender, NamedTextColor.WHITE, "sessions.row", r.id(), r.plugin(), r.targetVersion() == null
                            ? "?" : r.targetVersion(), r.status());
                }
            } catch (Exception e) {
                fail(sender, "sessions", e);
            }
        });
    }

    public void info(CommandSender sender, String id) {
        schedulers.async(() -> {
            try {
                pipeline.flush(2000);
                Repository.SessionInfo i = repository.info(id);
                if (i == null) { say(sender, NamedTextColor.RED, "session.unknown", id); return; }
                var r = i.session();
                Session live = sessions.values().stream().filter(s -> s.id.equals(id)).findFirst().orElse(null);
                long dropped = live == null ? r.dropped() : pipeline.dropped(id);
                say(sender, NamedTextColor.AQUA, "info.head", r.id(), r.plugin(), r.targetVersion(), r.status());
                say(sender, NamedTextColor.WHITE, "info.time", time(r.started()), r.ended() == 0 ? "-" : time(r.ended()));
                say(sender, NamedTextColor.WHITE, "info.counts", i.flags(), i.trials(), i.perfSamples(), i.errorGroups(),
                        dropped, r.writeErrors());
                if (r.jarSha256() != null) say(sender, NamedTextColor.GRAY, "info.hash", r.jarSha256());
            } catch (Exception e) {
                fail(sender, "info", e);
            }
        });
    }

    private static String time(long millis) {
        return java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString().replace('T', ' ');
    }

    public void delete(CommandSender sender, String id, boolean confirmed) {
        if (sessions.values().stream().anyMatch(s -> s.id.equals(id))) {
            say(sender, NamedTextColor.RED, "delete.live");
            return;
        }
        if (!confirmed) { say(sender, NamedTextColor.YELLOW, "delete.confirm", id); return; }
        schedulers.async(() -> {
            try {
                boolean ok = repository.delete(id);
                knownIds.remove(id);
                say(sender, ok ? NamedTextColor.GREEN : NamedTextColor.RED, ok ? "delete.ok" : "session.unknown", id);
            } catch (Exception e) {
                fail(sender, "delete", e);
            }
        });
    }

    public void targetDisabled(Plugin target) {
        Session session = sessions.get(key(target.getName()));
        if (session == null || session.target != target) return;
        sessions.remove(key(target.getName()));
        detach(session);
        stopIfIdle();
        // During shutdown async tasks may never run.
        if (plugin.isEnabled() && !Bukkit.isStopping()) schedulers.async(() -> finishDisabled(session));
        else finishDisabled(session);
    }

    private void finishDisabled(Session session) {
        persist(session);
        try {
            repository.setStatus(session.id, "target_disabled");
        } catch (java.sql.SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Could not set status", e);
        }
    }

    /** onDisable: synchronous, because no new tasks can be scheduled. */
    public void shutdown() {
        closed = true;
        List<Session> open = sessions();
        sessions.clear();
        open.forEach(this::detach);
        stopIfIdle();
        open.forEach(this::persist);
        pipeline.close();
        try {
            repository.close();
        } catch (java.sql.SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Could not close database", e);
        }
    }
}
