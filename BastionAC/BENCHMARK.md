# BastionAC load benchmark (19.11.2026)

<p><b>English</b> · <a href="BENCHMARK.ru.md">Русский</a></p>

How much CPU the anti-cheat costs on a two-core server — the kind of server
Bastion was written for. The same measurement was made with Grim for comparison.

## Setup

- **Server:** Fabric 1.21.11 + Fabric API, flat world, peaceful, view and
  simulation distance 4 chunks, network compression off. The server process is
  pinned to **two cores** (Ryzen 7 8845H), 2 GB of memory.
- **Configurations:** plain server; + BastionAC 4.0.0+build.1 (without
  BastionAuth and BastionClaims); + Grim 2.3.74-39d7eb1 (the Fabric build from
  Modrinth). Both anti-cheats on their default settings (clean `config/` before
  each suite).
- **Players are bots** (protocol 1.21.11, on the other two cores) behaving like
  the vanilla client: 70 % walk a circle with the vanilla physics bit for bit
  (float rounding, Minecraft's sine table, grass friction, the airborne first
  tick after a teleport) and turn in whole steps of the sensitivity grid; 30 %
  hit their own invulnerable pig every 11–16 ticks. They answer keep-alives and
  ping transactions and acknowledge teleports and chunks. Primary spacing is a
  96-block grid, out of each other's sight; clustered spacing (32 blocks) is
  measured as a separate single run.
- **Honest bots, checked:** over all 50-player runs BastionAC recorded 0 alerts,
  0 exceptions, and 0 setbacks; Grim logged 2 startup/status anti-cheat lines
  per run.
- **Measurement:** one minute of warm-up, then 120 seconds — the server
  process's CPU time (% of one core) and the average tick time (`/tick query`).

## Results

50 players (`spacing=96`), three repeats of each configuration in rotated order:

| | CPU, % of one core | over the plain server | tick time |
|---|---:|---:|---:|
| plain server | 101.9 ± 4.5 | — | 41.6 ms |
| + BastionAC | 107.7 ± 1.1 | +5.8 | 40.1 ms |
| + Grim | 108.2 ± 3.5 | +6.3 | 40.2 ms |

Single runs (50 players):

| spacing | plain server | + BastionAC | + Grim |
|---:|---:|---:|---:|
| 96 blocks | 97.9 % · 37.8 ms | 108.4 % · 37.7 ms | 117.6 % · 43.2 ms |
| 32 blocks (clustered) | 84.9 % · 21.6 ms | 82.7 % · 17.6 ms | 108.8 % · 24.5 ms |

BastionAC adds +5.8 % of one core on average in the rotated 50-player series
(within ~0.5 % of Grim on CPU while keeping average MSPT slightly lower:
40.1 ms vs 41.6 ms plain, and 17.6 ms vs 21.6 ms plain / 24.5 ms Grim when
clustered at 32 blocks). On this 2-core pinned VM alongside host background load,
80–100 players already push the plain server past 77–95 ms/tick and
intermittently trigger Vanilla's 60-second Server Watchdog (`max-tick-time`),
just as 200 players did on an idle host previously.

## Limits

- Measured on BastionAC `4.0.0+build.1`. In `4.1.0`, the new Argus detectors
  (`move.high_jump`, `move.vert_teleport`, `move.ground_spoof`, `BurstWindow`,
  `elytra.*`) run off the main server thread in the Argus background worker,
  while the live `elytra` check runs only when a player is gliding.
- The bots are a model of play: honest, no cheats. Argus hardly ran on the
  50-player runs (no alerts, no cases); its background cost per 10 minutes of
  telemetry (~150 ms) runs off the main server thread.
- Grim on Fabric is an alpha build; its history store (SQLite) did not start
  (no driver), everything else ran.
- One kind of load (walking in circles and hitting a mob) on a flat world.

## Reproduce

Scripts in [`tools/acbench`](tools/acbench): `bench_bots.py` — the bots,
`bench_run.py` — runs the configurations, `bench_repeat.py` — repeats in
rotated order. Raw results in `tools/acbench/results/`.

Windows (core affinity and process CPU time come from kernel32), Python 3 and
JDK 21. Put the `libraries/` and `versions/` of a Fabric 1.21.11 server into
`$ACBENCH_ROOT/server` and point `ACBENCH_JAVA`, `ACBENCH_FABRIC_API`,
`ACBENCH_BASTIONAC`, `ACBENCH_GRIM` at the jars:

```bash
python bench_repeat.py 50 3 60 120          # 50 players, 3 repeats, 60 s warm-up, 120 s measured
python bench_run.py vanilla,bastion,grim 100 60 120
```

## BastionAC 4.4 Update — Detection & Load Comparison

Measured on the same 2-core pinned environment (`view-distance=8`, `simulation-distance=6`, `spacing=64`, clean world/bans reset before every run):

### Detection Matrix (16 isolated bots: 4 honest + 12 distinct cheat types, 120 s)

| Configuration | MSPT avg | P95 | P99 | CPU (1 core) | Honest FP | Cheats caught (live) | Argus (SUSPECT/GUILTY) |
|---|---:|---:|---:|---:|---:|---:|---:|
| BastionAC 4.4 (build.1) | 23.20 ms | 26.57 ms | 115.40 ms | 70.5% | 0/4 (0%) | 8/12 (66.7%) | — |
| Grim 2.3.74 | 24.07 ms | 28.84 ms | 149.71 ms | 71.7% | 0/4 (0%) | 7/12 (58.3%) | — |
| **BastionAC 4.4 (build.4)** | **27.60 ms** | **37.52 ms** | **57.47 ms** | **102.1%** | **0/4 (0%)** | **12/12 (100%)** | **10/12** |

- **P99 tail latency:** `57.47 ms` vs `115.40 ms` (`-50.2%` vs build.1) and `149.71 ms` (`-61.6%` vs Grim 2.3.74).
- **Live detection:** `12/12` (`100%`) with `0/4` false positives on honest bots.
- Note on soft reach (~3.25 bl against a stationary mob): live reach itself does not trigger at +0.25 bl within the lag-compensation margin; in the matrix test that bot was flagged by the updated periodic `RhythmTracker` (`autoclick`), while blatant reach (~3.85 bl) triggered both live `reach ×100` and Argus `GUILTY (1.0000)`.

### 40-Bot Raid / Storm Scenarios (`view-distance=8`, `simulation-distance=6`)

| Scenario | Configuration | MSPT avg | P95 | P99 | Honest FP | Cheats caught (live) |
|---|---|---:|---:|---:|---:|---:|
| `calm_vd8` (40 honest) | Vanilla | 43.28 ms | 64.25 ms | 119.57 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC 4.4 (build.1) | 39.83 ms | 64.24 ms | 116.25 ms | 0/40 | — |
| `calm_vd8` (40 honest) | Grim 2.3.74 | 45.97 ms | 61.02 ms | 253.38 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC 4.4 (build.4) | 54.01 ms | 102.95 ms | 226.52 ms | 0/40 | — |
| `attack_raid` (30 honest + 10 cheat) | BastionAC 4.4 (build.4) | 74.09 ms | 132.45 ms | 443.12 ms | 0/30 | 10/10 (Argus 10/10) |
| `attack_storm` (15 honest + 25 cheat) | Vanilla | 54.38 ms | 126.40 ms | 346.78 ms | 0/15 | — |
| `attack_storm` (15 honest + 25 cheat) | BastionAC 4.4 (build.4) | 76.43 ms | 112.36 ms | 203.96 ms | 0/15 | 25/25 (5/5 analyzed) |

### Background Analyzer (`Analysis.run`) Microbenchmark

Across 50 real-format sessions (`4 730 391` records, `22.58 h`), the refactored `BastionAC 4.4` engines reduce mean analysis time from `123.37 ms` to **`47.87 ms` (`-61.2%`)**, P95 from `660.77 ms` to `230.57 ms`, and P99 from `1 148.42 ms` to `516.76 ms`.
