# BastionAC

<p><b>English</b> · <a href="README.ru.md">Русский</a> · <a href="../README.md">← Bastion</a></p>

A server-side anti-cheat engine for Fabric (Minecraft 1.21.11). It needs no client
mod. It started as a targeted answer to **Meteor** and its forks and grew into a
general engine; version 2.24 added a full pass over **Wurst 7**, built from that
client's own source and defaults.

## Publication policy from January 1

Starting **January 1**, public releases of Bastion on GitHub will gradually be trimmed in selected server-side checks, features, and model accuracy for security reasons. Public updates will also become less frequent and published with a longer delay. For full-build installation or commercial server inquiries, contact the author: [@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep).

## New in 4.4

- **Refactored Argus engines (`lab-4.4`, `98` features + `sig`):**
  - added `AimKinematics`, `ClickDynamics`, `CombatBursts`, and `Physical` shared geometric/physics analyzers;
  - paired holdout comparison vs `4.2` across two independent worlds: `ordinary` alerts **`1 358 → 1 463 / 1 536`**, `TOGGLER` **`65 → 156 / 192`**, **`0 / 1 192` false positives** (max honest score `0.226` with norms, `0.320` cold);
  - background `Analysis.run` throughput improved by **`-61.2%`** (`123.37 ms → 47.87 ms` mean across 50 sessions / `4.73M` records).
- **Live detection & network hardening:**
  - `HitboxHistory.trackMob` adds lightweight lag-compensation tracking for recently attacked mobs (PvE reach) using internal tick clocks;
  - adaptive `CommonPing` interval (`20` ticks calm / `10` ticks in combat) with an **8-slot in-flight ring buffer** in `Telemetry.Track` so high-ping players never drop overlapping pongs;
  - expanded `PacketFeatures.pingGap` median window buffer (`32 → 128`) for combat-rate pings;
  - universal phase-coherent periodic clicker detection in `RhythmTracker` (remains observe-only by default);
  - live `detect_matrix` benchmark (16 bots, 2 cores): **`12/12` live detection, `0/4` FP, `P99 57.47 ms`** vs `7/12` and `149.71 ms` for Grim 2.3.74 ([report](BENCHMARK.md)).

## New in 4.2

- **Private packet-only 3D replay (`/bac replay`):**
  - `/bac replay <caseId | file> [sec]` and the `[▶ 3D-повтор]` button inside `/bac argus case <id>` let staff inspect recorded sessions directly in-world on a vanilla client without modifying the real world;
  - renders a private viewer-only scene (`MannequinEntity` with poses and swings, look ray, target hitbox outline, virtual block updates from `R_TERRAIN_SNAP`/`R_PLACE`/`R_BROKEN`, color-coded trail, BossBar, ActionBar, and a 9-slot playback/flag-jump/camera hotbar) with clean inventory and block rollback on exit.
- **Telemetry v2 (`TelemetryFormat.VERSION = 2`):**
  - full backward compatibility with v1 `.btl.gz` streams;
  - `R_INTERACT_CTX` (3 bytes on non-zero masks, `0` bytes on normal ticks) records `WALLS`, `INTERACT_WALLS`, `AIR_PLACE`, `ENTITY_PREDICT`, and `CRIT_NO_FALL` context bits;
  - `R_TERRAIN_SNAP` records a compact RLE `9×9×9` block snapshot around the player on `R_FLAG` with a `10` s per-player cooldown.
- **Argus expansion & `lab-4.2.0` calibration (`73` weights, `0/705` holdout false alerts):**
  - added behavioral and context features (`pkt.order_dups`, `world.place_bridge`, `world.place_center_hit`, `world.fast_place`, `world.auto_action`, `move.step_up`, `move.water_walk`, `inv.auto_totem`, `cmb.no_swing`, `cmb.use_attack`, `cmb.multi_target`, `cmb.walls`, `world.interact_walls`, `world.air_place`, `cmb.entity_predict`, `cmb.criticals_fake`);
  - hardened `move.air_turn` against post-stall packet bursts, gated uncorroborated `cmb.reach` when target track history is absent, and fixed bed-sleep displacement and tool-swap mining timing (`mine.break_early`).

## New in 4.1

- **Argus 4.1 movement & anti-hunger detectors (`Features.ALL`: 64 features, 7 hard):**
  - `move.high_jump` — detects abnormal upward takeoff velocities (`d2y > max(0.65, jumpStr * 1.55)`) from verified ground;
  - `move.vert_teleport` *(hard)* — catches single-packet vertical teleports beyond vanilla gravity/jump limits while exempting server impulses, slimes, beds, liquids, bubble columns, levitation and slow falling;
  - `move.ground_spoof` — catches both **AntiHunger** (`onGround=false` on verified solid ground) and **NoFall / Air GroundSpoof** (`onGround=true` while falling with no support), gated by healthy low-ping / low-MSPT checks.
- **Sliding burst window (`BurstWindow`):**
  - a ring-buffer window over judged ticks (`move.wall_climb`, `move.air_gain`, `move.air_turn`, `move.rise`, `move.ground_spoof`) computes effective hit rates from the densest burst so brief cheat toggles inside long honest sessions are not diluted.
- **Anti-cheat kick telemetry (`ACT_KICK` / `Signal.Kind.AC_KICK`):**
  - VL auto-kicks write `ACT_KICK` into session telemetry and emit `Signal.Kind.AC_KICK` (`prior = 1.6`) to Argus, feeding directly into case evidence even when fewer than two distinct checks repeated.
- **Jitter & false-positive guards (`onlyWeakPingGapSuspect`):**
  - prevents isolated `pkt.ping_gap` ISP/route-jitter spikes (without hard hits, check signals, corroborating features, or strong `support >= 12` & `evidence >= 2.8`) from triggering `SUSPECT`, proactive enforcement, or auto-ban (paired with `onlyWeakGcdSuspect` for isolated `cmb.gcd_off`).
- **Elytra & wind-charge / explosion handling:**
  - new `elytra` live check (42nd check, observe-only by default: `ElytraA/B/C/D` with 1:1 vanilla `calcGlidingVelocity` & `FireworkRocketEntityMixin` rocket-boost tracking), plus Argus `elytra.pred_offset` / `elytra.energy_gain` features and elytra-hop desync exemptions in live movement checks and Argus replay;
  - `ExplosionS2CPacket` (wind charges, TNT, creepers) grants velocity budget and a 200-tick NoFall exemption in live checks, and a 3500 ms drag-tracked `ServerImpulse` grace window in Argus replay.

## New in 4.0

- **Causal offline prediction engines in Argus:**
  - `MovementPredictionEngine` adds `move.pred_offset`, `pred.input_offset`,
    `pred.noslow`, and `pred.kb_ignore` from session telemetry replay;
  - `CombatPredictionEngine` adds `cmb.hitbox_miss`, `cmb.backtrack`,
    `cmb.snap_back`, `cmb.angular_jerk`, and `cmb.step_entropy`;
  - expands `Features.ALL` from 40 to **59 features** (with 47 trained weights
    in `bastionac/argus-prior.json`, `lab-4.0.0`).
- **Exact teleport handshake & reaction gates:**
  - `MovementFeatures` verifies each confirmed server teleport (`tpSentId` and
    quantized 1/4096 coordinates) as a single-use allowance rather than a blind
    time window, eliminating honest `move.teleport` false positives and raising
    its trained prior weight to `2.5` (`CLICK_TP`: 34/36 suspect, 33/36 guilty);
  - `CombatFeatures` keeps `3.5σ` across the 17-lag search (`cmb.track_lag`) and
    separates the 3-lag instant check (`r ∈ {-1, 0, +1}`) with a `2.8σ`
    Bonferroni gate (`3·P(Z > 2.8) = 0.0077 < 0.01`) so positive
    `cmb.track_instant` signals (`>= 0.15`) are no longer masked when the full
    17-lag curve is inconclusive, while keeping honest negative controls intact.
- **Convergent training & `lab-4.0.0` model:**
  - `EvidenceOptimiser` (laboratory FISTA projected solver, `<= 1e-8` projected
    residual) trains 3 bags across synthetic and player-disjoint real sessions
    under the strict honest budget (`<= 1.2` logit per feature);
  - held-out detection: **825/900 (91.7 %)** across all 25 cheat scenarios with
    norms (**800/900 = 88.9 %** cold), **435/504 (86.3 %)** across the 14 base
    modules (**410/504 = 81.3 %** cold), **0/500** honest and **0/500** stress
    false positives, **196/196** held-out real clean (`max 0.0920`), **90/90**
    fresh honest clean (`max 0.0920` live).
- **Runtime hardening:** concurrent maps (`ConcurrentHashMap`) in `EspShield`
  and `OreShield`, vanilla spear range support (`player.getAttackRange()`), and
  cleanup of stale empty item-use state across desync-prone items.
- **Load benchmark (4.0.0):** rotated 50-player 2-core run adds +5.8 % of one
  core (MSPT 40.1 ms vs 41.6 ms plain, `0` alerts), clustered 32-block run
  17.6 ms vs 21.6 ms plain / 24.5 ms Grim ([report](BENCHMARK.md)).

## New in 3.7

3.6 never reached this repository; everything since 3.5.0-beta is in 3.7.0.

- **Info shield.** What a cheat could read is not sent:
  - ores and buried storage with no open face go out as the stone around them,
    decided from the world on every block sent, so no client packet can make the
    server reveal them; an opened vein is shown whole;
  - storage blocks (chests, barrels, furnaces, hoppers…) look like stone beyond
    48 blocks, and nearer until there is a line of sight;
  - players are sent only inside a 200° view cone with an open line to their
    hitbox, or within 16 blocks;
  - dropped items are sent only with a line of sight, or within 8 blocks.

  Everything is set from the game: `/bac shield`. In minigame worlds the player
  shield is off, and another mod may ask to reveal one viewer–target pair
  (`EspShield.setReveal`).
- **Russian or English** for everything the mod says (`/bac lang ru|en`), with
  overrides in `config/bastionac/lang/<code>.json`.
- **False flags, traced from session recordings:**
  - NoSlow follows vanilla physics, since eating does not stop a sprint already
    started;
  - FastFall and NoFall are fixed in water-topped shafts, on sprint-hops down a
    slope and right after a server stall;
  - HighJump accepts a landing on a block corner, a wall or a snow edge judged
    from the start of the tick, and a step-up by a hair;
  - Speed no longer treats ceiling hops in a 2-high tunnel as walking;
  - Nuker counts only instant breaks.
- **Setbacks wait for the threshold.** Config schema v16 turns
  `instantMovementSetback` off once, so a single flag no longer sets a player
  back. Thresholds are unchanged.
- **Argus:**
  - ice slipperiness in the physics replay;
  - lying down in a bed is not a "teleport on foot";
  - the X-ray "purity drop" probe ignores coal and copper veins.

## New in 3.5 beta

- **Builds instead of versions.** The mod version (3.5.0-beta) changes only with
  new features; every build in between gets a number:
  `bastionac-3.5.0-beta+build.4.jar`, shown in game as `3.5.0-beta+build.4`.
- **Proactive mode** (`/bac proactive on`, off by default). The checks only add
  VL and raise signals; setbacks, cancels and kicks are held back. Argus looks at
  the case 10 seconds after the alert and reads it again every 30 seconds. From a
  score of 75 % every check bites for that player for 30 minutes; a confident
  guilty verdict bans. What cannot wait (flight, speed, timer, vehicles, Blink,
  impossible packets) is cut at once, as without the mode. Without a working
  Argus the mode switches itself off.
- **The worst fight.** Argus judges every encounter on its own and looks at the
  worst one of a session, so a module switched on for a single fight (a
  "toggler") no longer drowns in the honest play around it. The model was
  retrained in Argus Lab, now on real honest sessions as well.
- **False alerts.** GCD no longer mistakes a fast camera swing for interpolated
  aim; Reach on mobs allows for how far the mob flew from the last hit and does
  not judge hits at multi-second pings; MultiTarget needs off-crosshair hits on
  targets around the player, not just three targets in a row in a crowd.
- **Load, measured:** on two cores with 50 players the anti-cheat adds +0.6 % of
  one core, within the scatter of the measurement; Grim adds +11.6 % in the same
  benchmark ([report](BENCHMARK.md)).
- **Bypasses closed:** Anti-KB with the ping answer dropped, a sawtooth NoSlow,
  two vehicle packets per tick, the vehicle setback that landed on the cheat's
  spot, a hovering BoatFly, InvMove at a walk, AutoTotem through the F key. A
  packet flood now kicks instead of banning for good, and is not counted right
  after a server stall.

## New in 3.4

- **ClickTP closed.** One packet carrying a player on foot more than 2 blocks
  sideways (scaled by the speed attribute) is a teleport: BigMove flags it and
  sets the player back. A client sends one position per tick whatever its ping,
  and honest play peaks near 0.6 blocks a tick; elytra, riptide, vehicles,
  server-granted flight and knockback have their own allowances. Before, only
  jumps past 6 blocks — 7.8 while sprinting — were caught.
- **Argus sees teleports** (`move.teleport`, a physically impossible fact) and no
  longer reads hovering in creative as flying against gravity.
- **When it happened:** every feature in a case and in its report lists the times
  of its events.
- Building into someone's claim no longer looks like HighJump: a jump off a block
  the server just refused counts from that block's top.

## New in 3.3.2 (hotfix)

- **Argus for players who left.** An investigation of an offline player reads
  their last recorded session; the name is matched case-insensitively against
  their telemetry. Before, every request read the hour before now — empty for
  a player who had left.
- **Investigate a past alert.** In the alert history: left click — Argus reads the
  session that was running at that alert; right click — teleport to where it
  happened; shift-left — the player's cases (offline too).
- **Outcomes are visible.** Each alert shows Argus's case and verdict; a case opened
  by alerts that ends clean or with too little data tells staff once; cases closed
  in the last day stay listed.
- Coordinates in the alert line and in the history; the plain entity-interact
  packet is judged by its click point (trading over a counter); sounds moved by
  the info shield keep their loudness.

## New in 3.3.1

- **Info shield.**
  - Other players' health goes out as "alive at full health" and their
    absorption as none; what they wear and hold goes out with its looks only,
    without enchantments, durability, names or contents.
  - Global sounds (dragon, Wither, End portal) and far horns arrive from a
    point towards the source instead of its coordinates.
- **InteractWalls:** clicking a block, breaking one or right-clicking an entity
  through a wall is refused (hits through walls were already Walls). It is
  light: one ray, only on the action itself.
- **The Nether only up to its fog:** players there are sent chunks out to the
  fog at 96 blocks (6 chunks), not the full view distance. That is fewer
  chunks, so less load.
- **A dead player's actions are dropped** (death-screen dupes and ghost hits).

## New in 3.3

- **Argus is trained.** Argus Lab generates synthetic sessions in the real
  telemetry format:
  - honest players of every ping, sensitivity, aim and click rhythm;
  - honest players on a bad day;
  - 12 cheats at adjustable strength, alone and in bundles.
  Every session runs through the live feature code and scorer.
- **The trained model ships with the mod** (`bastionac/argus-prior.json`).
  Staff labels refine it instead of starting from all-ones. It is trained on
  three independent corpora (bagging), with and without server norms. On the
  held-out set, at 0 % false alarms (0 % on the stress set too), detection
  is 75.7 % with norms and 70.4 % on a fresh server: X-ray 100 %, smooth
  KillAura 100 % (86 % without norms), Blink 92 %, PingSpoof 67 %, Reach
  +0.9 100 %, AimAssist at full strength 50 %.
- **Lag-compensated aim and reaction lag.** Aim error is measured against the
  target's track at the moment the player could see it: on a 100 ms ping a
  KillAura used to "miss like a human". The aim's reaction time to the
  target's own jinks (minus ping and interpolation) is 3.5–6.4 ticks for a
  hand and ≈ 0 for an aura; the strength of the answer with no reaction at
  all is 0.02–0.10 for a hand and 0.6–0.8 for an aura.
- **Training safeguards:**
  - one feature adds at most 1.2 logit to any honest session;
  - an empty session is never suspicious (bias ≤ −2.5);
  - a labelled cheater with no evidence teaches nothing.
- **Fixed:**
  - per-hour features (Blink) now count episodes, not hours;
  - the click rhythm ignores pauses (log scale);
  - reach is judged at any ping, with the allowance taken from how fast the
    target actually backed off.
- `./gradlew argusLab` runs the bench; `--args="500 12 --write"` retrains the
  model. Full report in Russian: [ARGUS-LAB.ru.md](ARGUS-LAB.ru.md).

## New in 3.2 — Argus progress, live

The case card shows what Argus is doing with the case right now and how long it
takes, redrawn twice a second while the card is open: collecting (with a
countdown), queued (jobs ahead), waiting for a lagging server, then each stage of
the analysis — telemetry files read, physics replay, packets, combat, client, the
rock around the tunnels (cells read), mining, scoring — and finally the wait for
the final pass. Every stage's time is kept for the last run. The case list updates
the cases that are moving. Only the changed slot is sent; the window is never
reopened.

## New in 3.1

- **Argus obeys staff and answers in minutes.** A cheater / not a cheater / ban /
  close decision is final; a case is never analysed twice at once; the first
  verdict comes in a couple of minutes, the final one at once on guilty or when
  the player leaves.
- **Argus is sharper.** A bug that let computed aim (rotations off the mouse
  sensitivity grid) go uncounted is fixed; reach ignores high-ping hits. End-to-end
  scenarios in the tests: honest — clean, KillAura — guilty, reach — suspect,
  Speed+Timer — guilty. The server norms cannot be poisoned by one player.
- **X-ray is visible to staff** — an `[X-ray]` alert in chat and `[XRAY]` in the console.
- **BrandSpoof** catches a changed or doctored brand, a missing one and a 1.21.2+
  client without `ClientTickEnd`.
- **Backtrack via PingSpoof closed:** the lag-compensation window is capped by
  the server's own transactions.
- Offline operators are exempt from delayed bans.
- **3.1.2:** one case per episode — a signal hours after a case went quiet opens
  a new case instead of re-reading days of old play; AUTO bans need at least
  10 minutes of telemetry unless a fact is physically impossible; the reach
  window spans the recent round-trip range on a jittery connection (capped).

## New in 3.0 — telemetry and Argus

- **Session telemetry.** Every session is recorded to its own compact binary file
  (`logs/bastionac/sessions/`): movement packets with their arrival time, the keys
  held (1.21.2+ `PlayerInput`), client tick ends, teleports and their confirms,
  server put-backs, knockback, a 1 Hz server-side state sample, ping, every block
  broken with how exposed it was, the 5×5×5 around every valuable ore, attacks with
  their aim geometry. About half a megabyte per player-hour, written on its own
  low-priority thread, held under a size cap (3 GB by default) and a retention
  (30 days). `tools/btl_dump.py` turns a file into text.
- **Argus**, an analytical investigation beside the checks. It does not react to a
  single flag: an alert, an EDR chain, an X-ray probe, a loop of server put-backs,
  an admin's request or its own scan of a finished session opens a *case*. The case
  is read on the Argus thread: a vanilla physics replay (air control, ground
  friction, gravity, jumps and pushes against the keys actually held), timing and
  protocol shape (tick rate, held-back movement, faked ping), aim and clicking,
  and for X-ray how much ore the tunnels revealed against what a blind tunnel
  through the same rock would reveal (read from a sample of the world). Every
  feature is compared with this server's own honest players (median/MAD) and the
  player's own history; the result is a calibrated score and a plain-language
  report: a first verdict within minutes, the final one at once when it is guilty
  or the player has left, otherwise after 15 minutes. A staff decision (cheater /
  not a cheater / ban / close) closes the case for good.
- **Modes**: shadow (cases only), assist (staff get the verdict and a button,
  default), auto (a confident verdict with independent evidence bans by itself).
  The owner's "cheater / not a cheater" labels retrain the weights.
- **False positives fixed**: PacketOrder in server put-back loops (teleport
  handshake now matched by vanilla's teleport id), Timer and Blink under network or
  server stalls (now a balance on packet *arrival* time with a lag credit), X-ray
  exposure (liquids and see-through blocks count as open; deepslate counts as
  stone).
- **New check `entitypredict`**: an attack on an entity the client was never sent
  (CrystalAura id prediction).

## Three principles

1. **Nothing is punished on one event.** Suspicious ticks fill a buffer, and the
   buffer feeds a violation level (VL) that decays over time. Only a pattern that
   keeps repeating crosses a threshold. False positives are kept out by design, not
   by hand-tuning.
2. **Check the outcome, not the signature.** A signature catches one
   implementation and breaks on the next; an outcome ("this player took no fall
   damage although vanilla had to charge it") catches all of them. Where it helps,
   both run side by side.
3. **Stay light; move the heavy thinking off the tick.** The live checks are cheap:
   one comparison per packet, one ray per action, buffers instead of a full
   movement simulation on every packet. The expensive work — a physics replay of
   the whole session, combat statistics, the X-ray test against the world — runs
   once per case, on Argus's own thread, and pauses while the server is busy
   (MSPT above 45). Prediction is not dropped; it is moved off the hot path. The
   price is a small window for subtle combat tweaks that Argus then catches from
   the session statistics, not on the first hit.

## Information and exploit protection

An anti-cheat that only reads packets reacts after the fact. BastionAC also
works ahead of the cheat: it does not send what a cheat could exploit, and it
drops what a vanilla client could never send.

**Information cheats are starved, not chased.** A cheat that only *reads*
packets sends nothing suspicious back, so it cannot be detected — only left with
nothing to read (`InfoShield`, outgoing packets):

| Leak | What the client gets instead |
|---|---|
| other players' health (health ESP) | "alive at full health"; 0 still plays the death animation; no absorption |
| other players' gear (enchantments, durability, names, shulker contents) | the item's looks only: model, trim, dye, banner, head, glint |
| global and far sounds — dragon, Wither, End portal, horns (coordinates in the packet) | a point towards the source along the same line: the direction stays, the coordinates go |
| everything past the Nether fog (terrain, players, mobs for a fog-less client or ESP) | chunks only up to the fog at 96 blocks (`netherViewDistance` 6) |
| ores and buried chests, barrels, shulkers with no open face (X-ray) | the stone around them, decided from the world on every block sent; an opened vein is shown whole |
| storage blocks far away (storage ESP) | stone beyond 48 blocks, and nearer until there is a line of sight |
| players behind walls (player ESP) | not sent outside a 200° view cone or without a line to the hitbox, unless within 16 blocks |
| dropped items behind walls (item ESP) | not sent without a line of sight, unless within 8 blocks |
| with BastionAuth: the account before the password (location, inventory, effects, game mode, chat) | limbo above spawn, an empty inventory, a plain survival picture, chat held until login |

**Exploits are blocked at the protocol, on the spot.** Things a vanilla client
can never produce need no statistics:

| Exploit | Response |
|---|---|
| book and NBT bombs (past the vanilla 100 pages × 1024 characters) | dropped, permanent ban |
| creative-slot item smuggling outside creative (grace window after a game-mode change) | dropped, permanent ban |
| packet floods (sustained rate over a window) | permanent ban |
| BookBot (book edits faster than the screen allows) | kick |
| actions from the death screen (dupes at death, hits from the grave) | dropped |
| clicking, breaking or using an entity through a wall (`InteractWalls`) | refused and resynced |
| an attack on an entity the client was never sent (`EntityPredict`) | flagged, attack dropped |
| with BastionAuth: any packet before login except the handful needed to log in | dropped before its handler |

## Checks (42)

| Area | Checks |
|---|---|
| Movement | Speed · Fly · HighJump · BigMove · Timer (balance on arrival time) · Blink · NoSlow · NoWeb · GroundSpoof · AntiHunger · NoFall (by packet *and* by outcome) · FastFall (vanilla gravity curve) · Spider · FastLadder · Jesus · Step · PacketOrder · Elytra (glide physics, firework boost, energy envelope, bounce) |
| Combat | Reach (lag-compensated against the victim's hitbox history) · Angle · Aim (exact hitbox-centre lock, flick-and-return) · Walls · MultiTarget · UseAttack · NoSwing · Criticals · Velocity · CPS · AutoTotem · EntityPredict (an attack on an entity the client was never sent — CrystalAura id prediction) |
| World | FastBreak · FastPlace · Nuker · PacketMine · Scaffold · AirPlace · AutoPlace (computed face-centre clicks) · InteractWalls (a block clicked or broken, or an entity used, through a wall) · XRay (statistical, staff alerts, never bans) |
| Rhythm | AutoClick · AutoAction — machine-even timing at human-plausible rates |
| Client & transport | Vehicle (BoatFly) · InvMove · BrandSpoof · GCD (aim grid) · BadRotation |
| Protocol guard | Packet flood · book/NBT bombs · creative-slot smuggling |
| Analysis (Argus) | Not checks but a session-level investigation: vanilla physics replay, causal movement/combat prediction, sliding burst windows, tick rate and held-back movement, faked ping, aim and clicking, elytra physics, X-ray reveal test against the world |

42 is the number of check types. HighJump, NoWeb, AntiHunger and FastLadder are signatures inside Fly, NoSlow, GroundSpoof and Spider. The protocol guard is a separate filter, and Argus is a separate analysis layer.

## Client versions

The mod runs on a **Minecraft 1.21.11** server. Players on other versions
(**1.21.1 – 26.3**) are admitted by ViaVersion and ViaBackwards on the server, and
the anti-cheat knows each player's real protocol: a client older than 1.21.2 has no
tick ends and no `PlayerInput` of its own (Via makes them up), so the checks and
features that depend on them use the move-packet clock or stand down for it.

Some of these rest on facts rather than statistics:
- **PacketOrder** — since 1.21.2 the client closes every tick with
  `ClientTickEnd`, and a vanilla client sends at most one movement packet per tick.
- **Step** — the `+0.42 / +0.753` packet pair.
- **BadRotation** — a pitch beyond ±90°.
- **AutoPlace** — clicks at the exact geometric centre of a block face.

A vanilla client can produce none of these.

## From a flag to a ban

```mermaid
flowchart LR
    P[Packet] --> CK[Check] -->|suspicious| B[Buffer]
    B -->|repeats| V[VL + decay]
    V -->|alertVl| AL[Staff alert]
    V -->|mitigateVl| MI[Setback / cancel the action]
    V -->|kickVl| KI[Kick]
    AL -->|2 ban-eligible alerts<br/>in 50 min| TB[Temp-ban ladder<br/>2h → 12h → 48h → 14d → 30d]
    AL --> CH{Attack chain:<br/>distinct checks in 60 min}
    CH -->|2| WA[Watch list]
    CH -->|3+ ban-eligible| TB
    AR[Argus AUTO verdict] --> TB
    PG[Protocol guard:<br/>crash / flood / NBT bomb] --> PB[Permanent ban]
```

- **VL.** Every flag adds the check's `weight` to its VL; the VL decays by
  `decayPerSecond`. Crossing `alertVl` alerts staff, `mitigateVl` sets the
  player back or drops the action, `kickVl` kicks. `-1` turns a stage off.
- **Temp-ban.** `alertsToBan` (2) alerts from ban-eligible checks inside
  `alertWindowMinutes` (50) ban through the vanilla ban list. The length is
  picked by how many bans the player already had in `banHistoryHours`
  (336 h = 14 days): `banStepsMinutes` = 15 m → 1 h → 6 h → 24 h (heavy ladder
  `heavyBanStepsMinutes` = 1 h → 6 h → 24 h → 7 d → 30 d for severe/high-confidence verdicts).
- **Never ban on their own** (`banExcludedChecks`, 22 checks): bigmove, timer,
  groundspoof, noswing, autoclick, autoaction, velocity, gcd, xray, vehicle,
  airplace, invmove, brandspoof, packetorder, aim, autoplace, jesus, autototem,
  fastfall, entitypredict, interactwalls, elytra. They alert, mitigate and feed the
  chain; staff decide.
- **Observe-only** (no setback, no kick): autoclick, autoaction, noswing,
  groundspoof, multitarget, gcd, xray, brandspoof, autototem, elytra. BadRotation does
  not mitigate but kicks at VL 15.
- **Chain** (`AttackChainDetector`): within `chainWindowMinutes` (60), 2 distinct
  checks at alert level put the player on the watch list; 3 distinct
  ban-eligible checks ban through the same ladder. It counts *different* checks,
  not points, so one module cannot ban a player through the chain. Recon and
  evasion (leaving before a kick, rejoining) are context and never ban.
- **Catastrophic filters** (crash exploits, packet floods, NBT and book bombs)
  ban permanently at once (`catastrophicPermabanEnabled`; when off, the longest
  ladder step instead).
- **Staff** (operator level 3+) are never auto-banned, by the ladder, a chain,
  Argus or the catastrophic filters. They are still alerted and kicked.

## Commands

All `/bac` commands need operator level 3 or higher.

| Command | |
|---|---|
| `/bac`, `/bac panel` | Open the panel |
| `/bac dossier <name>` (`/bac досье <name>`) | Open a player's staff dossier |
| `/bac shield` | Open the InfoShield / OreShield / EspShield menu |
| `/bac alerts` | Turn alerts on or off for yourself |
| `/bac status <name>` | A player's client version, brand, ping and current VLs |
| `/bac freeze <name> [reason]` · `unfreeze <name>` · `frozen` | Freeze a player for a check, release them, list frozen players |
| `/bac argus` · `argus case <id>` · `argus explain <id>` | Argus case list, one case card, its report in chat |
| `/bac argus analyze <name>` · `argus status` | Open a case on a player (offline too), Argus queue state |
| `/bac argus mode shadow\|assist\|auto` | Argus mode |
| `/bac proactive [on\|off]` | Show or toggle proactive mode |
| `/bac telemetry [name]` | Telemetry state, for the server or one player |
| `/bac lang [code]` | Show or switch language (`ru`, `en`, or custom `lang/<code>.json`) |
| `/bac reload` · `/bac version` | Reload the config · version and check count |

## Tooling for staff

- **`/bac` panel.** A chest GUI with:
  - online players and their VLs;
  - alert and punishment history;
  - attack chains;
  - the network map of linked accounts;
  - in-game settings for every check.
- **Clickable alerts.** Hovering shows the check, details, coordinates and ping;
  clicking teleports you to the player.
- **Context buffer.** On the first alert, the packets that led up to it are frozen
  so they can be reviewed later.
- **Shadow telemetry.** Measures packet pressure and the cost of each check without
  ever acting on it.

## Technical reference

### Default thresholds

Fresh-install values of `checks.<name>` in `config.json`. "—" in mitigate/kick
means `-1` (stage off); "Bans" says whether the check's alerts count towards
the temp-ban and the chain.

| Check | Weight | Alert VL | Mitigate VL | Kick VL | Decay /s | Bans |
|---|---|---|---|---|---|---|
| `speed` | 1.0 | 6 | 8 | 20 | 0.75 | ✓ |
| `fly` | 1.0 | 5 | 7 | 20 | 0.75 | ✓ |
| `spider` | 3.0 | 3 | 4 | 8 | 0.5 | ✓ |
| `timer` | 1.0 | 4 | 6 | 16 | 0.1 | — |
| `bigmove` | 5.0 | 5 | 5 | 20 | 0.5 | — |
| `groundspoof` | 1.0 | 5 | — | — | 0.5 | — |
| `nofall` | 2.0 | 3 | 5 | 12 | 0.4 | ✓ |
| `reach` | 1.0 | 3 | 5 | 7 | 0.5 | ✓ |
| `angle` | 1.0 | 4 | 7 | 10 | 0.75 | ✓ |
| `walls` | 1.0 | 3 | 6 | 8 | 0.5 | ✓ |
| `multitarget` | 1.0 | 4 | — | — | 0.75 | ✓ |
| `useattack` | 1.0 | 2 | 3 | 10 | 0.5 | ✓ |
| `noswing` | 1.0 | 4 | — | — | 0.75 | — |
| `cps` | 1.0 | 4 | 6 | 15 | 1.0 | ✓ |
| `fastbreak` | 1.0 | 3 | 5 | 12 | 0.5 | ✓ |
| `nuker` | 1.0 | 3 | 5 | 12 | 0.5 | ✓ |
| `fastplace` | 1.0 | 4 | 6 | 15 | 1.0 | ✓ |
| `autoclick` | 1.0 | 3 | — | — | 0.05 | — |
| `autoaction` | 1.0 | 3 | — | — | 0.05 | — |
| `velocity` | 2.0 | 3 | 5 | 12 | 0.5 | — |
| `packetmine` | 2.0 | 4 | 6 | 12 | 0.5 | ✓ |
| `criticals` | 1.0 | 3 | 5 | 12 | 0.5 | ✓ |
| `blink` | 2.0 | 3 | 5 | 12 | 0.5 | ✓ |
| `noslow` | 1.0 | 3 | 5 | 12 | 0.5 | ✓ |
| `scaffold` | 2.0 | 4 | 6 | 12 | 0.5 | ✓ |
| `gcd` | 2.0 | 3 | — | — | 0.05 | — |
| `xray` | 2.0 | 3 | — | — | 0.05 | — |
| `vehicle` | 2.0 | 4 | 6 | 14 | 0.5 | — |
| `airplace` | 3.0 | 3 | 4 | 10 | 0.5 | — |
| `interactwalls` | 2.0 | 3 | 4 | 12 | 0.5 | — |
| `invmove` | 1.5 | 4 | 6 | 14 | 0.5 | — |
| `brandspoof` | 6.0 | 5 | — | — | 0.02 | — |
| `packetorder` | 2.0 | 4 | 6 | 14 | 0.4 | — |
| `aim` | 2.0 | 4 | 6 | 12 | 0.1 | — |
| `autoplace` | 2.0 | 4 | 6 | 12 | 0.2 | — |
| `jesus` | 1.5 | 4 | 5 | 12 | 0.5 | — |
| `step` | 3.0 | 3 | 6 | 12 | 0.3 | ✓ |
| `autototem` | 3.0 | 3 | — | — | 0.02 | — |
| `badrotation` | 5.0 | 5 | — | 15 | 0.2 | ✓ |
| `fastfall` | 2.0 | 4 | 6 | 12 | 0.5 | — |
| `entitypredict` | 3.0 | 3 | 3 | 12 | 0.2 | — |
| `elytra` | 2.0 | 4 | — | — | 0.35 | — |

Selected `general` keys: `maxCps` 14 (hits above it are dropped), `joinGraceTicks`
60, `setbackMinIntervalTicks` 10, `timerMaxAheadMs` 400, `timerLagBankMs` 30000,
`velocityVerifyTicks` 4, `velocityMinRatio` 0.6, `velocityConfirmStreak` 3,
`blinkMaxIatStdMs` 1.0, `noSlowMaxFactor` 0.35. Info shield:
`hideOtherPlayersHealth`, `hideOtherPlayersEquipmentDetails`,
`hideSoundOrigins`, `ignoreDeadPlayerActions` (all on), `netherViewDistance` 6
(0 = off).

### Argus

| Key | Default | Meaning |
|---|---|---|
| `argus.mode` | `ASSIST` | `SHADOW` cases only · `ASSIST` verdict + button for staff · `AUTO` bans on its own |
| `collectMinutes` | 2 | collecting after the first signal before the first analysis |
| `reanalyzeMinutes` | 3 | a case with new signals is read again at most this often |
| `deadlineMinutes` | 7 | the final verdict at the latest (sooner on guilty or when the player leaves) |
| `windowMinutes` | 60 | telemetry read before the signal |
| `suspectScore` / `guiltyScore` | 0.60 / 0.95 | verdict thresholds |
| `autoBanScore` | 0.97 | AUTO bans only from this score, with independent evidence |
| `autoBanMinMinutes` | 10 | AUTO needs this much telemetry unless a fact is physically impossible |
| `minBaselineSessions` | 20 | AUTO needs this many honest sessions in the server norms first |
| `pauseAboveMspt` | 45 | the analyser pauses while the server tick is slower |
| `caseRetentionDays` | 60 | closed cases are kept this long |
| `worldSampleBlocksPerTick` | 6000 | how fast the X-ray test may read the world |

Features (64, `Features.ALL`; 49 feature weights + `sig` shipped in `bastionac/argus-prior.json`) by group:
- **Movement** (24) — `move.pred_offset`, `pred.input_offset`, `pred.noslow`,
  `pred.kb_ignore`, `move.air_gain`, `air_turn`, `ground_gain`, `rise`,
  `fall_fast`, `jump_nokey`, `move_nokey`, `sprint_noforward`, `input_dir`,
  `teleport`, `vert_teleport`, `ground_spoof`, `air_jump`, `high_jump`,
  `wall_climb`, `veh.land_speed`, `veh.rise`, `veh.hover`, `elytra.pred_offset`,
  `elytra.energy_gain`.
- **Packets** (6) — `pkt.tick_rate`, `extra_moves`, `timer_episodes`, `blind_stall`,
  `phase_loops`, `ping_gap`.
- **Combat** (26) — `cmb.hitbox_miss`, `backtrack`, `snap_back`, `angular_jerk`,
  `step_entropy`, `reach`, `reach_lc`, `reach_over`, `aim_error`, `aim_lc_error`,
  `aim_center`, `aim_lc_center`, `track_lag`, `track_instant`, `snap`, `rot_const`,
  `gcd_off`, `yaw_grid`, `yaw_wrap`, `click_rhythm`, `rhythm_kurt`, `blind_hit`,
  `enc.aim_lc_center`, `enc.aim_lc_error`, `enc.aim_center`, `enc.reach_over`.
- **Client** (2) — `cli.brand_spoof`, `cheat_channel`.
- **Mining** (6) — `mine.reveal_z`, `diamond_reveal_z`, `discovery_rate`,
  `diamond_discovery`, `hidden_probe`, `wall_breaks`.

Seven are *hard* — a vanilla client cannot produce them at all, so they may stand
on their own: `move.jump_nokey`, `move.teleport`, `move.vert_teleport`,
`pkt.tick_rate`, `cmb.yaw_wrap`, `mine.wall_breaks`, `cli.cheat_channel`.

Each feature is scored against the server's own median/MAD of honest players and
the player's history, then combined by a logistic model whose prior ships in
`bastionac/argus-prior.json` (`lab-4.0.0` base + 4.1 weights) and is refined by staff labels.

### Telemetry

`telemetry.enabled` (on), `retentionDays` 30, `maxTotalMb` 3072, `maxSessionMb`
200 (a runaway session stops recording movement), `pingIntervalTicks` 40,
`recordTargets` and `recordOreContext` on. Files are
`logs/bastionac/sessions/<date>/<uuid>__<name>__<start>.btl.gz`, written on a
low-priority thread; `tools/btl_dump.py` prints one as text.

### Files

| Path | What |
|---|---|
| `config/bastionac/config.json` | settings; schema version 20, migrated on start without overwriting the admin's own values |
| `config/bastionac/bans.json` · `history.json` · `networks.json` · `frozen.json` | bans and ban history, alert/punishment history, linked-account map, frozen players |
| `config/bastionac/argus/cases.json` · `baselines.json` · `model.json` | Argus cases, server norms, the trained weights |
| `logs/bastionac/sessions/` | session telemetry |
| `logs/bastionac/argus/` | Argus reports |
| `logs/bastionac/dumps/` | context-buffer packet dumps (`.dump.gz`) from first alerts |

### With BastionAuth

Through reflection, with no hard dependency: the checks stand down while
BastionAuth holds a player before login; the limbo return is announced in
advance (`expectServerMove`), so it is not read as a teleport; the client brand
BastionAuth captured in the configuration phase feeds BrandSpoof; linked
accounts arrive through `noteLinkedAccount`, and the panel's network tab reads
and sets verdicts in BastionAuth's link ledger.

## Build

```bash
./gradlew build      # JDK 21 → build/libs/bastionac-<version>+build.<N>.jar
./gradlew test       # 401 unit tests (runtests.ps1 on Windows non-ASCII paths)
./gradlew argusLab   # Argus Lab bench; --args="500 12 --write" retrains the prior
```

Full Russian documentation and version history: [`DETAILS.ru.md`](DETAILS.ru.md).
Argus Lab report (Russian): [`ARGUS-LAB.ru.md`](ARGUS-LAB.ru.md).
