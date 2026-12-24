# BastionAC Benchmark (4.4)

<p><b>English</b> · <a href="BENCHMARK.ru.md">Русский</a></p>

Detection accuracy and CPU load of **BastionAC 4.4** on a two-core server — the
kind of server Bastion was written for — compared with a plain server and Grim
`2.3.74`.

## BastionAC 4.4 — Detection & Load

Measured on a 2-core pinned server (`view-distance=8`, `simulation-distance=6`,
`spacing=64`, 2 GB heap, flat world, clean config, world and bans reset before
every run):

### Live detection matrix (16 isolated bots: 4 honest + 12 distinct cheat types, 120 s)

| Configuration | MSPT avg | P95 | P99 | CPU (1 core) | Honest FP | Cheats caught (live) | Argus (SUSPECT/GUILTY) |
|---|---:|---:|---:|---:|---:|---:|---:|
| BastionAC 4.4 (pre-fix) | 23.20 ms | 26.57 ms | 115.40 ms | 70.5% | 0/4 (0%) | 8/12 (66.7%) | — |
| Grim 2.3.74 | 24.07 ms | 28.84 ms | 149.71 ms | 71.7% | 0/4 (0%) | 7/12 (58.3%) | — |
| **BastionAC 4.4** | **27.60 ms** | **37.52 ms** | **57.47 ms** | **102.1%** | **0/4 (0%)** | **12/12 (100%)** | **10/12** |

- **P99 tail latency:** `57.47 ms` vs `115.40 ms` (`-50.2%` vs `4.4 (pre-fix)`) and `149.71 ms` (`-61.6%` vs Grim 2.3.74).
- **Live detection:** `12/12` (`100%`) with `0/4` false positives on honest bots.
- *Note:* `4.4 (pre-fix)` refers to the earlier `4.4` snapshot before the 8-slot in-flight ping ring buffer and PvE `HitboxHistory.trackMob` were added.
- Note on soft reach (~3.25 bl against a stationary mob): live reach itself does not trigger at +0.25 bl within the lag-compensation margin; in the matrix test that bot was flagged by the updated periodic `RhythmTracker` (`autoclick`), while blatant reach (~3.85 bl) triggered both live `reach ×100` and Argus `GUILTY (1.0000)`.

### 40-Bot Raid / Storm Scenarios (`view-distance=8`, `simulation-distance=6`)

| Scenario | Configuration | MSPT avg | P95 | P99 | Honest FP | Cheats caught (live) |
|---|---|---:|---:|---:|---:|---:|
| `calm_vd8` (40 honest) | Vanilla | 43.28 ms | 64.25 ms | 119.57 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC 4.4 (pre-fix) | 39.83 ms | 64.24 ms | 116.25 ms | 0/40 | — |
| `calm_vd8` (40 honest) | Grim 2.3.74 | 45.97 ms | 61.02 ms | 253.38 ms | 0/40 | — |
| `calm_vd8` (40 honest) | BastionAC 4.4 | 54.01 ms | 102.95 ms | 226.52 ms | 0/40 | — |
| `attack_raid` (30 honest + 10 cheat) | BastionAC 4.4 | 74.09 ms | 132.45 ms | 443.12 ms | 0/30 | 10/10 (Argus 10/10) |
| `attack_storm` (15 honest + 25 cheat) | Vanilla | 54.38 ms | 126.40 ms | 346.78 ms | 0/15 | — |
| `attack_storm` (15 honest + 25 cheat) | BastionAC 4.4 | 76.43 ms | 112.36 ms | 203.96 ms | 0/15 | 25/25 (5/5 analyzed) |

### Background Analyzer (`Analysis.run`) Microbenchmark

Across 50 real-format sessions (`4 730 391` records, `22.58 h`), the refactored `BastionAC 4.4` engines reduce mean analysis time from `123.37 ms` to **`47.87 ms` (`-61.2%`)**, P95 from `660.77 ms` to `230.57 ms`, and P99 from `1 148.42 ms` to `516.76 ms`.

## 50-Bot Rotated CPU Baseline (`vd=4`, 3 Repeats)

Measured with `view-distance=4`, `simulation-distance=4`, `spacing=96` (plus a
separate 32-block clustered run), one minute warm-up, then 120 s measured. All
50 bots are honest (70 % walk a circle with bit-exact vanilla physics, 30 % hit
their own invulnerable pig every 11–16 ticks).

| | CPU, % of one core | over the plain server | tick time |
|---|---:|---:|---:|
| plain server | 101.9 ± 4.5 | — | 41.6 ms |
| + BastionAC (`4.0` baseline) | 107.7 ± 1.1 | +5.8 | 40.1 ms |
| + Grim `2.3.74` | 108.2 ± 3.5 | +6.3 | 40.2 ms |

Single runs (50 players):

| spacing | plain server | + BastionAC | + Grim |
|---:|---:|---:|---:|
| 96 blocks | 97.9 % · 37.8 ms | 108.4 % · 37.7 ms | 117.6 % · 43.2 ms |
| 32 blocks (clustered) | 84.9 % · 21.6 ms | 82.7 % · 17.6 ms | 108.8 % · 24.5 ms |

Over all 50-player runs BastionAC recorded 0 alerts, 0 exceptions, and 0
setbacks; Grim logged 2 startup/status anti-cheat lines per run. On this 2-core
pinned VM alongside host background load, 80–100 players already push the plain
server past 77–95 ms/tick and intermittently trigger Vanilla's 60-second Server
Watchdog (`max-tick-time`).

## Setup

- **Server:** Fabric 1.21.11 + Fabric API, flat world, peaceful, network
  compression off. Process pinned to **two cores** (Ryzen 7 8845H), 2 GB heap.
- **Anti-cheats:** default configs (clean `config/` before each suite). Grim
  `2.3.74-39d7eb1` is the Fabric build from Modrinth.
- **Players:** protocol 1.21.11 bots running on two other cores, answering
  keep-alives and ping transactions and acknowledging teleports and chunks.

## Limits

- The **50-bot `vd=4` rotated CPU baseline** was measured on `4.0`; the
  **16-bot detection matrix** and **40-bot `vd=8` stress runs** were measured on
  `4.4`. In `4.4`, the adaptive `CommonPing` interval (`20` ticks calm / `10`
  ticks combat) adds ~8–10 ms under dense 40-bot 2-core load in exchange for
  catching short PingSpoof and Blink bursts faster.
- In `4.1–4.4`, new Argus detectors run off the main server thread in the
  background worker (`47.87 ms` mean per session across 50 sessions).
- Grim on Fabric is an alpha build; its history store (SQLite) did not start
  (no driver), everything else ran.
- Synthetic bots on a flat world cannot model every real survival interaction.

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
