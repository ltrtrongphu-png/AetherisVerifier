package dev.trongphu.verifier.bot;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Line-delimited JSON over a loopback socket, protected by a random token per run. One client. */
public final class ControlServer implements AutoCloseable {
    private static final int MAX_LINE = 1 << 20;

    private final ServerSocket server;
    private final String token;
    private final Consumer<JsonObject> events;
    private final Map<Long, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private volatile Socket client;
    private volatile BufferedWriter out;
    private volatile boolean closed;

    public ControlServer(Consumer<JsonObject> events) throws IOException {
        this.events = events;
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        this.token = HexFormat.of().formatHex(random);
        this.server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Thread thread = new Thread(this::run, "AetherisVerifier-control");
        thread.setDaemon(true);
        thread.start();
    }

    public int port() { return server.getLocalPort(); }
    public String token() { return token; }
    public CompletableFuture<Void> ready() { return ready; }

    private void run() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                socket.setSoTimeout(10_000);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String hello = readLine(in);
                if (hello == null || !authentic(hello)) {
                    socket.close();
                    continue;
                }
                socket.setSoTimeout(0);
                client = socket;
                out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                ready.complete(null);
                for (String line; (line = readLine(in)) != null; ) dispatch(line);
                break; // the only client left
            } catch (IOException | RuntimeException e) {
                if (closed || client != null) break;
            }
        }
        fail("Mất kết nối với tiến trình bot");
    }

    private static String readLine(BufferedReader in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') return line.toString();
            if (line.length() >= MAX_LINE) throw new IOException("line too long");
            line.append((char) c);
        }
        return null;
    }

    private boolean authentic(String line) {
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                    o.get("token").getAsString().getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void dispatch(String line) {
        try {
            JsonObject message = JsonParser.parseString(line).getAsJsonObject();
            if (message.has("reply")) {
                var future = pending.remove(message.get("reply").getAsLong());
                if (future != null) future.complete(message);
            } else {
                events.accept(message);
            }
        } catch (RuntimeException e) {
            java.util.logging.Logger.getLogger("AetherisVerifier").warning("Bot gửi dữ liệu lỗi: " + e.getMessage());
        }
    }

    /** Completes with the reply; fails after the timeout or when the bot reports ok=false. */
    public CompletableFuture<JsonObject> request(JsonObject message, long timeoutMillis) {
        long id = ids.incrementAndGet();
        message.addProperty("id", id);
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            write(message);
        } catch (IOException e) {
            pending.remove(id);
            future.completeExceptionally(e);
        }
        return future.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .whenComplete((r, e) -> pending.remove(id))
                .thenApply(reply -> {
                    if (reply.has("ok") && !reply.get("ok").getAsBoolean()) {
                        throw new IllegalStateException(reply.has("error") ? reply.get("error").getAsString() : "bot error");
                    }
                    return reply;
                });
    }

    private synchronized void write(JsonObject message) throws IOException {
        BufferedWriter writer = out;
        if (writer == null || closed) throw new IOException("Tiến trình bot chưa kết nối");
        writer.write(message.toString());
        writer.write('\n');
        writer.flush();
    }

    private void fail(String reason) {
        out = null;
        ready.completeExceptionally(new IOException(reason));
        pending.values().forEach(f -> f.completeExceptionally(new IOException(reason)));
        pending.clear();
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
            if (client != null) client.close();
        } catch (IOException ignored) {
            // closing anyway
        }
        fail("Đã đóng");
    }
}
