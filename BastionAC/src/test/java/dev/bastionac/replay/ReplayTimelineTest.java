package dev.bastionac.replay;

import dev.bastionac.argus.CaseFile;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static dev.bastionac.argus.features.MiningFeatures.pack;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class ReplayTimelineTest {
    @TempDir Path root;

    private SessionWriter writer() {
        var w = new SessionWriter("p", "Test", 1000, "test", 1 << 20);
        w.header("{\"start\":1000,\"name\":\"Test\",\"uuid\":\"p\"}");
        return w;
    }

    private Path save(SessionWriter w) throws IOException {
        Path file = Files.createDirectories(root.resolve("day")).resolve("test.btl.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(w.drain());
        }
        return file;
    }

    @Test void recordedDecemberV1PreservesTeleportsAndTheTwoFlagsInsideOneTick() throws Exception {
        Path file = root.resolve("archive.btl.gz");
        try (var archive = getClass().getResourceAsStream("/dev/bastionac/argus/case_lag_burst.btl.gz")) {
            assertNotNull(archive);
            Files.copy(archive, file);
        }
        ReplayTimeline t = ReplayTimeline.load(file);
        long start = 1_796_417_290_052L;
        assertEquals(1, t.formatVersion());
        assertEquals(start, t.startMs());
        assertEquals(-23.5, t.seek(start).x());
        assertEquals(13949.312, t.seek(start + 1).x(), .001);
        assertTrue(t.seek(start + 1000).vehicle());
        assertFalse(t.seek(start + 6000).vehicle());
        assertEquals(2, t.flags().size());
        var timer = t.nextFlagAfter(start).orElseThrow();
        assertEquals("timer", timer.check());
        assertEquals(start + 10_149, timer.t());
        var blink = t.nextFlagAfter(timer.t()).orElseThrow();
        assertEquals("blink", blink.check());
        assertEquals(timer, t.prevFlagBefore(blink.t()).orElseThrow());
        assertEquals(List.of(timer, blink), t.seek(blink.t()).flags());
        assertEquals(13970.212, t.seek(start + 22_691).corrections().getFirst().x(), .001);
        assertEquals(timer, t.seek(timer.t()).flag());
    }

    @Test void windowKeepsIndependentMovementRotationAndPriorInput() throws Exception {
        var w = writer();
        w.move(1000, true, -4, 64, 3, true, 179, -175, true, false);
        w.input(1010, IN_FORWARD | IN_LEFT | IN_SNEAK);
        w.slot(1020, 7);
        w.pong(1030, 88);
        w.move(1100, true, 0, 66, 7, false, 0, 0, false, false);
        w.move(1200, false, 0, 0, 0, true, -179, 175, true, false);
        w.move(1300, true, 8, 68, 11, false, 0, 0, true, false);
        w.flag(1050, "outside", 2, "");
        w.flag(1120, "first", 1.5, "details");
        w.flag(1120, "second", 3, "");
        w.flag(1200, "third", 4, "");
        w.flag(1260, "outside", 5, "");
        var t = ReplayTimeline.load(save(w), 1075, 1250);
        assertEquals(2, t.formatVersion());
        assertEquals(1075, t.seek(-1).t());
        assertEquals(1250, t.seek(Long.MAX_VALUE).t());
        assertEquals(-1, t.seek(1075).x());
        assertTrue(t.seek(1075).ground());
        assertEquals(180, t.seek(1100).yaw(), .001);
        assertEquals(-180, t.seek(1100).pitch(), .001);
        var frame = t.seek(1150);
        assertEquals(2, frame.x());
        assertEquals(66.5, frame.y());
        assertEquals(8, frame.z());
        assertFalse(frame.ground());
        assertTrue(frame.crouching());
        assertEquals(7, frame.slot());
        assertEquals(88, frame.ping());
        assertEquals(IN_FORWARD | IN_LEFT | IN_SNEAK, frame.input());
        assertEquals(3, t.flags().size());
        assertEquals(2, frame.flags().size());
        assertTrue(t.prevFlagBefore(1120).isEmpty());
        assertEquals("second", t.prevFlagBefore(1200).orElseThrow().check());
        assertEquals("third", t.nextFlagAfter(1120).orElseThrow().check());
        assertTrue(t.nextFlagAfter(1200).isEmpty());
        assertEquals(frame, t.seek(1150));
    }

    @Test void outOfOrderBurstsAndResetsDoNotInterpolateAcrossWorlds() throws Exception {
        var w = writer();
        w.move(1000, true, 0, 64, 0, false, 0, 0, false, false);
        w.move(1200, true, 3, 64, 0, false, 0, 0, true, false);
        w.move(1100, true, 1, 64, 0, false, 0, 0, true, false);
        w.move(1200, true, 5, 64, 0, false, 0, 0, false, false);
        w.input(1200, IN_RIGHT);
        w.vehicle(1210, true, 3, 4);
        w.life(1300, LIFE_WORLD, 1, -500, 77, 500);
        w.move(1400, true, -496, 78, 504, false, 0, 0, true, false);
        var t = ReplayTimeline.load(save(w));
        assertEquals(3, t.seek(1150).x());
        assertTrue(t.seek(1150).ground());
        assertFalse(t.seek(1250).ground());
        assertTrue(t.seek(1250).vehicle());
        assertEquals(5, t.seek(1299).x());
        assertEquals(-500, t.seek(1300).x());
        var after = t.seek(1350);
        assertEquals(-498, after.x());
        assertEquals(1, after.world());
        assertEquals(0, after.yaw());
        assertEquals(0, after.input());
        assertFalse(after.vehicle());
    }

    @Test void trackedStateTargetCoordinatesSwingsAndExpiryFollowThePlaybackClock() throws Exception {
        var w = writer();
        var state = new SessionWriter.State();
        state.x = 10;
        state.y = 64;
        state.z = -3;
        state.flags = ST_ON_GROUND | ST_SNEAKING;
        state.ping = 77;
        w.state(1000, state);
        w.target(1010, 4, 2, 1, -1, .3f, 1.8f);
        w.vehicle(1050, true, 5, 6);
        w.vehicle(1100, false, 0, 0);
        w.env(1150, ENV_GLIDING);
        w.swing(1160, 0);
        w.swing(1180, 1);
        w.flag(1200, "check", 4, "");
        w.correction(1200, CORR_COLLIDE, 9, 63, -3, 10, 64, -3, 1);
        var attack = new SessionWriter.Attack();
        attack.targetId = 4;
        attack.cx = 13;
        attack.cy = 65;
        attack.cz = -6;
        w.attack(1210, attack);
        state.flags = ST_SWIMMING;
        w.state(3000, state);
        var t = ReplayTimeline.load(save(w));
        assertEquals(77, t.seek(1000).ping());
        var box = t.targetsAt(1010).getFirst();
        assertEquals(12, box.x());
        assertEquals(66.27, box.y(), .001);
        assertEquals(-4, box.z());
        assertTrue(t.seek(1099).vehicle());
        assertFalse(t.seek(1100).vehicle());
        assertTrue(t.seek(1150).gliding());
        assertEquals(List.of(new ReplayTimeline.Swing(1180, 1)), t.swings(1160, 1250));
        assertEquals(1, t.targetsAt(1210).size());
        assertEquals(13, t.targetsAt(1210).getFirst().x());
        assertTrue(t.targetsAt(1210).getFirst().attack());
        assertTrue(t.targetsAt(1600).isEmpty());
        assertEquals(1, t.seek(1949).corrections().size());
        assertTrue(t.seek(1950).corrections().isEmpty());
        assertNotNull(t.seek(2699).flag());
        assertNull(t.seek(2700).flag());
        assertTrue(t.seek(3000).swimming());
        assertFalse(t.seek(3000).gliding());
    }

    @Test void blockChangesUndoAcrossSnapshotBoundariesAndViewersAreIndependent() throws Exception {
        var w = writer();
        w.life(1000, LIFE_WORLD, 0, -1, 64, 16);
        int[] cells = new int[TERRAIN_CELLS];
        Arrays.fill(cells, -1);
        cells[364] = 0;
        cells[364 + 81 - 9 + 3] = 24;
        long pos = pack(-1, 64, 16), neighbour = pack(0, 63, 19), other = pack(1, 64, 16);
        w.flag(1100, "terrain", 1, "", pos, () -> cells);
        w.place(1200, 0, pack(-1, 63, 16), 1, .5f, 1, .5f, false, 10, 1);
        w.place(1220, 0, pack(-1, 63, 16), 1, .5f, 1, .5f, false, 77, 2);
        w.broken(1300, pos, 55, 1);
        w.broken(1300, other, 17, 6);
        w.broken(1400, neighbour, 24, 2);
        w.place(1400, 0, pack(-1, 63, 19), 5, 1, .5f, .5f, false, 10, 3);
        w.life(1450, LIFE_WORLD, 1, -1, 64, 16);
        w.broken(1500, pos, 93, 1);
        var history = ReplayTimeline.load(save(w)).blocks();
        var a = history.cursor(id -> id == 10 ? 55 : -1);
        var b = history.cursor(id -> -1);
        var client = new HashMap<Long, Integer>();
        ReplayBlocks.Sink send = (p, raw) -> {
            if (raw == ReplayBlocks.RESTORE) client.remove(p);
            else client.put(p, raw);
        };
        a.seek(1250, 0, -1, 1, c -> true, send);
        assertEquals(Map.of(pos, 55, neighbour, 24, other, 17), client);
        a.seek(1400, 0, -1, 1, c -> true, send);
        assertEquals(Map.of(pos, 0, neighbour, 55, other, 0), client);
        var second = new HashMap<Long, Integer>();
        b.seek(1250, 0, -1, 1, c -> true, second::put);
        assertEquals(Map.of(pos, 0, neighbour, 24, other, 17), second);
        a.seek(1250, 0, -1, 1, c -> true, send);
        assertEquals(55, client.get(pos));
        a.seek(1150, 0, -1, 1, c -> true, send);
        assertEquals(0, client.get(pos));
        a.seek(1000, 0, -1, 1, c -> true, send);
        assertEquals(Map.of(other, 17), client);
        a.seek(1450, 1, -1, 1, c -> true, send);
        assertEquals(Map.of(pos, 93), client);
        a.seek(1451, 1, -1, 1, c -> true, (p, raw) -> fail("unchanged cell resent"));
        client.clear();
        a.invalidate(new ReplayBlocks.Chunk(1, -1, 1));
        a.seek(1451, 1, -1, 1, c -> true, send);
        assertEquals(Map.of(pos, 93), client);
        a.clear(send);
        assertTrue(client.isEmpty());
        assertEquals(24, second.get(neighbour));
    }

    @Test void caseAddsFifteenSecondsAndDirectFileKeepsTheEntireSession() throws Exception {
        var w = writer();
        w.move(1000, true, 1, 70, 2, true, 45, 0, true, false);
        w.place(1200, 0, pack(1, 68, 2), 1, .5f, 1, .5f, false, 7, 1);
        w.flag(3000, "outside", 1, "");
        w.flag(20000, "inside", 2, "");
        w.move(51000, true, 51, 70, 2, false, 0, 0, true, false);
        var name = save(w).getFileName().toString();
        var c = new CaseFile();
        c.uuid = "p";
        c.sessionFiles.add(name);
        c.openedAt = 20000;
        c.lastSignalAt = 25000;
        var clip = ReplaySource.incident(c).read(root);
        assertEquals(5000, clip.startMs());
        assertEquals(40000, clip.endMs());
        assertEquals(1, clip.flags().size());
        assertEquals(5, clip.at(clip.startMs()).seek(clip.startMs()).x());
        var blocks = new HashMap<Long, Integer>();
        clip.at(5000).blocks().cursor(i -> 23).seek(5000, 0, 0, 0, chunk -> true, blocks::put);
        assertEquals(Map.of(pack(1, 69, 2), 23), blocks);
        c.windowFrom = 27000;
        c.windowTo = 30000;
        assertEquals(12000, ReplaySource.incident(c).read(root).startMs());
        var full = ReplaySource.file(name).read(root);
        assertEquals(1000, full.startMs());
        assertEquals(51000, full.endMs());
        assertEquals(2, full.flags().size());
        assertThrows(IOException.class, () -> ReplaySource.file("../day/" + name).read(root));
        c.uuid = "someone-else";
        assertThrows(IOException.class, () -> ReplaySource.incident(c).read(root));
    }

    @Test void reconnectKeepsFlagOffsetsAndResetsPoseTerrainAndControlsInBothDirections() throws Exception {
        var first = writer();
        first.life(1000, LIFE_WORLD, 0, 10, 64, 0);
        first.input(1100, IN_FORWARD);
        first.env(1200, ENV_GLIDING);
        first.place(1300, 0, pack(10, 63, 0), 1, .5f, 1, .5f, false, 10, 1);
        first.flag(1400, "before", 3, "");
        first.tickEnd(2000);
        Path early = Files.move(save(first), root.resolve("first.btl.gz"));
        var next = new SessionWriter("p", "Test", 10000, "test", 4096);
        next.header("{\"start\":10000,\"name\":\"Test\",\"uuid\":\"p\"}");
        next.life(10000, LIFE_WORLD, 0, -90, 70, 0);
        next.flag(10020, "after", 2, "");
        next.tickEnd(11000);
        Path late = save(next);
        var c = new CaseFile();
        c.uuid = "p";
        c.sessionFiles.add(late.getFileName().toString());
        c.sessionFiles.add(early.getFileName().toString());
        c.openedAt = 1400;
        c.lastSignalAt = 10020;
        var replay = ReplaySource.incident(c).read(root);
        assertEquals(List.of("before", "after"), replay.flags().stream().map(ReplayTimeline.Flag::check).toList());
        Runnable noop = () -> {};
        var control = new ReplayController(replay, 1000, noop, noop, noop, noop);
        assertTrue(replay.at(control.time()).seek(control.time()).gliding());
        control.tick();
        assertEquals(10000, control.time());
        var fresh = replay.at(control.time());
        assertEquals(-90, fresh.seek(10000).x());
        assertFalse(fresh.seek(10000).gliding());
        assertEquals(0, fresh.seek(10000).input());
        fresh.blocks().cursor(i -> 23).seek(10000, 0, 0, 0, chunk -> true, (p, raw) -> fail("old placement"));
        control.click(0);
        assertEquals(2000, control.time());
        assertEquals(10, replay.at(control.time()).seek(control.time()).x());
        control.click(4);
        assertEquals(10020, control.time());
        control.jump(400);
        assertEquals("before", replay.at(control.time()).seek(control.time()).flag().check());
    }

    @Test void lastEnvironmentIsVisibleButHalfWrittenTerrainDoesNotExtendTheReplay() throws Exception {
        var w = writer();
        w.life(1000, LIFE_WORLD, 0, 1, 64, 1);
        w.env(1200, ENV_GLIDING);
        var clip = ReplayTimeline.load(save(w));
        assertEquals(1200, clip.endMs());
        assertTrue(clip.seek(1200).gliding());
        var incomplete = writer();
        incomplete.life(1000, LIFE_WORLD, 0, 1, 64, 1);
        incomplete.flag(1200, "cut", 1, "", pack(1, 64, 1), () -> new int[TERRAIN_CELLS]);
        byte[] raw = incomplete.drain();
        var data = TelemetryReader.readRaw(Arrays.copyOf(raw, raw.length - 1));
        assertTrue(data.truncated);
        assertTrue(data.terrainSnaps.isEmpty());
    }

    @Test void incompleteSessionRemainsSeekableOnlyWithCoordinates() throws Exception {
        var w = writer();
        w.move(1000, true, 1, 70, 2, true, 45, 0, true, false);
        w.flag(1020, "cut", 1, "incomplete");
        byte[] raw = w.drain();
        var data = TelemetryReader.readRaw(Arrays.copyOf(raw, raw.length - 3));
        var t = new ReplayTimeline(data, 0, 2000);
        assertTrue(t.truncated());
        assertEquals(1000, t.endMs());
        assertTrue(t.flags().isEmpty());
        var empty = writer();
        empty.tickEnd(1200);
        assertThrows(IllegalArgumentException.class, () -> ReplayTimeline.load(save(empty)));
    }
}
