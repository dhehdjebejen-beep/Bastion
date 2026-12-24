package dev.bastionac.replay;

import dev.bastionac.mixin.ReplayGameModeAccessor;
import dev.bastionac.mixin.ReplayPlayerAccessor;
import net.minecraft.entity.player.PlayerAbilities;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.storage.WriteView;
import net.minecraft.text.Text;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Vec2f;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.World;

import java.util.Set;

/** Single server-thread owner of a viewer, from the first mode change through rollback. */
public final class ReplaySession implements AutoCloseable {
    private final MinecraftServer server;
    final ServerPlayerEntity player;
    private final ServerWorld home;
    private final Vec3d position, velocity, netherOrigin;
    private final float yaw, pitch;
    private final double fallDistance;
    private final GameMode mode, previous;
    private final PlayerAbilities.Packed abilities;
    private final boolean invisible, noClip, onGround;
    private final ReplayInventory<ItemStack> inventory;
    private final ReplaySequence timeline;
    private ReplayTimeline current;
    private final ReplayController control;
    private final ReplayHud hud;
    private final ReplayGameModeAccessor modes;
    private PlayerListS2CPacket clientMode;
    private ReplayScene scene;
    private ServerWorld destination;
    private int tick, loading, selected, lastClick = -10;
    private boolean jump = true, exit, warnedCustom, refreshHotbar;

    ReplaySession(ServerPlayerEntity player, ReplaySequence timeline, long offsetMs) {
        this.player = player;
        this.timeline = timeline;
        home = player.getEntityWorld();
        server = home.getServer();
        position = player.getEntityPos();
        velocity = player.getVelocity();
        netherOrigin = ((ReplayPlayerAccessor) player).bastionac$getNetherOrigin();
        onGround = player.isOnGround();
        yaw = player.getYaw();
        pitch = player.getPitch();
        fallDistance = player.fallDistance;
        mode = player.getGameMode();
        previous = player.interactionManager.getPreviousGameMode();
        modes = (ReplayGameModeAccessor) player.interactionManager;
        abilities = player.getAbilities().pack();
        invisible = player.isInvisible();
        noClip = player.noClip;
        var inv = player.getInventory();
        inventory = new ReplayInventory<>(inv.size(), inv.getSelectedSlot(), inv::getStack, ItemStack::copy);
        selected = inventory.selected();
        hud = new ReplayHud(player, timeline);
        control = new ReplayController(timeline, offsetMs, this::removeScene, this::returnHome,
                this::restoreMode, this::restoreInventory);
    }

    void start() {
        // The client checks the player list for slot selection and the interaction
        // manager for the HUD. Both must say adventure for vanilla right clicks.
        modes.bastionac$setReplayMode(GameMode.ADVENTURE, previous);
        clientMode = new PlayerListS2CPacket(PlayerListS2CPacket.Action.UPDATE_GAME_MODE, player);
        modes.bastionac$setReplayMode(GameMode.SPECTATOR, previous);
        player.noClip = true;
        player.fallDistance = 0;
        player.setVelocity(Vec3d.ZERO);
        player.sendAbilitiesUpdate();
        home.getChunkManager().updatePosition(player);
        render();
        message("§b[Повтор] §fПКМ по предмету — управление §7• /bac replay stop"
                + (timeline.truncated() ? " §e• Запись неполная" : ""));
    }

    private void clientView() {
        player.networkHandler.sendPacket(clientMode);
        player.networkHandler.sendPacket(new GameStateChangeS2CPacket(GameStateChangeS2CPacket.GAME_MODE_CHANGED,
                GameMode.ADVENTURE.getIndex()));
        player.networkHandler.sendPacket(new PlayerAbilitiesS2CPacket(player.getAbilities()));
        player.networkHandler.sendPacket(new UpdateSelectedSlotS2CPacket(selected));
        hotbar();
    }

    private ServerWorld world(int index) {
        return switch (index) {
            case 0 -> server.getOverworld();
            case 1 -> server.getWorld(World.NETHER);
            case 2 -> server.getWorld(World.END);
            default -> {
                if (!warnedCustom) message("§e[Повтор] У записи нет имени измерения. Подложка — исходный мир.");
                warnedCustom = true;
                yield home;
            }
        };
    }

    boolean uses(ServerWorld world) { return home == world || destination == world; }

    /** Keep the normal inventory and player data. Only replace transient camera state. */
    void saveHome(WriteView view) {
        view.put("Dimension", World.CODEC, home.getRegistryKey());
        view.put("Pos", Vec3d.CODEC, position);
        view.put("Motion", Vec3d.CODEC, velocity);
        view.put("Rotation", Vec2f.CODEC, new Vec2f(yaw, pitch));
        view.putBoolean("OnGround", onGround);
        view.putDouble("fall_distance", fallDistance);
        view.putInt("playerGameType", mode.getIndex());
        view.put("abilities", PlayerAbilities.Packed.CODEC, abilities);
        view.putInt("SelectedItemSlot", inventory.selected());
        if (netherOrigin == null) view.remove("entered_nether_pos");
        else view.put("entered_nether_pos", Vec3d.CODEC, netherOrigin);
    }

    void invalidate(int cx, int cz) {
        if (scene != null) scene.invalidate(cx, cz);
    }

    void select(int slot) {
        if (slot >= 0 && slot < 9) selected = slot;
    }

    void invalidateHotbar() { refreshHotbar = true; }

    boolean sendingScene() { return scene != null && scene.sending(); }

    private void hotbar() {
        hud.hotbar();
        refreshHotbar = false;
    }

    void resync() {
        player.playerScreenHandler.syncState();
        hotbar();
    }

    void click(int slot) {
        // One click on a block/entity can also produce a use-item packet and an offhand packet.
        if (tick - lastClick < 2 || exit) return;
        lastClick = tick;
        player.updateLastActionTime();
        switch (control.click(slot < 0 ? selected : slot)) {
            case SEEK, CAMERA -> jump = true;
            case FLAGS -> hud.flags(1);
            case NO_FLAG -> message("§7[Повтор] Следующих флагов нет");
            case EXIT -> exit = true; // Finish at tick end, after the paired interaction packets.
            case NONE -> { }
        }
    }

    void flags(int page) { hud.flags(page); }

    void jump(long offset) {
        control.jump(offset);
        jump = true;
    }

    boolean tick() {
        if (exit || player.getEntityWorld() != destination || !player.isSpectator()
                || player.currentScreenHandler != player.playerScreenHandler) return false;
        tick++;
        if (!jump && loading == 0) control.tick();
        if (!player.getAbilities().flying) {
            player.getAbilities().flying = true;
            player.sendAbilitiesUpdate();
        }
        if (refreshHotbar) hotbar();
        render();
        return true;
    }

    private void render() {
        var clip = timeline.at(control.time());
        var f = clip.seek(control.time());
        boolean changed = current != clip || scene == null || scene.dimension != f.world();
        if (changed) {
            if (scene != null) scene.clear();
            current = clip;
            destination = world(f.world());
            if (destination == null) throw new IllegalStateException("Recorded world unavailable");
            jump = true;
        }
        // A mannequin camera hides the vanilla hotbar. Move the viewer's own
        // camera to the recorded eye position and hide the model in POV mode.
        if (control.pov()) {
            double y = f.eyeY() - player.getEyeHeight(player.getPose());
            if (changed || jump || player.squaredDistanceTo(f.x(), y, f.z()) > 1.0e-8
                    || player.getYaw() != f.yaw() || player.getPitch() != f.pitch()) {
                move(f.x(), y, f.z(), f.yaw(), f.pitch());
            }
        } else if (jump || player.squaredDistanceTo(f.x(), f.y(), f.z()) > 48 * 48) {
            double rad = Math.toRadians(f.yaw());
            move(f.x() + Math.sin(rad) * 4, f.y() + 1.6, f.z() - Math.cos(rad) * 4, f.yaw(), 23);
        }
        if (changed) {
            scene = new ReplayScene(player, clip, f.world());
            clientView();
        }
        if (!scene.ready((int) Math.floor(f.x()) >> 4, (int) Math.floor(f.z()) >> 4)) {
            if (++loading > 300) throw new IllegalStateException("Replay chunk timed out");
            if (jump || tick % 10 == 0) hud.update(control, f, true);
            jump = false;
            return;
        }
        if (loading > 0) {
            loading = 0;
            jump = true;
            clientView();
        }
        scene.render(f, control.pov(), jump, tick);
        if (jump || tick % 2 == 0 && !control.paused() || tick % 10 == 0 || tick - lastClick == 1)
            hud.update(control, f, false);
        jump = false;
    }

    private void move(double x, double y, double z, float yaw, float pitch) {
        if (player.getEntityWorld() != destination) {
            if (!player.teleport(destination, x, y, z, Set.of(), yaw, pitch, true))
                throw new IllegalStateException("Could not enter recorded world");
        } else {
            player.networkHandler.requestTeleport(x, y, z, yaw, pitch);
            // In POV a new teleport may precede the acknowledgement of the
            // previous one. Do not wait for an accepted move to update chunks.
            if (!player.getWatchedSection().equals(ChunkSectionPos.from(player)))
                destination.getChunkManager().updatePosition(player);
        }
    }

    private void removeScene() {
        try {
            if (scene != null) scene.clear();
        } finally {
            hud.close();
        }
    }

    private void returnHome() {
        try {
            if (player.getEntityWorld() == home && (player.networkHandler == null || !player.networkHandler.isConnectionOpen())) {
                player.refreshPositionAndAngles(position, yaw, pitch);
            } else if (!player.teleport(home, position.x, position.y, position.z, Set.of(), yaw, pitch, true)) {
                throw new IllegalStateException("Could not restore viewer location");
            }
        } finally {
            ((ReplayPlayerAccessor) player).bastionac$setNetherOrigin(netherOrigin);
            player.setOnGround(onGround);
            player.fallDistance = fallDistance;
            player.setVelocity(velocity);
        }
    }

    private void restoreMode() {
        modes.bastionac$setReplayMode(mode, previous);
        player.getAbilities().unpack(abilities);
        player.noClip = noClip;
        if (player.networkHandler != null && player.networkHandler.isConnectionOpen()) {
            player.networkHandler.sendPacket(new PlayerListS2CPacket(PlayerListS2CPacket.Action.UPDATE_GAME_MODE, player));
            player.networkHandler.sendPacket(new GameStateChangeS2CPacket(GameStateChangeS2CPacket.GAME_MODE_CHANGED, mode.getIndex()));
            player.sendAbilitiesUpdate();
        }
        player.setInvisible(invisible);
    }

    private void restoreInventory() {
        var inv = player.getInventory();
        inv.setSelectedSlot(inventory.selected());
        if (player.networkHandler == null || !player.networkHandler.isConnectionOpen()) return;
        // The overlay only existed on this client. Preserve legitimate server-side
        // inventory changes (e.g. a grant while watching) instead of duplicating items.
        inventory.restore(inv::getStack, ItemStack::areEqual, (slot, stack) ->
                player.networkHandler.sendPacket(new SetPlayerInventoryS2CPacket(slot, stack)));
        player.networkHandler.sendPacket(new UpdateSelectedSlotS2CPacket(inventory.selected()));
        player.playerScreenHandler.syncState();
    }

    private void message(String text) { player.sendMessage(Text.literal(text), false); }
    @Override public void close() { control.close(); }
}
