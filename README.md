<p align="center">
  <img src="docs/images/banner-en.png" alt="Bastion — server-side security suite for Minecraft Fabric 1.21.11">
</p>

<p align="center">
  <img alt="Minecraft 1.21.11" src="https://img.shields.io/badge/Minecraft-1.21.11-10b981">
  <img alt="Clients 1.21.1–26.3 via ViaVersion" src="https://img.shields.io/badge/clients-1.21.1%E2%80%9326.3%20via%20ViaVersion-06b6d4">
  <img alt="Fabric" src="https://img.shields.io/badge/loader-Fabric-DBD0B4">
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-f59e0b">
  <img alt="License: PolyForm Noncommercial 1.0.0" src="https://img.shields.io/badge/license-PolyForm%20Noncommercial%201.0.0-475569">
</p>

<p align="center"><b>English</b> · <a href="README.ru.md">Русский</a></p>

**Bastion** is three standalone server-side mods for offline-mode Fabric servers (`1.21.11`): authentication (`BastionAuth 2.0.0`), land claims (`BastionClaims 1.21.0`), and anti-cheat (`BastionAC 4.4`). Players join with a standard client (versions `1.21.1–26.3` work through ViaVersion and ViaBackwards) and install nothing.

<p align="center"><img src="docs/images/modules-en.png" alt="BastionAuth 2.0, BastionClaims 1.21, BastionAC 4.4"></p>

## Comparison & Benchmarks (`BastionAC 4.4`)

All live tests were run on a server pinned to **2 CPU cores**, 2 GB heap, flat world, clean config and world reset before each run. Full methodology and raw numbers: [`BastionAC/BENCHMARK.md`](BastionAC/BENCHMARK.md) and [`BastionAC/ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md).

### Live detection matrix (16 isolated bots: 4 honest + 12 distinct cheat types, 120 s)

| Build | MSPT avg | P95 | P99 | CPU (1 core) | Honest FP | Caught live | Argus (S/G) |
|---|---:|---:|---:|---:|---:|---:|---:|
| BastionAC `4.4` (build.1) | 23.20 ms | 26.57 ms | 115.40 ms | 70.5% | 0/4 (0%) | 8/12 (66.7%) | — |
| Grim `2.3.74` | 24.07 ms | 28.84 ms | 149.71 ms | 71.7% | 0/4 (0%) | 7/12 (58.3%) | — |
| **BastionAC `4.4` (build.4)** | **27.60 ms** | **37.52 ms** | **57.47 ms** | **102.1%** | **0/4 (0%)** | **12/12 (100%)** | **10/12** |

- `P99` tail dropped **-50.2%** vs build.1 (`115.40 → 57.47 ms`) and **-61.6%** vs Grim (`149.71 → 57.47 ms`).
- Soft reach (`~3.25` bl on a stationary mob) did not trip live `reach` inside the lag margin; in the matrix run that bot was flagged by the updated periodic `RhythmTracker` (`autoclick`), while blatant reach (`~3.85` bl) tripped both live `reach` and Argus `GUILTY (1.0000)`.

### Argus offline model (`4.2 → 4.4`, two independent synthetic worlds)

| Metric | `4.2` | `4.4` (`lab-4.4`) | Change |
|---|---:|---:|---:|
| `ordinary` alerts (`n = 1 536`) | 1 358 | **1 463** | +105 |
| `TOGGLER` alerts (`n = 192`) | 65 | **156** | +91 |
| `AIM_ASSIST` (`n = 48`) | 6 | **35** | ×5.8 |
| `AUTOCLICKER` (`n = 48`, alert-only) | 16 | **46** | ×2.9 |
| `REACH` (`n = 48`) | 28 | **43** | +15 |
| Negative controls (`n = 1 192`) | 0 FP | **0 FP** | max score `0.226` |
| `Analysis.run` mean (`50` sessions, `4.73M` records) | 123.37 ms | **47.87 ms** | **-61.2%** |

### CPU overhead (honest load, 2 cores)

- **50 honest players, `vd=4`, 3 rotated repeats (`4.0` baseline):** plain `41.6 ms` (`101.9%` of 1 core), BastionAC `40.1 ms` (`+5.8%`), Grim `40.2 ms` (`+6.3%`). Clustered within 32 blocks: BastionAC `17.6 ms` vs Grim `24.5 ms`.
- **40 honest players, `vd=8`, `sd=6` (`4.4` build.4 with adaptive `CommonPing`):** `54.01 ms` (`0/40` FP) vs plain `43.28 ms` and Grim `45.97 ms`. Tighter adaptive pings trade a few milliseconds on dense 2-core loads for faster detection of short ping spoofs and blinks.

## Modules

| Module | Version | Scope |
|---|---|---|
| [**BastionAuth**](BastionAuth) | `2.0.0` | Offline-mode auth: Argon2id + HMAC-SHA256 server pepper, single-argument `/reg <password>`, pre-login packet firewall & permission freeze, limbo spectator mask, adaptive 4-tier AntiBot (`GuiCaptcha` / virtual `MapCaptcha`), dual-window IP registration limiter (`2/10m`, `3/60m`), TOTP 2FA on maps, code word, IP bans & full login IP history, and **v2 multi-account linking** (`GcdFingerprint`, `LinkScorerV2`, `SessionHandovers`). |
| [**BastionClaims**](BastionClaims) | `1.21.0` | Standalone land claims enforced in server-side mixins: buckets, fluids, pistons, hoppers, dispensers, crafters, explosions, fire, projectiles, falling blocks, griefing mobs (including enderman pickup/place), allays, copper golems, portals, fishing rods, sculk. 2D full-height by default (3D in Advanced), up to 8 zones with `resize`, roles, `mobspawn` flag, spawn zone, Russian/English commands, and operator WorldEdit with undo. |
| [**BastionAC**](BastionAC) | `4.4` | 42 live checks (elytra physics, wind-charge/explosion impulses, PvE `HitboxHistory.trackMob`, adaptive `CommonPing` with 8-slot in-flight ring buffer, universal periodic `RhythmTracker`), Meteor/Wurst signatures, **InfoShield** (hidden ores, distant/buried storage, occluded players/items), **Argus `lab-4.4`** (`98` features + `sig`, background worker that pauses under load), telemetry v2, and packet-only **3D replay** (`/bac replay`). |

Modules have no hard dependencies on each other. When installed together they communicate over optional reflection bridges:

- `BastionAuth → BastionAC`: account links (`noteLinkedAccount`) and limbo exit notifications (`expectServerMove`).
- `BastionAC → BastionAuth`: pre-login freeze check, client brand from configuration phase, and link ledger access for `/bac`.
- `BastionClaims → BastionAuth`: code-word verification before deleting or transferring a claim (fails closed if broken).
- `BastionClaims`: exposes a small dependency-free `ClaimApi` for external plugins/mods.

```mermaid
flowchart LR
    C([Vanilla client]) --> FW
    subgraph Auth [BastionAuth 2.0.0]
        FW[Packet firewall] --> LG[Argon2id + pepper · 2FA · AntiBot]
        LG --> LK[(Link ledger v2)]
    end
    LG -->|authenticated| W((World))
    W --> AC
    subgraph AC [BastionAC 4.4]
        CH[42 live checks] --> VL[Buffers & VL] --> ACT[Alert · mitigate · kick · ban]
        CH --> TL[(Telemetry v2)]
        VL --> AR[Argus lab-4.4]
        TL --> AR
    end
    W --> CL
    subgraph CL [BastionClaims 1.21.0]
        MX[Server mixins] --> CF[Claims · flags · roles]
    end
    LK -. link check .-> ACT
```

## Publication policy from January 1

Starting **January 1**, public releases of Bastion on GitHub will gradually have selected server-side checks, features, and model precision trimmed for security reasons. Public updates will be published less frequently and with a longer delay.

For inquiries about installing the full anti-cheat build or commercial server usage, contact the author: [@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep).

## Building & Tests

Each module is a standalone Gradle project requiring **JDK 21**:

```bash
cd BastionAC        # or BastionAuth / BastionClaims
./gradlew build     # → build/libs/<mod>-<version>+build.<N>.jar
./gradlew test
```

Total unit tests: **982** (`730` in `BastionAC`, `166` in `BastionAuth`, `86` in `BastionClaims`). Put the built jars into `mods/` next to [Fabric API](https://modrinth.com/mod/fabric-api). In-game language switches live with `/bac lang`, `/auth lang`, and `/claims lang` (`ru` / `en`).

## Documentation

- [`BastionAC/README.md`](BastionAC/README.md) · [`README.ru.md`](BastionAC/README.ru.md) · [`DETAILS.ru.md`](BastionAC/DETAILS.ru.md) · [`ARCHIVE-PRE-4.0.ru.md`](BastionAC/ARCHIVE-PRE-4.0.ru.md)
- [`BastionAC/BENCHMARK.md`](BastionAC/BENCHMARK.md) · [`ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md)
- [`BastionAuth/README.md`](BastionAuth/README.md) · [`README.ru.md`](BastionAuth/README.ru.md) · [`DETAILS.ru.md`](BastionAuth/DETAILS.ru.md)
- [`BastionClaims/README.md`](BastionClaims/README.md) · [`README.ru.md`](BastionClaims/README.ru.md) · [`DETAILS.ru.md`](BastionClaims/DETAILS.ru.md)

## License

[PolyForm Noncommercial 1.0.0](LICENSE). Noncommercial use, forks, and redistribution are permitted with the license text and `Required Notice` intact. Commercial use (selling the mods or forks, or running them on a monetized server) is prohibited without separate terms from the author.

## Author

[@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep)
