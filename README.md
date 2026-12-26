# PluginVerifier 3.0.0 (tác giả: trongphu)

Kiểm chứng plugin khác trên Paper / Purpur / Folia 1.21.x, Java 21. Biên dịch theo Paper API 1.21.11.

Trả lời: plugin có làm chậm hoặc lỗi không, bản mới tốt hơn hay tệ hơn, AntiCheat bắt đúng và bắt nhầm bao nhiêu,
và plugin có chạy đúng khi bot thao tác không.

## Trạng thái kiểm thử (đọc trước)
- **Đã kiểm trong môi trường build:** biên dịch bằng `javac` với Paper API 1.21.11 dựng từ mã nguồn (không qua
  Gradle); 46 test JUnit (session chạy trên **server giả**); 16 test Node, gồm mã hoá/giải mã mọi preset packet
  bằng schema của 1.21.1, 1.21.3, 1.21.4, 1.21.5, 1.21.6, 1.21.8, 1.21.9, 1.21.11.
- **Đã chạy bot thật:** 10 → 50 → 100 bot vào server giao thức flying-squid **1.21.4** (không phải Paper) trên
  localhost; gửi preset packet, burst đồng thời, ghi và phát lại 132/132 gói; không bot nào rớt.
- **CHƯA chạy trên Paper, Purpur hay Folia thật:** lệnh Brigadier, các probe (economy, gui, permission,
  protection, combat), packet hook PacketEvents, cấp OP, MSPT, GUI, boss bar. **Chưa chạy `./gradlew build`.**
  Hãy làm theo `TESTING.md` trước khi tin kết quả.

## Build
    ./gradlew build        # Windows: gradlew.bat build
JAR: `verifier-plugin/build/libs/PluginVerifier-3.0.0.jar`.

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

Một cửa sổ nhãn là một mẫu. Dưới `evaluation.min-samples` mẫu mỗi nhãn thì có cảnh báo. Khoảng tin cậy là Wilson 95%.

## Tích hợp AntiCheat
Xem `examples/plugin-bridge/`. Plugin không dùng API thì khai `event-hooks` trong config.
Sau lần đầu AntiCheat gọi `action(...)`, phiên đó không còn đoán setback/kick theo teleport.

## Người chơi ảo
Cần đủ: `bots.enabled: true`, `bots.test-server: true`, `server-ip=127.0.0.1`, `online-mode=false`, Node.js 22+.
Lần đầu chạy lệnh bot, plugin giải nén vào `plugins/PluginVerifier/bots/` rồi báo thiếu Mineflayer: chạy `npm ci`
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

Probe economy và protection **cần khai báo** (`probes.*` trong config); thiếu thì kết quả là KHÔNG ĐỦ DỮ LIỆU.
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
- Folia không có MSPT toàn server: gate `max-mspt-delta` sẽ là KHÔNG ĐỦ DỮ LIỆU.
- Quét tĩnh chỉ là dấu hiệu cần xem lại. Bot mô phỏng không chứng minh AntiCheat bắt được mọi cheat client.
- Bot chỉ kết nối `127.0.0.1` với `online-mode=false`. Không dùng `/reload`.
