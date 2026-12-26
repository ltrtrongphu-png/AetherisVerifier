# Kiến trúc và luồng dữ liệu

    /verify bot ...                               bots/ (tiến trình Node, 1..100 bot Mineflayer)
         |                                          |  profile, packet, net, record/replay
    BotManager <== ControlServer (loopback, token, JSON theo dòng) ==>  bot.js
         |                                          |  kết nối TCP thật tới 127.0.0.1
         |                                          v
         |                          Paper/Folia Netty (handshake, login, config, play)
         |                                          |
         |                      PacketObserver (PacketEvents, tuỳ chọn): IN / OUT
         |                                          |
         |                                   Bukkit event
         |                                          |
         |               ListenerHooks (proxy chỉ cho plugin đích) -> SessionObserver
         |                        |                 |          (CANCEL, state leak, histogram)
    ProbeRunner            ReactionListener     CausalTrace (48 bước / người chơi)
    (economy, gui,         (teleport, velocity,      |
     permission,            kick, console)           |
     protection, combat,          |                  |
     anticheat)                   +--> SessionManager.reaction() <-- VerifierApi / V3, log
         |                                          |
         +-------- finding ------------>  EventPipeline: shard theo người chơi (RingBuffer)
                                                    |  một luồng ghi, theo lô
                                                    v
                                          SQLite WAL (Repository)
                                                    |
                          Evaluator / Latency / Gates / Comparator
                                                    |
                              ReportExporter: JSON v3, HTML, CSV, JUnit XML

## Luồng
- Event: luồng sở hữu của server. Không I/O, không lock ngoài deque trace của chính người chơi đó.
- Probe, spawn bot: luồng async/virtual; chạm vào player/block qua EntityScheduler/RegionScheduler.
- Ghi database khi đang chạy: chỉ luồng ghi và AsyncScheduler.
