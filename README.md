<p align="center">
  <img src="docs/images/banner-en.svg" alt="Bastion — server-side security suite for Minecraft Fabric 1.21.11">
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

<p align="center"><img src="docs/images/modules-en.svg" alt="BastionAuth, BastionClaims, BastionAC"></p>

## The idea

- **Light, as measured.** On a two-core server with 50 players BastionAC adds
  +5.8 % of one core across rotated runs (MSPT 40.1 ms vs 41.6 ms plain); Grim
  adds +6.3 % in the same rotated setup, and rises to 24.5 ms when players
  cluster in 32 blocks while BastionAC stays at 17.6 ms. Detailed benchmarks,
  repeats, and the `4.4` live detection matrix vs Grim are in the
  [BastionAC README](BastionAC/README.md) and [benchmark report](BastionAC/BENCHMARK.md).
- **Pre-login isolation — nothing before login.** Before confirming identity
  with a password, 2FA, or a recognised session, a connection gets nothing: no
  world (empty chunks instead), no chat, no inventory, no commands, no
  permissions, and a packet firewall drops everything outside the login
  allow-list.
- **No premium auto-login — on purpose.** Automatic login by a Mojang license is
  skipped by personal choice: on an offline-mode server, a stolen or third-party
  licensed client should not automatically open an account without a password.
  Optional Mojang auto-login may be added in a future version, while the base
  model treats every player uniformly via password, 2FA, and sessions bound to
  IP, client profile, and launcher installation.
- **An anti-cheat that is precise rather than heavy.** The checks rest on vanilla
  physics and protocol, and the disputed cases are investigated by Argus over the
  whole session — instead of simulating every player on every tick.
- **For the sport of it.** The whole project was written out of curiosity and to
  protect the author's own live server: to understand how cheats and the defences
  against them work, and to see what can come of it.

## Status

- **Built for a Minecraft 1.21.11 server on Fabric only.** No other server version
  or mod loader has been built or tested.
- **Clients 1.21.1 – 26.3 can play** when ViaVersion and ViaBackwards run on the
  server: Via translates their packets, and the mods work with them unchanged.
  BastionAC knows each player's real client version and adapts the checks that
  depend on it (clients older than 1.21.2 send no tick ends and no keys of their own).
- **Running in production** on the live offline-mode server **MaxCore** (Java
  Edition 1.21.1 – 26.3, any launcher), so anyone can find it and test these
  mods in practice.
- **Publication policy from January 1.** Starting January 1, public releases on
  GitHub will gradually be trimmed in selected server-side checks, features, and
  model accuracy for security reasons. Public updates will become less frequent
  and published with a longer delay, so the live server may run a newer and
  stronger build than the one published here. For full-build installation or
  commercial server inquiries, contact the author:
  [@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep).
- In-game texts support Russian and English (configurable live with `/bac lang`,
  `/auth lang`, `/claims lang`). Code comments and this documentation are in English.

## Modules

| Module | Version | In one line |
|---|---|---|
| [**BastionAuth**](BastionAuth) | 2.0.0 | Login and registration for offline-mode servers: Argon2id with a server pepper (HMAC-SHA256), simplified single-argument `/reg <password>`, packet firewall and spectator limbo before login, adaptive 4-tier AntiBot with GUI and virtual-map captcha, dual-window IP serial-registration limiter (`2` in `10` min, `3` in `60` min), TOTP 2FA, code word, address bans (`/банip`) and full login IP history, growing per-IP account quota, sessions bound to IP/profile/launcher, and **alt-account detection v2** (`GcdFingerprint`, `LinkScorerV2`, `SessionHandovers`). |
| [**BastionClaims**](BastionClaims) | 1.21.0 | Land claims protected by server-side mixins, not only client callbacks: pistons, fluids, hoppers, dispensers and crafters, explosions, fire (including extinguishing legacy lava/lightning fire on claims/spawn), projectiles, falling blocks, griefing mobs (including enderman block pickup/placement), allays, copper golems, portals, fishing rods, sculk. Full-height 2D claims by default (3D in Advanced), `/приват` menu and built-in `/claim help` / `/приват помощь` with Russian subcommands, zone `resize`, `mobspawn` hostile-spawn flag, member roles, protected spawn zone, and operator WorldEdit with undo. |
| [**BastionAC**](BastionAC) | 4.4 | Anti-cheat engine: 42 live checks (elytra flight physics, wind-charge/explosion impulse tracking, PvE `HitboxHistory.trackMob`, adaptive `CommonPing` with an 8-slot in-flight ring buffer, periodic `RhythmTracker`) with decay buffers, lag-compensated combat, protocol invariants, Meteor and Wurst signatures, **InfoShield** (enclosed ores, far/buried storage, walls-occluded players and items), telemetry v2, private **3D packet replay** (`/bac replay`), and **Argus `lab-4.4`** (98 features + `sig`, offline background worker). See [BastionAC](BastionAC/README.md) for benchmarks and comparisons. |

Each mod works on its own. When they run together, they talk through soft
reflection bridges, and no mod has a hard dependency on another:

| From → to | What crosses |
|---|---|
| BastionAuth → BastionAC | graded account links (`noteLinkedAccount`); a warning before a player leaves limbo (`expectServerMove`), so the move is not a teleport |
| BastionAC → BastionAuth | whether a player is still held before login (checks stand down); the client brand captured at configuration; the link ledger, read and given verdicts from the `/bac` network tab |
| BastionClaims → BastionAuth | the code word, required before a claim is transferred or deleted; a broken bridge fails closed |
| BastionClaims ↔ external mods | optional reflection API (`ClaimApi`): `claimAt`, `isInClaim`, `statusLine`, `taxRoll`, `setArrested` / `isArrested`, `claimIdAt`, `claimNameAt`, `guestContainersAt`, `countOf`, `bonusBlocksOf`, `maxBlocksOf`, `openMenu` |

A missing mod simply leaves its bridge off.

## How they fit together

```mermaid
flowchart LR
    C([Vanilla client]) -->|every packet| FW
    subgraph Auth [BastionAuth 2.0.0]
        FW[Packet firewall<br/>whitelist until login] --> LG[Login / register<br/>AntiBot · Argon2id + pepper, 2FA]
        LG --> LK[(Account-link ledger v2)]
    end
    LG -->|authenticated| W((World))
    W --> AC
    subgraph AC [BastionAC 4.4]
        CH[42 checks] --> VL[Buffers → violation levels<br/>with decay] --> ACT[Alert · mitigate · kick<br/>tempban ladder]
        CH --> TL[(Telemetry v2)]
        VL -->|alerts, kicks, EDR chains,<br/>suspicious moments| AR[Argus lab-4.4:<br/>98 features vs. norms]
        TL --> AR
    end
    W --> CL
    subgraph CL [BastionClaims 1.21.0]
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
  login); what a vanilla client could never send (book and NBT bombs, creative
  smuggling, floods, clicks through walls) is dropped on the spot.

## Building

Each module is a standalone Gradle project. You need JDK 21; the Gradle wrapper
downloads everything else.

```bash
cd BastionAC        # or BastionAuth / BastionClaims
./gradlew build     # → build/libs/<mod>-<version>+build.<N>.jar
```

The version of a mod changes only with new features; every build in between
gets the next number (`4.4+build.1`). The counter is in
`<mod>/build.number`, the shared script in [`buildnumber.gradle`](buildnumber.gradle).

To install, put the jar into the server's `mods/` folder next to
[Fabric API](https://modrinth.com/mod/fabric-api). Each mod writes its config to
`config/<mod>/` on first start.

## Tests

The repository has **982 unit tests**: 166 in BastionAuth, 86 in BastionClaims
and 730 in BastionAC. Run them with `./gradlew test` in a module folder.
The Argus model is trained and measured on the Argus Lab bench
(`./gradlew argusLab` in `BastionAC`).

## Documentation

- Every module has an English overview (`README.md`) and a Russian one
  (`README.ru.md`).
- `DETAILS.ru.md` in each module holds the full Russian documentation and the
  version history (`BastionAC` keeps `4.0+` in the main docs; `2.23 – 3.7.0` is
  archived in [`BastionAC/ARCHIVE-PRE-4.0.ru.md`](BastionAC/ARCHIVE-PRE-4.0.ru.md)).
- [`BastionAC/ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md) is the Argus Lab report:
  how the Argus model is trained and how well it detects each cheat.
- [`BastionAC/BENCHMARK.md`](BastionAC/BENCHMARK.md) measures the anti-cheat's
  load and live detection matrix on two cores, compared with Grim.
- [`docs/RESEARCH-4.4.md`](docs/RESEARCH-4.4.md) ([Русский](docs/RESEARCH-4.4.ru.md))
  — engineering notes on the `BastionAC 4.2 → 4.4` overhaul, per-bot `Grim 2.3.74`
  comparison, harness bugs, and the `BastionAuth` fingerprint pipeline audit.

## License

[PolyForm Noncommercial 1.0.0](LICENSE). You may use, fork, change and
distribute the mods for any noncommercial purpose, as long as every copy carries
the license and the `Required Notice` line. Commercial use is **not** allowed:
selling the mods or forks of them, or running them on a server that earns money
(donations for perks, paid ranks, paid access). For commercial terms, contact the
author.

## Author

[@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep)
