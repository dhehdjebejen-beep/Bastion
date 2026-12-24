package dev.bastionac.argus;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import dev.bastionac.argus.features.*;
import dev.bastionac.telemetry.*;
import java.util.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Deterministic counterexamples exercise assumptions that are absent from ordinary training. */
final class PhysicalControlsTest {
    static final long T0 = 1_700_000_000_000L;
    static final int FLOOR = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;

    private static SessionWriter start() {
        var w = new SessionWriter("dev", "dev", T0, "f", 1L << 32);
        w.header("{\"uuid\":\"dev\",\"start\":" + T0 + "}");
        w.client(T0,"vanilla",774,"en_us", 12, 1, 127, 0, List.of());
        w.life(T0, LIFE_WORLD, 0, 0, 64, 0);
        return w;
    }

    static SessionWriter.State state(int tick) {
        var st = new SessionWriter.State();
        st.serverTick = tick;
        st.msptAvg = 25;
        st.lastTickMs = 22;
        st.ping = 60;
        st.flags = ST_CHUNK_LOADED | ST_ON_GROUND;
        st.gravity = .08f;
        st.jumpStrength = .42f;
        st.speedAttr = .1f;
        st.stepHeight = .6f;
        st.y = 64;
        return st;
    }

    private static SessionData network(String kind) throws Exception {
        var w = start();
        long length = kind.equals("short") ? 95_000 : 450_000;
        Random r = new Random(844_647_013L);
        TreeMap<Long,List<Runnable>> events = new TreeMap<>();
        for (int i = 0; i <= length / 50; i++) {
            long t = 50L*i;
            long phase = t % 15_000;
            boolean stall = phase < 250;
            long oscillation = Math.abs(500 - t % 1000);
            long c = T0 + t + (kind.equals("clientQueue") && stall ? 250-phase : r.nextInt(6))
                    + (kind.equals("growingQueue") ? oscillation/5 : kind.equals("driftBudget") ? oscillation/13 : 0);
            long s = T0 + t + (kind.equals("serverQueue") && stall ? 250-phase : r.nextInt(5));
            if (i % 20 == 0) {
                var st = state(i);
                events.computeIfAbsent(s, k->new ArrayList<>()).add(()->w.state(s, st));
            }
            events.computeIfAbsent(s, k->new ArrayList<>()).add(()->w.serverTick(s));
            if (!kind.equals("noClock")) events.computeIfAbsent(c, k->new ArrayList<>()).add(()->w.tickEnd(c));
        }
        for (int sent = kind.equals("sampledDownlink") ? 50 : 590; sent < length; sent += 2000) {
            int rtt = path(kind, sent) + r.nextInt(9) - 4;
            long got = T0 + sent + rtt;
            events.computeIfAbsent(got, k->new ArrayList<>()).add(()->w.pong(got,rtt));
        }
        for (int sent = 15000; sent < length; sent += 15000) {
            int extra = switch (kind) {
                case "baseline", "shift", "slope", "jitter", "downlink", "sampledDownlink" -> 0;
                case "outlier" -> sent == 30000 ? 700 : 0;
                case "oneTick" -> 40;
                case "driftBudget" -> 70;
                default -> 140;
            };
            int rtt = path(kind, sent) + extra + r.nextInt(9)-4;
            long got = T0 + sent + rtt;
            events.computeIfAbsent(got, k->new ArrayList<>()).add(()->w.keepAlive(got,rtt));
            if (kind.equals("cohort")) events.get(got).add(()->w.pong(got, 60));
            if (kind.equals("laterProbe")) events.computeIfAbsent(got - 70, k->new ArrayList<>()).add(()->w.pong(got-70,60));
        }
        for (var group : events.values()) group.forEach(Runnable::run);
        return TelemetryReader.readRaw(w.drain());
    }

    private static int path(String kind, int time) {
        return switch (kind) {
            case "shift" -> time < 155000 ? 35 : 180;
            case "slope" -> 25 + time / 3000;
            case "jitter" -> 100 + (int)(80 * Math.sin(time / 470.0));
            // Every outbound packet waits for the same gate. No packet type is inspected.
            case "downlink", "sampledDownlink" -> 60 + Math.max(0, 140 - time % 15_000);
            default -> 60;
        };
    }

    private static SessionData actions(String kind, boolean mine) throws Exception {
        var w = start();
        double x = 0, vx = 0;
        long pos = 0;
        Random rnd = new Random(844_647_014L);
        int nextClick = 0;
        for (int i=0; i<750; i++) {
            long a = T0 + i*50L;
            long t = kind.equals("compressed") ? a - i%10*50L : a + rnd.nextInt(8);
            if (i%20 == 0) {
                var st = state(i);
                if (kind.equals("world")) st.world = 3;
                if (kind.equals("effects")) st.effects = new int[]{3, 1, 400};
                if (kind.equals("creative")) st.gameMode = 1;
                if (kind.equals("largeRtt")) st.ping = 380;
                w.state(a,st);
            }
            boolean ground = !kind.equals("landing") || i%15>0;
            boolean press = !mine && !kind.equals("stationary") && (!kind.equals("inertia") || i%60 < 20);
            if (kind.equals("slowProbe") && i%40==0) w.pong(t,250);
            if (kind.equals("blast") && i%40==0) w.velocity(t,.4,0,0,true);
            if (kind.equals("correction") && i%10==0) w.correction(t,1,x,64,0,x,64,0,1);
            if (kind.equals("teleport") && i%10==0) w.teleportSent(t,i,x,64,0,0);
            int extra = switch(kind) {
                case "ice" -> ENV_ICE;
                case "water" -> ENV_LIQUID;
                case "vehicle" -> ENV_VEHICLE;
                case "pushable" -> ENV_PUSHABLE_NEAR;
                default -> 0;
            };
            w.env(t,(ground ? FLOOR : 0) | extra);
            if (!kind.equals("noInput")) w.input(t,press || kind.equals("stale") ? IN_FORWARD : 0);
            if (kind.equals("stale")) press = i%60 < 20;
            if (Math.abs(vx)<.003) vx=0;
            if (press) vx+=.098;
            x+=vx;
            vx*=.546;
            w.move(t, true, x, ground ? 64 : 64.1, 0, true, kind.equals("sideways") ? 0 : -90, 0, ground, false);
            if (mine) {
                if (i % 15 == 0) {
                    pos = MiningFeatures.pack(i/15 % 4,65,0);
                    w.action(t,0,pos,1,i,1,9,1,1);
                }
                if (i%15 == 1 && kind.equals("swap")) w.slot(t,(i/15)%9);
                if (i%15 == (kind.equals("normal") ? 9 : 3)) w.action(t,2,pos,1,i,1,0,kind.equals("tool") ? 2 : 1,1);
            } else if (i >= nextClick && (!(kind.equals("inertia") || kind.equals("stale")) || i%60 >= 20)) {
                nextClick = i + 3 + rnd.nextInt(5);
                boolean open = kind.equals("container");
                w.click(t + rnd.nextInt(3),kind.equals("mismatch") || open ? 4 : 0,1,0,
                        kind.equals("drag") ? 5 : open ? 1 : 0,open);
                if (kind.equals("closed")) w.close(t+4,0);
            }
            w.tickEnd(t+5);
        }
        return TelemetryReader.readRaw(w.drain());
    }

    @Test void delayAloneDoesNotEstablishRepeatedOvertakes() throws Exception {
        var isolated = Physical.net(network("isolatedChannel"));
        for (String kind : List.of("baseline", "shift", "slope", "jitter", "outlier", "oneTick", "cohort",
                "clientQueue", "serverQueue", "growingQueue", "driftBudget", "noClock", "short", "isolatedChannel",
                "laterProbe", "downlink", "sampledDownlink")) {
            var s = network(kind);
            var fs = new FeatureSet();
            PacketFeatures.analyze(s,fs);
            var n = Physical.net(s);
            assertEquals(Set.of("isolatedChannel","laterProbe","downlink").contains(kind), n.sustained(), kind);
            if (kind.equals("downlink")) assertEquals(isolated,n);
            assertEquals(kind.equals("laterProbe"), positive(fs,"pkt.overtakes"), kind);
        }
    }

    private static boolean positive(FeatureSet fs, String key) {
        var v = fs.value(Features.spec(key));
        return v != null && v.value() > 0;
    }

    @Test void containersAndCoastingAreNotPropelledPlayerInventoryClicks() throws Exception {
        for (String kind : List.of("inertia","stale","ice","water","vehicle","pushable","compressed","blast","closed",
                "world","correction","teleport","creative","largeRtt","noInput","sideways","mismatch","drag",
                "stationary","slowProbe","active","container")) {
            SessionData s = actions(kind,false);
            var fs = new FeatureSet();
            PacketFeatures.analyze(s,fs);
            assertEquals(kind.equals("active"),positive(fs,"inv.drive_series"),kind);
        }
    }

    @Test void twoClockCheckRequiresStableGroundAndTool() throws Exception {
        for (String kind : List.of("landing","swap","tool","normal","creative","largeRtt","world","effects","water","compressed","early")) {
            SessionData s = actions(kind,true);
            var fs = new FeatureSet();
            WorldFeatures.analyze(s,fs);
            assertEquals(kind.equals("early"),positive(fs,"mine.short_series"),kind);
        }
    }
}
