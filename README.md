# AetherisVerifier 3.1.0 (tác giả: trongphu)

Mục tiêu hỗ trợ Paper / Purpur / Folia 1.21.4 đến 1.21.11 bằng **một JAR duy nhất**, Java 21. Plugin được biên dịch với Paper API 1.21.4 (mốc thấp nhất trong dải hỗ trợ) để tránh phụ thuộc API chỉ xuất hiện ở phiên bản mới hơn.

Trả lời: plugin có làm chậm hoặc lỗi không, bản mới tốt hơn hay tệ hơn, AntiCheat bắt đúng và bắt nhầm bao nhiêu,
và plugin có chạy đúng khi bot thao tác không.

## Trạng thái kiểm thử (đọc trước)
- **CI tự động:** Node.js 22 chạy `npm ci` + `npm test`; Java 21 chạy `./gradlew clean build` một lần với Paper API 1.21.4. CI xác nhận chỉ tạo đúng một JAR.
  Đây là kiểm tra compile/unit test, **không phải** khởi động server thật.
- **Session test:** có test dùng server giả. Kết quả này không chứng minh loader, scheduler, packet hook hay GUI hoạt động trên Paper/Folia.
- **Đã có kiểm thử bot giao thức trước đó:** 10 → 50 → 100 bot vào server flying-squid **1.21.4** trên localhost;
  đây không phải Paper và không chứng minh plugin runtime.
- **CHƯA xác minh trên server thật:** Paper 1.21.4, Paper 1.21.11, Folia hoặc Purpur; các mục A–L trong `TESTING.md` vẫn cần chạy trên server cô lập.
  Không coi API compile hoặc test giả là PASS runtime.

## Đổi tên từ PluginVerifier
- Tên Paper plugin và JAR mới: `AetherisVerifier` / `AetherisVerifier-3.1.0.jar`.
- Lần khởi động đầu, thư mục `plugins/PluginVerifier` được chuyển sang `plugins/AetherisVerifier`; database, config, recordings và thư mục bot được giữ nguyên.
- Nếu cả hai thư mục đều có dữ liệu, plugin sẽ dừng để tránh ghi đè hoặc chọn nhầm database. Hãy dừng server và hợp nhất thủ công trước khi bật lại.
- Để giữ tương thích, lệnh vẫn là `/verify`, permission vẫn có tiền tố `pluginverifier.*`, và API Java vẫn dùng package `dev.trongphu.verifier`.

## Build
    ./gradlew clean build        # Windows: gradlew.bat clean build
JAR duy nhất: `verifier-plugin/build/libs/AetherisVerifier-3.1.0.jar`.
JAR này được build trên API 1.21.4 và là bản dùng chung cho Paper/Purpur/Folia 1.21.4–1.21.11; không cần chọn JAR theo từng bản Minecraft.

## Lệnh
| Lệnh | Quyền (`pluginverifier.`) |
|---|---|
| `/verify sessions [trang] [plugin]`, `info <id>`, `status`, `export <id> [json\|html\|csv\|both\|all]`, `compare <cũ> <mới>`, `gui` | `view` |
| `/verify connect\|disconnect\|scan <plugin>`, `label <player> legit\|cheat:<loại>\|stop`, `test <kịch bản> <player>`, `test stop <player>`, `reload` | `control` |
| `/verify delete <id> confirm` | `delete` |
| `/verify bot spawn <số> [tiền tố]`, `bot do <bot> <hành động>`, `bot list`, `bot stop <bot\|all>` | `bot` |
| `/verify autotest <plugin> [mức] [seed]` rồi `/verify autotest confirm` | `bot` |
| `/verify suite run <tên>`, `record start <tên> <plugin>`, `record stop` | `bot` |

`pluginverifier.admin` (mặc định OP) gồm view, control, delete. `pluginverifier.bot` mặc định OP.

`bot do`: `chat <nội dung>`, `click <slot>`, `close`, `profile <hồ sơ>`, hoặc `walk sprint jump sprintjump sneak swim
climb look dig place use attack open mount drive dismount drop elytra respawn wait` `[giây]`.

## Đo độ chính xác AntiCheat
1. `/verify connect <AntiCheat>`
2. `/verify test fly-basic Steve` (hoặc gắn nhãn tay). Kịch bản ở `scenarios.yml`.
3. `/verify export <id>`

Một cửa sổ nhãn là một mẫu. Mỗi loại cheat được tính riêng và tập mẫu legit cũng phải đạt `evaluation.min-samples`; dưới ngưỡng thì kết quả là `INSUFFICIENT`, không phải PASS/FAIL kết luận. Khoảng tin cậy là Wilson 95%.

## Tích hợp AntiCheat
Xem `examples/plugin-bridge/`. Plugin không dùng API thì khai `event-hooks` trong config.
Sau lần đầu AntiCheat gọi `action(...)`, phiên đó không còn đoán setback/kick theo teleport.

## Người chơi ảo
Cần đủ: `bots.enabled: true`, `bots.test-server: true`, `server-ip=127.0.0.1`, `online-mode=false`, Node.js 22+.
Lần đầu chạy lệnh bot, plugin giải nén vào `plugins/AetherisVerifier/bots/` rồi báo thiếu Mineflayer: chạy `npm ci`
trong thư mục đó (khoá `mineflayer` 4.39.0). Folia: tạo sẵn world test, ghi vào `bots.folia-world` (world này không bị xoá).

Mức autotest: `smoke`, `functional`, `fuzz`, `stress`, `soak`, `anticheat`, `all` (`all` không gồm `anticheat`).
Kết quả JSON và JUnit XML ở `reports/autotest/`. PASS chỉ nghĩa là các kịch bản đã chạy không phát hiện lỗi.

Ví dụ suite (`suites/shop-test.yml`):

    suite: shop-test
    target: MyShop
    bots: 2
    setup:
      - grant: ["myshop.use"]
      - give: {item: DIAMOND, amount: 10}
    steps:
      - command: "shop sell"
      - gui_click: {slot: 11}
      - wait_ticks: 20
    assert:
      - inventory: {item: DIAMOND, equals: 0}
      - chat_matches: "(?i)sold"
      - no_new_exceptions: true

Quyền tạm luôn được thu hồi khi suite kết thúc.

## Mới trong 3.1.0 — độ tin cậy báo cáo
- Probe `INSUFFICIENT` được đưa vào kết luận; phiên chưa hoàn tất, thiếu packet capture, thiếu mẫu theo từng loại cheat hoặc dữ liệu rớt không được PASS.
- Chỉ đo thời gian listener mà chưa chạy probe chức năng hoặc lượt gắn nhãn hoàn chỉnh sẽ cho kết luận `INSUFFICIENT`; gate FPR/recall không kết luận PASS/FAIL khi dưới ngưỡng mẫu.
- Chỉ `causal` và `reported` được tính vào latency xác minh; `inferred` và log-only vẫn lưu để xem xét nhưng không chứng minh phản ứng.
- Bot rời giữa lượt gắn nhãn làm lượt đó bị loại và tạo finding `INSUFFICIENT`.
- Bộ đếm bot báo packet movement bị rớt/đảo thứ tự; lượt AntiCheat có packet bị rớt hoặc reorder bị loại và ghi `INSUFFICIENT`, không tính như mẫu bắt trượt.
- Các truy cập server-global, world và command map trong đường probe/bot được đưa qua global scheduler; thao tác block tiếp tục chạy trên region scheduler, player qua entity scheduler.
- Finding mới có bản dịch tiếng Việt và tiếng Anh.
- GUI stress báo số thao tác đã thử/thành công/lỗi/bỏ qua; không chạy đủ bảy thao tác thì không PASS.
- Protection chỉ PASS khi block không đổi **và** listener của plugin đích thực sự huỷ event tương ứng; không thay đổi block đơn thuần không còn được coi là bằng chứng.
- CI chạy Node.js 22 và build Java 21 **một lần** bằng Paper API 1.21.4, xác nhận tạo duy nhất `AetherisVerifier-3.1.0.jar` dùng chung cho 1.21.4–1.21.11.

## Mới trong 3.0
| Lệnh | Việc làm |
|---|---|
| `connect <plugin> [--profile auto\|anticheat\|economy\|combat\|protection\|permission\|gui]` | kết nối, tự nhận diện hoặc ép hồ sơ |
| `scan <plugin> [--deep]` | điểm rủi ro, entry point; `--deep` đi theo lambda |
| `bot spawn <1-100> [kịch bản] [--group g] [--ramp-ms n]` | kịch bản: `idle`, `auto`, tên probe, hoặc hồ sơ hành vi |
| `bot run <nhóm> <kịch bản>` | chạy trên bot đang có |
| `bot packet <bot\|nhóm> <preset> [--count n] [--interval-ms n]` | tối đa 200 gói mỗi bot mỗi lần |
| `bot grant <bot\|nhóm> <quyền\|op> [--ttl-sec n]` | OP cần `bots.allow-op: true`, tự thu hồi |
| `bot cmd <bot\|nhóm> <lệnh>` | cùng một thời điểm; vẫn qua danh sách lệnh cấm |
| `bot net <nhóm> <ping> <jitter> <loss%> [--reorder]` | ping chia đều hai chiều |
| `bot record start\|stop <tên>`, `bot replay <tên> [--speed s]` | ghi/phát lại gói bot gửi |
| `bench <phiên>`, `export <phiên> junit` | CI gates |

Ví dụ nhanh:

    /verify connect MyShop
    /verify bot spawn 20 auto --group shop
    /verify export <phiên> all

Probe economy, GUI, permission và protection **cần khai báo** (`probes.*` trong config); thiếu thì kết quả là KHÔNG ĐỦ DỮ LIỆU.
Tài liệu: `docs/ARCHITECTURE.md`, `docs/MIGRATION.md`, `TESTING.md`.

## Chưa làm / không làm được
- Lớp 3 cần PacketEvents trên server; không có thì chuỗi nhân quả chỉ gồm event và hành động. Mã băm payload
  chỉ lấy tối đa 128 byte đầu.
- "Nhân quả" chắc chắn chỉ khi phản ứng xảy ra ngay trong handler của plugin đích (`causal`). Phản ứng hoãn sang
  tick sau được ghi `inferred` (suy đoán theo thời gian); xem cột `attribution`.
- `COMMAND_EXEC`: `Bukkit.dispatchCommand` không phát sự kiện nào, nên chỉ thấy qua log của plugin hoặc
  `VerifierApiV3.reaction`.
- Độ trễ tính từ lúc mở nhãn hoặc lúc tiêm packet, gồm cả thời gian lệnh đi tới tiến trình bot.
- Mất gói/đảo thứ tự là mô phỏng ở tầng ứng dụng, chỉ áp dụng cho gói di chuyển (TCP không mất gói).
- Phát lại gửi đúng các gói theo đúng nhịp, nhưng **không bảo đảm** server phản ứng y hệt (tick, RNG server,
  entity id khác). Gói gắn với phiên (keep-alive, chat có chữ ký) không được phát lại.
- Probe protection chỉ thử 4 đường: phá, đặt, đổ nước, TNT. Chưa thử piston, projectile, xe, armor stand, end crystal.
- Probe permission đoán "bị từ chối" bằng regex trên tin trả về: WARN cần người xem lại.
- Chưa có probe riêng cho knockback so với vanilla hay đua nhiều mục tiêu; combat chỉ đo hit, huỷ, khung bất tử, vận tốc.
- Nếu PacketEvents không được hook, báo cáo ghi finding `INSUFFICIENT` cho packet capture; không giả định đã quan sát đủ packet.
- Folia không có MSPT toàn server: gate `max-mspt-delta` sẽ là KHÔNG ĐỦ DỮ LIỆU.
- Quét tĩnh chỉ là dấu hiệu cần xem lại. Bot mô phỏng không chứng minh AntiCheat bắt được mọi cheat client.
- Bot chỉ kết nối `127.0.0.1` với `online-mode=false`. Không dùng `/reload`.
