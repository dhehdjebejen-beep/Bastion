package dev.bastionac.argus;

import dev.bastionac.config.ACConfig;
import dev.bastionac.checks.MovementChecks;
import dev.bastionac.core.PlayerData;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class LagBurstRegressionTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String CASE = "case_lag_burst";
    private static final String FIXTURE = "/dev/bastionac/argus/case_lag_burst.btl.gz";
    private static final long START = 1_700_000_000_000L;

    private static InputStream recordedStream() {
        InputStream in = LagBurstRegressionTest.class.getResourceAsStream(FIXTURE);
        assertNotNull(in, "the anonymized recorded burst must ship with the regression");
        return in;
    }

    private static SessionData recordedSession() throws Exception {
        try (InputStream in = new GZIPInputStream(recordedStream())) {
            return TelemetryReader.readRaw(in.readAllBytes());
        }
    }

    private static PlayerData player(int tickEndKind) {
        PlayerData d = new PlayerData(PLAYER, CASE);
        d.tickEndKind = tickEndKind;
        return d;
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void recordedCatchupAcrossJoinGraceDoesNotOverdrawTimer(int initialClockKind) throws Exception {
        SessionData s = recordedSession();
        PlayerData d = player(initialClockKind);
        ACConfig.General cfg = new ACConfig.General();
        long graceEnd = s.startMs + 10_000;
        double worst = 0;
        int alerts = 0;
        boolean observedWholeConnectionStall = false;
        Rtts rtts = new Rtts();

        for (int i = 0; i < s.tickEndT.n; i++) {
            long at = s.tickEndT.a[i];
            boolean exempt = at < graceEnd;
            if (!exempt) d.tickEndKind = 1;
            rtts.through(s, d, at);
            double ahead = MovementChecks.timerOverdraw(d, at, true, exempt, cfg);
            if (ahead > 0 && MovementChecks.shouldFlagTimer(d, ahead, at)) alerts++;
            if (exempt) assertEquals(0.0, d.timer.balance(), 1e-9, "the existing grace reset remains intact");
            worst = Math.min(worst, d.observedTimerBalance());
            if (at >= s.startMs + 10_141 && at <= s.startMs + 10_150) {
                observedWholeConnectionStall |= d.netStalledNear(at) && d.tickStallMs() >= 1_390;
            }
        }

        assertEquals(0, alerts, "only a proven network burst may recover its lost wait");
        assertEquals(-44.0, worst, 0.001, "the recorded clock never gained 400 ms");
        assertTrue(observedWholeConnectionStall, "Blink must see the tick stall before the grace boundary");
        assertEquals(s.tickEndT.n, d.clientTicks());
        assertEquals(Map.of("timer", 1L, "blink", 1L),
                s.flagCheck.stream().collect(java.util.stream.Collectors.groupingBy(k -> k, java.util.stream.Collectors.counting())));
        assertTrue(s.pongRtt.n > 0);
        assertTrue(java.util.stream.IntStream.range(0, s.pongRtt.n).anyMatch(i -> s.pongRtt.a[i] == 1391));
    }

    @Test
    void recordedLagBurstStaysCleanWithItsOriginalSignals(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(CASE + ".btl.gz");
        try (InputStream in = recordedStream()) {
            Files.copy(in, file);
        }
        CaseFile c = new CaseFile();
        c.uuid = PLAYER.toString();
        c.name = CASE;
        c.addSignal(new Signal(START, PLAYER, CASE, Signal.Kind.ALERT, "timer VL 5.0: queued ticks"));
        c.addSignal(new Signal(START, PLAYER, CASE, Signal.Kind.PROBE_BURST, "timer+blink"));

        Analysis.Output out = analyze(file, Argus.signalEvidence(c));
        assertNull(out.error);
        assertEquals(Map.of("timer", 1, "blink", 1), out.flagsByCheck);
        assertEquals(0.45, out.result.signalEvidence(), 1e-9);
        assertEquals(0.0, out.result.evidence(), 1e-9);
        assertEquals(0, out.features.acc("move.vert_teleport").momentTotal);
        assertEquals(0, out.features.acc("move.ground_spoof").momentTotal);
        assertFalse(out.result.hardHit());
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(out.result, new ACConfig.ArgusCfg()));
    }

    @Test
    void stableLowPingGroundSpoofAndVerticalTeleportStillConvict(@TempDir Path dir) throws Exception {
        SessionWriter w = new SessionWriter(PLAYER.toString(), "case_stable_cheat", START, "test", 1L << 30);
        w.header("{\"uuid\":\"" + PLAYER + "\",\"name\":\"case_stable_cheat\",\"start\":" + START + ",\"protocol\":776}");
        w.env(START, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.ground(START, 1);
        w.speed(START, 0.1f);
        long t = START;

        for (int i = 0; i < 800; i++) {
            t += 50;
            w.move(t, true, 0, 64, 0, false, 0, 0, true, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) w.state(t, state(64));
            if (i % 40 == 0) w.pong(t, 20);
        }
        for (int i = 0; i < 60; i++) {
            t += 50;
            w.move(t, true, 0, 64, 0, false, 0, 0, false, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) {
                w.state(t, state(64));
                w.flag(t, "groundspoof", 6, "onGround=false on verified floor");
            }
            if (i % 40 == 0) w.pong(t, 20);
        }
        double y = 64;
        w.env(t, 0);
        for (int i = 0; i < 4; i++) {
            t += 50;
            y -= 100;
            w.move(t, true, 0, y, 0, false, 0, 0, true, false);
            w.tickEnd(t + 1);
            w.flag(t, "bigmove", 5 * (i + 1), "vertical displacement -100 blocks");
        }
        Path file = dir.resolve("case_stable_cheat.btl.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(w.drain());
        }

        Analysis.Output out = analyze(file, 0);
        assertNull(out.error);
        assertEquals(4.0, out.features.acc("move.vert_teleport").num, 1e-9);
        assertTrue(out.features.acc("move.ground_spoof").num >= 60);
        assertTrue(out.result.strong() >= 2, "both existing movement checks must remain strong");
        assertTrue(out.result.hardHit());
        assertTrue(out.result.signalEvidence() > 1, "repeated distinct checks retain their signal weight");
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(out.result, new ACConfig.ArgusCfg()));
    }

    @Test
    void stableLowPingTimerOverdrawIsNotForgivenAfterGrace() {
        PlayerData d = player(1);
        ACConfig.General cfg = new ACConfig.General();
        long now = START;
        long firstOverdraw = -1;
        boolean alerted = false;
        d.noteNetworkRtt(START, 20);
        for (int i = 0; i < 650; i++) {
            now += 45;
            double ahead = MovementChecks.timerOverdraw(d, now, true, now < START + 10_000, cfg);
            if (ahead > 0) {
                if (firstOverdraw < 0) firstOverdraw = now;
                assertFalse(d.provenTimerLag(now));
                if (MovementChecks.shouldFlagTimer(d, ahead, now)) {
                    alerted = true;
                    break;
                }
            }
        }
        assertTrue(firstOverdraw > 0 && firstOverdraw <= START + 15_500, "the existing overdraw threshold still catches stable acceleration");
        assertTrue(alerted && now <= START + 21_000, "the existing repeated-overdraw buffer must still alert");
        assertFalse(d.netStalledNear(now));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void nativeTeleportGraceKeepsTheWaitThatPaysForQueuedTicks(int tickEndKind) {
        PlayerData d = player(tickEndKind);
        ACConfig.General cfg = new ACConfig.General();
        long now = START;
        for (int i = 0; i < 200; i++) d.recordTimerArrival(now += 50, true, false, 30_000);
        d.noteNetworkRtt(now, 20);
        d.beginTeleport(0, 64, 0, 200);
        now += 1500;
        d.noteNetworkRtt(now, 700);
        for (int i = 0; i < 10; i++) {
            assertFalse(d.recordTimerArrival(now, true, d.isFullyExempt(201), 30_000));
        }
        d.teleportPending = false;
        boolean recovered = false;
        for (int i = 0; i < 20; i++) {
            double ahead = MovementChecks.timerOverdraw(d, now, true, d.isFullyExempt(202), cfg);
            assertEquals(0.0, ahead, 1e-9, "the partial burst crossing a confirmed teleport keeps its verified wait");
            recovered |= d.provenTimerLag(now);
        }
        assertTrue(recovered);
        MovementChecks.timerOverdraw(d, now + 50, true, false, cfg);
        assertEquals(0.0, d.timer.balance(), 1e-9);
    }

    @Test
    void confirmedNetworkSpikeDoesNotPardonExcessTicks() {
        PlayerData d = player(1);
        ACConfig.General cfg = new ACConfig.General();
        long now = START;
        for (int i = 0; i < 200; i++) MovementChecks.timerOverdraw(d, now += 50, true, true, cfg);
        d.noteNetworkRtt(now, 20);
        now += 1000;
        d.noteNetworkRtt(now, 700);
        int alerts = 0;
        for (int i = 0; i < 70; i++) {
            double ahead = MovementChecks.timerOverdraw(d, now, true, false, cfg);
            if (ahead > 0 && MovementChecks.shouldFlagTimer(d, ahead, now)) alerts++;
        }
        assertTrue(alerts > 0, "a one-second wait cannot buy 70 ticks of acceleration");
        assertTrue(d.observedTimerBalance() < -400);
        assertFalse(d.provenTimerLag(now));
        assertFalse(d.netStalledNear(now), "excess ticks must not gain a Blink exemption either");
    }

    @Test
    void delayedPongWithoutTickStallDoesNotPardonTimerGain() {
        PlayerData d = player(1);
        ACConfig.General cfg = new ACConfig.General();
        MovementChecks.timerOverdraw(d, START, true, true, cfg);
        d.noteNetworkRtt(START, 20);
        int alerts = 0;
        for (int i = 1; i <= 120; i++) {
            long now = START + i * 30L;
            if (i == 24) d.noteNetworkRtt(now, 700);
            double ahead = MovementChecks.timerOverdraw(d, now, true, false, cfg);
            if (ahead > 0 && MovementChecks.shouldFlagTimer(d, ahead, now)) alerts++;
        }
        assertTrue(alerts > 0);
        assertFalse(d.netStalledNear(START + 3600));
    }

    @Test
    void steadyHighRttAloneDoesNotCreateNetworkProof() {
        PlayerData d = player(1);
        ACConfig.General cfg = new ACConfig.General();
        long now = START;
        for (int i = 0; i < 200; i++) MovementChecks.timerOverdraw(d, now += 50, true, true, cfg);
        d.noteNetworkRtt(now, 900);
        now += 1500;
        d.noteNetworkRtt(now, 1400);
        MovementChecks.timerOverdraw(d, now, true, false, cfg);
        assertFalse(d.provenTimerLag(now), "a high RTT without a fresh jump from a known low RTT proves no lost network wait");
        assertFalse(d.netStalledNear(now), "a gap first observed during grace needs network proof for Blink too");
    }

    @Test
    void authenticationFreezeStillResetsTheClock() {
        PlayerData d = player(1);
        d.recordTimerArrival(START, true, false, 30_000);
        d.authFrozen = true;
        for (int i = 0; i < 60; i++) assertFalse(d.recordTimerArrival(START + 1500, true, false, 30_000));
        d.authFrozen = false;
        assertTrue(d.recordTimerArrival(START + 1500, true, false, 30_000));
        assertEquals(0.0, d.timer.balance(), 1e-9);
    }

    @Test
    void legacyMovementClockStillResetsDuringGrace() {
        PlayerData d = player(2);
        d.recordTimerArrival(START, false, false, 30_000);
        for (int i = 0; i < 60; i++) assertFalse(d.recordTimerArrival(START + 1500, false, true, 30_000));
        assertTrue(d.recordTimerArrival(START + 1500, false, false, 30_000));
        assertEquals(0.0, d.timer.balance(), 1e-9);
        assertFalse(d.recordTimerArrival(START + 1550, true, false, 30_000));
        assertFalse(d.netStalledNear(START + 1550));
    }

    private static Analysis.Output analyze(Path file, double signals) {
        Analysis.Input in = new Analysis.Input();
        in.uuid = PLAYER.toString();
        in.name = CASE;
        in.file = file;
        in.signalEvidence = signals;
        return Analysis.run(in, new Baselines(), new Calibration());
    }

    private static SessionWriter.State state(double y) {
        SessionWriter.State st = new SessionWriter.State();
        st.msptAvg = 8;
        st.lastTickMs = 8;
        st.ping = 20;
        st.y = y;
        st.health = 20;
        st.food = 20;
        st.speedAttr = 0.1f;
        st.gravity = 0.08f;
        st.jumpStrength = 0.42f;
        st.stepHeight = 0.6f;
        st.flags = ST_CHUNK_LOADED;
        return st;
    }

    private static final class Rtts {
        int pong, keepAlive;

        void through(SessionData s, PlayerData d, long at) {
            while (pong < s.pongT.n || keepAlive < s.keepAliveT.n) {
                long p = pong < s.pongT.n ? s.pongT.a[pong] : Long.MAX_VALUE;
                long k = keepAlive < s.keepAliveT.n ? s.keepAliveT.a[keepAlive] : Long.MAX_VALUE;
                if (Math.min(p, k) > at) return;
                if (p <= k) {
                    d.noteNetworkRtt(p, s.pongRtt.a[pong++]);
                } else {
                    d.noteNetworkRtt(k, s.keepAliveRtt.a[keepAlive++]);
                }
            }
        }
    }
}
