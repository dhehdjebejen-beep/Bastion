# BastionClaims

<p><b>English</b> · <a href="README.ru.md">Русский</a> · <a href="../README.md">← Bastion</a></p>

Land claims for Fabric servers (Minecraft 1.21.11). The protection sits in
server-side mixins, not only in client-event callbacks, so a client that sends
packets past the usual path still hits it.

## Claiming

- **Wooden-axe selection.** A marked wand (`/claim wand` / `/приват топор`; ordinary axes are never intercepted) or `/claim pos1` / `/claim pos2`.
- **2D full-height by default (3D in Advanced):**
  - **2D** (primary mode, `fullHeightByDefault = true`) covers bedrock to sky and costs only the base area;
  - **3D** (cuboid, cost = volume) is moved into the **Advanced** submenu in the GUI (with a warning that above/below is unprotected) and remains available via `/claim create3d` / `/приват создать3д`.
- **Multi-zone claims and resizing.** Up to 8 boxes in one claim (`addzone` / `зона`), plus in-place zone resizing (`/claim resize` / `/приват изменить` or the Resize button in the GUI) to adjust boundaries without deleting and recreating.
- **Built-in help and Russian commands.** Both `/claim` and `/приват` without arguments open the chest GUI; `/claim help` and `/приват помощь` print a step-by-step chat guide with a menu button, and Russian subcommands work alongside English ones.
- **Limits grow with play time**, read from the vanilla `play_time` statistic.
  Tiers are configurable.
- Transfer to another player with confirmation. A chest GUI for everything.
- **Spawn zone.** A square around spawn is protected like a claim of nobody's,
  every flag closed (`spawnZone`); doors and buttons there work for everyone.
- **Owners switch only safe flags** (`playerFlags`: `pvp`, `mobdmg`, and `mobspawn` by
  default); explosions, fluids, pistons, hoppers and the rest stay with staff.
- **Russian or English** for everything the mod says (`/claims lang ru|en`).

## Members and roles

- **Members** (`/claim add <name>`) build and use everything like the owner, but
  cannot manage the claim.
- **Roles** are permission sets inside a claim: `build`, `containers` (chests and
  workstations), `doors` (doors, buttons, levers), `entities` (animals, frames). A
  member with a role may do only what it grants — say, a "guest" role with doors
  only. A member without a role has full rights.
- `/claim role create <role>`, `/claim role perm <role> <perm> on|off`,
  `/claim role give <name> <role|none>`, `/claim role delete <role>`,
  `/claim add <name> <role>`, or the Roles button in the claim menu. Up to 10
  roles per claim; a new role starts with no rights.

## What is protected

| Threat | How it is closed |
|---|---|
| Breaking, placing, containers, doors, interactions, PvP | Server-side callbacks and access checks |
| Explosions (TNT, creepers, fireballs) | Blocks inside survive, entities take neither damage nor knockback, no explosion fire |
| Item frames, paintings, armor stands, minecarts, animals | Protected from *any* source, including arrows and TNT from outside the border |
| Buckets: pouring and scooping inside someone else's claim | Mixin on `BucketItem`, which also catches item-use packets that skip `UseBlockCallback` |
| Water and lava flowing in from outside | Mixin on `FlowableFluid.flow`; the owner's own fluids flow as usual |
| Pistons pushing blocks across the border | Mixin on `PistonHandler.calculatePush` |
| Hoppers and hopper minecarts pulling from chests inside | Mixin on `HopperBlockEntity` |
| Trees next to a claim | Tree guard with a configurable radius and height; a sapling in a neighbouring claim cannot grow into yours either |
| Fire | Fire does not spread inside a claim, and fire outside cannot burn or ignite blocks inside |
| Dispensers on the border | A dispenser outside cannot pour, ignite or place anything in the cell inside |
| Projectiles | Fire arrows do not prime TNT or light campfires and candles; strangers' arrows do not ring bells, power targets or break dripstone; fire charges do not ignite |
| Channeling lightning | No fire and no struck creatures in someone else's claim |
| Falling blocks | Sand, gravel or anvils that started outside break into items |
| Mobs & hostile spawns | Endermen cannot pick up or place blocks inside a claim (preventing carried-block dupes), alongside wither, ravagers, dragon, door-breaking zombies (`mobs` flag); optional `mobspawn` flag blocks natural hostile mob spawns |
| Farmland and Frost Walker | Strangers do not trample crops or freeze water |
| Fishing rods | Strangers cannot hook animals, villagers, armor stands or dropped items out of a claim (needs the `entities` right) |
| Sculk | A catalyst outside the border does not spread sculk into the claim; the owner's own sculk farm inside works as usual |

**Flags** (12 total, all off by default): `pvp`, `mobdmg`, `mobspawn` (owner-toggleable
by default; note that `mobspawn on` **blocks** natural hostile spawns), plus
`mobs`, `explosions`, `fluids`, `pistons`, `hoppers`, `fire`, `containers`,
`doors`, `entities`. Workstations (crafting table, anvil and similar) count as
containers, so the `containers` flag opens them to guests.

## Explainable decisions

- `/claim why` — why you can or cannot act here: whose claim it is, which flag
  applies, what you are here and which role you have.
- Operators manage any claim: the server-wide claim list in the menu,
  `/claims here`, `/claims manage`, `/claims flag`.
- `/claim trace` — prints PASS/FAIL for every click and break attempt.
- `/claim borders` — shows the claim edges with particles.

## Operator WorldEdit

`/we` offers:
- set, replace, walls, faces, hollow;
- copy, cut, paste, rotate, flip, stack, move;
- undo and redo.

Large jobs are **spread over ticks** (20 000 blocks a tick; 100 000 per
operation by default), so they do not freeze the server. Undo restores **block-entity contents** — chest items, sign text,
spawners — and replaced containers never spill items. `move` carries contents
along; its undo carries back whatever is inside the moved chests *now*, so nothing
can be duplicated. Builders in another mod's build mode may use it only inside
their own claim.

## Robustness and API

- **Fail closed.** If `claims.json` cannot be read, the mod recovers from the last
  known-good `claims.json.bak`, or refuses to start. It never runs a world without
  protection.
- **Writes** go through a single I/O thread, a temp file and an atomic move.
- **`ClaimApi`** lets other mods:
  - look up the claim at a position or a player;
  - list every claim with its owner and cost (for a land tax);
  - **arrest** a claim (for example for unpaid land tax). An arrested claim locks
    everyone out, the owner included, until the arrest is lifted.

## Technical reference

### Defaults (`config/bastionclaims/config.json`)

| Key | Default | Meaning |
|---|---|---|
| `progression.tiers` | 0 h: 2 claims × 80 000 · 5 h: 4 × 150 000 · 15 h: 8 × 250 000 | limits by play time; cost is the footprint for 2D, the volume for 3D |
| `fullHeightByDefault` | true | plain `create` makes a 2D claim |
| `minSideLength` | 5 | shortest horizontal side (no micro-claims) |
| `maxZonesPerClaim` / `zoneMaxDistance` | 8 / 256 | boxes per claim, how far a new box may be from the others |
| `wandItem` | `minecraft:wooden_axe` | the wand; only a marked one selects |
| `wandFreeBurst` / `wandCooldownSeconds` / `wandBurstResetMinutes` | 3 / 15 / 5 | how often a new wand can be taken |
| `opBypassLimits` / `opBypassProtection` | true / false | operators ignore limits; protection only after `/claim bypass` |
| `protection.*` | all on | block, interact, explosion, PvP, mob grief, mob damage, fluid, piston, hopper, fire, tree and entity protection, each switchable server-wide |
| `protection.treeGuardRadius` / `treeGuardHeight` | 6 / 32 | how far a growing tree is checked |
| `workstationBlocks` | crafting table, anvils, loom, smithing table, stonecutter, grindstone, cartography and fletching tables, enchanting table, composter, cauldrons, respawn anchor, bell | blocks with a screen but no inventory; they count as containers, so the `containers` flag opens them to guests |
| `serviceEntityNames` | | NPC names anyone may right-click inside any claim |
| `worldEdit.maxBlocks` / `blocksPerTick` / `undoDepth` | 100 000 / 20 000 / 10 | per operation (up to 5 000 000 in the config), per tick, undo steps |
| `worldEdit.builderMaxBlocks` / `buildersOnlyInsideOwnClaim` / `respectClaims` | 20 000 / true / true | limits for builders who are not operators |
| `worldEditSessionKeepMinutes` | 30 | selection, clipboard and undo kept after a disconnect |

A broken config is backed up and replaced with defaults; `/claims reload` applies
changes without a restart. Old configs are migrated only where they still carry
the old defaults.

### Flags

All off by default (off = protected).

| Flag (aliases) | On means |
|---|---|
| `pvp` | players may fight inside |
| `mobdmg` (`mobdamage`) | hostile mobs may hurt players inside |
| `mobspawn` (`hostiles`, `spawns`, `спавнмобов`) | **blocks** natural hostile mob spawns inside the claim |
| `mobs` (`mobgrief`) | mobs may grief: endermen (block pickup & placement), the wither, ravagers, the dragon, door breakers, mob explosions |
| `explosions` (`tnt`) | explosions break blocks and hurt entities inside |
| `fluids` (`liquids`, `water`) | water and lava flow in from outside |
| `pistons` | pistons outside push blocks across the border |
| `hoppers` | hoppers and hopper minecarts outside pull from or push into containers inside |
| `fire` (`огонь`) | fire ticks and spreads inside |
| `containers` (`chests`) | guests open containers and workstations |
| `doors` (`buttons`) | guests use doors, trapdoors, gates, buttons, levers, pressure plates |
| `entities` (`существа`) | guests use and hit animals, villagers, frames and stands |

### Server-side hooks

| Mixin | Target | Closes |
|---|---|---|
| `BucketItemMixin` | `BucketItem.placeFluid`, `use` | pouring and scooping, also from item-use packets that skip `UseBlockCallback` |
| `FlowableFluidMixin` | `FlowableFluid.flow` | fluids flowing in |
| `PistonHandlerMixin` | `PistonHandler.calculatePush` | pushes across the border |
| `HopperBlockEntityMixin` | `getInputInventory`, `getOutputInventory` | hoppers pulling from or pushing into a claim |
| `DispenserBlockMixin` | `DispenserBlock.dispense` | a dispenser outside acting on the cell inside |
| `ExplosionImplMixin` | `getBlocksToDestroy`, `damageEntities` | blocks, explosion fire, damage and knockback |
| `EntityDamageMixin` | `damage` of frames, paintings, vehicles, armour stands | entities hit by any source |
| `FireBlockMixin`, `LavaFireMixin` | `scheduledTick`, `trySpreadingFire`, `LavaFluid.onRandomTick` | extinguishes blocked fire inside claims (keeps infiniburn fireplaces) and blocks lava ignition and fire reaching in |
| `ProjectileBlockHitMixin`, `SmallFireballMixin` | `onBlockHit` | arrows, tridents and fire charges acting on blocks |
| `LightningMixin` | `spawnFire`, `tick` | claim fire and Channeling lightning strikes |
| `FallingBlockMixin` | `FallingBlockEntity.tick` | blocks that started falling outside |
| `MobGriefMixins` | endermen (`PickUpBlockGoal`, `PlaceBlockGoal`), wither, ravager, dragon, `BreakDoorGoal`, `StepAndDestroyBlockGoal` | mob griefing (including enderman block pickup/placement) |
| `HostileSpawnMixin` | `SpawnHelper.canSpawn` | natural hostile mob spawns when `mobspawn` flag is on |
| `FarmlandMixin`, `FrostWalkerMixin` | `onLandedUpon`, the Frost Walker effect | trampling and freezing |
| `SaplingGrowthMixin` | `SaplingBlock.generate` | trees growing into a claim |
| `FishingBobberMixin` | `pullHookedEntity` | pulling entities and items out |
| `SculkSpreadMixins` | `SculkSpreadManager`, `SculkBlock`, `SculkVeinBlock` | sculk spreading in |

### Storage

`claims.json` is a flat list; a chunk index (`dim → chunk → claims`) is built at
load, so the owner of a block is found without scanning. Every change is
serialised on the server thread (claims are changed in place) and written by the
single `BastionClaims-IO` thread through a temp file and an atomic move. A copy
that parsed cleanly is kept as `claims.json.bak`. If both files are unreadable
the mod refuses to start, and it never overwrites a file it could not read.

### For other mods

`dev.bastionclaims.api.ClaimApi`, made to be called through reflection:
`claimAt(player)`, `isInClaim(player)`, `statusLine(player)` (the sidebar line),
`claimIdAt(dim, x, y, z)`, `claimNameAt(…)`, `guestContainersAt(…)`,
`countOf(player)`, `openMenu(player)`, `taxRoll()` (each claim as
`{id, ownerUuid, ownerName, name, cost, dim, arrested}`), `setArrested(id, on,
reason)`, `isArrested(id)`.

Bridges, all optional: BastionAuth's code word must be spoken before a claim is
transferred or deleted (a broken bridge fails closed and logs it); an external
mod's build mode can let builders use WorldEdit under its creative block rules.

## Commands

| Player — `/claim` (alias `/приват`, no args opens GUI menu) |
|---|
| `help` (`помощь`) · `wand` (`топор`) · `pos1` · `pos2` · `create <name>` (`создать`) · `create2d` (`создать2д`) · `create3d` (`создать3д`) · `resize` (`изменить`) · `list` (`список`) · `info` (`инфо`) · `rename` |
| `add <name> [role]` (`добавить`, `trust`) · `remove` (`убрать`, `untrust`) · `role` (`роль`: `list`, `create`, `perm`, `give`, `delete`) · `transfer` · `flag <flag> <on\|off>` · `addzone` (`зона`) · `zones` · `delzone` · `borders` (`границы`) · `why` (`почему`) · `trace` · `delete` (`удалить`) → `confirm` (`подтвердить`) |

| Staff — `/claims` (op 2+) |
|---|
| `reload` · `lang [ru\|en]` · `bypass` · `list <name>` · `delete <name> <claim>` · `here` · `manage <name> <claim>` · `flag <name> <flag> on\|off <claim>` · `/we …` |

For operators, `/claim bypass` works the same as `/claims bypass`.

## Build

```bash
./gradlew build   # JDK 21 → build/libs/bastionclaims-<version>+build.<N>.jar
./gradlew test    # 83 unit tests
```

The config lives in `config/bastionclaims/config.json` (hot-reload) and the claims
in `config/bastionclaims/claims.json`.

Full Russian documentation and version history: [`DETAILS.ru.md`](DETAILS.ru.md).
