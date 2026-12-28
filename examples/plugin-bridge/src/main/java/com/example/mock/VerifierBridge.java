package com.example.mock;

import dev.trongphu.verifier.api.ActionTaken;
import dev.trongphu.verifier.api.ActionType;
import dev.trongphu.verifier.api.Flag;
import dev.trongphu.verifier.api.VerifierApi;
import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.api.v3.VerifierApiV3;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

/**
 * Ví dụ giả lập, không gắn với plugin cụ thể nào. Đây là lớp DUY NHẤT được chạm tới API của AetherisVerifier,
 * và chỉ tạo khi AetherisVerifier đã bật:
 *
 *   if (getServer().getPluginManager().isPluginEnabled("AetherisVerifier")) bridge = VerifierBridge.create(this);
 */
public final class VerifierBridge {
    private final Plugin owner;
    private final VerifierApi api;

    private VerifierBridge(Plugin owner, VerifierApi api) {
        this.owner = owner;
        this.api = api;
    }

    public static VerifierBridge create(Plugin owner) {
        VerifierApi api = Bukkit.getServicesManager().load(VerifierApi.class);
        return api == null || api.apiVersion() < 1 ? null : new VerifierBridge(owner, api);
    }

    /** Gọi được từ mọi luồng. Trả về flagId để gắn với hành động. */
    public UUID flag(UUID player, String check, String category, double vl, String detail) {
        if (!api.isObserving(owner)) return null;
        UUID id = UUID.randomUUID();
        api.flag(owner, new Flag(id, player, check, category, vl, detail));
        return id;
    }

    public void blocked(UUID flagId, UUID player, String detail) {
        api.action(owner, new ActionTaken(flagId, player, ActionType.CANCEL, detail));
    }

    /** Phản ứng AetherisVerifier không tự thấy được, ví dụ lệnh console do plugin chạy. */
    public void ranCommand(UUID player, String command) {
        if (api instanceof VerifierApiV3 v3) v3.reaction(owner, player, ReactionType.COMMAND_EXEC, command);
    }
}
