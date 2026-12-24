# BastionAC 4.4 and BastionAuth: Engineering Notes, Grim Comparison, and Bug Postmortems

<p><b>English</b> · <a href="RESEARCH-4.4.ru.md">Русский</a> · <a href="../README.md">← Bastion</a></p>

> **Note.** Selected technical details, model weights, thresholds, and specific findings discovered during training and debugging are intentionally withheld for security reasons and to prevent leaks, and are not planned for future disclosure. This document does not contain the full internal dataset and is not intended to argue that `Bastion` is "better than `Grim`" — the two engines represent different architectural approaches with distinct strengths, limits, and trade-offs.

## Why 4.2 Needed the 4.4 Overhaul

`BastionAC` targets a `Fabric 1.21.11` server running on two pinned CPU cores with zero client mods. To avoid saturating the main game loop, detection is split across two layers: lightweight live checks execute on the tick thread (comparisons, rays, buffers), while heavy investigation (full physics replay, camera kinematics, click rhythm, world X-ray sampling) runs on the background Argus worker thread that pauses whenever MSPT climbs.

By `4.2`, blatant violations such as obvious `Fly`, `Speed`, `Timer`, and `KillAura` were already caught reliably. Gaps remained in two areas: subtle tuning (`AimAssist`, borderline `Reach`, steady `AutoClicker` at 10–14 CPS) and episodic toggling (`TOGGLER`), where a module is active for only 30 seconds inside a 15-minute honest session. Whole-session averages dilute those bursts.

Lowering thresholds outright was not viable because honest players would get caught in the crossfire. In `4.4`, the analytical layer was reorganized around four dedicated modules and expanded to **`98` features + `sig`**:

- `AimKinematics` handles camera geometry and kinematics. An earlier blind spot involved `LOOK/POS/LOOK` packet sequences inside a single client tick: naive angular deltas read repackaged packets as unnatural snaps, and correlated centering aggregates could be counted twice. The module normalizes intra-tick ordering, tolerates stationary aim, and removes double counting.
- `ClickDynamics` inspects click-interval distributions, spectral regularity, and sustained sequences during stationary actions, separating machine-even timing from normal human variance.
- `CombatBursts` uses multi-scale sliding windows so a brief toggle burst is no longer buried inside a long legitimate session.
- `Physical` consolidates shared physics and geometry routines with cached friction and trajectory state, continuous ray-vs-hitbox intersection, and strict stream-order target snapshots.

Across two independent synthetic worlds (`2,920` sessions), the paired `4.2 → 4.4` comparison delivered the largest gains directly in the target categories:

| Category | Fixed panel (`n`) | `4.2 → 4.4` | 2 new worlds (`n`) | `4.2 → 4.4` |
|---|---:|---|---:|---|
| `AIM_ASSIST` | 24 | 2 → **13** | 48 | 6 → **35** |
| `AUTOCLICKER` (alert-only) | 24 | 3 → **23** (`0` `GUILTY`) | 48 | 16 → **46** (`0` `GUILTY`) |
| `BREAK_EARLY` | 24 | 16 → **24** | 48 | 32 → **48** |
| `CLICK_MOTION` | 24 | 16 → **23** | 48 | 32 → **48** |
| `REACH` | 24 | 14 → **21** | 48 | 28 → **43** |
| `TOGGLER+AIM_ASSIST` | 24 | 0 → **19** | 48 | 1 → **30** |
| `TOGGLER+AURA` | 24 | 10 → **16** | 48 | 15 → **42** |
| `TOGGLER+AURA_SMOOTH` | 24 | 6 → **16** | 48 | 12 → **41** |
| `TOGGLER+REACH` | 24 | 17 → **21** | 48 | 37 → **43** |
| **`ordinary` (total)** | **768** | **674 → 728** | **1,536** | **1,358 → 1,463** |
| **`TOGGLER` (total)** | **96** | **33 → 72** | **192** | **65 → 156** |
| **`negative` (honest + stress)** | **596** | **0 → 0** | **1,192** | **0 → 0** |

The honest and stress negative controls (high ping, jitter, fast manual clicking) produced `0 / 1,192` false positives (max score `0.226` with server norms and `0.320` cold). Removing double counting eliminated a handful of older borderline flags while tightening evidentiary independence; an independent parity check passed with zero discrepancies (`maxError = 2.22e-16`).

## Background Analyzer Throughput and Raycast Cost

Reusing cached buffers inside the shared analyzers also cut background analysis time substantially. Across `50` real-format telemetry sessions (`4,730,391` records, `22.58` hours total):

| `Analysis.run` metric | `4.2` | `4.4` | Change |
|---|---:|---:|---:|
| Mean time | 123.37 ms | **47.87 ms** | **−61.2%** |
| `P95` | 660.77 ms | **230.57 ms** | −65.1% |
| `P99` | 1,148.42 ms | **516.76 ms** | −55.0% |
| Thread CPU time | 116.88 ms | **46.77 ms** | **−60.0%** |
| Memory allocations | 140.81 MB | **8.68 MB** | **−93.8%** |

In a standalone single-box raycast microbenchmark, median latency measured **`59.41 ns`** for `BastionAC 4.4`, `54.24 ns` for vanilla Minecraft, and `57.52 ns` for `Grim 2.3.74`, with zero discrepancies against a rational reference.

## Live `detect_matrix` Harness and Per-Bot Breakdown

Synthetic suites catch structural flaws, while integration bugs tend to surface only on a live server. The `detect_matrix` harness runs `16` isolated bots (`4` honest and `12` distinct cheat types) on `Fabric 1.21.11` pinned to two CPU cores (`Xmx2G`, flat world, `view-distance=8`, `simulation-distance=6`, `120` s window, with world, bans, and configs reset before every run).

An early `4.4` snapshot caught `8/12` cheats live with a `P99` tail of `115.40 ms`. Log analysis revealed three concrete causes:

1. **PvE reach blind spot.** `HitboxHistory` tracked only players, so a bot swinging with blatant `Reach` (~3.85 blocks) against a stationary mob bypassed live `reach`. A lightweight `HitboxHistory.trackMob` path was added solely for recently attacked mobs using the same internal tick clock.
2. **Overlapping pong loss at high RTT.** Telemetry kept a single `pingId`/`pingSentMs` slot; whenever round-trip latency exceeded the combat send interval, the next ping overwrote the previous one and dropped the reply. That single slot was replaced with an `8`-slot in-flight ring buffer (`Track.IN_FLIGHT = 8`), and the `PacketFeatures.pingGap` median buffer expanded from `32` to `128`.
3. **Transaction cadence trade-off.** A full prediction engine such as `Grim` sends roughly `50,000` transaction pings across this matrix to reconstruct client physics continuously. `BastionAC 4.4` uses an adaptive `CommonPing` (`20` ticks calm / `10` ticks combat), producing roughly `2,900–3,600` pings per run (`15–18×` fewer). That cuts packet overhead while accepting lower sensitivity to ultra-short 1–2 tick desyncs.

| Bot / category | `Grim 2.3.74` (live) | `BastionAC 4.4` (pre-fix) | **`BastionAC 4.4` (live + Argus)** |
|---|---|---|---|
| `LegitWalk1` | clean | clean (`CLEAN 0.0474`) | **clean (`CLEAN 0.0474`)** |
| `LegitWalk2` | clean | clean (`CLEAN 0.0474`) | **clean (`CLEAN 0.0474`)** |
| `LegitFight1` | clean | clean (`CLEAN 0.0493`) | **clean (`CLEAN 0.0477`)** |
| `LegitFight2` | clean | clean (`CLEAN 0.0500`) | **clean (`CLEAN 0.0489`)** |
| `ChSpeed` | `Simulation ×6` | `speed ×119` (`GUILTY 1.00`) | **`speed ×245` (`GUILTY 1.0000`)** |
| `ChFly` | `AimDuplicateLook ×1` | `fly ×41` (`GUILTY 1.00`) | **`fly ×109` (`GUILTY 1.0000`)** |
| `ChNoFall` | `AimDuplicateLook ×18` | `groundspoof ×82, fly ×29` (`GUILTY 1.00`) | **`groundspoof ×153, fly ×118` (`GUILTY 1.0000`)** |
| `ChTimer` | missed | missed | **`timer ×38` (`GUILTY 0.9980`)** |
| `ChBadPkt` | `Timer/TickTimer/BadPacketsD` | `badrotation ×140` (`GUILTY 0.9998`) | **`badrotation ×111` (`GUILTY 0.9999`)** |
| `ChAimAssist` | `Simulation ×5, Post ×2` | `reach ×3, gcd ×1` (`SUSPECT`) | **`gcd ×108, aim ×71, autoclick ×6` (`GUILTY 1.0000`)** |
| `ChAuraSnap` | `Post ×7` | `aim ×39` (`SUSPECT 0.6341`) | **`aim ×108, autoclick ×6` (`SUSPECT 0.8933`)** |
| `ChReachBlat` (~3.85 bl, mob) | **`Reach ×214`** | missed (`CLEAN 0.0582`) | **`reach ×100, autoclick ×5` (`GUILTY 1.0000`)** |
| `ChClick19` (19–20 CPS) | missed | `cps ×38` (`SUSPECT 0.6341`) | **`cps ×431, autoclick ×1` (`SUSPECT 0.6341`)** |
| `ChClick13` (13.3 CPS) | missed | missed (`CLEAN 0.0612`) | **`autoclick ×52` (`CLEAN 0.0551`)** |
| `ChToggler` | missed | `aim ×6` (`GUILTY 0.9999`) | **`aim ×19` (`GUILTY 1.0000`)** |
| `ChReachSoft` (~3.25 bl) | missed | missed (`CLEAN 0.0572`) | **`autoclick ×5` (`CLEAN 0.0537`)** |
| **MSPT avg / P95 / P99** | 24.07 / 28.84 / 149.71 ms | 23.20 / 26.57 / 115.40 ms | **27.60 / 37.52 / 57.47 ms** |
| **CPU (1 core) / FP / live** | 71.7% / 0/4 / 7/12 | 70.5% / 0/4 / 8/12 | **102.1% / 0/4 / 12/12 (Argus 10/12)** |

`Grim 2.3.74` handled blatant stationary-mob reach immediately (`Reach ×214`) where the pre-fix `4.4` snapshot had a blind spot. At the same time, the Fabric alpha build of `Grim` missed `ChTimer`, `ChClick19`, `ChClick13`, `ChToggler`, and soft reach on this matrix, posted a higher `P99` of `149.71 ms` on two cores, and emitted `6` initialization errors (missing SQLite JDBC driver and `REFMAP` issues). After the fixes, `BastionAC 4.4` cut `P99` by `50.2%` relative to the pre-fix snapshot and by `61.6%` relative to `Grim`, with `0` mod errors.

One benchmark incident highlighted why test harnesses need inspection before blaming code. During an intermediate `calm_vd8` run (`40` honest bots), tick time spiked unexpectedly to `90.7 ms`. Inspection of the world directory turned up over `1,160` leaked invulnerable pigs carrying `PersistenceRequired:1b` alongside stale `banned-players.json` entries carried across runs. Once cleanup was fixed, timings returned to baseline.

## 40-Bot Stress Scenarios and Architectural Trade-offs

Beyond the `16`-bot matrix, load was tested with `40` bots (`view-distance=8`, `simulation-distance=6`, two CPU cores):

| Scenario | Configuration | MSPT avg | P95 | P99 | FP | Live caught |
|---|---|---:|---:|---:|---:|---:|
| `calm_vd8` (40 honest) | Vanilla | 43.28 ms | 64.25 ms | 119.57 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC `4.4` (pre-fix) | 39.83 ms | 64.24 ms | 116.25 ms | 0/40 | — |
| `calm_vd8` (40 honest) | Grim `2.3.74` | 45.97 ms | 61.02 ms | 253.38 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC `4.4` | 54.01 ms | 102.95 ms | 226.52 ms | 0/40 | — |
| `attack_raid` (30 honest + 10 cheat) | BastionAC `4.4` | 74.09 ms | 132.45 ms | 443.12 ms | **0/30** | **10/10** (Argus 10/10) |
| `attack_storm` (15 honest + 25 cheat) | Vanilla | 54.38 ms | 126.40 ms | 346.78 ms | 0/15 | — |
| `attack_storm` (15 honest + 25 cheat) | BastionAC `4.4` | 76.43 ms | 112.36 ms | 203.96 ms | **0/15** | **25/25** (5/5 analyzed) |

Under the `attack_storm` load (`25` simultaneous cheat bots), the background Argus worker yields the CPU automatically once `pauseAboveMspt = 45` is crossed. Live checks continue catching `25/25` with `0/15` false positives on honest bots, while `P99` stays below the plain server (`203.96 ms` vs `346.78 ms`).

| Aspect | `BastionAC 4.4` | `Grim 2.3.74` (Fabric alpha) |
|---|---|---|
| Detection model | Two-tier: lightweight live + background Argus | Full tick-by-tick client physics simulation |
| Transaction pings in `detect_matrix` | ~`2,900–3,600` (adaptive `20/10` ticks) | ~`50,000` |
| Memory (RSS) on 50-bot run | ~`187 MB` lower in paired comparison | Higher due to simulation buffers |
| Primary strength | Subtle/toggle cheats, clickers, 3D replay, low P99 | Immediate physical catch of blatant movement/reach |
| Main trade-off | Background verdict window, ~8–10 ms on combat ping | Higher ping volume and cluster simulation load |

Known limits remain explicit. Soft `Reach` (`+0.20..+0.25` blocks) can fall inside lag-compensation tolerance without raising a live `reach` flag (in the matrix that bot was flagged by the periodic `RhythmTracker`, while blatant reach at ~3.85 blocks fired both live `reach` and Argus `GUILTY`). `AutoClicker` stays capped at `SUSPECT` without auto-bans because steady manual jitter-clicking at `10–14 CPS` overlaps with scripted clicking at the `50 ms` client tick boundary.

## Targeted False-Positive Fixes and Verdict Auditability

Two common false-positive patterns were addressed without weakening core checks:

- **`FastPlace` during crop planting.** `isCropPlanting` (including `StemBlock` and `AttachedStemBlock`) moved *ahead* of the placement-rate counter and rhythm check. Rapid seed planting no longer builds false VL while `interactWalls`, `autoPlace`, `airPlace`, and `scaffold` remain unchanged.
- **`NoFall` on server-initiated vehicle mounting, teleports, and climbables.** Pending fall tracking (`pendingFallTick`, `pendingFallDescent`) resets on vehicle transitions, external non-setback teleports, and entering ladders, vines, or liquids. Internal anti-cheat setbacks (`internalSetbackTeleport`) do not reset fall state, keeping evasion paths closed.

To let staff inspect disputed verdicts without client mods, Telemetry v2 (backward compatible with v1 `.btl.gz`) adds `R_INTERACT_CTX` (`3` bytes when a context mask is non-zero, `0` bytes on normal ticks) and compact RLE `9×9×9` `R_TERRAIN_SNAP` snapshots captured only on flags. `/bac replay` renders a viewer-only packet scene (`MannequinEntity` poses and swings, look ray, target hitbox, virtual blocks, and color-coded trail) with full inventory and block rollback on exit.

## BastionAuth Audit: Where Client Fingerprints Were Lost

On offline-mode servers, IP-only correlation breaks down against both legitimate users behind mobile CGNAT and ban evaders on VPNs. Modless linking in `LinkScorer v2` therefore relies on independent signal classes: client brand, decomposed `ClientInfo` fields (language, view distance, skin parts, particles, chat mode, main hand), non-default mod channels, sanitized launcher UUIDs, password fingerprints, and short session handovers.

Auditing the previous `BastionAuth` pipeline revealed three defects in the code itself that dropped the strongest client-side signals:

1. **Uncalled fingerprint cache.** `DeviceFingerprint.record(...)` — the only method writing device hashes into memory — had zero callers; only `compute(...)` ran without caching. Consequently, `cached(uuid)` always returned `null`, deferred mod-channel capture exited early (`0%` database coverage), and post-`/login` link deepening with password fingerprints never ran in real time.
2. **`minecraft:brand` ordering race.** Session profiles were computed before the configuration-phase client brand bound to the player's UUID, leaving a share of records stored as `unknown`.
3. **Daily rescan drift and unfiltered placeholder UUIDs.** Background `LinkRescan` omitted channel lists and the common-profile flag, skewing rescored totals relative to live joins, while `00000000-0000-0000-0000-000000000000` was discarded only during scoring rather than before database insertion.

After fixing the pipeline, `LinkScorer v2` separates network correlation (`net_score`) from client correlation (`client_score`) so shared mobile NATs do not blend into client matches, and enforces four strict action tiers:

| Tier | Condition | Action |
|---|---|---|
| Hint (`HINT`) | Single client signal or weak cross-IP link | Logged in the ledger for staff review; no player restriction |
| Soft gate (`SOFT_GATE`) | Manual alt verdict or high confidence across multiple independent signals | Secondary limits; trusted and family pairs excluded |
| Quarantine (`ANTI_EVASION_QUARANTINE`) | Recent ban on a linked account plus multiple independent signals (including VPN-resistant ones) | Temporary login hold with staff alert, not a permanent ban |
| Automatic permaban (`AUTOBAN`) | Prohibited on modless fingerprints alone | Permitted only for the account's own proven violations in `BastionAC` |

---

Source code, benchmarks, and unit tests (`982` tests across the three modules) are available at [github.com/dhehdjebejen-beep/Bastion](https://github.com/dhehdjebejen-beep/Bastion).
