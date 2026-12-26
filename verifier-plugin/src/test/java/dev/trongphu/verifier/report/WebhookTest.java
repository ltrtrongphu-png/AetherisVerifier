package dev.trongphu.verifier.report;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class WebhookTest {
    @Test
    void retriesThenGivesUpWithoutLoggingTheUrl() throws Exception {
        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            bodies.add(new String(x.getRequestBody().readAllBytes()));
            x.sendResponseHeaders(bodies.size() < 3 ? 500 : 204, -1);
            x.close();
        });
        server.start();
        List<String> logs = new ArrayList<>();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { logs.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/SECRET";
        try {
            assertTrue(Webhook.post(url, "hi @everyone", logger, 1));
            assertEquals(3, bodies.size());
            assertTrue(bodies.getFirst().contains("\"parse\":[]"), "mentions disabled");
        } finally {
            server.stop(0);
        }
        assertFalse(Webhook.post(url, "hi", logger, 1));
        assertTrue(logs.stream().noneMatch(l -> l.contains("SECRET")));
    }
}
