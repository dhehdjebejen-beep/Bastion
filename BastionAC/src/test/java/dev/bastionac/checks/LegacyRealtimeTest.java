package dev.bastionac.checks;

import dev.bastionac.core.PlayerData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LegacyRealtimeTest {
    private static PlayerData legacy() {
        var d = new PlayerData(UUID.randomUUID(), "test");
        d.resolveProtocol(767);
        return d;
    }

    @Test void serverProbeAndUninterruptedSurfaceAreBothRequired() {
        var d = legacy();
        d.noteNetworkRtt(1000, 45);
        for (int i = 0; i < 20; i++) assertFalse(MovementChecks.surfaceRun(d, 1000 + 50L * i, true, .2, 0));
        d.noteProbe(2000, 65);
        for (int i = 0; i < 9; i++) assertFalse(MovementChecks.surfaceRun(d, 2000 + 50L * i, true, .2, 0));
        assertFalse(MovementChecks.surfaceRun(d, 2450, true, .2, .05));
        for (int i = 1; i <= 9; i++) assertFalse(MovementChecks.surfaceRun(d, 2450 + 50L * i, true, .2, 0));
        assertTrue(MovementChecks.surfaceRun(d, 2950, true, .2, 0));
        assertFalse(MovementChecks.surfaceRun(d, 3000, false, .2, 0));
        assertFalse(d.timelyProbe(7001));
        d.noteProbe(7100, 240);
        assertFalse(d.timelyProbe(7101));
    }

    @Test void lagFlushDoesNotCompleteSurfaceRun() {
        var d = legacy();
        d.noteProbe(1000, 40);
        for (int i = 0; i < 10; i++) assertFalse(MovementChecks.surfaceRun(d, 1000 + 50L * i, true, .2, 0));
        for (int i = 0; i < 32; i++) assertFalse(MovementChecks.surfaceRun(d, 1800 + i, true, .2, 0));
        assertEquals(0, d.surfaceRun);
    }

    @Test void lookOnlyGroundClaimNeedsTheLastPhysicalScan() {
        var d = legacy();
        d.lastEnvSupport = d.lastOnFloorFace = true;
        MovementChecks.stationaryGround(d, true);
        assertTrue(d.lastPacketGround && d.lastGroundBacked && d.lastGroundedOnFace);
        MovementChecks.stationaryGround(d, false);
        assertFalse(d.lastPacketGround || d.lastGroundBacked || d.lastGroundedOnFace);
        d.resetMovement(5, 80, 5);
        d.surfaceRun = 9;
        MovementChecks.stationaryGround(d, true);
        assertTrue(d.lastPacketGround);
        assertFalse(d.lastGroundBacked || d.lastGroundedOnFace);
        assertEquals(0, d.surfaceRun);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void multitargetIgnoresMissingOrIrregularProxyTicks(boolean synthetic) {
        var d = legacy();
        d.sendsTickEnd = synthetic;
        d.currentArrivalMs = 20_000;
        d.currentArrivalTicks = 1;
        assertNull(CombatChecks.checkMultitarget(d, 1, 8000, false, 0));
        d.currentArrivalTicks += 60;
        d.currentArrivalMs += 70;
        assertNull(CombatChecks.checkMultitarget(d, 2, 9000, false, 90));
        d.currentArrivalMs += 100;
        assertNotNull(CombatChecks.checkMultitarget(d, 3, 9000, false, -120));
        d.currentArrivalMs += 400;
        assertNull(CombatChecks.checkMultitarget(d, 4, 9000, false, 30));
    }

    @Test void movementInsideNetworkFlushSeparatesUnrelatedTargets() {
        var d = legacy();
        d.sendsTickEnd = true;
        d.currentArrivalMs = 100_000;
        for (int i = 1; i <= 4; i++) {
            for (int j = 0; j < 7; j++) ClientChecks.onMovePacket(null, d);
            assertNull(CombatChecks.checkMultitarget(d, i, 9000, false, i * 80));
        }
        d.currentArrivalMs += 500;
        assertNull(CombatChecks.checkMultitarget(d, 5, 9000, false, 0));
        assertNull(CombatChecks.checkMultitarget(d, 6, 9000, false, 90));
    }

    @Test void respawnAndWorldChangeBreakPendingEvidence() {
        var d = legacy();
        d.kbActive = d.kbPending = d.vehicleInit = d.lastPacketGround = d.lastGroundBacked = true;
        d.surfaceRun = 9;
        d.shortClipStreak = 2;
        assertTrue(d.applyRespawnReset(1000, 100, true, 10, 20, 30));
        assertFalse(d.applyRespawnReset(1000, 20, false, 20, 30, 40));
        assertEquals(1100, d.respawnGraceUntil);
        assertFalse(d.kbPending || d.kbActive || d.vehicleInit || d.lastPacketGround || d.lastGroundBacked);
        assertEquals(0, d.surfaceRun);
        assertEquals(0, d.shortClipStreak);
        d.kbAwaitPong = d.kbPending = true;
        d.surfaceRun = 9;
        d.afterWorldChange(false, 10, 0, 10, 1200);
        assertFalse(d.kbAwaitPong || d.kbPending);
        assertEquals(0, d.surfaceRun);
    }

    @Test void ghastHoverAndPoweredAscentHaveTheirOwnProfile() {
        assertTrue(VehicleChecks.canFly("happy_ghast"));
        assertFalse(VehicleChecks.canFly("oak_chest_boat"));
        assertFalse(VehicleChecks.canFly("hopper_minecart"));
        double ceiling = VehicleChecks.ghastRiseLimit(.05);
        assertTrue(ceiling > .05 * (5.0 / 3) / .09 && ceiling < 1.2);
        assertTrue(VehicleChecks.ghastRiseLimit(.1) > ceiling);
    }
}
