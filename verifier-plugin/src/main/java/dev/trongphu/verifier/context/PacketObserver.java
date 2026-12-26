package dev.trongphu.verifier.context;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Packet rates plus the in/out halves of the causal trace. Only loaded when PacketEvents is installed. */
final class PacketObserver implements PacketRates {
    private static final class Window {
        long start = System.nanoTime();
        int moves, attacks, lastMoves, lastAttacks;

        synchronized void add(boolean move) {
            roll();
            if (move) moves++; else attacks++;
        }

        synchronized String read() {
            roll();
            return "moves/s=" + lastMoves + " interact/s=" + lastAttacks;
        }

        private void roll() {
            long elapsed = System.nanoTime() - start;
            if (elapsed < 1_000_000_000L) return;
            boolean idle = elapsed >= 2_000_000_000L;
            lastMoves = idle ? 0 : moves;
            lastAttacks = idle ? 0 : attacks;
            moves = attacks = 0;
            start = System.nanoTime();
        }
    }

    private final ConcurrentHashMap<UUID, Window> windows = new ConcurrentHashMap<>();
    private final PacketListenerCommon listener;

    PacketObserver(CausalTrace trace, LongSupplier tick) {
        listener = PacketEvents.getAPI().getEventManager().registerListener(
                new PacketListenerAbstract(PacketListenerPriority.MONITOR) {
                    @Override
                    public void onPacketReceive(PacketReceiveEvent event) {
                        UUID id = event.getUser().getUUID();
                        if (id == null) return;
                        boolean move = WrapperPlayClientPlayerFlying.isFlying(event.getPacketType());
                        if (move || event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
                            windows.computeIfAbsent(id, k -> new Window()).add(move);
                        }
                        String type = event.getPacketType().getName();
                        if (type.equals("KEEP_ALIVE") || type.equals("PONG")) return;
                        trace.add(id, tick.getAsLong(), "IN", type, hash(event.getByteBuf()));
                    }

                    @Override
                    public void onPacketSend(PacketSendEvent event) {
                        var type = event.getPacketType();
                        // only packets that can be a reaction: setback, velocity, kick, title, chat
                        if (type != PacketType.Play.Server.PLAYER_POSITION_AND_LOOK
                                && type != PacketType.Play.Server.ENTITY_VELOCITY
                                && type != PacketType.Play.Server.DISCONNECT
                                && type != PacketType.Play.Server.SET_TITLE_TEXT
                                && type != PacketType.Play.Server.SYSTEM_CHAT_MESSAGE) return;
                        UUID id = event.getUser().getUUID();
                        if (id != null) trace.add(id, tick.getAsLong(), "OUT", type.getName(), "");
                    }
                });
    }

    /** Hash of at most 128 payload bytes, so identical packets can be recognised without storing them. */
    private static String hash(Object buffer) {
        if (buffer == null) return "";
        int start = ByteBufHelper.readerIndex(buffer);
        int length = Math.min(128, ByteBufHelper.readableBytes(buffer));
        int hash = 1;
        try {
            for (int i = 0; i < length; i++) hash = 31 * hash + ByteBufHelper.readByte(buffer);
        } finally {
            ByteBufHelper.readerIndex(buffer, start);
        }
        return "#" + Integer.toHexString(hash);
    }

    @Override
    public String describe(UUID playerId) {
        Window window = windows.get(playerId);
        return window == null ? "" : window.read();
    }

    @Override
    public void forget(UUID playerId) { windows.remove(playerId); }

    @Override
    public void close() { PacketEvents.getAPI().getEventManager().unregisterListener(listener); }
}
