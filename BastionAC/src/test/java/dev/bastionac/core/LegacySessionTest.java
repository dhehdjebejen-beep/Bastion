package dev.bastionac.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LegacySessionTest {
    @Test void protocolCanResolveAfterJoinAndSurvivesTransientUnknown() {
        var data = new PlayerData(UUID.randomUUID(), "test");
        assertFalse(ClientVersion.legacy(-1));
        for (int p : new int[]{0, 47, 767}) {
            data.resolveProtocol(p);
            data.resolveProtocol(-1);
            assertEquals(p, data.clientProtocol);
            assertEquals(2, data.tickEndKind);
            assertTrue(data.clientVersionLabel.contains(ClientVersion.REDUCED));
        }
        for (int p : new int[]{768, 774, 775, 776, 777}) {
            data.resolveProtocol(p);
            assertFalse(data.clientVersionLabel.contains(ClientVersion.REDUCED));
            assertNotEquals(2, data.tickEndKind);
            if (p >= 775) assertTrue(data.clientVersionLabel.startsWith("26." + (p - 774)));
        }
    }

    @Test void shortEntryRejectsGrazingAndAlreadyEmbeddedPositions() {
        assertTrue(CorrectionTracker.entersCube(-.31, .5, .61, .1));
        assertTrue(CorrectionTracker.entersCube(.6, 1.31, 0, -.61));
        assertFalse(CorrectionTracker.entersCube(-.31, .01, .61, 0));
        assertFalse(CorrectionTracker.entersCube(.1, .2, .5, .3));
        assertFalse(CorrectionTracker.entersCube(-.31, .5, .31, 0));
        assertFalse(CorrectionTracker.entersCube(-.31, .5, 1.1, 0));
        assertFalse(CorrectionTracker.entersCube(-.31, .5, Double.NaN, 0));
    }

    @Test void storageStaysVisibleNearInteractionsInMotionAndWhenLinked() {
        assertTrue(EspShield.exposeStorage(144, 0, false, false));
        assertTrue(EspShield.exposeStorage(900, .1, false, false));
        assertTrue(EspShield.exposeStorage(900, 0, true, false));
        assertTrue(EspShield.exposeStorage(900, 0, false, true));
        assertFalse(EspShield.exposeStorage(900, 0, false, false));
    }

    @Test void disconnectClearsOnlyThatConnectionsChannelSnapshots() {
        Object a = new Object(), b = new Object();
        ChannelLedger.noteRegister(a, List.of("test:one"));
        ChannelLedger.noteRegister(b, List.of("test:two"));
        var copy = ChannelLedger.declared(a);
        ChannelLedger.forget(a);
        assertEquals(Set.of("test:one"), copy);
        assertTrue(ChannelLedger.active(a).isEmpty());
        assertTrue(ChannelLedger.declared(a).isEmpty());
        assertEquals(Set.of("test:two"), ChannelLedger.active(b));
        ChannelLedger.forget(b);
    }
}
