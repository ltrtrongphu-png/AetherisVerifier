# Kiểm thử thủ công (làm trên bản sao server test)

## Paper 1.21.4–1.21.11 (dùng cùng một JAR) và Folia (chạy riêng từng môi trường)
1. Sao lưu `plugins/AetherisVerifier/`. Khởi động với database 1.0.0: console không lỗi, có file `v1-backup`,
   `config.yml` có khoá mới và giá trị cũ giữ nguyên.
2. `connect` một plugin, dùng tính năng của nó (phải chạy như cũ), `status`, `disconnect`, kết nối lại.
3. Tắt plugin đích giữa phiên (phiên có trạng thái `target_disabled`). Tắt server khi phiên đang mở.
4. Kill tiến trình server khi phiên đang mở, bật lại: phiên có trạng thái `interrupted`.
5. `sessions`, `info`, `delete` (không xoá được phiên đang chạy), `reload` với một khoá config sai.
6. `test fly-basic <player>`: boss bar, nhãn tự đóng; chết, đổi world, thoát giữa lượt thì lượt bị loại.
7. Hai người test cùng lúc, hai AntiCheat cùng kết nối.
8. `gui`: thử click, kéo, shift-click, phím số, phím F: không lấy được vật phẩm.
9. `export <id> all`, mở HTML khi không có mạng; `compare` hai phiên giống nhau không được báo hồi quy.

## Đổi tên AetherisVerifier
1. Với bản cũ, bảo đảm dữ liệu nằm trong `plugins/PluginVerifier/`, tắt server hoàn toàn rồi thay JAR.
2. Khởi động bản mới: thư mục cũ phải được chuyển nguyên vẹn sang `plugins/AetherisVerifier/`; kiểm tra `verifier.db`, `config.yml`, `scenarios.yml`, `lang/`, `suites/` và `bots/`.
3. Tạo tình huống cả hai thư mục đều có dữ liệu: plugin phải tự dừng và giữ nguyên cả hai, không ghi đè database.
4. Xác nhận `/verify`, `pluginverifier.admin` và các permission con vẫn hoạt động.

## Bot
10. Để `server-ip` trống: lệnh bot phải bị từ chối.
11. `npm ci` trong `plugins/AetherisVerifier/bots`, `bot spawn 1`, `bot do`, `bot stop all`: không còn tiến trình
    `node`, không còn thư mục `verifier_test_*` (Paper).
12. `autotest <plugin mẫu cài sẵn lỗi> fuzz` phải FAIL; chạy lại cùng seed cho cùng danh sách bước.
13. `autotest <AntiCheat> anticheat`; thử `stop-below-tps: 19.9` để thấy tự dừng.
14. `suite run`, `record start/stop`, `bots.schedule`, `bots.on-jar-change`.
14a. Chạy AntiCheat một lượt không loss, sau đó `bot net <nhóm> 200 20 2 --reorder` và chạy lại: lượt bị rớt/đảo thứ tự packet phải có finding `INSUFFICIENT` và không tăng confusion-matrix sample.
15. Kill server khi bot đang chạy: tiến trình node tự thoát; lần bật sau world test cũ bị xoá.

## Đo chi phí
16. `/spark profiler` trước và sau `connect`.

## 3.1.0: ma trận kiểm chứng trên server thật (chưa chạy, cần chạy riêng từng môi trường)
### CI hiện tự động hoá được gì
- Node.js 22: `npm ci` + `npm test` (preset/schema packet và logic bot thuần).
- Java 21: `./gradlew clean build` một lần với Paper API 1.21.4 (mốc thấp nhất), chỉ tạo một JAR cho toàn dải 1.21.4–1.21.11.
- Đây **không** phải server runtime test. Kể cả khi CI xanh, A–L bên dưới vẫn chưa được xác nhận trên Paper/Folia thật.
- Session test dùng server giả; không ghi chúng thành bằng chứng khởi động plugin thật.
- Code path đã được rà để truy cập world/command map qua global scheduler, block qua region scheduler và player qua entity scheduler; vẫn cần chạy Folia thật để xác minh runtime.
- Probe protection chỉ PASS khi block không đổi và listener của plugin đích đã huỷ event (break/place/bucket/explosion); không có event xác nhận thì `INSUFFICIENT`, không PASS.
- JUnit/XML và logic gate có unit test, nhưng lệnh `/verify bench` vẫn cần dữ liệu từ phiên server thật.

### Điều kiện an toàn trước khi chạy server
- Chỉ dùng bản sao server mới, bind test server vào `127.0.0.1`, `online-mode=false`.
- Server JAR và thao tác chấp nhận EULA do người vận hành tự cung cấp/thực hiện. Không tự tải JAR hoặc tự chấp nhận EULA.
- Không đưa bot/OP test lên server thật; giữ nguyên blocklist và giới hạn loopback.

Dùng `test-server-presets/` (CHỈ server test cô lập), `bots.max-bots: 100`, cài PacketEvents.
Làm trên Paper 1.21.4 (mốc thấp nhất), Paper 1.21.11 (mốc cao nhất) và Folia. Purpur là môi trường bổ sung, chưa được xác minh.

| # | Thao tác | PASS khi | Bằng chứng hiện có |
|---|---|---|---|
| A | `connect X`, `status`, `disconnect X`, `connect X`, tắt X giữa phiên | không exception; listener được khôi phục | Chỉ test session/server giả; chưa chạy Paper thật |
| B | `bot spawn 10`, rồi 50, rồi 100 (`bot stop` giữa các nấc) | không bot lỗi; TPS >= 19 khi đứng yên; dropped = 0 | Có loadtest protocol-only 10→50→100 trên flying-squid 1.21.4; chưa chạy Paper |
| C | `bot packet all <từng preset>` | server không crash; packet bị từ chối có log | Có Node packet/schema unit tests; chưa chạy PacketEvents trên Paper |
| D | `bot net default 200 20 2` rồi `bot list` | ping đo được khoảng 200 ms, không rớt | Chưa chạy server thật |
| E | shop mẫu CỐ Ý không đồng bộ, `bot spawn 10 economy` | báo FAIL; bản đã sửa thì PASS | Có unit test invariants; chưa chạy bot với shop trên Paper |
| F | GUI mẫu cho lấy vật phẩm khi double-click, `bot spawn 1 gui` | WARN | Có unit test GUI stress helper; chưa chạy GUI trên Paper |
| G | lệnh mẫu kiểm quyền sai, `bot spawn 1 permission` | WARN hoặc FAIL | Có kiểm tra cấu hình thiếu bằng unit test; chưa chạy command probe trên Paper |
| H | vùng claim + `probes.protection`, `bot spawn 1 protection` | PASS chỉ khi block không đổi và handler target huỷ event; nếu không chứng minh được thì INSUFFICIENT | Có unit test quy tắc PASS/FAIL/INSUFFICIENT; chưa chạy region claim trên Paper/Folia |
| I | anticheat bất kỳ, `bot spawn 4 anticheat`, `export <id> all` | có ma trận, độ trễ, timeline; lượt bot lỗi bị loại | Có evaluator/latency unit tests; chưa chạy AntiCheat thật |
| J | `bot grant <bot> op --ttl-sec 30`; kill server khi còn OP, bật lại | bot không còn OP | Có code journal/revoke; chưa thử crash recovery trên server thật |
| K | `bench <id>` với `gates` bật | đúng PASS/FAIL, `junit` đọc được trong CI | Có unit tests Gates/JUnit; chưa chạy bench với session Paper thật |
| L | `/spark profiler` trước và sau `connect` với 100 bot | ghi lại MSPT delta | Chưa chạy; MSPT không có phép đo runtime xác thực trong CI |

Kiểm thử bot không cần server Paper: chạy một server giao thức offline ở localhost rồi
`cd verifier-bots && node tools/loadtest.js <cổng> 1.21.4 10 50 100`.
