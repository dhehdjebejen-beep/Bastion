package dev.bastionclaims.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.bastionclaims.BastionClaims;
import dev.bastionclaims.model.Claim;
import dev.bastionclaims.util.Lang;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * In-memory registry of all claims, persisted to {@code config/bastionclaims/
 * claims.json}. Fast "who owns this block?" lookups are served from a per-world
 * chunk index ({@code dim -> chunkKey -> claims}); every mutation rewrites the
 * JSON file. All access happens on the server thread.
 */
public final class ClaimManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final List<Claim> CLAIMS = new ArrayList<>();
    // dim -> (packed chunk x/z -> claims touching that chunk column)
    private static final Map<String, Map<Long, List<Claim>>> INDEX = new ConcurrentHashMap<>();

    private static volatile Path file;

    public static synchronized void init(Path configDir) throws IOException {
        Files.createDirectories(configDir);
        file = configDir.resolve("claims.json");
        load();
    }

    // ------------------------------------------------------------------ persistence

    /**
     * Set when claims.json exists but could not be parsed. While it is true we
     * refuse to write: an unreadable file must never be silently overwritten
     * with an empty list, which would destroy every claim on the server.
     */
    private static volatile boolean readFailed;

    public static boolean isReadFailed() {
        return readFailed;
    }

    /**
     * Drops the in-memory registry and, crucially, the path it writes to.
     *
     * <p>Tests point this manager at a throwaway directory; leaving the static
     * pointing there afterwards means a later save can land in a folder the test
     * framework is busy deleting.
     */
    public static synchronized void detach() {
        CLAIMS.clear();
        INDEX.clear();
        readFailed = false;
        file = null;
    }

    /**
     * Loads the registry from the primary file, falling back only to the last
     * known-good backup. A protection mod must never continue with an empty
     * registry after a parse error: that would silently turn every claim into
     * unclaimed land.
     */
    private static void load() throws IOException {
        CLAIMS.clear();
        INDEX.clear();
        readFailed = false;
        migratedToUuids = 0;
        if (file == null || !Files.exists(file)) return;

        try {
            installClaims(readClaims(file));
            BastionClaims.LOGGER.info("Загружено приватов — {}", CLAIMS.size());
            persistUuidMigration();
            keepGoodCopy();
            return;
        } catch (Exception primaryFailure) {
            CLAIMS.clear();
            INDEX.clear();
            Path broken = preserveBrokenPrimary();
            Path backup = file.resolveSibling("claims.json.bak");

            if (Files.isRegularFile(backup)) {
                try {
                    installClaims(readClaims(backup));
                    persistUuidMigration();
                    BastionClaims.LOGGER.warn("Не удалось прочитать claims.json. Восстановлено приватов — {}, из файла {}. "
                                    + "Повреждённый файл сохранён под именем {}.",
                            CLAIMS.size(), backup.getFileName(), broken.getFileName());
                    return;
                } catch (Exception backupFailure) {
                    CLAIMS.clear();
                    INDEX.clear();
                    readFailed = true;
                    IOException fatal = new IOException("Не удалось прочитать claims.json и claims.json.bak. "
                            + "Запуск без защиты приватов остановлен.", primaryFailure);
                    fatal.addSuppressed(backupFailure);
                    throw fatal;
                }
            }

            readFailed = true;
            throw new IOException("Не удалось прочитать claims.json, рабочей копии claims.json.bak нет. "
                    + "Запуск без защиты приватов остановлен. Копия повреждённого файла — "
                    + broken.getFileName(), primaryFailure);
        }
    }

    /**
     * Rewrites claims.json once after a load that backfilled legacy name-only
     * records with UUID ownership, so the next startup is a pure UUID load and
     * a crash between the two cannot lose the migration.
     */
    private static void persistUuidMigration() {
        if (migratedToUuids <= 0) return;
        BastionClaims.LOGGER.info("Приватов, переведённых на учёт владельцев по уникальному идентификатору — {}", migratedToUuids);
        save();
    }

    private static List<Claim> readClaims(Path source) throws IOException {
        String json = Files.readString(source, StandardCharsets.UTF_8);
        Type type = new TypeToken<List<Claim>>() {}.getType();
        List<Claim> loaded = GSON.fromJson(json, type);
        if (loaded == null) {
            throw new IOException(source.getFileName() + " должен содержать массив записей");
        }
        return loaded;
    }

    /**
     * Set when at least one installed claim needed the legacy name → UUID
     * backfill, so {@code load()} can rewrite the file once after the whole
     * list is validated instead of writing it per claim.
     */
    private static int migratedToUuids;

    /** Installs only structurally valid claims; silently dropping one is fail-open. */
    private static void installClaims(List<Claim> loaded) throws IOException {
        for (Claim c : loaded) {
            if (c == null || c.id == null || c.id.isBlank() || c.owner == null || c.owner.isBlank()
                    || c.dim == null || c.dim.isBlank()) {
                throw new IOException("В claims.json найден приват без идентификатора, владельца или мира");
            }
            if (c.minX > c.maxX || c.minY > c.maxY || c.minZ > c.maxZ) {
                throw new IOException("В claims.json перепутаны границы основной зоны");
            }
            if (c.members == null) c.members = new ArrayList<>();
            // Claims written before multi-zone support have no list at all.
            if (c.extraZones == null) c.extraZones = new ArrayList<>();
            for (Claim.Box zone : c.extraZones) {
                if (zone == null) throw new IOException("В claims.json найдена пустая дополнительная зона");
                if (zone.minX > zone.maxX || zone.minY > zone.maxY || zone.minZ > zone.maxZ) {
                    throw new IOException("В claims.json перепутаны границы дополнительной зоны");
                }
            }
            // Fill owner/member UUID mirrors for records written before UUID
            // ownership existed. migrateToUuids() is idempotent; the before/
            // after comparison counts only claims whose JSON will actually
            // change, so an already-migrated file is not rewritten.
            boolean ownerUuidMissing = c.ownerUuid == null || c.ownerUuid.isEmpty();
            int memberUuidsBefore = c.memberUuids == null ? 0 : c.memberUuids.size();
            c.migrateToUuids();
            if (ownerUuidMissing || (c.memberUuids != null && c.memberUuids.size() > memberUuidsBefore)) {
                migratedToUuids++;
            }
            CLAIMS.add(c);
            indexAdd(c);
        }
    }

    private static Path preserveBrokenPrimary() {
        Path broken = file.resolveSibling(file.getFileName() + ".broken-" + System.currentTimeMillis());
        try {
            Files.copy(file, broken, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException copyFailed) {
            BastionClaims.LOGGER.error("Не удалось сохранить повреждённый файл claims.json", copyFailed);
        }
        return broken;
    }

    /** Snapshot of the last file that parsed cleanly, for recovery on next startup. */
    private static void keepGoodCopy() {
        Path target = file;
        if (target != null) keepGoodCopy(target);
    }

    private static void keepGoodCopy(Path target) {
        try {
            Files.copy(target, target.resolveSibling("claims.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            BastionClaims.LOGGER.warn("Не удалось обновить claims.json.bak. Причина — {}", e.toString());
        }
    }

    /** Single writer thread: keeps writes ordered and off the server tick. */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BastionClaims-IO");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    /**
     * Serialises on the calling (server) thread and writes on the I/O thread.
     *
     * <p>Serialisation stays on the tick on purpose: {@code Claim} objects are
     * mutated in place by the flag setters, so handing the live list to another
     * thread would let Gson read a claim halfway through a change. Turning a few
     * hundred claims into JSON is a bounded millisecond; the disk write is the
     * unpredictable part, and that is what moves off.
     *
     * <p>The write itself still goes through a temp file and an atomic move, so
     * a crash mid-write leaves the previous file intact rather than a truncated
     * one — and every mutation is still persisted immediately, with no window
     * where a just-created claim exists only in memory.
     */
    private static void save() {
        if (file == null) return;
        if (readFailed) {
            BastionClaims.LOGGER.error("Запись в claims.json запрещена из-за ошибки чтения при запуске. "
                    + "Восстановите данные из claims.json.bak или .broken-* и перезапустите сервер.");
            return;
        }
        String json = GSON.toJson(CLAIMS);
        // The destination is fixed when the snapshot is taken: a queued write
        // must land in the file its data came from, even if the registry is
        // re-initialised (or detached) before the I/O thread gets to it.
        Path target = file;
        IO.execute(() -> writeAtomically(json, target));
    }

    /** Blocking write — used on shutdown, where the data must reach the disk now. */
    public static synchronized void saveNow() {
        if (file == null || readFailed) return;
        String json = GSON.toJson(CLAIMS);
        Path target = file;
        try {
            // Queue the final snapshot behind earlier saves. Writing it directly
            // could race an older queued write and restore stale claim data.
            IO.submit(() -> writeAtomically(json, target)).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            // The writer thread is a daemon: if the JVM exits before it reaches the final
            // snapshot, the newest claims are lost. Write that snapshot here as well (prior incident,
            // a slow disk under load took longer than the old 5 s). The queued copy is the
            // same data and is last in the queue, so nothing older can land after it.
            BastionClaims.LOGGER.error("При остановке сервера не удалось дождаться сохранения claims.json. "
                    + "Повторная запись в потоке остановки", e);
            writeAtomically(json, target);
        }
    }

    private static void writeAtomically(String json, Path target) {
        if (target == null) return;
        Path tmp = null;
        try {
            tmp = Files.createTempFile(target.getParent(), target.getFileName() + ".", ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            keepGoodCopy(target);
        } catch (IOException e) {
            BastionClaims.LOGGER.error("Не удалось записать claims.json", e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // The next startup can safely remove an orphaned unique temp file.
                }
            }
        }
    }

    // ------------------------------------------------------------------ chunk index

    static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    // Every zone of a claim is indexed; zones sharing a chunk must not add the
    // same claim to that bucket twice or removal would leave a stale entry.
    private static void indexAdd(Claim c) {
        Map<Long, List<Claim>> world = INDEX.computeIfAbsent(c.dim, k -> new ConcurrentHashMap<>());
        for (Claim.Box b : c.zones()) {
            for (int cx = b.minX >> 4; cx <= (b.maxX >> 4); cx++) {
                for (int cz = b.minZ >> 4; cz <= (b.maxZ >> 4); cz++) {
                    List<Claim> bucket = world.computeIfAbsent(chunkKey(cx, cz), k -> new ArrayList<>());
                    if (!bucket.contains(c)) bucket.add(c);
                }
            }
        }
    }

    private static void indexRemove(Claim c) {
        Map<Long, List<Claim>> world = INDEX.get(c.dim);
        if (world == null) return;
        for (Claim.Box b : c.zones()) {
            for (int cx = b.minX >> 4; cx <= (b.maxX >> 4); cx++) {
                for (int cz = b.minZ >> 4; cz <= (b.maxZ >> 4); cz++) {
                    long key = chunkKey(cx, cz);
                    List<Claim> bucket = world.get(key);
                    if (bucket != null) {
                        bucket.remove(c);
                        if (bucket.isEmpty()) world.remove(key);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ lookups

    /** The claim covering this block, or {@code null} if the block is unclaimed. */
    public static Claim claimAt(String dim, int x, int y, int z) {
        Map<Long, List<Claim>> world = INDEX.get(dim);
        List<Claim> bucket = world == null ? null : world.get(chunkKey(x >> 4, z >> 4));
        if (bucket != null) {
            for (Claim c : bucket) {
                if (c.contains(x, y, z)) return c;
            }
        }
        Claim spawn = spawnZone();
        return spawn != null && spawn.contains(dim, x, y, z) ? spawn : null;
    }

    /** Id of the spawn protection; it is never saved and never in the index. */
    public static final String SPAWN_ZONE_ID = "server:spawn";
    private static volatile Object spawnBuiltFor;
    private static volatile Claim spawnClaim;

    /** True for the spawn protection, which no command may change. */
    public static boolean isServerZone(Claim c) {
        return c != null && SPAWN_ZONE_ID.equals(c.id);
    }

    /** The spawn protection as a claim, rebuilt whenever the config is reloaded. */
    public static Claim spawnZone() {
        dev.bastionclaims.config.ClaimConfig cfg = BastionClaims.config();
        if (cfg == null || cfg.spawnZone == null || !cfg.spawnZone.enabled) return null;
        dev.bastionclaims.config.ClaimConfig.SpawnZone z = cfg.spawnZone;
        if (spawnBuiltFor != z) {
            Claim c = Claim.of(SPAWN_ZONE_ID, Lang.t("Сервер"), z.name, z.dim,
                    z.centerX - z.radius, -2048, z.centerZ - z.radius,
                    z.centerX + z.radius, 4096, z.centerZ + z.radius);
            c.fullHeight = true;
            c.guestDoors = z.guestDoors;
            spawnClaim = c;
            spawnBuiltFor = z;
        }
        return spawnClaim;
    }

    /**
     * First existing claim overlapping the given cuboid, or {@code null}. Used to
     * reject overlapping new claims. {@code ignoreId} is skipped (for resizes).
     */
    public static Claim firstOverlap(String dim, int minX, int minY, int minZ,
                                     int maxX, int maxY, int maxZ, String ignoreId) {
        Claim spawn = spawnZone();
        if (spawn != null && spawn.sameDim(dim) && spawn.intersects(minX, minY, minZ, maxX, maxY, maxZ)) return spawn;
        Map<Long, List<Claim>> world = INDEX.get(dim);
        if (world == null) return null;
        for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
            for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
                List<Claim> bucket = world.get(chunkKey(cx, cz));
                if (bucket == null) continue;
                for (Claim c : bucket) {
                    if (ignoreId != null && ignoreId.equals(c.id)) continue;
                    if (c.intersects(minX, minY, minZ, maxX, maxY, maxZ)) return c;
                }
            }
        }
        return null;
    }

    /** First overlapping claim that {@code owner} does not own, or {@code null}. */
    public static Claim firstForeignOverlap(String dim, int minX, int minY, int minZ,
                                            int maxX, int maxY, int maxZ, String owner) {
        return firstForeignOverlap(dim, minX, minY, minZ, maxX, maxY, maxZ, owner, null);
    }

    /** As {@link #firstForeignOverlap}, matching the operator by UUID. */
    public static Claim firstForeignOverlap(String dim, int minX, int minY, int minZ,
                                            int maxX, int maxY, int maxZ, UUID owner) {
        return firstForeignOverlap(dim, minX, minY, minZ, maxX, maxY, maxZ, null, owner);
    }

    private static Claim firstForeignOverlap(String dim, int minX, int minY, int minZ,
                                             int maxX, int maxY, int maxZ, String ownerName,
                                             UUID ownerUuid) {
        Map<Long, List<Claim>> world = INDEX.get(dim);
        if (world == null) return null;
        for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
            for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
                List<Claim> bucket = world.get(chunkKey(cx, cz));
                if (bucket == null) continue;
                for (Claim c : bucket) {
                    if (ownerUuid != null ? c.isOwner(ownerUuid) : c.isOwner(ownerName)) continue;
                    if (c.intersects(minX, minY, minZ, maxX, maxY, maxZ)) return c;
                }
            }
        }
        return null;
    }

    public static List<Claim> claimsOf(String owner) {
        List<Claim> out = new ArrayList<>();
        for (Claim c : CLAIMS) {
            if (c.isOwner(owner)) out.add(c);
        }
        return out;
    }

    public static int countOf(String owner) {
        int n = 0;
        for (Claim c : CLAIMS) if (c.isOwner(owner)) n++;
        return n;
    }

    /**
     * Claims owned by UUID — the authoritative form wherever a player object
     * is at hand. {@link Claim#isOwner(UUID)} also falls back to the stored
     * name for pre-migration records, so this sees every claim.
     */
    public static List<Claim> claimsOf(UUID owner) {
        List<Claim> out = new ArrayList<>();
        for (Claim c : CLAIMS) {
            if (c.isOwner(owner)) out.add(c);
        }
        return out;
    }

    public static int countOf(UUID owner) {
        int n = 0;
        for (Claim c : CLAIMS) if (c.isOwner(owner)) n++;
        return n;
    }

    public static Claim byId(String id) {
        if (id == null) return null;
        for (Claim c : CLAIMS) {
            if (id.equals(c.id)) return c;
        }
        return null;
    }

    public static Claim byOwnerAndName(String owner, String name) {
        for (Claim c : CLAIMS) {
            if (c.isOwner(owner) && c.name != null && c.name.equalsIgnoreCase(name)) return c;
        }
        return null;
    }

    public static boolean nameTaken(String owner, String name) {
        return byOwnerAndName(owner, name) != null;
    }

    public static List<Claim> all() {
        return new ArrayList<>(CLAIMS);
    }

    // ------------------------------------------------------------------ mutations

    /** Creates and registers a claim (no validation — callers check limits/overlap). */
    public static synchronized Claim create(String owner, String name, String dim,
                                            int x1, int y1, int z1, int x2, int y2, int z2) {
        return create(owner, name, dim, false, x1, y1, z1, x2, y2, z2);
    }

    /** As {@link #create}, marking the claim as a full-height 2D claim when requested. */
    public static synchronized Claim create(String owner, String name, String dim, boolean fullHeight,
                                            int x1, int y1, int z1, int x2, int y2, int z2) {
        Claim c = Claim.of(UUID.randomUUID().toString(), owner, name, dim, x1, y1, z1, x2, y2, z2);
        c.fullHeight = fullHeight;
        // The display name stays for messages; ownership is checked by UUID
        // from here on. On an offline server the player UUID is exactly this
        // offline-UUID derivation, so the mirror cannot drift.
        c.setOwnerUuid(Claim.offlineUuid(owner));
        CLAIMS.add(c);
        indexAdd(c);
        save();
        return c;
    }

    /** Adds a zone to an existing claim. Re-indexes so lookups see it at once. */
    public static synchronized void addZone(Claim c, Claim.Box zone) {
        if (c == null || zone == null) return;
        indexRemove(c);
        if (c.extraZones == null) c.extraZones = new ArrayList<>();
        c.extraZones.add(zone);
        indexAdd(c);
        save();
    }

    /**
     * Removes the zone at a 1-based index as shown to the player. Index 1 is the
     * primary box and cannot be removed — deleting that means deleting the claim.
     */
    public static synchronized boolean removeZone(Claim c, int oneBasedIndex) {
        if (c == null || c.extraZones == null) return false;
        int i = oneBasedIndex - 2; // 1 = primary, 2 = first extra
        if (i < 0 || i >= c.extraZones.size()) return false;
        indexRemove(c);
        c.extraZones.remove(i);
        indexAdd(c);
        save();
        return true;
    }

    /**
     * Replaces the bounds of an existing zone ({@code zoneIndex == 0} is primary,
     * {@code >= 1} is an entry in {@code extraZones}) and refreshes the chunk index.
     */
    public static synchronized boolean resizeZone(Claim c, int zoneIndex, Claim.Box newBox) {
        if (c == null || newBox == null) return false;
        if (zoneIndex == 0) {
            indexRemove(c);
            c.minX = newBox.minX; c.minY = newBox.minY; c.minZ = newBox.minZ;
            c.maxX = newBox.maxX; c.maxY = newBox.maxY; c.maxZ = newBox.maxZ;
            indexAdd(c);
            save();
            return true;
        }
        int extraIdx = zoneIndex - 1;
        if (c.extraZones == null || extraIdx < 0 || extraIdx >= c.extraZones.size()) return false;
        indexRemove(c);
        c.extraZones.set(extraIdx, newBox);
        indexAdd(c);
        save();
        return true;
    }

    public static synchronized boolean remove(Claim c) {
        if (c == null) return false;
        boolean removed = CLAIMS.remove(c);
        if (removed) {
            indexRemove(c);
            save();
        }
        return removed;
    }

    /**
     * Hands the claim to another player. Names are unique per owner, so a clash
     * with something the new owner already has gets a numeric suffix instead of
     * failing the transfer. The previous owner keeps no access — trusted users
     * are left as they were.
     *
     * @return the name the claim ended up with
     */
    public static synchronized String setOwner(Claim c, String newOwner, int maxNameLen) {
        return setOwner(c, newOwner, null, maxNameLen);
    }

    /**
     * As {@link #setOwner(Claim, String, int)}, with the new owner's UUID
     * supplied by a caller that has the player online — the transfer then
     * keeps the exact identity even if the display name is odd. Falls back to
     * the offline-UUID derivation of the name otherwise.
     *
     * @return the name the claim ended up with
     */
    public static synchronized String setOwner(Claim c, String newOwner, UUID newOwnerUuid, int maxNameLen) {
        if (c == null) return null;
        c.name = uniqueNameFor(newOwner, c.name, maxNameLen);
        c.owner = newOwner;
        c.setOwnerUuid(newOwnerUuid != null ? newOwnerUuid : Claim.offlineUuid(newOwner));
        // The owner is not their own guest — clear both mirrors, name and UUID.
        c.removeMember(newOwner);
        c.removeMemberUuid(Claim.offlineUuid(newOwner));
        if (newOwnerUuid != null) c.removeMemberUuid(newOwnerUuid);
        save();
        return c.name;
    }

    /** {@code base}, or "base 2", "base 3"… — the first name free for that owner. */
    public static String uniqueNameFor(String owner, String base, int maxNameLen) {
        String name = base == null || base.isBlank() ? Lang.t("приват") : base.trim();
        if (!nameTaken(owner, name)) return name;
        for (int n = 2; n < 1000; n++) {
            String suffix = " " + n;
            String head = name.length() + suffix.length() > maxNameLen
                    ? name.substring(0, Math.max(1, maxNameLen - suffix.length()))
                    : name;
            String candidate = head + suffix;
            if (!nameTaken(owner, candidate)) return candidate;
        }
        return name + " " + System.currentTimeMillis() % 1000;
    }

    public static synchronized boolean rename(Claim c, String newName) {
        if (c == null) return false;
        c.name = newName;
        save();
        return true;
    }

    public static synchronized boolean addMember(Claim c, String member) {
        return addMember(c, member, null);
    }

    /**
     * Adds a trusted user by name and, when the player is online, by their
     * exact UUID. The name list stays for display; the UUID list is what the
     * protection checks go through.
     *
     * @return true when either mirror changed and was persisted
     */
    public static synchronized boolean addMember(Claim c, String member, UUID memberUuid) {
        if (c == null) return false;
        boolean addedName = c.addMember(member);
        boolean addedUuid = memberUuid != null
                ? c.addMemberUuid(memberUuid)
                : c.addMemberUuid(Claim.offlineUuid(member));
        boolean changed = addedName || addedUuid;
        if (changed) save();
        return changed;
    }

    public static synchronized boolean removeMember(Claim c, String member) {
        return removeMember(c, member, null);
    }

    /**
     * Removes a trusted user from both mirrors. When the exact UUID is known
     * (player online) it is removed directly; the offline-UUID of the typed
     * name is removed as well, so legacy entries added by name only still go.
     *
     * @return true when either mirror changed and was persisted
     */
    public static synchronized boolean removeMember(Claim c, String member, UUID memberUuid) {
        if (c == null) return false;
        boolean removedName = c.removeMember(member);
        // Names are kept lower-case, but the UUID was made from the name as the
        // player spells it: removing "steve" took away the offline UUID of
        // "steve" and left the real one of "Steve" — the player vanished
        // from the list, still counted as a member, and the menu would not offer
        // to add them back . Every UUID the name can stand for goes.
        java.util.Set<UUID> ids = uuidsOf(member);
        if (memberUuid != null) ids.add(memberUuid);
        boolean removedUuid = false;
        for (UUID id : ids) removedUuid |= c.removeMemberUuid(id);
        boolean changed = removedName || removedUuid;
        if (changed) save();
        return changed;
    }

    // ------------------------------------------------------------------ names and UUIDs

    private static volatile net.minecraft.server.MinecraftServer server;

    public static void attach(net.minecraft.server.MinecraftServer s) {
        server = s;
    }

    /**
     * Every UUID a name may stand for on this offline-mode server: the online
     * player of that name in any letter case, the server's name cache, and the
     * offline formula of the name as given.
     */
    public static java.util.Set<UUID> uuidsOf(String name) {
        java.util.Set<UUID> out = new java.util.LinkedHashSet<>();
        if (name == null || name.isBlank()) return out;
        var s = server;
        if (s != null) {
            for (var p : s.getPlayerManager().getPlayerList()) {
                if (p.getGameProfile().name().equalsIgnoreCase(name)) out.add(p.getUuid());
            }
        }
        for (Map.Entry<UUID, String> e : nameCache().entrySet()) {
            if (e.getValue().equalsIgnoreCase(name)) out.add(e.getKey());
        }
        out.add(Claim.offlineUuid(name));
        return out;
    }

    /** The UUID this claim actually trusts for a listed member name (for roles), or the offline one. */
    public static UUID memberUuid(Claim c, String name) {
        for (UUID id : uuidsOf(name)) if (c.isMember(id)) return id;
        return Claim.offlineUuid(name);
    }

    /** usercache.json: UUID → name as the player spells it. Empty when unreadable. */
    private static Map<UUID, String> nameCache() {
        Map<UUID, String> out = new HashMap<>();
        Path f = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("usercache.json");
        if (!Files.isRegularFile(f)) return out;
        try {
            var arr = com.google.gson.JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonArray();
            for (var el : arr) {
                var o = el.getAsJsonObject();
                if (!o.has("name") || !o.has("uuid")) continue;
                try {
                    out.put(UUID.fromString(o.get("uuid").getAsString()), o.get("name").getAsString());
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (Exception e) {
            BastionClaims.LOGGER.warn("Не удалось прочитать usercache.json. Причина — {}", e.toString());
        }
        return out;
    }

    /**
     * Members left behind by the removal bug above: a trusted UUID whose player
     * the name cache knows, but whose name is no longer on the claim's list.
     * Removed once at start, with a log line each.
     */
    public static synchronized void repairOrphanMembers() {
        Map<UUID, String> names = nameCache();
        if (names.isEmpty()) return;
        int fixed = 0;
        for (Claim c : CLAIMS) {
            if (c.memberUuids == null) continue;
            for (String raw : new ArrayList<>(c.memberUuids)) {
                UUID id;
                try {
                    id = UUID.fromString(raw);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                String name = names.get(id);
                if (name == null || c.isMember(name)) continue;
                c.removeMemberUuid(id);
                fixed++;
                BastionClaims.LOGGER.info("В привате «{}» игрок {} был удалён по имени. Оставшийся доступ по идентификатору снят",
                        c.name, name);
            }
        }
        if (fixed > 0) save();
    }

    // ------------------------------------------------------------------ roles

    /** Most roles one claim may define. */
    public static final int MAX_ROLES = 10;

    /** Creates an empty role; false when the name is taken or the claim is full. */
    public static synchronized boolean createRole(Claim c, String name) {
        if (c == null || name == null || name.isBlank()) return false;
        if (c.roles == null) c.roles = new java.util.LinkedHashMap<>();
        if (c.findRole(name) != null || c.roles.size() >= MAX_ROLES) return false;
        c.roles.put(name, new ArrayList<>());
        save();
        return true;
    }

    /** Deletes a role; its members become full members again. */
    public static synchronized boolean deleteRole(Claim c, String name) {
        String r = c == null ? null : c.findRole(name);
        if (r == null) return false;
        c.roles.remove(r);
        if (c.memberRoles != null) c.memberRoles.values().removeIf(r::equals);
        save();
        return true;
    }

    public static synchronized boolean setRolePerm(Claim c, String name, Claim.Perm perm, boolean on) {
        String r = c == null ? null : c.findRole(name);
        if (r == null || perm == null) return false;
        java.util.List<String> perms = c.roles.computeIfAbsent(r, k -> new ArrayList<>());
        perms.remove(perm.key);
        if (on) perms.add(perm.key);
        save();
        return true;
    }

    /** Gives a member a role (null = full member). False when not a member or no such role. */
    public static synchronized boolean setMemberRole(Claim c, UUID member, String role) {
        if (c == null || member == null || !c.isMember(member)) return false;
        if (c.memberRoles == null) c.memberRoles = new java.util.LinkedHashMap<>();
        if (role == null) {
            c.memberRoles.remove(member.toString());
        } else {
            String r = c.findRole(role);
            if (r == null) return false;
            c.memberRoles.put(member.toString(), r);
        }
        save();
        return true;
    }

    public static synchronized void setPvp(Claim c, boolean allow) {
        if (c == null) return;
        c.allowPvp = allow;
        save();
    }

    public static synchronized void setMobGriefing(Claim c, boolean allow) {
        if (c == null) return;
        c.allowMobGriefing = allow;
        save();
    }

    public static synchronized void setMobDamage(Claim c, boolean allow) {
        if (c == null) return;
        c.allowMobDamage = allow;
        save();
    }

    public static synchronized void setExplosions(Claim c, boolean allow) {
        if (c == null) return;
        c.allowExplosions = allow;
        save();
    }

    public static synchronized void setFluidFlow(Claim c, boolean allow) {
        if (c == null) return;
        c.allowFluidFlow = allow;
        save();
    }

    public static synchronized void setPistons(Claim c, boolean allow) {
        if (c == null) return;
        c.allowPistons = allow;
        save();
    }

    public static synchronized void setHoppers(Claim c, boolean allow) {
        if (c == null) return;
        c.allowHoppers = allow;
        save();
    }

    public static synchronized void setFireSpread(Claim c, boolean allow) {
        if (c == null) return;
        c.allowFireSpread = allow;
        save();
    }

    public static synchronized void setGuestContainers(Claim c, boolean allow) {
        if (c == null) return;
        c.guestContainers = allow;
        save();
    }

    public static synchronized void setGuestEntities(Claim c, boolean allow) {
        if (c == null) return;
        c.guestEntities = allow;
        save();
    }

    /** Seals or unseals a claim. Owner and members lose access while sealed. */
    public static synchronized void setArrested(Claim c, boolean arrested, String reason) {
        if (c == null) return;
        c.arrested = arrested;
        c.arrestReason = arrested && reason != null ? reason : "";
        save();
    }

    public static synchronized void setGuestDoors(Claim c, boolean allow) {
        if (c == null) return;
        c.guestDoors = allow;
        save();
    }

    public static synchronized void setDenyHostileSpawns(Claim c, boolean deny) {
        if (c == null) return;
        c.denyHostileSpawns = deny;
        save();
    }

    private ClaimManager() {}
}
