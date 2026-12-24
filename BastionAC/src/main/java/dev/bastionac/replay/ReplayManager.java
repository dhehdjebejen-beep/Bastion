package dev.bastionac.replay;

import dev.bastionac.BastionAC;
import dev.bastionac.argus.Argus;
import dev.bastionac.core.Alerts;
import dev.bastionac.core.FreezeManager;
import dev.bastionac.core.Guard;
import dev.bastionac.mixin.ChunkDeltaUpdateAccessor;
import dev.bastionac.telemetry.Telemetry;
import dev.bastionac.telemetry.TelemetryIO;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.c2s.play.ClickSlotC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ChunkDataS2CPacket;
import net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.InventoryS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket;
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.SetPlayerInventoryS2CPacket;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.storage.WriteView;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.Vec3d;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** All session state belongs to the server thread. Only immutable requests cross to the disk reader. */
public final class ReplayManager {
    private static final Map<ServerPlayerEntity, ReplaySession> ACTIVE = new IdentityHashMap<>();
    private static final Map<ServerPlayerEntity, Request> PENDING = new IdentityHashMap<>();
    private static ExecutorService reader;
    private static final class Request { Future<?> task; }

    private ReplayManager() {}

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(ReplayManager::tick);
        ServerWorldEvents.UNLOAD.register((server, world) -> {
            for (var session : List.copyOf(ACTIVE.values())) if (session.uses(world)) stop(session.player);
            for (var player : List.copyOf(PENDING.keySet())) if (player.getEntityWorld() == world) stop(player);
        });
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (!(player instanceof ServerPlayerEntity sp) || !watching(sp)) return ActionResult.PASS;
            use(sp, hand, -1);
            return ActionResult.FAIL;
        });
    }

    private static boolean allowed(ServerPlayerEntity player) {
        return player != null && player.networkHandler != null && Alerts.isAdmin(player)
                && player.isAlive() && !player.isRemoved() && player.networkHandler.isConnectionOpen()
                && !BastionAC.isAuthFrozen(player) && !FreezeManager.blocksActions(player);
    }

    public static int start(ServerPlayerEntity player, String id, long offsetMs) {
        if (!allowed(player)) return 0;
        MinecraftServer server = player.getEntityWorld().getServer();
        if (server.isStopping() || TelemetryIO.root() == null) return error(player, "Телеметрия недоступна");
        if (watching(player) || PENDING.containsKey(player)) return error(player, "Сначала завершите повтор — /bac replay stop");
        ReplaySource source;
        if (id.endsWith(".btl.gz")) {
            source = ReplaySource.file(id);
            for (var writer : Telemetry.openWriters()) {
                if (id.equals(writer.fileName())) Telemetry.flushNow(UUID.fromString(writer.uuid));
            }
        } else {
            var incident = Argus.get(id.startsWith("#") ? id.substring(1) : id);
            if (incident == null) return error(player, "Дело не найдено");
            source = ReplaySource.incident(incident);
            Telemetry.flushNow(UUID.fromString(incident.uuid));
        }
        if (reader == null) reader = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("BastionAC-Replay").factory());
        Request request = new Request();
        var root = TelemetryIO.root();
        request.task = reader.submit(() -> {
            try {
                TelemetryIO.drain(5000);
                ReplaySequence timeline = source.read(root);
                server.execute(() -> {
                    if (!PENDING.remove(player, request) || server.isStopping() || !allowed(player)
                            || server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
                    enter(player, timeline, offsetMs);
                });
            } catch (Exception e) {
                server.execute(() -> {
                    if (!PENDING.remove(player, request)) return;
                    if (server.isStopping() || !allowed(player) || server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
                    BastionAC.LOGGER.warn("Запись {} недоступна: {}", id, e.toString());
                    error(player, "Нет доступной записи с координатами за это время");
                });
            }
        });
        // Only server-thread callbacks access the map. Publish a cancellable task, never a placeholder.
        PENDING.put(player, request);
        player.sendMessage(Text.literal("§7[Повтор] Чтение записи…"), false);
        return 1;
    }

    private static void enter(ServerPlayerEntity player, ReplaySequence timeline, long offsetMs) {
        if (player.hasVehicle() || player.hasPassengers() || player.isSleeping() || player.isUsingItem()
                || player.getCameraEntity() != player || !player.getLeftShoulderNbt().isEmpty() || !player.getRightShoulderNbt().isEmpty()) {
            error(player, "Для просмотра встаньте отдельно, освободите плечи и завершите действие");
            return;
        }
        try {
            if (player.currentScreenHandler != player.playerScreenHandler) player.closeHandledScreen();
            var session = new ReplaySession(player, timeline, offsetMs);
            ACTIVE.put(player, session);
            session.start();
        } catch (RuntimeException e) {
            failed(player, e);
        }
    }

    public static void tick(MinecraftServer server) {
        if (ACTIVE.isEmpty()) return;
        for (var session : List.copyOf(ACTIVE.values())) {
            ServerPlayerEntity player = session.player;
            try {
                if (!allowed(player) || server.getPlayerManager().getPlayer(player.getUuid()) != player || !session.tick()) stop(player);
            } catch (RuntimeException e) {
                failed(player, e);
            }
        }
    }

    private static void failed(ServerPlayerEntity player, RuntimeException e) {
        BastionAC.LOGGER.error("Ошибка повтора для {}", player.getUuid(), e);
        stop(player);
        error(player, "Не удалось показать запись");
    }

    private static int error(ServerPlayerEntity player, String message) {
        if (player != null && player.networkHandler != null && player.networkHandler.isConnectionOpen())
            player.sendMessage(Text.literal("§c[Повтор] " + message), false);
        return 0;
    }

    public static boolean stop(ServerPlayerEntity player) {
        Request request = PENDING.remove(player);
        if (request != null) request.task.cancel(true);
        ReplaySession session = ACTIVE.get(player);
        if (session != null) {
            // Travel home is still camera movement. Resume tracking and advancement
            // criteria only after the original position and game mode are back.
            try {
                Guard.run("replay cleanup", session::close);
            } finally {
                ACTIVE.remove(player);
            }
            if (player.networkHandler != null && player.networkHandler.isConnectionOpen()) Guard.run("replay tracking", () ->
                    player.getEntityWorld().getChunkManager().updatePosition(player));
        }
        return session != null || request != null;
    }

    public static void shutdown() {
        for (var p : List.copyOf(PENDING.keySet())) stop(p);
        for (var p : List.copyOf(ACTIVE.keySet())) stop(p);
        if (reader != null) reader.shutdownNow();
        reader = null;
    }

    public static int jump(ServerPlayerEntity player, long offset) {
        if (!watching(player)) return error(player, "Повтор не запущен");
        ACTIVE.get(player).jump(offset);
        return 1;
    }

    public static int flags(ServerPlayerEntity player, int page) {
        if (!watching(player)) return error(player, "Повтор не запущен");
        ACTIVE.get(player).flags(page);
        return 1;
    }

    public static boolean watching(ServerPlayerEntity player) { return !ACTIVE.isEmpty() && ACTIVE.containsKey(player); }

    public static void saveHome(ServerPlayerEntity player, WriteView view) {
        ReplaySession session = ACTIVE.get(player);
        if (session != null) session.saveHome(view);
    }

    public static void selected(ServerPlayerEntity player, int slot) {
        var session = ACTIVE.get(player);
        if (session != null) session.select(slot);
    }

    public static void use(ServerPlayerEntity player, Hand hand, int sequence) {
        var session = ACTIVE.get(player);
        if (session == null || player.networkHandler == null) return;
        if (sequence >= 0) player.networkHandler.sendPacket(new PlayerActionResponseS2CPacket(sequence));
        if (hand == Hand.MAIN_HAND) session.click(-1);
    }

    public static void interact(ServerPlayerEntity player, PlayerInteractEntityC2SPacket packet) {
        packet.handle(new PlayerInteractEntityC2SPacket.Handler() {
            @Override public void attack() {}
            @Override public void interact(Hand hand) { use(player, hand, -1); }
            @Override public void interactAt(Hand hand, Vec3d pos) { use(player, hand, -1); }
        });
    }

    public static void action(ServerPlayerEntity player, int sequence) {
        var session = ACTIVE.get(player);
        if (session == null || player.networkHandler == null) return;
        if (sequence > 0) player.networkHandler.sendPacket(new PlayerActionResponseS2CPacket(sequence));
        session.resync();
    }

    public static void click(ServerPlayerEntity player, ClickSlotC2SPacket packet) {
        var session = ACTIVE.get(player);
        if (session == null || player.networkHandler == null) return;
        if (packet.syncId() == 0 && packet.actionType() == SlotActionType.PICKUP && packet.slot() >= 36 && packet.slot() < 45)
            session.click(packet.slot() - 36);
        session.resync();
    }

    /** Ignore the scene's own writes, but follow real world updates inside other bundles. */
    public static void outgoing(ServerPlayerEntity viewer, Packet<?> packet) {
        if (viewer == null || !viewer.getEntityWorld().getServer().isOnThread()) return;
        ReplaySession session = ACTIVE.get(viewer);
        if (session != null && !session.sendingScene()) invalidate(session, packet, 0);
    }

    public static boolean changesOverlay(Packet<?> packet) {
        return packet instanceof BlockUpdateS2CPacket || packet instanceof ChunkDeltaUpdateS2CPacket
                || packet instanceof ChunkDataS2CPacket || changesInventory(packet);
    }

    private static boolean changesInventory(Packet<?> packet) {
        return packet instanceof InventoryS2CPacket full && full.syncId() == 0
                || packet instanceof ScreenHandlerSlotUpdateS2CPacket slot && slot.getSyncId() == 0
                    && slot.getSlot() >= 36 && slot.getSlot() <= 45
                || packet instanceof SetPlayerInventoryS2CPacket item && (item.slot() < 9 || item.slot() == 40);
    }

    private static void invalidate(ReplaySession session, Packet<?> packet, int depth) {
        if (packet instanceof net.minecraft.network.packet.s2c.play.BundleS2CPacket bundle) {
            if (depth < dev.bastionac.core.OutgoingPackets.MAX_BUNDLE_DEPTH)
                for (var child : bundle.getPackets()) invalidate(session, child, depth + 1);
            return;
        }
        if (changesInventory(packet)) session.invalidateHotbar();
        else if (packet instanceof ChunkDataS2CPacket chunk) session.invalidate(chunk.getChunkX(), chunk.getChunkZ());
        else if (packet instanceof BlockUpdateS2CPacket update) session.invalidate(update.getPos().getX() >> 4, update.getPos().getZ() >> 4);
        else if (packet instanceof ChunkDeltaUpdateS2CPacket) {
            var section = ((ChunkDeltaUpdateAccessor) packet).bastionac$sectionPos();
            session.invalidate(section.getX(), section.getZ());
        }
    }
}
