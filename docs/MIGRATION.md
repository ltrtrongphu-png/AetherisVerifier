# 2.0.0 -> 3.0.0

## Nâng cấp
1. Sao lưu `plugins/PluginVerifier/`, thay JAR, khởi động. Database tự sao lưu rồi lên `user_version` 3;
   `config.yml` được thêm khoá mới, giá trị cũ giữ nguyên.
2. Chạy lại `npm ci` trong `plugins/PluginVerifier/bots`.

## Thêm mới
| File | Lý do |
|---|---|
| `verifier-api/.../api/v3/{VerifierApiV3,ReactionType}` | khai báo phản ứng, không phá API v1 |
| `command/{Args,BotCommands}` | tuỳ chọn `--x`, lệnh bot theo nhóm |
| `profile/{Capability,ProfileDetector}` | tự nhận diện loại plugin |
| `probe/{ProbeRunner,ReactionListener,ReactionTracker,CombatMonitor,Invariants,Snapshots}` | probe và độ trễ |
| `session/SessionObserver`, `context/CausalTrace` | chuỗi nhân quả, state leak |
| `eval/{Latency,Gates}` | độ trễ, ngưỡng CI |
| `test/.../V3Test`, `verifier-bots/test/protocol.test.js`, `verifier-bots/tools/loadtest.js` | kiểm thử |
| `test-server-presets/`, `docs/`, `examples/plugin-bridge/` | preset, tài liệu, ví dụ generic |

## Sửa
| File | Lý do |
|---|---|
| `hook/ListenerHooks` | observer, ngữ cảnh nhân quả theo luồng, đếm proxy còn lại |
| `pipeline/EventPipeline` | shard, wait strategy, gộp lỗi, flush theo shard |
| `context/{ContextTracker,PacketObserver}` | trace IN/OUT |
| `session/{SessionManager,Session,Settings}` | reaction, finding, hồ sơ, MSPT, config mới |
| `storage/{Database,Repository}` | schema 3, tên người chơi, NORMAL sync |
| `report/ReportExporter`, `report.html` | JSON v3, JUnit, gates, timeline, p50/p95/p99 |
| `scan/StaticScanner`, `rules.yml` | risk score, entry point, `--deep`, quy tắc mới |
| `bot/BotManager`, `bot.js`, `lib.js` | 100 bot, ramp, packet, mạng, ghi/phát, OP có hạn, 1.21~1.21.11 |
| `command/VerifyCommand`, `PluginVerifierPlugin`, `sched/Schedulers`, `model/Entry`, `adapter/BukkitEventAdapter`, `api/VerifierApiImpl`, `config.yml`, `lang/*` | nối các phần trên |

## Xoá / đổi tên
`examples/anticheat-bridge` -> `examples/plugin-bridge` (mock generic).

## Giữ nguyên
`VerifierApi`, `Flag`, `ActionType`, `ActionTaken`, `VerifierLoader`, kịch bản, suite, GUI, autotest, webhook,
CSV, adapter Vulcan có sẵn (để cấu hình cũ tiếp tục chạy), `paper-plugin.yml`, `RingBuffer`, `Evaluator`,
`Comparator`, `Stats`.
