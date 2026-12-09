package dev.bastionac.checks;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The faces InteractWalls looks for on a block that is not a full cube. */
class InteractWallsShapeTest {

    /**
     * An upside-down stair facing west: the top slab spans the whole cell, the step hangs
     * under its west half. The underside of the slab over the east-side notch is a face
     * pointing down half a block inside the cell — the face a player under the notch breaks.
     */
    @Test
    void undersideOfTheTopSlabIsHalfABlockInsideTheCell() {
        BlockPos pos = new BlockPos(6309, 62, -4695);
        Box topSlab = new Box(0, 0.5, 0, 1, 1, 1);
        Vec3d[] pts = WorldChecks.shapeFacePoints(pos, topSlab, Direction.DOWN);
        assertEquals(5, pts.length);
        for (Vec3d p : pts) {
            assertEquals(62.48, p.y, 1e-9, "a hair under y = 62.5, not at the cell's bottom 62.0");
            assertTrue(p.x > 6309 && p.x < 6310 && p.z > -4695 && p.z < -4694, "inside the cell's footprint");
        }
        assertEquals(6309.5, pts[0].x, 1e-9);
        assertEquals(-4694.5, pts[0].z, 1e-9);
    }

    @Test
    void cellFaceStaysWhereItWas() {
        Vec3d[] pts = WorldChecks.facePoints(new BlockPos(0, 64, 0), Direction.UP);
        assertEquals(65.0, pts[0].y, 1e-9);
        assertEquals(0.5, pts[0].x, 1e-9);
        assertEquals(0.95, pts[1].x, 1e-9, "corners reach 0.45 from face centre");
    }

    @Test
    void clientVersionLabelAndRecentlyTouchedBlockWindowWork() {
        assertTrue(dev.bastionac.core.ClientVersion.versionLabel(774).contains("1.21.11"));
        assertTrue(dev.bastionac.core.ClientVersion.versionLabel(767).contains("1.21"));
        assertTrue(dev.bastionac.core.ClientVersion.versionLabel(777).contains("26.3"));
        assertTrue(dev.bastionac.core.ClientVersion.versionLabel(-1).contains("1.21.11"));

        dev.bastionac.core.PlayerData pd = new dev.bastionac.core.PlayerData(java.util.UUID.randomUUID(), "TestPlayer");
        long p = new BlockPos(5681, 64, -10344).asLong();
        pd.noteTouchedBlock(p, 10_000L);
        assertTrue(pd.wasRecentlyTouched(p, 10_300L, 500L));
        org.junit.jupiter.api.Assertions.assertFalse(pd.wasRecentlyTouched(p, 10_700L, 500L));
    }

    @Test
    void spearUseEffectsAndServerSprintDesyncDoNotTriggerNoSlowWhileFoodDoes() {
        // 1.21.11 Spear: UseEffectsComponent(canSprint=true, interactVibrations=false, speedMultiplier=1.0f), KINETIC_WEAPON=true
        org.junit.jupiter.api.Assertions.assertFalse(MovementChecks.noSlowApplicable(1.0f, true, true));
        org.junit.jupiter.api.Assertions.assertFalse(MovementChecks.noSlowApplicable(1.0f, true, false));
        // Food / Bow / Shield: UseEffectsComponent.DEFAULT (canSprint=false, speedMultiplier=0.2f)
        assertTrue(MovementChecks.noSlowApplicable(0.2f, false, false));

        // Even if noSlowStep is evaluated after server-side knockbackTarget cleared isSprinting()
        // (dropping server speedAttr from 0.13 to 0.10 while client still holds sprint input),
        // effectiveNoSlowSpeedAttr restores 0.13 when canSprintUsing is true:
        double effSpeed = MovementChecks.effectiveNoSlowSpeedAttr(0.10, false, true, true);
        assertEquals(0.13, effSpeed, 1e-9);
        double step = MovementChecks.noSlowStep(0.2806, true, true, 0.0, true, effSpeed, 1.0f, 0.6f, false);
        double bound = MovementChecks.noSlowSlack(step, true) + 0.005;
        assertTrue(bound > 0.32 && bound > 0.2807, "Spear sprint step 0.2807 must be well below bound " + bound);

        // Conversely, eating an apple (useMul=0.2f, canSprint=false) at 0.2806 bl/tick MUST exceed bound:
        double foodEffSpeed = MovementChecks.effectiveNoSlowSpeedAttr(0.10, false, true, false);
        assertEquals(0.10, foodEffSpeed, 1e-9);
        double shadow = 0.2806;
        for (int t = 0; t < 6; t++) {
            double foodStep = MovementChecks.noSlowStep(shadow, true, true, 0.0, false, foodEffSpeed, 0.2f, 0.6f, false);
            double foodBound = MovementChecks.noSlowSlack(foodStep, true) + 0.005;
            shadow = Math.min(foodStep, 0.2806);
            if (t >= 3) {
                assertTrue(0.2806 > foodBound, "NoSlow cheat at 0.2806 with apple must exceed bound " + foodBound);
            }
        }
    }

    @Test
    void advancePastVoxelExitsCropBlockInOneStep() {
        BlockPos crop = new BlockPos(41, 66, 208);
        Vec3d hit = new Vec3d(41.35, 66.55, 208.45);
        Vec3d dirUnit = new Vec3d(0.45, -0.78, -0.43).normalize();
        Vec3d next = WorldChecks.advancePastVoxel(hit, dirUnit, crop);
        // Must step past the 1x1x1 voxel boundary along at least one axis instead of stalling by 0.01
        assertTrue(next.distanceTo(hit) > 0.05, "must exit crop voxel in one step, moved " + next.distanceTo(hit));
        assertTrue(next.y < 66.0 || next.x >= 42.0 || next.z < 208.0, "must leave voxel bounds: " + next);
    }

    @Test
    void singleModerateTimerBurstBuffersWhileRepeatedOrHeavyBurstsFlag() {
        dev.bastionac.core.PlayerData pd = new dev.bastionac.core.PlayerData(java.util.UUID.randomUUID(), "TimerTest");
        // Single post-login catch-up (~430 ms): buffered, not an immediate alert
        org.junit.jupiter.api.Assertions.assertFalse(MovementChecks.shouldFlagTimer(pd, 430.0));
        // Second episode (real x1.1 timer): confirmed
        assertTrue(MovementChecks.shouldFlagTimer(pd, 430.0));
        // Severe burst (>= 800 ms): flags immediately
        dev.bastionac.core.PlayerData heavy = new dev.bastionac.core.PlayerData(java.util.UUID.randomUUID(), "HeavyTimer");
        assertTrue(MovementChecks.shouldFlagTimer(heavy, 850.0));
    }

    @Test
    void speedLimitDropAndInteractProbePointsCoverEdgeSlits() {
        assertTrue(MovementChecks.isSpeedLimitDrop(0.65, 0.05));
        org.junit.jupiter.api.Assertions.assertFalse(MovementChecks.isSpeedLimitDrop(0.65, 0.60));
        org.junit.jupiter.api.Assertions.assertFalse(MovementChecks.isSpeedLimitDrop(-1.0, 0.05));

        Box zombie = new Box(6309.2, 34.0, -4614.2, 6309.8, 35.95, -4613.6);
        Vec3d[] pts = CombatChecks.interactProbePoints(new Vec3d(6308.0, 35.62, -4613.9), zombie);
        assertEquals(11, pts.length);
    }
}
