package dev.trongphu.verifier;

import dev.trongphu.verifier.api.VerifierApi;
import dev.trongphu.verifier.api.VerifierApiImpl;
import dev.trongphu.verifier.bot.BotManager;
import dev.trongphu.verifier.bot.Recorder;
import dev.trongphu.verifier.bot.TestRunner;
import dev.trongphu.verifier.command.VerifyCommand;
import dev.trongphu.verifier.gui.Gui;
import dev.trongphu.verifier.scenario.ScenarioRunner;
import dev.trongphu.verifier.session.ConfigMerge;
import dev.trongphu.verifier.sched.Schedulers;
import dev.trongphu.verifier.session.ServerListener;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import dev.trongphu.verifier.storage.Repository;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Level;

public final class AetherisVerifierPlugin extends JavaPlugin {
    private Schedulers schedulers;
    private SessionManager manager;
    private ScenarioRunner scenarios;
    private TestRunner tests;

    @Override
    public void onEnable() {
        if (!migrateLegacyDataFolder()) return;
        Settings.Loaded loaded = loadSettings();
        if (loaded.settings() == null) {
            getLogger().severe(String.join("; ", loaded.errors()));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // At startup invalid keys fall back to their defaults; /verify reload is strict.
        loaded.errors().forEach(e -> getLogger().warning("config.yml: " + e + " (dùng mặc định)"));
        Settings settings = loaded.settings();
        Path data = getDataFolder().toPath();
        Lang.load(settings.language(), data.resolve("lang"));
        try {
            Files.createDirectories(data.resolve("suites"));
            if (!Files.exists(data.resolve("scenarios.yml"))) saveResource("scenarios.yml", false);
            Repository repository = new Repository(data.resolve("verifier.db"));
            schedulers = new Schedulers(this);
            manager = new SessionManager(this, schedulers, settings, repository);
        } catch (IOException | SQLException e) {
            getLogger().log(Level.SEVERE, "Cannot open database, disabling (the file is left untouched)", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        scenarios = new ScenarioRunner(manager);
        String problem = scenarios.load(data.resolve("scenarios.yml"));
        if (problem != null) getLogger().warning(problem);
        tests = new TestRunner(manager, new BotManager(manager));
        Recorder recorder = new Recorder();
        Gui gui = new Gui(this, manager, scenarios, tests);

        var events = getServer().getPluginManager();
        events.registerEvents(new ServerListener(manager), this);
        events.registerEvents(new dev.trongphu.verifier.probe.ReactionListener(manager), this);
        events.registerEvents(scenarios, this);
        events.registerEvents(recorder, this);
        events.registerEvents(gui, this);
        getServer().getServicesManager().register(VerifierApi.class, new VerifierApiImpl(manager), this,
                ServicePriority.Normal);

        VerifyCommand command = new VerifyCommand(this, manager, scenarios, tests, recorder, gui);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register(command.build(), "Kiểm chứng plugin", List.of()));
        manager.startup();
        schedulers.async(() -> tests.bots().cleanupLeftovers());
        schedulers.global(tests::startSchedules);
        schedulers.asyncRepeating(manager::cleanup, 86_400);
        getLogger().info("AetherisVerifier ready (" + (schedulers.folia() ? "Folia" : "Paper") + "). Không dùng /reload.");
    }

    /**
     * Preserve existing databases, configuration, recordings and bot setup when the plugin is renamed.
     * If both directories contain data, stop rather than silently choosing or overwriting a database.
     */
    private boolean migrateLegacyDataFolder() {
        Path current = getDataFolder().toPath();
        Path legacy = current.resolveSibling("PluginVerifier");
        try {
            if (LegacyDataMigration.migrate(legacy, current)) {
                getLogger().info("Đã chuyển dữ liệu cũ từ plugins/PluginVerifier sang plugins/AetherisVerifier.");
            }
            return true;
        } catch (IOException e) {
            getLogger().severe("AetherisVerifier không khởi động để bảo vệ dữ liệu. "
                    + "Hãy dừng server và hợp nhất thủ công hai thư mục; không dữ liệu nào bị ghi đè: "
                    + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return false;
        }
    }

    /**
     * Reads config.yml strictly, then adds keys that are new in this version without touching the
     * user's values. A broken file is never overwritten.
     */
    private Settings.Loaded loadSettings() {
        saveDefaultConfig();
        Path file = getDataFolder().toPath().resolve("config.yml");
        YamlConfiguration config = new YamlConfiguration();
        config.options().parseComments(true);
        try {
            config.load(file.toFile());
            try (var in = getResource("config.yml")) {
                var defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
                if (ConfigMerge.addMissing(config, defaults)) config.save(file.toFile());
            }
        } catch (IOException | InvalidConfigurationException e) {
            return new Settings.Loaded(null, List.of("config.yml không đọc được: " + e.getMessage()));
        }
        return Settings.load(config);
    }

    /** Returns the problems; an empty list means the new configuration is active. */
    public List<String> reloadSettings() {
        Settings.Loaded loaded = loadSettings();
        if (loaded.settings() == null || !loaded.errors().isEmpty()) return loaded.errors();
        String problem = scenarios.load(getDataFolder().toPath().resolve("scenarios.yml"));
        if (problem != null) return List.of(problem);
        Lang.load(loaded.settings().language(), getDataFolder().toPath().resolve("lang"));
        manager.apply(loaded.settings());
        return List.of();
    }

    @Override
    public void onDisable() {
        if (tests != null) tests.shutdown();
        if (scenarios != null) scenarios.shutdown();
        getServer().getServicesManager().unregisterAll(this);
        if (manager != null) manager.shutdown();
        if (schedulers != null) schedulers.cancelAll();
        manager = null;
    }
}
