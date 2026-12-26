package dev.trongphu.verifier.storage;

import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.model.Entry.Action;
import dev.trongphu.verifier.model.Entry.Evidence;
import dev.trongphu.verifier.model.Entry.Failure;
import dev.trongphu.verifier.model.Entry.Finding;
import dev.trongphu.verifier.model.Entry.Reaction;
import dev.trongphu.verifier.model.Entry.Trial;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** SQLite (WAL). One connection guarded by the object monitor; never used from a tick thread while running. */
public final class Repository implements AutoCloseable {
    private final Connection connection;

    private final Path file;

    public record SessionRow(String id, String plugin, long started, long ended, String scanJson, String statsJson,
                             String targetVersion, String jarSha256, String status, long dropped, long writeErrors) {}

    public record SessionInfo(SessionRow session, long flags, long trials, long errorGroups, long perfSamples) {}

    public record PerfSample(long time, String listener, String event, long calls, long p50, long p95, long p99) {}

    public record ErrorGroup(String fingerprint, String type, String message, String stack, long count,
                             long firstSeen, long lastSeen) {}

    /** MSPT values are -1 when unknown (Folia has no server-wide MSPT). */
    public record Meta(String profiles, double baselineMspt, double meanMspt, long handlerP99Nanos, long coalesced) {}

    private static final String SESSION_COLUMNS = "id, plugin, started, ended, scan, stats, target_version,"
            + " jar_sha256, status, dropped, write_errors";

    public Repository(Path file) throws SQLException {
        this.file = file;
        this.connection = Database.open(file);
    }

    public synchronized void createSession(String id, String plugin, long started) throws SQLException {
        createSession(id, plugin, started, null, null);
    }

    public synchronized void createSession(String id, String plugin, long started, String version, String sha256)
            throws SQLException {
        update("INSERT INTO session(id, plugin, started, target_version, jar_sha256, status) VALUES(?,?,?,?,?,'running')",
                id, plugin, started, version, sha256);
    }

    public synchronized void saveScan(String id, String json) throws SQLException {
        update("UPDATE session SET scan=? WHERE id=?", json, id);
    }

    public synchronized void saveStats(String id, String json, long ended) throws SQLException {
        update("UPDATE session SET stats=?, ended=?, status='completed' WHERE id=?", json, ended, id);
    }

    /** Periodic checkpoint so a killed server still leaves usable data. */
    public synchronized void checkpoint(String id, String statsJson, long dropped, long writeErrors) throws SQLException {
        update("UPDATE session SET stats=?, dropped=?, write_errors=? WHERE id=?", statsJson, dropped, writeErrors, id);
    }

    public synchronized void setStatus(String id, String status) throws SQLException {
        update("UPDATE session SET status=? WHERE id=?", status, id);
    }

    /** Sessions still open at startup were cut off by a crash or kill. */
    public synchronized int markInterrupted() throws SQLException {
        return update("UPDATE session SET status='interrupted' WHERE ended=0");
    }

    public synchronized void write(List<Entry> batch) throws SQLException {
        connection.setAutoCommit(false);
        try {
            for (Entry entry : batch) {
                switch (entry) {
                    case Reaction r -> {
                        update("INSERT INTO reaction(session,time,tick,player_id,player_name,type,stimulus,latency_ms,"
                                        + "latency_ticks,attribution,detail,chain) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                                r.sessionId(), r.time(), r.tick(), r.playerId(), r.playerName(), r.type(), r.stimulus(),
                                r.latencyMillis(), r.latencyTicks(), r.attribution(), r.detail(), r.chain());
                    }
                    case Finding f -> update("INSERT INTO finding(session,time,probe,status,title,detail)"
                                    + " VALUES(?,?,?,?,?,?)",
                            f.sessionId(), f.time(), f.probe(), f.status(), f.title(), f.detail());
                    case Evidence e -> update("INSERT INTO evidence(session,time,tick,player_id,player_name,check_name,"
                                    + "vl,detail,source,cancelled,ping,tps,mspt,context,suspect,reason,category,flag_id)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            e.sessionId(), e.time(), e.tick(), e.playerId(), e.playerName(), e.check(), e.vl(),
                            e.detail(), e.source(), e.cancelled() ? 1 : 0, e.ping(), e.tps(), e.mspt(),
                            e.context(), e.suspectFalsePositive() ? 1 : 0, e.suspectReason(), e.category(), e.flagId());
                    case Action a -> update("INSERT INTO action(session,time,player_id,type,detail,flag_id,inferred)"
                                    + " VALUES(?,?,?,?,?,?,?)",
                            a.sessionId(), a.time(), a.playerId(), a.type(), a.detail(), a.flagId(), a.inferred() ? 1 : 0);
                    case Trial t -> update("INSERT INTO trial(session,player_id,player_name,label,started,ended,scenario,round)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                            t.sessionId(), t.playerId(), t.playerName(), t.label(), t.start(), t.end(), t.scenario(), t.round());
                    case Failure f -> update("INSERT INTO failure(session,time,listener,event,error) VALUES(?,?,?,?,?)",
                            f.sessionId(), f.time(), f.listener(), f.event(), f.error());
                }
            }
            // once per player and batch, not once per row
            java.util.Map<String, Object[]> names = new java.util.HashMap<>();
            for (Entry entry : batch) {
                if (entry instanceof Evidence e) names.put(e.playerId(), new Object[] {e.playerName(), e.time()});
                if (entry instanceof Trial t) names.put(t.playerId(), new Object[] {t.playerName(), t.end()});
                if (entry instanceof Reaction r) names.put(r.playerId(), new Object[] {r.playerName(), r.time()});
            }
            for (var n : names.entrySet()) {
                rememberPlayer(n.getKey(), (String) n.getValue()[0], (Long) n.getValue()[1]);
            }
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void rememberPlayer(String uuid, String name, long seen) throws SQLException {
        if (uuid == null || name == null || name.isEmpty() || name.equals(uuid)) return;
        update("INSERT INTO player(uuid,last_name,seen) VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET"
                + " last_name=excluded.last_name, seen=excluded.seen", uuid, name, seen);
    }

    public synchronized String lastName(String uuid) throws SQLException {
        List<String> names = query("SELECT last_name FROM player WHERE uuid=?", r -> r.getString(1), uuid);
        return names.isEmpty() ? null : names.getFirst();
    }

    public synchronized List<Reaction> reactions(String id) throws SQLException {
        return query("SELECT session,time,tick,player_id,player_name,type,stimulus,latency_ms,latency_ticks,"
                + "attribution,detail,chain FROM reaction WHERE session=? ORDER BY time LIMIT 5000",
                r -> new Reaction(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4), r.getString(5),
                        r.getString(6), r.getString(7), r.getLong(8), r.getLong(9), r.getString(10), r.getString(11),
                        r.getString(12)), id);
    }

    public synchronized List<Finding> findings(String id) throws SQLException {
        return query("SELECT session,time,probe,status,title,detail FROM finding WHERE session=? ORDER BY time",
                r -> new Finding(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5),
                        r.getString(6)), id);
    }

    public synchronized void saveMeta(String id, Meta m) throws SQLException {
        update("INSERT OR REPLACE INTO session_meta(session,profiles,baseline_mspt,mean_mspt,handler_p99,coalesced)"
                + " VALUES(?,?,?,?,?,?)", id, m.profiles(), m.baselineMspt(), m.meanMspt(), m.handlerP99Nanos(),
                m.coalesced());
    }

    public synchronized Meta meta(String id) throws SQLException {
        List<Meta> rows = query("SELECT profiles,baseline_mspt,mean_mspt,handler_p99,coalesced FROM session_meta"
                + " WHERE session=?", r -> new Meta(r.getString(1), r.getDouble(2), r.getDouble(3), r.getLong(4),
                r.getLong(5)), id);
        return rows.isEmpty() ? new Meta("", -1, -1, 0, 0) : rows.getFirst();
    }

    public synchronized void addPerfSamples(String id, List<PerfSample> samples) throws SQLException {
        for (PerfSample p : samples) {
            update("INSERT INTO perf_sample(session,time,listener,event,calls,p50,p95,p99) VALUES(?,?,?,?,?,?,?,?)",
                    id, p.time(), p.listener(), p.event(), p.calls(), p.p50(), p.p95(), p.p99());
        }
    }

    public synchronized void saveErrorGroups(String id, List<ErrorGroup> groups) throws SQLException {
        for (ErrorGroup g : groups) {
            update("INSERT OR REPLACE INTO error_group(session,fingerprint,type,message,stack,count,first_seen,last_seen)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                    id, g.fingerprint(), g.type(), g.message(), g.stack(), g.count(), g.firstSeen(), g.lastSeen());
        }
    }

    public synchronized List<PerfSample> perfSamples(String id) throws SQLException {
        return query("SELECT time,listener,event,calls,p50,p95,p99 FROM perf_sample WHERE session=? ORDER BY time",
                r -> new PerfSample(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5),
                        r.getLong(6), r.getLong(7)), id);
    }

    public synchronized List<ErrorGroup> errorGroups(String id) throws SQLException {
        return query("SELECT fingerprint,type,message,stack,count,first_seen,last_seen FROM error_group"
                        + " WHERE session=? ORDER BY count DESC",
                r -> new ErrorGroup(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5),
                        r.getLong(6), r.getLong(7)), id);
    }

    private static SessionRow row(ResultSet r) throws SQLException {
        return new SessionRow(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getString(5),
                r.getString(6), r.getString(7), r.getString(8), r.getString(9), r.getLong(10), r.getLong(11));
    }

    public synchronized SessionRow session(String id) throws SQLException {
        List<SessionRow> rows = query("SELECT " + SESSION_COLUMNS + " FROM session WHERE id=?", Repository::row, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** Newest first. plugin == null lists everything. */
    public synchronized List<SessionRow> sessions(String plugin, int offset, int limit) throws SQLException {
        return query("SELECT " + SESSION_COLUMNS + " FROM session WHERE (? IS NULL OR lower(plugin)=lower(?))"
                + " ORDER BY started DESC, id DESC LIMIT ? OFFSET ?", Repository::row, plugin, plugin, limit, offset);
    }

    public synchronized List<String> sessionIds() throws SQLException {
        return query("SELECT id FROM session ORDER BY started DESC LIMIT 500", r -> r.getString(1));
    }

    public synchronized SessionInfo info(String id) throws SQLException {
        SessionRow session = session(id);
        if (session == null) return null;
        return new SessionInfo(session, count("evidence", id), count("trial", id), count("error_group", id),
                count("perf_sample", id));
    }

    private long count(String table, String id) throws SQLException {
        return query("SELECT COUNT(*) FROM " + table + " WHERE session=?", r -> r.getLong(1), id).getFirst();
    }

    public synchronized boolean delete(String id) throws SQLException {
        return update("DELETE FROM session WHERE id=?", id) > 0;
    }

    /**
     * Retention: drops finished sessions older than maxAgeMillis, then the oldest ones while the
     * database is larger than maxBytes. A limit <= 0 is disabled. Returns the number of sessions removed.
     */
    public synchronized int cleanup(long maxAgeMillis, long maxBytes, long now) throws SQLException {
        int removed = 0;
        if (maxAgeMillis > 0) {
            removed += update("DELETE FROM session WHERE status<>'running' AND started<?", now - maxAgeMillis);
        }
        boolean vacuum = removed > 0;
        while (maxBytes > 0 && usedBytes() > maxBytes) {
            int n = update("DELETE FROM session WHERE id=(SELECT id FROM session WHERE status<>'running'"
                    + " ORDER BY started LIMIT 1)");
            if (n == 0) break;
            removed += n;
            vacuum = true;
        }
        if (vacuum) update("VACUUM");
        return removed;
    }

    private long usedBytes() throws SQLException {
        long pages = query("PRAGMA page_count", r -> r.getLong(1)).getFirst();
        long free = query("PRAGMA freelist_count", r -> r.getLong(1)).getFirst();
        long size = query("PRAGMA page_size", r -> r.getLong(1)).getFirst();
        return (pages - free) * size;
    }

    public Path file() { return file; }

    public synchronized List<Evidence> evidence(String id) throws SQLException {
        return query("SELECT session,time,tick,player_id,player_name,check_name,vl,detail,source,cancelled,ping,tps,"
                + "mspt,context,suspect,reason,category,flag_id FROM evidence WHERE session=? ORDER BY time",
                r -> new Evidence(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4), r.getString(5),
                        r.getString(6), r.getDouble(7), r.getString(8), r.getString(9), r.getInt(10) == 1,
                        r.getInt(11), r.getDouble(12), r.getDouble(13), r.getString(14), r.getInt(15) == 1,
                        r.getString(16), r.getString(17), r.getString(18)), id);
    }

    public synchronized List<Action> actions(String id) throws SQLException {
        return query("SELECT session,time,player_id,type,detail,flag_id,inferred FROM action WHERE session=? ORDER BY time",
                r -> new Action(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5),
                        r.getString(6), r.getInt(7) == 1), id);
    }

    public synchronized List<Trial> trials(String id) throws SQLException {
        return query("SELECT session,player_id,player_name,label,started,ended,scenario,round FROM trial"
                + " WHERE session=? ORDER BY started", r -> new Trial(r.getString(1), r.getString(2), r.getString(3),
                r.getString(4), r.getLong(5), r.getLong(6), r.getString(7), r.getInt(8)), id);
    }

    public synchronized List<Failure> failures(String id) throws SQLException {
        return query("SELECT session,time,listener,event,error FROM failure WHERE session=? ORDER BY time LIMIT 500",
                r -> new Failure(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5)), id);
    }

    private interface Mapper<T> { T map(ResultSet rows) throws SQLException; }

    private <T> List<T> query(String sql, Mapper<T> mapper, Object... args) throws SQLException {
        try (PreparedStatement statement = prepare(sql, args); ResultSet rows = statement.executeQuery()) {
            List<T> out = new ArrayList<>();
            while (rows.next()) out.add(mapper.map(rows));
            return out;
        }
    }

    private int update(String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = prepare(sql, args)) {
            return statement.executeUpdate();
        }
    }

    private PreparedStatement prepare(String sql, Object... args) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        return statement;
    }

    @Override
    public synchronized void close() throws SQLException {
        connection.close();
    }
}
