# ⚠️ ONLY FOR ISOLATED TEST SERVERS ⚠️

**KHÔNG BAO GIỜ chép các file này lên server thật.** Chúng tắt xác thực tài khoản và các lớp chống flood.
Server test phải chỉ nghe `127.0.0.1`, không mở cổng, không sau proxy, không chứa dữ liệu người chơi thật.

| File | Chép vào | Tác dụng |
|---|---|---|
| `server.properties` | gốc server (gộp các khoá) | localhost, offline, đủ chỗ cho 100 bot |
| `bukkit.yml` | gốc server (gộp) | bỏ giãn cách kết nối |
| `config/paper-global.yml` | `config/` (gộp) | nới giới hạn packet và số người vào mỗi tick |

Gộp từng khoá vào file đang có, đừng ghi đè cả file. Đo hiệu năng xong nhớ rằng số liệu trên preset này
không phản ánh cấu hình production.
