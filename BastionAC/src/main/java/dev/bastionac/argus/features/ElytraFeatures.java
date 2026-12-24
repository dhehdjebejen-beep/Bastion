package dev.bastionac.argus.features;

import dev.bastionac.checks.ElytraChecks;
import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/**
 * Argus movement features dedicated to Elytra gliding sessions (4.1.0).
 *
 * <p>Uses the exact 1:1 vanilla {@code calcGlidingVelocity} / rocket math from
 * {@link ElytraChecks} and the explicit {@code R_FIREWORK}/{@code ENV_FIREWORK}
 * stream (falling back to rocket item uses on older v1 session files). Soft features
 * only until live server baselines accumulate.
 */
public final class ElytraFeatures {

    private static final int EXCLUDE = ENV_SUPPORT | ENV_LIQUID | ENV_CLIMBABLE | ENV_WEB
            | ENV_POWDER | ENV_BUBBLE | ENV_SLIME | ENV_BED
            | ENV_LEVITATION | ENV_SLOW_FALLING | ENV_VEHICLE | ENV_RIPTIDE | ENV_FLYING;

    private ElytraFeatures() {}

    public static void analyze(SessionData s, FeatureSet out) {
        if (s.moveT.n < 8) {
            out.rate("elytra.pred_offset", 0, 0);
            out.rate("elytra.energy_gain", 0, 0);
            return;
        }

        long judged = 0, physBad = 0;
        long noFwJudged = 0, energyBad = 0;
        int energyStreak = 0;
        int consecutiveGlide = 0;
        int stateIdx = -1;

        float lastYaw = 0f, lastPitch = 0f, prevYaw = 0f, prevPitch = 0f;
        boolean hasAngle = false;
        double simVx = 0, simVy = 0, simVz = 0;
        boolean simValid = false;

        for (int i = 0; i < s.moveT.n; i++) {
            float yawNow = s.moveYaw.a[i];
            float pitchNow = s.movePitch.a[i];
            prevYaw = lastYaw;
            prevPitch = lastPitch;
            if (!Float.isNaN(yawNow)) lastYaw = yawNow;
            if (!Float.isNaN(pitchNow)) lastPitch = pitchNow;
            if (!Float.isNaN(yawNow) || !Float.isNaN(pitchNow)) hasAngle = true;

            boolean gliding = (s.moveEnv.a[i] & ENV_GLIDING) != 0;
            if (!gliding) {
                consecutiveGlide = 0;
                energyStreak = 0;
                simValid = false;
                continue;
            }
            consecutiveGlide++;
            if (i < 2 || consecutiveGlide < 6 || !hasAngle) {
                simValid = false;
                continue;
            }

            // Leave 3 ticks at the end of a glide segment unjudged (touchdown/dismount netcode).
            if (i + 3 >= s.moveT.n || (s.moveEnv.a[i + 1] & ENV_GLIDING) == 0
                    || (s.moveEnv.a[i + 2] & ENV_GLIDING) == 0
                    || (s.moveEnv.a[i + 3] & ENV_GLIDING) == 0) {
                energyStreak = 0;
                simValid = false;
                continue;
            }

            // Both velocities need explicit endpoints. Look-only packets carry a repeated
            // position in SessionData, not an observed zero velocity.
            if ((s.moveFlags.a[i] & s.moveFlags.a[i - 1] & s.moveFlags.a[i - 2] & MV_POS) == 0) {
                energyStreak = 0;
                simValid = false;
                continue;
            }
            long ti = s.moveT.a[i];
            while (stateIdx >= 0 && s.states.get(stateIdx).t > ti) stateIdx--;
            while (stateIdx + 1 < s.states.size() && s.states.get(stateIdx + 1).t <= ti) stateIdx++;
            SessionData.State st = stateIdx < 0 ? s.priorState : s.states.get(stateIdx);
            if (st != null && (st.world == 3 || st.gameMode == 1 || st.gameMode == 3
                    || st.mspt > 55 || st.lastTickMs > 150)) {
                energyStreak = 0;
                simValid = false;
                continue;
            }

            if ((s.moveFlags.a[i] & MV_HCOLL) != 0 || (s.moveFlags.a[i - 1] & MV_HCOLL) != 0
                    || ((s.moveEnv.a[i] | s.moveEnv.a[i - 1] | s.moveEnv.a[i - 2]) & EXCLUDE) != 0) {
                energyStreak = 0;
                simValid = false;
                continue;
            }

            long dt1 = s.moveT.a[i - 1] - s.moveT.a[i - 2];
            long dt2 = ti - s.moveT.a[i - 1];
            if (dt1 < 15 || dt1 > 120 || dt2 < 15 || dt2 > 120) {
                energyStreak = 0;
                simValid = false;
                continue;
            }
            if (between(s.tpSentT, ti - 500, ti + 500)
                    || between(s.corrT, ti - 500, ti + 500)
                    || between(s.velT, ti - 1500, ti + 200)
                    || between(s.lifeT, ti - 500, ti + 500)) {
                energyStreak = 0;
                simValid = false;
                continue;
            }

            double vx0 = s.moveX.a[i - 1] - s.moveX.a[i - 2];
            double vy0 = s.moveY.a[i - 1] - s.moveY.a[i - 2];
            double vz0 = s.moveZ.a[i - 1] - s.moveZ.a[i - 2];
            double dx = s.moveX.a[i] - s.moveX.a[i - 1];
            double dy = s.moveY.a[i] - s.moveY.a[i - 1];
            double dz = s.moveZ.a[i] - s.moveZ.a[i - 1];
            double prevH = Math.hypot(vx0, vz0);
            double h = Math.hypot(dx, dz);
            if (h > 5.0 || prevH > 5.0 || Math.abs(dy) > 5.0 || Math.abs(vy0) > 5.0) {
                energyStreak = 0;
                simValid = false;
                continue;
            }

            double gravity = (st != null && st.gravity > 0f && Float.isFinite(st.gravity)) ? st.gravity : 0.08;
            boolean fireworkActive = (s.moveEnv.a[i] & ENV_FIREWORK) != 0
                    || s.priorFireworkT > ti - 5500
                    || between(s.fireworkT, ti - 5500, ti + 200)
                    || (s.formatVersion == 1 && s.fireworkT.n == 0 && s.priorFireworkT == Long.MIN_VALUE
                        && legacyRocket(s, ti - 4500, ti + 200));

            double err;
            if (fireworkActive) {
                simValid = false;
                err = ElytraChecks.fireworkResidual(vx0, vy0, vz0, dx, dy, dz, lastYaw, lastPitch, prevYaw, prevPitch, gravity);
            } else {
                double bvx = simValid ? simVx : vx0;
                double bvy = simValid ? simVy : vy0;
                double bvz = simValid ? simVz : vz0;
                err = ElytraChecks.glideResidual(bvx, bvy, bvz, dx, dy, dz, lastYaw, lastPitch, prevYaw, prevPitch, gravity);
                if (err <= 0.015) {
                    simVx = dx;
                    simVy = dy;
                    simVz = dz;
                } else {
                    double[] nextSim = ElytraChecks.calcGlidingVelocity(bvx, bvy, bvz, lastYaw, lastPitch, gravity);
                    simVx = nextSim[0];
                    simVy = nextSim[1];
                    simVz = nextSim[2];
                }
                simValid = true;
            }
            double thr = fireworkActive ? 0.16 : 0.08;

            judged++;
            if (err > thr) {
                physBad++;
                out.moment("elytra.pred_offset", ti);
            }

            if (!fireworkActive) {
                noFwJudged++;
                if (ElytraChecks.isEnergyAnomaly(prevH, h, vy0, dy)) {
                    energyStreak++;
                    if (energyStreak >= 10) {
                        energyBad++;
                        out.moment("elytra.energy_gain", ti);
                    }
                } else {
                    energyStreak = 0;
                }
            } else {
                energyStreak = 0;
            }
        }

        out.rate("elytra.pred_offset", physBad, judged);
        out.rate("elytra.energy_gain", energyBad, noFwJudged);
    }

    private static boolean legacyRocket(SessionData s, long from, long to) {
        if (s.priorUseT > from && rocket(s.priorUseItem)) return true;
        for (int i = MovementFeatures.lowerBound(s.useT.a, s.useT.n, from + 1);
             i < s.useT.n && s.useT.a[i] <= to; i++) {
            if (rocket(s.useItem.a[i])) return true;
        }
        return false;
    }

    private static boolean rocket(int raw) {
        return raw >= 0 && net.minecraft.registry.Registries.ITEM.get(raw) == net.minecraft.item.Items.FIREWORK_ROCKET;
    }

    private static boolean between(Prim.Longs times, long from, long to) {
        if (times.n == 0) return false;
        int low = 0, high = times.n;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (times.a[mid] <= from) low = mid + 1;
            else high = mid;
        }
        return low < times.n && times.a[low] <= to;
    }
}
