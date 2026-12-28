## 3.1.0
- Đổi tên plugin hiển thị/JAR thành `AetherisVerifier`; chuyển dữ liệu cũ từ `plugins/PluginVerifier` an toàn, giữ `/verify`, `pluginverifier.*` và API package cũ.
- Kết luận bảo thủ: finding `INSUFFICIENT`, phiên chưa hoàn tất, thiếu packet capture, mẫu dưới ngưỡng và dữ liệu rớt không được xem là PASS.
- Chỉ đo thời gian listener mà không có probe chức năng/lượt nhãn hoàn chỉnh không được kết luận PASS; FPR/recall gates chuyển sang `INSUFFICIENT` khi thiếu mẫu, không suy ra FAIL từ mẫu nhỏ.
- Ngưỡng mẫu áp dụng riêng cho từng loại cheat và nhóm legit.
- Chỉ attribution `causal` và `reported` được tính vào latency/đáp ứng đã xác minh; `inferred` và log-only không được tính.
- Bot rời trong lượt gắn nhãn làm lượt đó bị loại và tạo finding `INSUFFICIENT`.
- Node bot trả bộ đếm movement packet bị rớt/đảo thứ tự; AntiCheat trial bị nhiễu mạng được loại khỏi mẫu và ghi `INSUFFICIENT`.
- Server-global/world/command-map access in bot/probe paths is routed through the global scheduler; block reads remain region-scheduled and player operations entity-scheduled.
- New reliability findings are localized in Vietnamese and English.
- GUI stress trả số thao tác đã thử, hoàn tất, lỗi và bỏ qua; thiếu thao tác không được PASS.
- Protection chỉ PASS khi không có thay đổi block và listener của plugin đích được quan sát huỷ đúng event; nếu không chứng minh được thao tác đã tới plugin thì trả `INSUFFICIENT`.
- CI kiểm tra Node.js 22 và build Java 21 một lần trên Paper API 1.21.4 (mốc thấp nhất), tạo duy nhất `AetherisVerifier-3.1.0.jar` dùng chung cho Paper/Purpur/Folia 1.21.4–1.21.11.
- Không đổi database `user_version` hoặc JSON `schemaVersion`; VerifierApi v1 và V3 giữ nguyên.

# Changelog

## 3.0.0
- Hồ sơ năng lực tự nhận diện (anticheat, combat, economy, protection, permission, gui) và bộ probe chạy bằng bot.
- Độ trễ phát hiện (ms/tick), phân loại phản ứng, chuỗi nhân quả packet → event → hành động → packet.
- Phát hiện handler huỷ event nhưng vẫn đổi trạng thái.
- `/verify connect --profile`, `scan --deep`, `bench`, `bot spawn|run|packet|grant|cmd|net|record|replay`, export `junit`.
- Pipeline chia shard, wait strategy, gộp lỗi lặp. SQLite `synchronous=NORMAL`.
- Database `user_version` 3 (tự sao lưu trước khi nâng cấp). JSON `schemaVersion` 3. CI gates.
- `VerifierApiV3.reaction(...)`; API v1 giữ nguyên.
- Extractor cấu hình: thêm `reasonPath`, `cancelSignals` (`event-hooks` cũ vẫn dùng được).

### Lưu ý khi nâng cấp
- Công cụ đọc JSON phải chấp nhận `schemaVersion: 3`.
- Database đã nâng lên 3 thì bản 2.0.0 không mở được: muốn quay lại hãy dùng file `verifier.db.v2-backup-*`.

## 2.0.0
- Phiên: `sessions`, `info`, `delete`, `reload`, `compare`, `gui`; dọn dữ liệu cũ; phiên gián đoạn; tiếng Việt và Anh.
- Quyền tách `view`, `control`, `delete`, `bot`.
- Database `user_version` 2: sao lưu `verifier.db.v1-backup-*` rồi nâng cấp trong một transaction.
- Module `verifier-api` cho AntiCheat.
- Kịch bản test với boss bar; F1, Wilson 95%, thời gian đến flag đầu.
- p50 và chuỗi p99 theo khoảng 10 giây; nhóm exception; SHA-256 JAR; ngưỡng PASS/WARN/FAIL.
- Báo cáo HTML mới, JSON `schemaVersion: 2`, CSV, Discord webhook.
- Quét tĩnh theo quy tắc YAML, có mức rủi ro.
- Bot giao thức (Mineflayer): autotest, suite, trình ghi, lịch chạy, JUnit XML.
- Gỡ một adapter cũ; khoá cấu hình của nó được bỏ qua.
- Cấu trúc Gradle nhiều module; JAR nằm ở `verifier-plugin/build/libs/`.

### Lưu ý khi nâng cấp
- Trường `p50Nanos` mới trong thống kê; phiên 1.0.0 hiện ô p50 trống.
- Công cụ đọc JSON nên kiểm `schemaVersion`.
