package dev.trongphu.verifier.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Opens the SQLite file and upgrades it. Version is kept in PRAGMA user_version. */
final class Database {
    static final int VERSION = 3;

    private Database() {}

    static Connection open(Path file) throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite driver not found", e);
        }
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try {
            try (Statement s = connection.createStatement()) {
                s.execute("PRAGMA busy_timeout=5000");
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA foreign_keys=ON");
            }
            migrate(connection, file);
            return connection;
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
    }

    private static int pragmaVersion(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA user_version")) {
            return r.next() ? r.getInt(1) : 0;
        }
    }

    private static boolean hasTable(Connection c, String name) throws SQLException {
        try (var s = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            s.setString(1, name);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    private static void migrate(Connection c, Path file) throws SQLException {
        int version = pragmaVersion(c);
        if (version == VERSION) return;
        if (version > VERSION) {
            throw new SQLException("Database version " + version + " is newer than this plugin supports (" + VERSION + ")");
        }
        boolean legacy = version == 0 && hasTable(c, "session");
        // any existing data is copied aside before the schema changes
        if (legacy || version > 0) backup(c, file, legacy ? 1 : version);
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            if (version < 2) schema2(s);
            schema3(s);
            s.execute("PRAGMA user_version=" + VERSION);
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private static void schema2(Statement s) throws SQLException {
        // 1.0.0 schema (no-op on an existing database)
        s.execute("CREATE TABLE IF NOT EXISTS session(id TEXT PRIMARY KEY, plugin TEXT NOT NULL,"
                + " started INTEGER NOT NULL, ended INTEGER NOT NULL DEFAULT 0, scan TEXT, stats TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS evidence(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, tick INTEGER, player_id TEXT, player_name TEXT, check_name TEXT, vl REAL,"
                + " detail TEXT, source TEXT, cancelled INTEGER, ping INTEGER, tps REAL, mspt REAL,"
                + " context TEXT, suspect INTEGER, reason TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS action(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, player_id TEXT, type TEXT, detail TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS trial(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " player_id TEXT, player_name TEXT, label TEXT, started INTEGER, ended INTEGER)");
        s.execute("CREATE TABLE IF NOT EXISTS failure(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, listener TEXT, event TEXT, error TEXT)");
        s.execute("CREATE INDEX IF NOT EXISTS evidence_session ON evidence(session, time)");
        // 2.0.0
        for (String column : new String[] {"target_version TEXT", "jar_sha256 TEXT",
                "status TEXT NOT NULL DEFAULT 'completed'", "dropped INTEGER NOT NULL DEFAULT 0",
                "write_errors INTEGER NOT NULL DEFAULT 0"}) {
            s.execute("ALTER TABLE session ADD COLUMN " + column);
        }
        s.execute("ALTER TABLE evidence ADD COLUMN category TEXT NOT NULL DEFAULT ''");
        s.execute("ALTER TABLE evidence ADD COLUMN flag_id TEXT");
        s.execute("ALTER TABLE action ADD COLUMN flag_id TEXT");
        s.execute("ALTER TABLE action ADD COLUMN inferred INTEGER NOT NULL DEFAULT 1");
        s.execute("ALTER TABLE trial ADD COLUMN scenario TEXT NOT NULL DEFAULT ''");
        s.execute("ALTER TABLE trial ADD COLUMN round INTEGER NOT NULL DEFAULT 0");
        s.execute("CREATE TABLE perf_sample(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, listener TEXT, event TEXT, calls INTEGER, p50 INTEGER, p95 INTEGER, p99 INTEGER)");
        s.execute("CREATE TABLE error_group(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " fingerprint TEXT, type TEXT, message TEXT, stack TEXT, count INTEGER,"
                + " first_seen INTEGER, last_seen INTEGER, PRIMARY KEY(session, fingerprint))");
        s.execute("CREATE INDEX perf_session ON perf_sample(session, time)");
    }

    private static void schema3(Statement s) throws SQLException {
        s.execute("CREATE TABLE reaction(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, tick INTEGER, player_id TEXT, player_name TEXT, type TEXT, stimulus TEXT,"
                + " latency_ms INTEGER, latency_ticks INTEGER, attribution TEXT, detail TEXT, chain TEXT)");
        s.execute("CREATE TABLE finding(session TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,"
                + " time INTEGER, probe TEXT, status TEXT, title TEXT, detail TEXT)");
        s.execute("CREATE TABLE player(uuid TEXT PRIMARY KEY, last_name TEXT NOT NULL, seen INTEGER NOT NULL)");
        s.execute("CREATE TABLE session_meta(session TEXT PRIMARY KEY REFERENCES session(id) ON DELETE CASCADE,"
                + " profiles TEXT, baseline_mspt REAL, mean_mspt REAL, handler_p99 INTEGER, coalesced INTEGER)");
        s.execute("CREATE INDEX reaction_session ON reaction(session, time)");
        s.execute("CREATE INDEX finding_session ON finding(session, time)");
    }

    /** VACUUM INTO produces a consistent copy even with a WAL file present. */
    private static void backup(Connection c, Path file, int from) throws SQLException {
        Path target = file.resolveSibling(file.getFileName() + ".v" + from + "-backup-" + System.currentTimeMillis());
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            throw new SQLException("Cannot prepare backup " + target, e);
        }
        try (var s = c.prepareStatement("VACUUM INTO ?")) {
            s.setString(1, target.toAbsolutePath().toString());
            s.execute();
        }
    }
}
