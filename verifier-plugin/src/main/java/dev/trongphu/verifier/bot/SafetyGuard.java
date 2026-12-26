package dev.trongphu.verifier.bot;

import java.util.ArrayList;
import java.util.List;

/** Bots only run on a throw-away server that listens on loopback. Every condition must hold. */
public final class SafetyGuard {
    private SafetyGuard() {}

    public static List<String> check(boolean enabled, boolean testServer, String serverIp, boolean onlineMode) {
        List<String> problems = new ArrayList<>();
        if (!enabled) problems.add("bots.enabled phải là true");
        if (!testServer) problems.add("bots.test-server phải là true (xác nhận đây là server test)");
        if (!"127.0.0.1".equals(serverIp)) problems.add("server.properties: server-ip phải là 127.0.0.1");
        if (onlineMode) problems.add("server.properties: online-mode phải là false (chỉ cho phép khi nghe localhost)");
        return problems;
    }
}
