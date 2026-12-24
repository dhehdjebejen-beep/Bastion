<p align="center">
  <img src="docs/images/banner-en.png" alt="Bastion — server-side security suite for Minecraft Fabric 1.21.11">
</p>

<p align="center">
  <img alt="Minecraft 1.21.11" src="https://img.shields.io/badge/Minecraft-1.21.11-62B47A">
  <img alt="Clients 1.21.1–26.3 via ViaVersion" src="https://img.shields.io/badge/clients-1.21.1%E2%80%9326.3%20via%20ViaVersion-62B47A">
  <img alt="Fabric" src="https://img.shields.io/badge/loader-Fabric-DBD0B4">
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-E76F00">
  <img alt="Server-side only" src="https://img.shields.io/badge/client-no%20mod%20needed-3B82F6">
  <img alt="License: PolyForm Noncommercial 1.0.0" src="https://img.shields.io/badge/license-PolyForm%20Noncommercial%201.0.0-7C5CFF">
</p>

<p align="center"><b>English</b> · <a href="README.ru.md">Русский</a></p>

**Bastion** is a family of three server-side mods that protect an offline-mode
("cracked") Minecraft server: accounts, land and fair play. Everything runs on the
server — players join with an unmodified client and install nothing.

<p align="center"><img src="docs/images/modules-en.png" alt="BastionAuth, BastionClaims, BastionAC"></p>

## The idea

- **Light and sharp, as measured.** On a two-core server with 50 honest players,
  BastionAC 4.0 adds +5.8% of one core across rotated runs (MSPT 40.1 ms vs
  41.6 ms plain); on the `4.4` detection matrix (16 isolated bots), BastionAC
  **4.4** catches **12/12 cheats live (`0/4` FP)** with **P99 57.47 ms** vs
  **7/12** and **149.71 ms** for Grim 2.3.74. Method, repeats, limits and scripts
  are in the [benchmark report](BastionAC/BENCHMARK.md).
- **Zero trust towards every player.** Before login a player gets nothing: no
  world (empty chunks instead), no chat, no inventory, no commands, no packets
  for their own mods. Trust is never granted for a name, an IP or a "premium"
  account — it is proven with the password, 2FA or a recognised device.
- **No premium login — on purpose.** Automatic login by a Mojang license is not
  implemented: in the author's view a Mojang session can be stolen, and then it
  opens the account without a single question. Instead there are Bastion's own
  mechanisms: a session bound to the IP, the client profile and the launcher
  installation, 2FA and a code word. A regular player gets in without the
  password; a stolen name does not.
- **An anti-cheat that is precise rather than heavy.** The checks rest on vanilla
  physics and protocol, and the disputed cases are investigated by Argus over the
  whole session — instead of simulating every player on every tick.
- **For the sport of it.** The whole project was written out of curiosity: to
  understand how cheats and the defences against them work, and to see what can
  come of it.

## Status

- **Built for a Minecraft 1.21.11 server on Fabric only.** No other server version
  or mod loader has been built or tested.
- **Clients 1.21.1 – 26.3 can play** when ViaVersion and ViaBackwards run on the
  server: Via translates their packets, and the mods work with them unchanged.
  BastionAC knows each player's real client version and adapts the checks that
  depend on it (clients older than 1.21.2 send no tick ends and no keys of their own).
- **Running in production** on a live offline-mode server (Java Edition
  1.21.1 – 26.3, any launcher).
- **Publication policy starting January 1.** Starting January 1, public releases
  in this repository will gradually have selected server-side checks, features,
  and model precision trimmed for security reasons. Public updates will become
  less frequent and arrive with a longer delay. For inquiries about installing the
  full anti-cheat build or commercial server usage, contact the author:
  [@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep).
- **The published code can lag behind the live build.** For security reasons,
  updates reach this repository on a schedule and with a delay.
- In-game texts support Russian and English (configurable live with `/bac lang`,
  `/auth lang`, `/claims lang`). Code comments and this documentation are in English.

## Modules

| Module | Version | In one line |
|---|---|---|
| [**BastionAuth**](BastionAuth) | 2.0.0 | Login and registration for offline-mode servers: Argon2id with a server pepper, simplified single-argument `/reg <password>`, packet firewall before login, adaptive 4-tier AntiBot with GUI and virtual-map captcha, dual-window IP serial-registration limiter (`2` in `10` min, `3` in `60` min) with `/auth reglimit status\|clear`, TOTP 2FA, multi-account detection with daily ledger recount, address bans (`/банip`) and full login IP history, growing per-IP account quota, and sessions bound to IP, client profile and launcher installation. |
| [**BastionClaims**](BastionClaims) | 1.21.0 | Land claims protected by server-side mixins, not only client callbacks: pistons, fluids, hoppers, dispensers and crafters, explosions, fire (including extinguishing legacy lava/lightning fire on claims/spawn), projectiles, falling blocks, griefing mobs (including enderman block pickup/placement), allays, copper golems, portals, fishing rods, sculk. Full-height 2D claims by default (3D in Advanced), `/приват` menu and built-in `/claim help` / `/приват помощь` with Russian subcommands, zone `resize`, `mobspawn` hostile-spawn flag, member roles, protected spawn zone, and operator WorldEdit with undo. |
| [**BastionAC**](BastionAC) | 4.4 | Anti-cheat engine: 42 live checks (elytra flight physics, wind-charge/explosion impulses, PvE `HitboxHistory`, adaptive `CommonPing` with 8-slot in-flight ring buffer, universal periodic `RhythmTracker`) with decay buffers, lag-compensated combat, protocol invariants, Meteor and Wurst signatures, and an **InfoShield** hiding enclosed ores, far/buried storage, walls-occluded players and items. **Argus `lab-4.4`** (`98` features + `sig`, `0/1 192` FP across two independent worlds, `ordinary` `1 463/1 536`, `TOGGLER` `156/192`, `Analysis.run` **`-61.2%`** faster) plus telemetry v2 and a private packet-only **3D replay viewer** (`/bac replay`). |

Each mod works on its own. When they run together, they talk through soft
reflection bridges, and no mod has a hard dependency on another:

| From → to | What crosses |
|---|---|
| BastionAuth → BastionAC | graded account links (`noteLinkedAccount`); a warning before a player leaves limbo (`expectServerMove`), so the move is not a teleport |
| BastionAC → BastionAuth | whether a player is still held before login (checks stand down); the client brand captured at configuration; the link ledger, read and given verdicts from the `/bac` network tab |
| BastionClaims → BastionAuth | the code word, required before a claim is transferred or deleted; a broken bridge fails closed |
| BastionClaims ↔ external mods | optional reflection API (`ClaimApi`) for sidebar status lines (`statusLine`), claim tax rolls (`taxRoll`) and arrest locks (`setArrested`), plus build-mode WorldEdit rules |

A missing mod simply leaves its bridge off.

## How they fit together

```mermaid
flowchart LR
    C([Vanilla client]) -->|every packet| FW
    subgraph Auth [BastionAuth]
        FW[Packet firewall<br/>whitelist until login] --> LG[Login / register<br/>AntiBot · Argon2id + pepper, 2FA]
        LG --> LK[(Account-link ledger)]
    end
    LG -->|authenticated| W((World))
    W --> AC
    subgraph AC [BastionAC]
        CH[42 checks] --> VL[Buffers → violation levels<br/>with decay] --> ACT[Alert · mitigate · kick<br/>tempban ladder]
        CH --> TL[(Session telemetry)]
        VL -->|alerts, kicks, EDR chains,<br/>suspicious moments| AR[Argus: features vs.<br/>server norms → verdict]
        TL --> AR
    end
    W --> CL
    subgraph CL [BastionClaims]
        MX[Server-side mixins<br/>blocks, fluids, pistons, hoppers,<br/>explosions, entities] --> CF[Claims · flags · trust]
    end
    LK -. same person? .-> ACT
```

## Principles

- **Server authority.** Protection lives in server-side hooks and mixins, so a
  client that skips the vanilla code path cannot skip the protection.
- **Fail closed.** An unreadable claims file refuses to start instead of silently
  unprotecting the world. Credentials are never written in plain text.
- **Evidence over hunches.** The anti-cheat buffers every suspicion and punishes
  only what repeats. Checks prefer outcomes and protocol facts over client-specific
  signatures.
- **Explainable decisions.** `/claim why`, `/claim trace`, `/auth links` and the
  `/bac` panel say *why* something was allowed, refused or flagged.
- **Light by design.** Live checks are cheap per packet; the heavy analysis (a
  physics replay of the whole session, combat statistics, the X-ray world test)
  runs once per case on its own thread and pauses when the server is busy.
- **Proactive, not only reactive.** What a cheat could read is not sent (other
  players' health and gear details, far sound origins, the Nether past its fog,
  enclosed ores, far storage, players and items behind walls, the account before
  login); what a vanilla client could never send (book and
  NBT bombs, creative smuggling, floods, clicks through walls) is dropped on the
  spot.

## Building

Each module is a standalone Gradle project. You need JDK 21; the Gradle wrapper
downloads everything else.

```bash
cd BastionAC        # or BastionAuth / BastionClaims
./gradlew build     # → build/libs/<mod>-<version>+build.<N>.jar
```

The version of a mod changes only with new features; every build in between
gets the next number (`3.7.0+build.1`). The counter is in
`<mod>/build.number`, the shared script in [`buildnumber.gradle`](buildnumber.gradle).

To install, put the jar into the server's `mods/` folder next to
[Fabric API](https://modrinth.com/mod/fabric-api). Each mod writes its config to
`config/<mod>/` on first start.

## Tests

The repository has 982 unit tests: 166 in BastionAuth, 86 in BastionClaims and 730
in BastionAC. Run them with `./gradlew test` in a module folder.
The Argus model is trained and measured on the Argus Lab bench
(`./gradlew argusLab` in `BastionAC`).

## Documentation

- Every module has an English overview (`README.md`) and a Russian one
  (`README.ru.md`).
- `DETAILS.ru.md` in each module holds the full Russian documentation and the
  version history.
- [`BastionAC/ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md) is the Argus Lab report:
  how the Argus model is trained and how well it detects each cheat.
- [`BastionAC/BENCHMARK.md`](BastionAC/BENCHMARK.md) measures the anti-cheat's
  load on two cores, compared with Grim.

## License

[PolyForm Noncommercial 1.0.0](LICENSE). You may use, fork, change and
distribute the mods for any noncommercial purpose, as long as every copy carries
the license and the `Required Notice` line. Commercial use is **not** allowed:
selling the mods or forks of them, or running them on a server that earns money
(donations for perks, paid ranks, paid access). For commercial terms, contact the
author.

## Author

[@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep)
