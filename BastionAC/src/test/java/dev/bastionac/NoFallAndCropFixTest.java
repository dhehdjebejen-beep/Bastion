package dev.bastionac;

import dev.bastionac.core.PlayerData;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NoFallAndCropFixTest {

    @Test
    void vehicleMountAndDismountClearPendingFall() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "TestPlayer");
        d.pendingFallTick = 120;
        d.pendingFallDescent = 7.5;

        d.noteVehicleState(true, 121);
        assertEquals(-1, d.pendingFallTick);
        assertEquals(0.0, d.pendingFallDescent);

        d.pendingFallTick = 130;
        d.pendingFallDescent = 5.2;
        d.noteVehicleState(false, 131);
        assertEquals(-1, d.pendingFallTick);
        assertEquals(0.0, d.pendingFallDescent);
    }

    @Test
    void nonSetbackTeleportClearsPendingFallButSetbackKeepsIt() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "TestPlayer");
        d.pendingFallTick = 200;
        d.pendingFallDescent = 8.4;

        d.internalSetbackTeleport = true;
        d.beginTeleport(10.0, 64.0, 10.0, 201);
        assertEquals(200, d.pendingFallTick);
        assertEquals(8.4, d.pendingFallDescent);

        d.internalSetbackTeleport = false;
        d.beginTeleport(20.0, 64.0, 20.0, 202);
        assertEquals(-1, d.pendingFallTick);
        assertEquals(0.0, d.pendingFallDescent);
    }
}
