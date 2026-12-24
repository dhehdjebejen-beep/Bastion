package dev.bastionac.argus.features;

import dev.bastionac.core.Lang;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Every feature Argus measures, with what it means and what "normal" looks
 * like before the server has learned it.
 *
 * <p>Each feature is one number per analysed window. The scorer compares it
 * with the population of honest sessions (median and MAD, robust against the
 * odd cheater in the pool) and, until that population exists, with the prior
 * written here — vanilla physics and protocol give most of them a hard
 * expectation anyway (a vanilla client never jumps without the jump key,
 * never ticks faster than 20 times a second).
 */
public final class Features {

    public enum Category {
        MOVEMENT(Lang.k("движение")), COMBAT(Lang.k("бой")), MINING(Lang.k("добыча")), PACKETS(Lang.k("пакеты")), CLIENT(Lang.k("клиент"));

        private final String ru;

        Category(String ru) {
            this.ru = ru;
        }

        /** In the server language. */
        public String label() {
            return Lang.t(ru);
        }
    }

    /** How the accumulated numbers become the feature's value. */
    public enum Agg { RATE, MEDIAN, P95, CV, LOG_CV, KURTOSIS, MAX, MIN, PER_HOUR, FLAG, Z }

    /**
     * @param direction   +1: higher is suspicious; -1: lower is suspicious
     * @param priorRef    the honest value before baselines exist
     * @param priorScale  how far from it is one "unit" of unusual
     * @param minScale    a baseline is never trusted to be tighter than this
     * @param halfSupport support (ticks, attacks, blocks…) at which the feature counts half
     * @param minSupport  below this the feature says nothing at all
     * @param weight      evidence multiplier (the calibration refines it)
     * @param hard        vanilla cannot produce it at all — may stand on its own
     * @param mul         display multiplier (100 for percentages)
     */
    public record Spec(String key, Category cat, Agg agg, int direction, double priorRef, double priorScale,
                       double minScale, double halfSupport, double minSupport, double weight, boolean hard,
                       String title, String unit, double mul) {

        /** Stored in Russian; read in the server language. */
        @Override
        public String title() {
            return Lang.t(title);
        }

        @Override
        public String unit() {
            return Lang.t(unit);
        }

        public String format(double v) {
            double x = v * mul;
            String u = unit();
            if (Math.abs(x) >= 100) return String.format(java.util.Locale.ROOT, "%.0f%s", x, u);
            if (Math.abs(x) >= 10) return String.format(java.util.Locale.ROOT, "%.1f%s", x, u);
            return String.format(java.util.Locale.ROOT, "%.2f%s", x, u);
        }
    }

    public static final Map<String, Spec> ALL = new LinkedHashMap<>();

    private static void add(Spec s) {
        ALL.put(s.key(), s);
    }

    static {
        add(new Spec("move.pred_offset", Category.MOVEMENT, Agg.RATE, 1, 0, .05, .05, 300, 150, 1.2, false,
                "невязка пошагового движения", "%", 100));
        add(new Spec("pred.input_offset", Category.MOVEMENT, Agg.RATE, 1, 0, .05, .05, 300, 150, 1, false,
                "невязка движения по клавишам", "%", 100));
        add(new Spec("pred.noslow", Category.MOVEMENT, Agg.RATE, 1, 0, .04, .04, 100, 30, 1.2, false,
                "движение вопреки замедлению предметом", "%", 100));
        add(new Spec("pred.kb_ignore", Category.MOVEMENT, Agg.RATE, 1, 0, .08, .08, 12, 6, 1.2, false,
                "непринятый импульс при уроне", "%", 100));
        add(new Spec("cmb.hitbox_miss", Category.COMBAT, Agg.RATE, 1, 0, .05, .05, 50, 30, 1.2, false,
                "промах луча мимо видимого хитбокса", "%", 100));
        add(new Spec("cmb.trailing_view", Category.COMBAT, Agg.RATE, 1, .08, .055, .055, 20, 30, 1.5, false,
                Lang.k("совпадение луча только с давним положением цели"), "%", 100));
        add(new Spec("cmb.backtrack", Category.COMBAT, Agg.RATE, 1, 0, .04, .04, 40, 20, 1.2, false,
                "попадание только в устаревший хитбокс", "%", 100));
        add(new Spec("cmb.snap_back", Category.COMBAT, Agg.RATE, 1, 0, .02, .02, 300, 100, 1, false,
                "симметричный возврат прицела", "%", 100));
        add(new Spec("cmb.angular_jerk", Category.COMBAT, Agg.P95, 1, 60000, 40000, 30000, 300, 100, .6, false,
                "угловой рывок прицела", "", 1));
        add(new Spec("cmb.step_entropy", Category.COMBAT, Agg.MEDIAN, -1, 2.5, .4, .4, 10, 5, .6, false,
                "энтропия шагов поворота", "", 1));
        // ---------------------------------------------------------- movement (physics replay)
        add(new Spec("move.air_gain", Category.MOVEMENT, Agg.RATE, 1, 0.003, 0.006, 0.003, 400, 150, 1.2, false,
                Lang.k("разгон в воздухе сверх ванильного"), "%", 100));
        add(new Spec("move.air_turn", Category.MOVEMENT, Agg.RATE, 1, 0.004, 0.008, 0.004, 400, 150, 1.0, false,
                Lang.k("смена направления в воздухе (strafe)"), "%", 100));
        add(new Spec("move.ground_gain", Category.MOVEMENT, Agg.RATE, 1, 0.004, 0.008, 0.004, 600, 200, 1.2, false,
                Lang.k("разгон по земле сверх ванильного"), "%", 100));
        add(new Spec("move.rise", Category.MOVEMENT, Agg.RATE, 1, 0.002, 0.005, 0.003, 400, 150, 1.3, false,
                Lang.k("подъём в воздухе против гравитации"), "%", 100));
        add(new Spec("move.fall_fast", Category.MOVEMENT, Agg.RATE, 1, 0.002, 0.005, 0.003, 300, 100, 1.0, false,
                Lang.k("падение быстрее гравитации"), "%", 100));
        add(new Spec("move.jump_nokey", Category.MOVEMENT, Agg.RATE, 1, 0.0, 0.02, 0.02, 20, 8, 1.5, true,
                Lang.k("прыжки без клавиши прыжка"), "%", 100));
        add(new Spec("move.move_nokey", Category.MOVEMENT, Agg.RATE, 1, 0.002, 0.006, 0.004, 300, 100, 1.2, false,
                Lang.k("разгон без клавиш движения"), "%", 100));
        add(new Spec("move.sprint_noforward", Category.MOVEMENT, Agg.RATE, 1, 0.01, 0.02, 0.01, 200, 60, 0.6, false,
                Lang.k("бег без клавиши «вперёд»"), "%", 100));
        add(new Spec("move.input_dir", Category.MOVEMENT, Agg.RATE, 1, 0.005, 0.01, 0.006, 400, 120, 1.2, false,
                Lang.k("разгон не в сторону нажатых клавиш (strafe)"), "%", 100));
        // 3.4: a single packet farther sideways than any foot covers in a tick — ClickTP.
        add(new Spec("move.teleport", Category.MOVEMENT, Agg.PER_HOUR, 1, 0.0, 0.5, 0.5, 0.3, 0.05, 1.5, true,
                Lang.k("телепорт пешком (больше 2 бл за тик)"), Lang.k("/ч"), 1));
        add(new Spec("move.vert_teleport", Category.MOVEMENT, Agg.PER_HOUR, 1, 0.0, 0.3, 0.3, 0.3, 0.0, 1.8, true,
                Lang.k("невозможный вертикальный рывок за тик"), Lang.k("/ч"), 1));
        add(new Spec("move.ground_spoof", Category.MOVEMENT, Agg.RATE, 1, 0.0, 0.008, 0.006, 120, 25, 1.4, false,
                Lang.k("подмена флага земли (onGround)"), "%", 100));
        add(new Spec("move.air_jump", Category.MOVEMENT, Agg.PER_HOUR, 1, 0.0, 0.5, 0.5, 0.3, 0, 1.2, false,
                Lang.k("повторный прыжок во время подъёма без опоры"), Lang.k("/ч"), 1));
        add(new Spec("move.high_jump", Category.MOVEMENT, Agg.PER_HOUR, 1, 0.0, 0.5, 0.5, 0.3, 0.0, 1.4, false,
                Lang.k("аномально высокий прыжок с земли (HighJump)"), Lang.k("/ч"), 1));
        add(new Spec("move.wall_climb", Category.MOVEMENT, Agg.RATE, 1, 0, .02, .02, 6, 6, 1.2, false,
                Lang.k("устойчивый подъём вдоль стены без лестницы и опоры"), "%", 100));
        add(new Spec("move.water_walk", Category.MOVEMENT, Agg.RATE, 1, 0, .04, .04, 12, 8, 1, false,
                Lang.k("движение по жидкости с флагом земли без опоры"), "%", 100));
        add(new Spec("move.step_up", Category.MOVEMENT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("подъём на блок за один тик без промежуточного движения"), Lang.k("/ч"), 1));
        add(new Spec("world.fast_place", Category.MOVEMENT, Agg.RATE, 1, 0, .04, .04, 15, 12, 1, false,
                Lang.k("слишком быстрая постановка разных блоков"), "%", 100));
        add(new Spec("world.auto_action", Category.MOVEMENT, Agg.RATE, 1, 0, .025, .025, 20, 20, 1, false,
                Lang.k("равномерный ритм добычи и постановки блоков"), "%", 100));
        add(new Spec("world.interact_walls", Category.MOVEMENT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("серии взаимодействий сквозь препятствия"), Lang.k("/ч"), 1));
        add(new Spec("world.air_place", Category.MOVEMENT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("серии попыток поставить блок без опоры"), Lang.k("/ч"), 1));
        add(new Spec("world.place_center_hit", Category.MOVEMENT, Agg.RATE, 1, 0, .03, .03, 8, 5, 1, false,
                Lang.k("серия попаданий точно в центр грани блока"), "%", 100));
        add(new Spec("world.place_inside", Category.MOVEMENT, Agg.RATE, 1, 0.0, 0.005, 0.004, 15, 5, 1.6, true,
                Lang.k("постановка блока изнутри грани (Scaffold)"), "%", 100));
        add(new Spec("world.place_off_aim", Category.MOVEMENT, Agg.RATE, 1, 0.01, 0.03, 0.02, 30, 10, 1.2, false,
                Lang.k("постановка блока мимо взгляда (Scaffold)"), "%", 100));
        add(new Spec("world.place_bridge", Category.MOVEMENT, Agg.RATE, 1, 0.0, 0.05, 0.04, 3, 2, 1.3, false,
                Lang.k("быстрая постановка блоков под ногами за невидимой гранью"), "%", 100));

        // Vehicles have their own server STATE stream; these supports are seconds,
        // not passenger movement packets. All remain soft because hull geometry is absent.
        add(new Spec("veh.land_speed", Category.MOVEMENT, Agg.RATE, 1, 0, 0.04, 0.04, 6, 3, 1.2, false,
                Lang.k("лодка: скорость по суше сверх трения и вёсел"), "%", 100));
        add(new Spec("veh.rise", Category.MOVEMENT, Agg.RATE, 1, 0, 0.04, 0.04, 4, 2, 1.2, false,
                Lang.k("лодка: устойчивый подъём вне воды"), "%", 100));
        add(new Spec("veh.hover", Category.MOVEMENT, Agg.RATE, 1, 0, 0.04, 0.04, 5, 3, 1.0, false,
                Lang.k("лодка: зависание после подъёма над сушей"), "%", 100));
        add(new Spec("elytra.pred_offset", Category.MOVEMENT, Agg.RATE, 1, 0.01, 0.05, 0.04, 150, 40, 1.1, false,
                Lang.k("невязка физики полёта на элитрах"), "%", 100));
        add(new Spec("elytra.energy_gain", Category.MOVEMENT, Agg.RATE, 1, 0.005, 0.04, 0.03, 150, 40, 1.1, false,
                Lang.k("полёт на элитрах без ракеты и потери энергии"), "%", 100));

        // ---------------------------------------------------------- packets & timing
        add(new Spec("pkt.tick_rate", Category.PACKETS, Agg.MEDIAN, 1, 20.0, 0.12, 0.08, 20, 6, 1.6, true,
                Lang.k("частота тиков клиента"), Lang.k("/с"), 1));
        add(new Spec("pkt.timer_episodes", Category.PACKETS, Agg.PER_HOUR, 1, 0.0, 2.0, 1.0, 0.25, 0.05, 1.2, false,
                Lang.k("выходы вперёд реального времени (таймер)"), Lang.k("/ч"), 1));
        add(new Spec("pkt.extra_moves", Category.PACKETS, Agg.RATE, 1, 0.0003, 0.002, 0.001, 2000, 600, 1.0, false,
                Lang.k("лишние пакеты движения в тике"), "%", 100));
        add(new Spec("pkt.order_dups", Category.PACKETS, Agg.RATE, 1, 0, .0005, .0005, 20, 5, 1, false,
                Lang.k("повтор одинакового пакета взгляда в одном тике"), "%", 100));
        add(new Spec("pkt.blind_stall", Category.PACKETS, Agg.PER_HOUR, 1, 0.3, 1.0, 0.5, 0.5, 0.1, 1.0, false,
                Lang.k("паузы движения при живом соединении (Blink)"), Lang.k("/ч"), 1));
        add(new Spec("pkt.ping_gap", Category.PACKETS, Agg.MEDIAN, 1, 0, 40, 25, 6, 3, 1.0, false,
                Lang.k("keep-alive медленнее нашего пинга (подмена пинга)"), Lang.k(" мс"), 1));
        add(new Spec("pkt.phase_loops", Category.PACKETS, Agg.PER_HOUR, 1, 0.0, 0.5, 0.5, 0.5, 0.05, 1.2, false,
                Lang.k("уход в блоки после пересылки блоков (Phase)"), Lang.k("/ч"), 1));
        add(new Spec("pkt.overtakes", Category.PACKETS, Agg.MAX, 1, 0, .18, .18, 1, 1, 1.8, false,
                Lang.k("разнесённые обгоны задержанных ответов при устойчивых часах"), "", 1));
        add(new Spec("inv.drive_series", Category.MOVEMENT, Agg.MAX, 1, 0, 3.5, 3.5, 1, 1, 1.8, false,
                Lang.k("подтверждённая тяга между кликами в личном инвентаре"), Lang.k(" т"), 1));
        add(new Spec("mine.short_series", Category.MINING, Agg.MAX, 1, 0, 1, 1, 1, 1, 1.8, false,
                Lang.k("серия досрочных завершений копки по двум часам"), "", 1));
        add(new Spec("inv.click_motion", Category.MOVEMENT, Agg.RATE, 1, 0.02, 0.08, 0.06, 40, 12, 0.7, false,
                Lang.k("клики по слотам инвентаря во время движения"), "%", 100));
        add(new Spec("inv.auto_totem", Category.PACKETS, Agg.RATE, 1, 0, .055, .055, 5, 3, .9, false,
                Lang.k("быстрая смена предмета во второй руке после урона"), "%", 100));
        add(new Spec("rot.pitch_outside", Category.PACKETS, Agg.RATE, 1, 0.0, 0.005, 0.005, 100, 20, 0.9, false,
                Lang.k("пакеты взгляда с наклоном за пределами ±90°"), "%", 100));

        // ---------------------------------------------------------- combat
        add(new Spec("cmb.walls", Category.COMBAT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("серии ударов сквозь стены"), Lang.k("/ч"), 1));
        add(new Spec("cmb.entity_predict", Category.COMBAT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("удары по целям до их появления у клиента"), Lang.k("/ч"), 1));
        add(new Spec("cmb.criticals_fake", Category.COMBAT, Agg.PER_HOUR, 1, 0, .5, .5, .3, 0, 1, false,
                Lang.k("серии критических ударов без падения"), Lang.k("/ч"), 1));
        add(new Spec("cmb.no_swing", Category.COMBAT, Agg.RATE, 1, 0, .05, .05, 12, 6, 1, false,
                Lang.k("серия ударов без взмаха руки"), "%", 100));
        add(new Spec("cmb.use_attack", Category.COMBAT, Agg.RATE, 1, 0, .05, .05, 12, 6, 1, false,
                Lang.k("удары во время использования предмета"), "%", 100));
        add(new Spec("cmb.multi_target", Category.COMBAT, Agg.RATE, 1, 0, .04, .04, 10, 5, 1, false,
                Lang.k("удары по разным целям за один тик"), "%", 100));
        add(new Spec("cmb.aim_center", Category.COMBAT, Agg.RATE, 1, 0.05, 0.06, 0.04, 40, 15, 1.2, false,
                Lang.k("удары точно в центр хитбокса"), "%", 100));
        add(new Spec("cmb.aim_error", Category.COMBAT, Agg.MEDIAN, -1, 9, 4, 2, 40, 15, 0.8, false,
                Lang.k("медианный промах прицела при ударе"), "°", 1));
        // Lag-compensated aim and reaction (3.3): against the target's track
        // as the player could have seen it, not where it is on the server now.
        add(new Spec("cmb.aim_lc_center", Category.COMBAT, Agg.RATE, 1, 0.03, 0.05, 0.03, 30, 15, 0.6, false,
                Lang.k("удары точно в цель, какой игрок её видел (с учётом лага)"), "%", 100));
        add(new Spec("cmb.aim_lc_error", Category.COMBAT, Agg.MEDIAN, -1, 6, 3, 1.5, 30, 15, 0.8, false,
                Lang.k("медианный промах с учётом лага"), "°", 1));
        add(new Spec(AimKinematics.KEY, Category.COMBAT, Agg.RATE, 1, 0, .008, .008, 16, AimKinematics.MIN_BLOCKS, 1.2, false,
                Lang.k("ранний отклик прицела на движение цели"), "", 1));
        add(new Spec("enc.pursuit", Category.COMBAT, Agg.MAX, 1, 0, .005, .005, 1, 1, 1.8, false,
                Lang.k("серия ранних откликов камеры в одном бою"), "", 1));
        add(new Spec("cmb.track_lag", Category.COMBAT, Agg.MEDIAN, -1, 3.5, 1.0, 0.7, 3, 2, 0.8, false,
                Lang.k("реакция прицела на рывки цели (за вычетом пинга)"), Lang.k(" т"), 1));
        add(new Spec("cmb.track_instant", Category.COMBAT, Agg.MEDIAN, 1, 0.05, 0.08, 0.05, 3, 2, 0.8, false,
                Lang.k("мгновенный ответ прицела на рывки цели (без реакции)"), "", 1));
        // The worst single fight (3.5 beta, a module switched on for one fight):
        // each value is the lower 99 % bound of one encounter's share, the
        // feature the highest of them (CombatFeatures.encounters).
        add(new Spec("enc.aim_lc_center", Category.COMBAT, Agg.MAX, 1, 0.02, 0.06, 0.04, 1, 1, 1.0, false,
                Lang.k("худшая стычка: удары точно в цель с учётом лага"), "%", 100));
        add(new Spec("enc.aim_lc_error", Category.COMBAT, Agg.MIN, -1, 4.0, 1.5, 0.8, 1, 1, 1.0, false,
                Lang.k("лучшая стычка: медианный промах с учётом лага"), "°", 1));
        add(new Spec("enc.aim_center", Category.COMBAT, Agg.MAX, 1, 0.03, 0.08, 0.05, 1, 1, 1.0, false,
                Lang.k("худшая стычка: удары точно в центр хитбокса"), "%", 100));
        add(new Spec("enc.reach_over", Category.COMBAT, Agg.MAX, 1, 0.01, 0.05, 0.04, 1, 1, 1.0, false,
                Lang.k("худшая стычка: удары дальше 3,1 блока"), "%", 100));
        add(new Spec("enc.reach_tail", Category.COMBAT, Agg.MAX, 1, .015, .004, .004, 1, 1, 1.8, false,
                Lang.k("верхний квантиль превышения дистанции по истории цели"), Lang.k("бл"), 1));
        add(new Spec("enc.reach_series", Category.COMBAT, Agg.MAX, 1, 0, .0005, .0005, 1, 1, 1.8, false,
                Lang.k("серия ударов за границей траектории хитбокса"), "%", 100));
        add(new Spec("enc.aim_lock", Category.COMBAT, Agg.MAX, 1, .06, .035, .035, 1, 1, 1.8, false,
                Lang.k("серия точных попаданий по движущейся цели"), "%", 100));
        add(new Spec("cmb.snap", Category.COMBAT, Agg.RATE, 1, 0.03, 0.05, 0.03, 40, 15, 1.0, false,
                Lang.k("рывок прицела к цели перед ударом"), "%", 100));
        add(new Spec("cmb.rot_const", Category.COMBAT, Agg.RATE, 1, 0.02, 0.03, 0.02, 300, 100, 1.0, false,
                Lang.k("одинаковые шаги поворота подряд (интерполяция)"), "%", 100));
        add(new Spec("cmb.gcd_off", Category.COMBAT, Agg.RATE, 1, 0.15, 0.12, 0.08, 200, 80, 0.8, false,
                Lang.k("повороты мимо сетки чувствительности"), "%", 100));
        add(new Spec("cmb.oscillator", Category.COMBAT, Agg.MAX, 1, 0, .08, .08, 1, 2, 1.4, false,
                Lang.k("повторяемый ритм кликов в соседних окнах"), "", 1));
        add(new Spec("cmb.farm_rate", Category.COMBAT, Agg.MAX, 1, 0, 1.4, 1.4, 1, 2, 1.4, false,
                Lang.k("серия частых атак при неподвижном прицеле"), Lang.k("/с"), 1));
        // The rhythm without its pauses, on a log scale (3.3): near zero a
        // plain scale squeezes 0.04 (a machine) and 0.13 (a steady hand)
        // together. Honest hands sit around ln 0.3 ≈ −1.2. A new key, so norms
        // learned on the old linear value are not compared with it.
        add(new Spec("cmb.click_rhythm", Category.COMBAT, Agg.LOG_CV, -1, -1.2, 0.35, 0.25, 60, 25, 0.9, false,
                Lang.k("ровность кликов (ln вариации, без пауз)"), "", 1));
        // Excess kurtosis is bounded below by -2; a 1.5 scale made the cold
        // threshold (-2.5) unreachable even for a bounded uniform oscillator.
        add(new Spec("cmb.rhythm_kurt", Category.COMBAT, Agg.KURTOSIS, -1, 2.0, 1.0, 1.0, 60, 30, 0.6, false,
                Lang.k("форма распределения кликов (эксцесс)"), "", 1));
        // Weight 1.6 (was 1.2) since high-ping hits are set aside: a p95 well
        // past vanilla's 3 blocks on a low ping is now worth a look by itself.
        add(new Spec("cmb.reach", Category.COMBAT, Agg.P95, 1, 2.85, 0.12, 0.08, 30, 10, 1.6, false,
                Lang.k("дистанция удара по игрокам (95-й процентиль)"), Lang.k(" бл"), 1));
        add(new Spec("cmb.reach_lc", Category.COMBAT, Agg.P95, 1, 2.9, 0.1, 0.06, 30, 15, 1.2, false,
                Lang.k("дистанция удара с учётом лага (95-й процентиль)"), Lang.k(" бл"), 1));
        add(new Spec("cmb.reach_over", Category.COMBAT, Agg.RATE, 1, 0.01, 0.02, 0.015, 30, 15, 1.4, false,
                Lang.k("удары дальше 3,1 блока сверх отхода цели (любой пинг)"), "%", 100));
        add(new Spec("cmb.blind_hit", Category.COMBAT, Agg.RATE, 1, 0.01, 0.03, 0.02, 40, 15, 1.0, false,
                Lang.k("удары по целям вне поля зрения"), "%", 100));
        add(new Spec("cmb.yaw_wrap", Category.COMBAT, Agg.PER_HOUR, 1, 0.0, 0.5, 0.5, 0.3, 0.05, 1.4, true,
                Lang.k("вращение рывком больше 360° за пакет (spinbot)"), Lang.k("/ч"), 1));
        add(new Spec("cmb.yaw_grid", Category.COMBAT, Agg.RATE, 1, 0.001, 0.004, 0.003, 2000, 300, 0.8, false,
                Lang.k("взгляд ровно по 45° (бот, Baritone)"), "%", 100));

        // ---------------------------------------------------------- mining
        add(new Spec("mine.range_attempt", Category.MINING, Agg.RATE, 1, 0.0, 0.03, 0.02, 50, 15, 0.8, false,
                Lang.k("попытки добычи за пределами досягаемости"), "%", 100));
        add(new Spec("mine.break_early", Category.MINING, Agg.RATE, 1, 0.01, 0.05, 0.04, 40, 12, 0.8, false,
                Lang.k("завершение добычи раньше расчётного минимума"), "%", 100));
        add(new Spec("mine.nuker_window", Category.MINING, Agg.RATE, 1, 0.0, 0.02, 0.02, 60, 23, 0.8, false,
                Lang.k("слишком много разных блоков за секунду (Nuker)"), "%", 100));
        add(new Spec("mine.wall_breaks", Category.MINING, Agg.RATE, 1, 0.0, 0.004, 0.003, 150, 30, 1.6, true,
                Lang.k("ломание блоков, закрытых со всех сторон"), "%", 100));
        add(new Spec("mine.hidden_probe", Category.MINING, Agg.RATE, 1, 0, .01, .01, 20, 15, 1.2, false,
                Lang.k("частый скрытый перебор далёких блоков без слома"), "%", 100));
        add(new Spec("mine.reveal_z", Category.MINING, Agg.Z, 1, 0, 1, 1, 6, 1, 1.4, false,
                Lang.k("руда, вскрытая туннелями, против случайного копания"), "σ", 1));
        add(new Spec("mine.diamond_reveal_z", Category.MINING, Agg.Z, 1, 0, 1, 1, 4, 0.5, 1.4, false,
                Lang.k("алмазы, вскрытые туннелями, против случайного копания"), "σ", 1));
        add(new Spec("mine.discovery_rate", Category.MINING, Agg.RATE, 1, 0.012, 0.012, 0.006, 300, 120, 1.0, false,
                Lang.k("находки руды на блок камня"), "%", 100));
        add(new Spec("mine.diamond_discovery", Category.MINING, Agg.RATE, 1, 0.004, 0.004, 0.003, 400, 150, 1.0, false,
                Lang.k("находки алмазов на блок глубинного камня"), "%", 100));

        // ---------------------------------------------------------- client identity
        add(new Spec("cli.cheat_channel", Category.CLIENT, Agg.FLAG, 1, 0, 1, 1, 1, 1, 1.5, true,
                Lang.k("канал известного чит-клиента"), "", 1));
        add(new Spec("cli.brand_spoof", Category.CLIENT, Agg.FLAG, 1, 0, 1, 1, 1, 1, 0.8, false,
                Lang.k("бренд «vanilla» при модовых каналах"), "", 1));
    }

    public static Spec spec(String key) {
        return ALL.get(key);
    }

    private Features() {}
}
