package dev.trongphu.verifier.errors;

import dev.trongphu.verifier.storage.Repository.ErrorGroup;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

/** Groups the exceptions of one session by stack trace. Thread safe. */
public final class ErrorCollector {
    private static final int MAX_GROUPS = 500;
    private static final int MAX_STACK = 30;

    private static final class Group {
        final String type, message, stack;
        final long first;
        long count, last;

        Group(String type, String message, String stack, long now) {
            this.type = type;
            this.message = message;
            this.stack = stack;
            this.first = now;
        }
    }

    private final ConcurrentHashMap<String, Group> groups = new ConcurrentHashMap<>();
    // The same Throwable can arrive from the listener wrapper and again from a logger.
    private final Set<Integer> seen = ConcurrentHashMap.newKeySet();

    public void add(Throwable error) {
        if (error == null) return;
        Throwable root = error;
        for (int i = 0; i < 20 && root.getCause() != null && root.getCause() != root; i++) root = root.getCause();
        if (seen.size() > 4096) seen.clear();
        if (!seen.add(System.identityHashCode(root))) return;
        StringBuilder stack = new StringBuilder();
        StringBuilder key = new StringBuilder(root.getClass().getName());
        StackTraceElement[] frames = root.getStackTrace();
        for (int i = 0; i < Math.min(frames.length, MAX_STACK); i++) {
            stack.append("  at ").append(frames[i]).append('\n');
            // Line numbers are left out of the key so that a new build still matches the old group.
            key.append('|').append(frames[i].getClassName()).append('#').append(frames[i].getMethodName());
        }
        record(key.toString(), root.getClass().getName(), String.valueOf(root.getMessage()), stack.toString());
    }

    /** A SEVERE log line without a Throwable; numbers are masked so similar lines group together. */
    public void addMessage(String message) {
        String masked = message.replaceAll("\\d+", "#");
        record("log|" + masked, "log", message, "");
    }

    private void record(String key, String type, String message, String stack) {
        String fingerprint = fingerprint(key);
        if (groups.size() >= MAX_GROUPS && !groups.containsKey(fingerprint)) return;
        long now = System.currentTimeMillis();
        Group group = groups.computeIfAbsent(fingerprint, k -> new Group(type, cut(message), stack, now));
        synchronized (group) {
            group.count++;
            group.last = now;
        }
    }

    private static String cut(String s) { return s.length() > 500 ? s.substring(0, 500) : s; }

    static String fingerprint(String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<ErrorGroup> snapshot() {
        return groups.entrySet().stream().map(e -> {
            Group g = e.getValue();
            synchronized (g) {
                return new ErrorGroup(e.getKey(), g.type, g.message, g.stack, g.count, g.first, g.last);
            }
        }).toList();
    }

    public long total() { return snapshot().stream().mapToLong(ErrorGroup::count).sum(); }

    /**
     * JUL handler. packagePrefix == null accepts everything (the target's own logger); otherwise only
     * throwables with a frame in that package (used on the server logger).
     */
    public Handler handler(String packagePrefix) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                Throwable thrown = record.getThrown();
                if (packagePrefix != null) {
                    if (thrown != null && fromPackage(thrown, packagePrefix)) add(thrown);
                } else if (thrown != null) {
                    add(thrown);
                } else if (record.getLevel().intValue() >= java.util.logging.Level.SEVERE.intValue()) {
                    addMessage(String.valueOf(record.getMessage()));
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }

    static boolean fromPackage(Throwable error, String prefix) {
        int depth = 0;
        for (Throwable t = error; t != null && depth < 20; t = t.getCause(), depth++) {
            for (StackTraceElement frame : t.getStackTrace()) {
                if (frame.getClassName().startsWith(prefix)) return true;
            }
        }
        return false;
    }
}
