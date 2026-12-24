package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import java.util.function.IntPredicate;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Combat packet sequences grouped by the client's tick-end markers. */
final class AttackSequences {
    private AttackSequences() {}

    static void analyze(SessionData s, FeatureSet out, IntPredicate continuousUse) {
        if (s.tickEndT.n < 5 || s.protocol >= 0 && s.protocol < 768 || s.swingTick.n != s.swingT.n) return;
        int swing = 0;
        Streak missing = new Streak("cmb.no_swing", 4), using = new Streak("cmb.use_attack", 4);
        Streak multiple = new Streak("cmb.multi_target", 3);
        for (int i = 0; i < s.attacks.size();) {
            var a = s.attacks.get(i++);
            boolean multi = false, valid = a.tick >= 0 && a.targetId > 0;
            while (i < s.attacks.size() && s.attacks.get(i).tick == a.tick) {
                var b = s.attacks.get(i++);
                valid &= b.ping <= 200 && b.targetId > 0 && b.slots == a.slots;
                multi |= b.targetId != a.targetId;
            }
            // Exclude clipped windows, correction bursts, quick swaps and legal spear use.
            var state = a.states == 0 ? null : s.states.get(a.states - 1);
            if (!valid || a.ping > 200 || a.t - s.firstT < 150 || s.lastT - a.t < 150
                    || state != null && (MovementFeatures.exemptMode(state) || state.has(ST_TELEPORT_PENDING
                            | ST_STAFF_FROZEN | ST_AUTH_FROZEN | ST_SLEEPING) || state.ping > 250)
                    || a.moves > 0 && (s.moveEnv.a[a.moves - 1] & (ENV_VEHICLE | ENV_FLYING | ENV_GLIDING)) != 0
                    || PacketFeatures.anyIn(s.slotT, a.t - 200, a.t + 100)
                    || PacketFeatures.anyIn(s.tpSentT, a.t - 500, a.t + 100)
                    || PacketFeatures.anyIn(s.corrT, a.t - 500, a.t + 100)
                    || CombatPredictionEngine.range(s, a.t) > 3) {
                missing.reset(); using.reset(); multiple.reset();
                continue;
            }
            // Judge once per attack tick. Accept either packet order, including
            // swings delayed across one tick boundary. Never reuse a swing.
            while (swing < s.swingT.n && (s.swingTick.a[swing] < a.tick - 1
                    || s.swingTick.a[swing] < a.tick && s.swingT.a[swing] < a.t - 125)) swing++;
            boolean matched = swing < s.swingT.n && (s.swingTick.a[swing] == a.tick
                    || Math.abs(s.swingTick.a[swing] - a.tick) == 1 && Math.abs(s.swingT.a[swing] - a.t) <= 125);
            if (matched) swing++;
            missing.observe(out, a.t, !matched);
            multiple.observe(out, a.t, multi);
            using.observe(out, a.t, stillUsing(s, a, continuousUse));
        }
    }

    // Shield and kinetic charge can stay set server-side after the client stopped using them.
    static boolean continuousUse(int raw) {
        if (raw <= 0) return false;
        var item = net.minecraft.registry.Registries.ITEM.get(raw);
        if (item == null || item.getComponents().contains(net.minecraft.component.DataComponentTypes.KINETIC_WEAPON)) return false;
        return switch (item.getDefaultStack().getUseAction()) {
            case EAT, DRINK, BOW, CROSSBOW -> true;
            default -> false;
        };
    }

    private static boolean stillUsing(SessionData s, SessionData.Attack a, IntPredicate continuousUse) {
        int u = a.uses - 1;
        if (u < 0 || s.useHand.a[u] != 0 || !continuousUse.test(s.useItem.a[u])) return false;
        long use = s.useT.a[u];
        if (a.t - use < 50 || a.t - use > 1500 || a.slots > 0 && s.slotT.a[a.slots - 1] >= use) return false;
        for (int i = a.actions - 1; i >= 0 && s.actionT.a[i] >= use; i--) {
            if (s.actionKind.a[i] == 5 || s.actionKind.a[i] == 6) return false;
        }
        int m = a.moves - 1;
        var state = a.states == 0 ? null : s.states.get(a.states - 1);
        if (m >= 0 && (state == null || s.moveT.a[m] >= state.t)) {
            long t = s.moveT.a[m];
            return t > use && a.t >= t && a.t - t <= 100 && (s.moveEnv.a[m] & ENV_USING_ITEM) != 0;
        }
        return state != null && state.t > use && a.t >= state.t && a.t - state.t <= 150 && state.has(ST_USING_ITEM);
    }

    private static final class Streak {
        private final String key;
        private final int minimum;
        private int count;
        private long last;

        Streak(String key, int minimum) { this.key = key; this.minimum = minimum; }
        void reset() { count = 0; }
        void observe(FeatureSet out, long t, boolean hit) {
            if (t - last > 1500 || t < last || !hit) reset();
            last = t;
            if (hit) count++;
            out.rate(key, count >= minimum ? 1 : 0, 1);
            if (count >= minimum) out.moment(key, t);
        }
    }
}
