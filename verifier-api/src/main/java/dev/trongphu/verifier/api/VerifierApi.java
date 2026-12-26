package dev.trongphu.verifier.api;

import org.bukkit.plugin.Plugin;

/**
 * API công khai cho AntiCheat, đăng ký qua {@code ServicesManager}.
 * Mọi phương thức gọi được từ bất kỳ luồng nào (kể cả netty), không chặn, không ném ngoại lệ
 * với tham số null hoặc sai. Khi không có phiên cho {@code source} thì trả về ngay.
 */
public interface VerifierApi {
    int VERSION = 1;

    int apiVersion();

    /** true khi đang có phiên theo dõi plugin này; dùng để bỏ qua việc dựng dữ liệu tốn kém. */
    boolean isObserving(Plugin antiCheat);

    void flag(Plugin source, Flag flag);

    /** Hành động THẬT đã thực hiện. Sau lần gọi đầu, phiên đó ngừng suy đoán theo teleport/kick. */
    void action(Plugin source, ActionTaken action);

    void checkTiming(Plugin source, String check, long nanos);
}
