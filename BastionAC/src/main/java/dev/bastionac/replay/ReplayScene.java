package dev.bastionac.replay;

import com.mojang.datafixers.util.Pair;
import net.minecraft.block.Block;
import net.minecraft.component.type.ProfileComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.EntityPosition;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.decoration.DisplayEntity;
import net.minecraft.entity.decoration.MannequinEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.particle.DustParticleEffect;
import net.minecraft.registry.Registries;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.bastionac.replay.ReplayTimeline.*;

/** Entity instances supply unique IDs and vanilla tracked metadata. They never join a world. */
final class ReplayScene {
    private static final DustParticleEffect GROUND = new DustParticleEffect(0x45e66b, .8f);
    private static final DustParticleEffect AIR = new DustParticleEffect(0x28dfff, .8f);
    private static final DustParticleEffect FLAG = new DustParticleEffect(0xffd334, 1.1f);
    private static final DustParticleEffect CORRECTION = new DustParticleEffect(0xff384a, 1.2f);
    private static final DustParticleEffect RAY = new DustParticleEffect(0xf0f6ff, .45f);
    private static final DustParticleEffect TARGET = new DustParticleEffect(0xff8642, .65f);

    private static final class Ghost extends MannequinEntity {
        Ghost(ServerWorld world, String name) {
            super(EntityType.MANNEQUIN, world);
            setNoGravity(true);
            setSilent(true);
            if (name.matches("[A-Za-z0-9_]{1,16}")) dataTracker.set(PROFILE, ProfileComponent.ofDynamic(name));
        }

        void pose(Frame f, boolean pov) {
            setInvisible(pov);
            setSneaking(f.crouching());
            setSwimming(f.swimming());
            setFlag(GLIDING_FLAG_INDEX, f.gliding());
            setPose(f.gliding() ? EntityPose.GLIDING : f.swimming() ? EntityPose.SWIMMING
                    : f.crouching() ? EntityPose.CROUCHING : EntityPose.STANDING);
        }
    }

    private final ServerPlayerEntity viewer;
    private final ReplayTimeline timeline;
    private final ServerWorld world;
    final int dimension;
    private final Ghost ghost;
    private final DisplayEntity.TextDisplayEntity label;
    private final ReplayBlocks.Cursor blocks;
    private final List<Packet<? super ClientPlayPacketListener>> batch = new ArrayList<>();
    private Flag shown;
    private boolean spawned, wings;
    private long lastTime = Long.MIN_VALUE;

    ReplayScene(ServerPlayerEntity viewer, ReplayTimeline timeline, int dimension) {
        this.viewer = viewer;
        this.timeline = timeline;
        this.dimension = dimension;
        world = viewer.getEntityWorld();
        ghost = new Ghost(world, timeline.name());
        label = new DisplayEntity.TextDisplayEntity(EntityType.TEXT_DISPLAY, world);
        label.setBillboardMode(DisplayEntity.BillboardMode.CENTER);
        label.setDisplayFlags((byte) (DisplayEntity.TextDisplayEntity.SHADOW_FLAG | DisplayEntity.TextDisplayEntity.SEE_THROUGH_FLAG));
        blocks = timeline.blocks().cursor(item -> Registries.ITEM.get(item) instanceof BlockItem b
                ? Block.getRawIdFromState(b.getBlock().getDefaultState()) : ReplayBlocks.RESTORE);
    }

    private void queue(Packet<? super ClientPlayPacketListener> packet) {
        batch.add(packet);
        if (batch.size() >= 512) flush();
    }

    private boolean sending;

    boolean sending() { return sending; }

    private void flush() {
        if (batch.isEmpty()) return;
        var packet = new BundleS2CPacket(List.copyOf(batch));
        batch.clear();
        sending = true;
        try {
            viewer.networkHandler.sendPacket(packet);
        } finally {
            sending = false;
        }
    }

    private void spawn(Entity e, double x, double y, double z, float yaw, float pitch) {
        queue(new EntitySpawnS2CPacket(e.getId(), e.getUuid(), x, y, z, pitch, yaw, e.getType(), 0, Vec3d.ZERO, yaw));
    }

    private void metadata(Entity entity, boolean full) {
        var tracker = entity.getDataTracker();
        var dirty = tracker.getDirtyEntries();
        var entries = full ? tracker.getChangedEntries() : dirty;
        if (entries != null) queue(new EntityTrackerUpdateS2CPacket(entity.getId(), entries));
    }

    private void flag(Flag flag) {
        if (flag == shown) return;
        if (shown != null) queue(new EntitiesDestroyS2CPacket(label.getId()));
        shown = flag;
        if (flag == null) return;
        Frame f = timeline.seek(flag.t());
        label.setText(Text.literal(String.format(Locale.ROOT, "§e⚑ %s §fVL %.1f", flag.check(), flag.vl())));
        spawn(label, f.x(), f.y() + 2.5, f.z(), 0, 0);
        metadata(label, true);
    }

    boolean ready(int x, int z) {
        return viewer.getChunkFilter().isWithinDistance(x, z)
                && !viewer.networkHandler.chunkDataSender.isInNextBatch(ChunkPos.toLong(x, z))
                && world.getChunkManager().isChunkLoaded(x, z);
    }

    void invalidate(int x, int z) {
        blocks.invalidate(new ReplayBlocks.Chunk(dimension, x, z));
    }

    private void block(long packed, int state) {
        BlockPos pos = BlockPos.fromLong(packed);
        if (!world.isInBuildLimit(pos)) return;
        if (state != ReplayBlocks.RESTORE) {
            var value = Block.STATE_IDS.get(state);
            if (value != null) queue(new BlockUpdateS2CPacket(pos, value));
            return;
        }
        // Never force a chunk load. An unloaded chunk will be replaced in full by vanilla.
        WorldChunk chunk = world.getChunkManager().getWorldChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return;
        var real = chunk.getBlockState(pos);
        queue(new BlockUpdateS2CPacket(pos, real));
        if (real.hasBlockEntity()) {
            var entity = chunk.getBlockEntity(pos, WorldChunk.CreationType.CHECK);
            if (entity != null) {
                var packet = entity.toUpdatePacket();
                if (packet != null) queue(packet);
            }
        }
    }

    void render(Frame f, boolean pov, boolean jump, int tick) {
        blocks.seek(f.t(), dimension, viewer.getBlockX() >> 4, viewer.getBlockZ() >> 4,
                c -> ready(c.x(), c.z()), this::block);
        if (jump || f.t() != lastTime) {
            if (!spawned) spawn(ghost, f.x(), f.y(), f.z(), f.yaw(), f.pitch());
            ghost.pose(f, pov);
            metadata(ghost, !spawned);
            spawned = true;
            var position = new EntityPosition(new Vec3d(f.x(), f.y(), f.z()), Vec3d.ZERO, f.yaw(), f.pitch());
            queue(new EntityPositionSyncS2CPacket(ghost.getId(), position, f.ground()));
            queue(new EntitySetHeadYawS2CPacket(ghost, MathHelper.packDegrees(f.yaw())));
            if (wings != (f.gliding() && !pov)) {
                wings = !wings;
                queue(new EntityEquipmentUpdateS2CPacket(ghost.getId(), List.of(Pair.of(EquipmentSlot.CHEST,
                        wings ? new ItemStack(Items.ELYTRA) : ItemStack.EMPTY))));
            }
            long after = jump || lastTime == Long.MIN_VALUE ? f.t() - 1 : lastTime;
            for (var swing : timeline.swings(after, f.t())) queue(new EntityAnimationS2CPacket(ghost,
                    swing.hand() == 1 ? EntityAnimationS2CPacket.SWING_OFF_HAND : EntityAnimationS2CPacket.SWING_MAIN_HAND));
            flag(f.flag());
            lastTime = f.t();
        }
        if (jump || tick % 3 == 0) particles(f);
        flush();
    }

    private void dust(DustParticleEffect effect, double x, double y, double z) {
        queue(new ParticleS2CPacket(effect, true, true, x, y, z, 0, 0, 0, 0, 1));
    }

    private void particles(Frame f) {
        Vec3d look = Vec3d.fromPolar(f.pitch(), f.yaw());
        for (int i = 1; i <= 16; i++) {
            double d = i * .25;
            dust(RAY, f.x() + look.x * d, f.eyeY() + look.y * d, f.z() + look.z * d);
        }
        for (long t = f.t(); t >= Math.max(timeline.startMs(), f.t() - 1500); t -= 100) {
            Frame p = timeline.seek(t);
            if (p.world() != dimension) break;
            dust(!p.corrections().isEmpty() ? CORRECTION : p.flag() != null ? FLAG : p.ground() ? GROUND : AIR,
                    p.x(), p.y() + .08, p.z());
        }
        int count = 0;
        for (var box : timeline.targetsAt(f.t())) {
            if (++count > 4) break;
            if (!(box.halfWidth() > 0 && box.height() > 0) || !Double.isFinite(box.x() + box.y() + box.z())) continue;
            double w = box.halfWidth(), h = box.height() / 2;
            var color = box.attack() ? CORRECTION : TARGET;
            for (int x = -1; x <= 1; x += 2) for (int z = -1; z <= 1; z += 2) {
                for (int j = -2; j <= 2; j++) dust(color, box.x() + w * x, box.y() + h * j / 2, box.z() + w * z);
                dust(color, box.x(), box.y() + h * x, box.z() + w * z);
                dust(color, box.x() + w * x, box.y() + h * z, box.z());
            }
        }
    }

    void clear() {
        batch.clear();
        if (viewer.getEntityWorld() != world || viewer.networkHandler == null || !viewer.networkHandler.isConnectionOpen()) return;
        queue(new EntitiesDestroyS2CPacket(ghost.getId(), label.getId()));
        blocks.clear(this::block);
        flush();
    }
}
