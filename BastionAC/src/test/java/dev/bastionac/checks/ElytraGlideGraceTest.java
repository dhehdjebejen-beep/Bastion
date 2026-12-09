package dev.bastionac.checks;

import dev.bastionac.core.PlayerData;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for sustained elytra gliding (23.11.2026 hotfix):
 * {@link PlayerData#noteGlideState(boolean, long)} previously armed a one-shot
 * 20-tick window on glide start, so any flight longer than 1 second triggered
 * Speed and Fly alerts/setbacks mid-air.
 */
class ElytraGlideGraceTest {

    @Test
    void sustainedGlideStaysMovementExemptWithTail() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "Glider");

        // On foot without gliding: no exemption granted.
        for (long t = 100; t < 110; t++) {
            d.noteGlideState(false, t);
            assertFalse(d.isMovementExempt(t), "on-foot tick " + t + " must not be exempt");
        }

        // Sustained 5-minute glide (6000 ticks): must stay movement-exempt every tick.
        for (long t = 200; t < 6200; t++) {
            d.noteGlideState(true, t);
            assertTrue(d.isMovementExempt(t), "gliding tick " + t + " must remain movement-exempt");
        }

        // Stop gliding at tick 6200: 20-tick landing/momentum tail, then checks resume.
        for (long t = 6200; t < 6220; t++) {
            d.noteGlideState(false, t);
            assertTrue(d.isMovementExempt(t), "post-glide tail tick " + t + " should still be exempt");
        }
        d.noteGlideState(false, 6220);
        assertFalse(d.isMovementExempt(6220), "movement checks must resume after 20-tick post-glide tail");
    }

    @Test
    void vehicleGraceRemainsTransitionOnly() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "Rider");
        d.noteVehicleState(true, 100);
        assertTrue(d.isMovementExempt(100));
        assertTrue(d.isMovementExempt(119));
        d.noteVehicleState(true, 120);
        assertFalse(d.isMovementExempt(120), "sustained vehicle riding must stay transition-only");
    }

    @Test
    void fireworkClientTickFreezeSurvivesWallClockExpiry() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "RocketFreeze");
        d.elytraFireworkUntilTick = 1040;
        d.elytraFireworkClientTicks = 30;
        d.elytraFireworkWallCapTick = 1085;

        // 2-second freeze pushed wall-clock past 1040, but client ticks remain within wall cap.
        assertTrue(d.isFireworkActive(1070));
        d.elytraFireworkClientTicks = 0;
        assertFalse(d.isFireworkActive(1070), "must expire once remaining client rocket ticks drain");
    }

    @Test
    void postGlideGraceExtendsByMovesWithPingWallCap() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "PingGlide");
        d.noteGlideState(true, 1000, 518);
        d.noteGlideState(false, 1001, 518);
        // At 518 ms ping, wall cap extends beyond 20 ticks while moves remain, then clears at moves==0.
        assertTrue(d.isMovementExempt(1030));
        d.elytraGraceMoves = 0;
        assertFalse(d.isMovementExempt(1030));
    }
}
