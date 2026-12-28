package dev.trongphu.verifier.report;

import com.google.gson.Gson;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.logging.Logger;

/** Discord webhook. Own daemon thread, limited retries. The URL is a secret and is never logged. */
public final class Webhook {
    private static final int ATTEMPTS = 3;

    private Webhook() {}

    public static Thread send(String url, String content, Logger logger) {
        Thread thread = new Thread(() -> post(url, content, logger, 2000), "AetherisVerifier-webhook");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    static boolean post(String url, String content, Logger logger, long backoffMillis) {
        String body = new Gson().toJson(Map.of(
                "content", content.length() > 1900 ? content.substring(0, 1900) : content,
                "allowed_mentions", Map.of("parse", java.util.List.of())));
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
                String problem;
                try {
                    int code = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode();
                    if (code / 100 == 2) return true;
                    problem = "HTTP " + code;
                } catch (java.io.IOException e) {
                    problem = e.getClass().getSimpleName();
                } catch (IllegalArgumentException e) {
                    logger.warning("Webhook: URL không hợp lệ");
                    return false;
                }
                logger.warning("Webhook lần " + attempt + "/" + ATTEMPTS + " lỗi: " + problem);
                if (attempt < ATTEMPTS) Thread.sleep(backoffMillis * attempt);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }
}
