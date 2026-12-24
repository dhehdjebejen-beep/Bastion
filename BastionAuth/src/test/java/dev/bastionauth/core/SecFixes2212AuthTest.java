package dev.bastionauth.core;

import dev.bastionauth.crypto.Secrets;
import dev.bastionauth.db.Database;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression suite covering the 5 BastionAuth security and fingerprinting fixes:
 * <ol>
 *   <li>P0: {@link DeviceFingerprint#record} populates {@code HASHES} cache and {@code SESSION_RESUME} schedules channel capture.</li>
 *   <li>P1: {@link DeviceFingerprint#claimPendingBrand} precedes {@code sessionProfile} and {@code record}.</li>
 *   <li>P1: Raw {@code minecraft:register}/{@code minecraft:unregister}/{@code c:register} capture (Config + Play, DoS-bounded) merged into {@code channelsOf}.</li>
 *   <li>P1: {@link LinkRescan} reads real {@code channels_hash}/{@code channels}, {@code channelsBaseline} and {@code commonProfile} from DB.</li>
 *   <li>P2: Placeholder client UUIDs (nil and repeated hex digit) rejected in {@link DeviceFingerprint#informativeClientUuid} and idempotently cleaned in {@link Database}.</li>
 * </ol>
 */
class SecFixes2212AuthTest {

    @TempDir
    Path dir;

    private static final DeviceFingerprint.SyncedClientOptionsView DEFAULT_OPTS =
            new DeviceFingerprint.SyncedClientOptionsView("ru_ru", 12, "FULL", true, 0x7F, "RIGHT", false, true, "ALL");

    private record FakeChannelPayload(CustomPayload.Id<FakeChannelPayload> id, List<Identifier> channels)
            implements CustomPayload {
        @Override
        public Id<? extends CustomPayload> getId() {
            return id;
        }
    }

    // ---------------------------------------------------------------- Fix 1 & Fix 2

    @Test
    void recordPopulatesHashesCacheAndBrandClaimedBeforeSessionProfile() throws Exception {
        Secrets secrets = Secrets.loadOrCreate(dir.resolve("secrets.bin"));
        Object connA = new Object();
        Object connB = new Object();
        UUID uuidA = UUID.randomUUID();
        UUID uuidB = UUID.randomUUID();
        try {
            DeviceFingerprint.noteBrandPayload(connA, "Fabric");
            DeviceFingerprint.noteBrandPayload(connB, "LunarClient");

            // Before claiming, brand defaults to "unknown".
            String profileBeforeClaim = DeviceFingerprint.sessionProfile(uuidA, DEFAULT_OPTS, secrets);
            assertNull(DeviceFingerprint.cached(uuidA));

            // Claiming pending brand before sessionProfile & record folds the real brand into both.
            assertEquals("Fabric", DeviceFingerprint.claimPendingBrand(connA, uuidA));
            assertEquals("fabric", DeviceFingerprint.brandOf(uuidA));
            String profileAfterClaim = DeviceFingerprint.sessionProfile(uuidA, DEFAULT_OPTS, secrets);
            String recorded = DeviceFingerprint.record(uuidA, DEFAULT_OPTS, "198.51.100.0/24", secrets);

            assertNotEquals(profileBeforeClaim, profileAfterClaim,
                    "sessionProfile must include the real claimed brand rather than unknown");
            assertEquals(DeviceFingerprint.sessionProfile("fabric", DEFAULT_OPTS, null,
                            m -> secrets.deviceHmac("session|" + m)),
                    profileAfterClaim);
            assertNotNull(recorded);
            assertEquals(recorded, DeviceFingerprint.cached(uuidA),
                    "DeviceFingerprint.record must populate the HASHES cache");
            assertEquals(secrets.deviceHmac(DeviceFingerprint.describe("fabric", DEFAULT_OPTS) + "|198.51.100.0/24"),
                    recorded);

            // Second concurrent connection's brand remains isolated.
            assertEquals("LunarClient", DeviceFingerprint.claimPendingBrand(connB, uuidB));
            assertEquals("lunarclient", DeviceFingerprint.brandOf(uuidB));
        } finally {
            DeviceFingerprint.forget(uuidA);
            DeviceFingerprint.forget(uuidB);
        }
        assertNull(DeviceFingerprint.cached(uuidA), "forget must clear cached hash");
        assertEquals("unknown", DeviceFingerprint.brandOf(uuidA), "forget must clear claimed brand");
    }

    @Test
    void channelCaptureScheduleComputesDueTick() {
        assertEquals(300L, AuthManager.channelCaptureDueTick(100L, 10));
        assertEquals(50L, AuthManager.channelCaptureDueTick(50L, 0));
        assertEquals(50L, AuthManager.channelCaptureDueTick(50L, -3));
    }

    // ---------------------------------------------------------------- Fix 3

    @Test
    void rawRegisterUnregisterConfigAndPlayMergeWithSendable() {
        Object conn = new Object();
        UUID uuid = UUID.randomUUID();
        try {
            // Config phase: raw NUL-separated register + unregister + Fabric RegistrationPayload + c:register
            DeviceFingerprint.noteRawRegister(conn,
                    "minecraft:brand\0fabric:attachment_sync\0modcfg:init\0modtmp:ephemeral"
                            .getBytes(StandardCharsets.US_ASCII));
            DeviceFingerprint.noteRawUnregister(conn,
                    "modtmp:ephemeral".getBytes(StandardCharsets.US_ASCII));
            DeviceFingerprint.noteChannelPayload(conn, new FakeChannelPayload(
                    new CustomPayload.Id<>(Identifier.of("minecraft", "register")),
                    List.of(Identifier.of("journeymap", "config"))));
            DeviceFingerprint.noteChannelPayload(conn, new FakeChannelPayload(
                    new CustomPayload.Id<>(Identifier.of("c", "register")),
                    List.of(Identifier.of("commonmod", "cfg"))));

            // Join handoff attaches Config channels to UUID
            DeviceFingerprint.claimPendingChannels(conn, uuid);

            // Play phase: additional registers and an unregister
            DeviceFingerprint.noteRawPlayerRegister(uuid,
                    "voicechat:secret\0shulkerboxtooltip:sync".getBytes(StandardCharsets.US_ASCII));
            DeviceFingerprint.noteRawPlayerUnregister(uuid,
                    "voicechat:secret".getBytes(StandardCharsets.US_ASCII));

            Set<String> declared = DeviceFingerprint.declaredChannelsOf(uuid);
            Set<String> active = DeviceFingerprint.activeChannelsOf(uuid);

            assertTrue(declared.contains("modcfg:init"));
            assertTrue(declared.contains("modtmp:ephemeral"), "monotonic declared set retains unregistered channels");
            assertTrue(declared.contains("journeymap:config"));
            assertTrue(declared.contains("commonmod:cfg"));
            assertTrue(declared.contains("voicechat:secret"));
            assertTrue(declared.contains("shulkerboxtooltip:sync"));

            assertTrue(active.contains("modcfg:init"));
            assertTrue(active.contains("shulkerboxtooltip:sync"));
            assertFalse(active.contains("modtmp:ephemeral"), "active set removes Config-unregistered channel");
            assertFalse(active.contains("voicechat:secret"), "active set removes Play-unregistered channel");

            String merged = DeviceFingerprint.formatChannelsStrings(
                    declared, List.of("minecraft:debug", "plasmo:voice"));
            assertEquals("commonmod:cfg,fabric:attachment_sync,journeymap:config,modcfg:init,modtmp:ephemeral,"
                    + "plasmo:voice,shulkerboxtooltip:sync,voicechat:secret", merged);
            assertFalse(DeviceFingerprint.channelsAreBaseline(merged));
            assertTrue(DeviceFingerprint.channelsAreBaseline("c:register,fabric:attachment_sync"));
        } finally {
            DeviceFingerprint.forget(uuid);
        }
        assertTrue(DeviceFingerprint.declaredChannelsOf(uuid).isEmpty(), "forget must clear declared channels");
        assertTrue(DeviceFingerprint.activeChannelsOf(uuid).isEmpty(), "forget must clear active channels");
    }

    @Test
    void rawChannelCaptureEnforcesDosBounds() {
        UUID uuid = UUID.randomUUID();
        try {
            // Overlong channel (> MAX_CHANNEL_LEN) and malformed identifiers are rejected
            String tooLong = "mod:" + "a".repeat(DeviceFingerprint.MAX_CHANNEL_LEN);
            List<String> parsed = DeviceFingerprint.parseRawChannels(
                    (tooLong + "\0BAD UPPER:ch\0mod:good_ch\0has space:ch").getBytes(StandardCharsets.US_ASCII));
            assertEquals(List.of("mod:good_ch"), parsed);

            // Oversized raw byte payload (> MAX_RAW_BYTES) is truncated cleanly
            StringBuilder rawFlood = new StringBuilder();
            for (int i = 0; i < 4000; i++) {
                rawFlood.append("mod:ch_").append(i).append('\0');
            }
            byte[] huge = rawFlood.toString().getBytes(StandardCharsets.US_ASCII);
            assertTrue(huge.length > DeviceFingerprint.MAX_RAW_BYTES);
            List<String> bounded = DeviceFingerprint.parseRawChannels(huge);
            assertTrue(bounded.size() <= DeviceFingerprint.MAX_PER_PACKET);

            // Flooding across multiple packets never exceeds MAX_CHANNELS
            List<String> batch1 = new ArrayList<>();
            List<String> batch2 = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                batch1.add("m1:c" + i);
                batch2.add("m2:c" + i);
            }
            DeviceFingerprint.notePlayerRegister(uuid, batch1);
            DeviceFingerprint.notePlayerRegister(uuid, batch2);
            assertEquals(DeviceFingerprint.MAX_CHANNELS, DeviceFingerprint.declaredChannelsOf(uuid).size());
            assertEquals(DeviceFingerprint.MAX_CHANNELS, DeviceFingerprint.activeChannelsOf(uuid).size());
        } finally {
            DeviceFingerprint.forget(uuid);
        }
    }

    // ---------------------------------------------------------------- Fix 4

    @Test
    void linkRescanUsesRealChannelsAndRespectsBaseline() throws Exception {
        try (Database db = new Database(dir.resolve("rescan-channels.db"))) {
            long now = System.currentTimeMillis();
            long old = now - 60L * 24 * 3_600_000L;
            String u1 = UUID.randomUUID().toString();
            String u2 = UUID.randomUUID().toString();
            String u3 = UUID.randomUUID().toString();
            String u4 = UUID.randomUUID().toString();

            // Pair 1 (u1, u2): different IPs, different device hashes (VPN /24 change),
            // same non-common profile (35) + same non-baseline mod channels (20) = 55 >= 50 (POSSIBLE).
            insertUser(db, u1, "AlphaOne", old, "ip-1", "pw-1");
            insertUser(db, u2, "BravoTwo", old, "ip-2", "pw-2");
            db.recordFingerprint(u1, "dev-1", "fabric", "ru_ru", 14, "LEFT", "10.0.1.0/24", now - 10_000);
            db.recordFingerprint(u2, "dev-2", "fabric", "ru_ru", 14, "LEFT", "10.0.2.0/24", now - 5_000);
            db.updateFingerprintExtras(u1, "dev-1", "prof-custom", null, null,
                    "ch-hash-mods", "fabric:attachment_sync,journeymap:main,shulkerboxtooltip:sync", false);
            db.updateFingerprintExtras(u2, "dev-2", "prof-custom", null, null,
                    "ch-hash-mods", "fabric:attachment_sync,journeymap:main,shulkerboxtooltip:sync", false);

            // Pair 2 (u3, u4): same profile (35), but ONLY baseline Fabric channels -> stays at 35 (< 50).
            insertUser(db, u3, "CharlieThree", old, "ip-3", "pw-3");
            insertUser(db, u4, "DeltaFour", old, "ip-4", "pw-4");
            db.recordFingerprint(u3, "dev-3", "fabric", "en_us", 10, "LEFT", "10.0.3.0/24", now - 10_000);
            db.recordFingerprint(u4, "dev-4", "fabric", "en_us", 10, "LEFT", "10.0.4.0/24", now - 5_000);
            db.updateFingerprintExtras(u3, "dev-3", "prof-custom-2", null, null,
                    "ch-hash-base", "c:register,fabric:attachment_sync", false);
            db.updateFingerprintExtras(u4, "dev-4", "prof-custom-2", null, null,
                    "ch-hash-base", "c:register,fabric:attachment_sync", false);

            LinkRescan.Result res = LinkRescan.compute(db, new AccountLinker(), now);
            assertEquals(1, res.added().size(), "only non-baseline mod-channel pair reaches >= 50");
            LinkRescan.Added added = res.added().get(0);
            assertEquals(55, added.score());
            assertTrue(added.signals().contains("mods"), "signals must include mods: " + added.signals());
            assertEquals(Database.pairKey(u1, u2), Database.pairKey(added.uuid(), added.otherUuid()));
        }
    }

    @Test
    void linkRescanUsesPersistedCommonProfileAndLegacySharedProfileFallback() throws Exception {
        try (Database db = new Database(dir.resolve("rescan-common.db"))) {
            long now = System.currentTimeMillis();
            long old = now - 60L * 24 * 3_600_000L;

            // Persisted common_profile = true: device (60/2=30) + ip (25) + host (0) = 55 (POSSIBLE), not 85 (LIKELY)
            String a1 = UUID.randomUUID().toString();
            String a2 = UUID.randomUUID().toString();
            insertUser(db, a1, "CommonOne", old, "ip-common", "pw-a1");
            insertUser(db, a2, "CommonTwo", old, "ip-common", "pw-a2");
            db.recordFingerprint(a1, "dev-common", "vanilla", "ru_ru", 12, "RIGHT", "10.1.0.0/24", now - 10_000);
            db.recordFingerprint(a2, "dev-common", "vanilla", "ru_ru", 12, "RIGHT", "10.1.0.0/24", now - 5_000);
            db.updateFingerprintExtras(a1, "dev-common", "prof-a", null, "play.example.net", null, null, true);
            db.updateFingerprintExtras(a2, "dev-common", "prof-a", null, "play.example.net", null, null, true);

            // Persisted common_profile = false: device (60) + ip (25) + host (0) = 85 (LIKELY)
            String b1 = UUID.randomUUID().toString();
            String b2 = UUID.randomUUID().toString();
            insertUser(db, b1, "CustomOne", old, "ip-custom", "pw-b1");
            insertUser(db, b2, "CustomTwo", old, "ip-custom", "pw-b2");
            db.recordFingerprint(b1, "dev-custom", "vanilla", "ru_ru", 12, "LEFT", "10.2.0.0/24", now - 10_000);
            db.recordFingerprint(b2, "dev-custom", "vanilla", "ru_ru", 12, "LEFT", "10.2.0.0/24", now - 5_000);
            db.updateFingerprintExtras(b1, "dev-custom", "prof-b", null, "play.example.net", null, null, false);
            db.updateFingerprintExtras(b2, "dev-custom", "prof-b", null, "play.example.net", null, null, false);

            // Legacy rows (common_profile IS NULL) where 3+ accounts share profile_hash:
            // c1 & c2 also share device_hash (same CGNAT /24) with different IPs -> halved to 30 (< 50, not added).
            String c1 = UUID.randomUUID().toString();
            String c2 = UUID.randomUUID().toString();
            String c3 = UUID.randomUUID().toString();
            insertUser(db, c1, "LegacyOne", old, "ip-c1", "pw-c1");
            insertUser(db, c2, "LegacyTwo", old, "ip-c2", "pw-c2");
            insertUser(db, c3, "LegacyThree", old, "ip-c3", "pw-c3");
            db.recordFingerprint(c1, "dev-cgnat", "vanilla", "ru_ru", 12, "RIGHT", "10.3.0.0/24", now - 10_000);
            db.recordFingerprint(c2, "dev-cgnat", "vanilla", "ru_ru", 12, "RIGHT", "10.3.0.0/24", now - 5_000);
            db.recordFingerprint(c3, "dev-other", "vanilla", "ru_ru", 12, "RIGHT", "10.4.0.0/24", now - 5_000);
            db.updateFingerprintExtras(c1, "dev-cgnat", "prof-crowd", null, null, null, null);
            db.updateFingerprintExtras(c2, "dev-cgnat", "prof-crowd", null, null, null, null);
            db.updateFingerprintExtras(c3, "dev-other", "prof-crowd", null, null, null, null);

            LinkRescan.Result res = LinkRescan.compute(db, new AccountLinker(), now);
            String keyA = Database.pairKey(a1, a2);
            String keyB = Database.pairKey(b1, b2);
            String keyC = Database.pairKey(c1, c2);

            LinkRescan.Added foundA = null;
            LinkRescan.Added foundB = null;
            LinkRescan.Added foundC = null;
            for (LinkRescan.Added a : res.added()) {
                String k = Database.pairKey(a.uuid(), a.otherUuid());
                if (k.equals(keyA)) foundA = a;
                if (k.equals(keyB)) foundB = a;
                if (k.equals(keyC)) foundC = a;
            }
            assertNotNull(foundA);
            assertEquals(55, foundA.score(), "common_profile=true must halve deviceHash weight");
            assertEquals(AccountLinker.Grade.POSSIBLE, foundA.grade());

            assertNotNull(foundB);
            assertEquals(85, foundB.score(), "common_profile=false must keep full deviceHash weight");
            assertEquals(AccountLinker.Grade.LIKELY, foundB.grade());

            assertNull(foundC, "legacy shared default profile_hash (3+ sharers) must halve deviceHash to 30 (< 50)");
        }
    }

    // ---------------------------------------------------------------- Fix 5

    @Test
    void informativeClientUuidRejectsNilAndRepeatedHexUuids() {
        UUID playerUuid = UUID.randomUUID();
        long now = System.currentTimeMillis();

        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve",
                        UUID.fromString("00000000-0000-0000-0000-000000000000"), now)));
        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve",
                        UUID.fromString("11111111-1111-1111-1111-111111111111"), now)));
        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve",
                        UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), now)));
        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve",
                        UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"), now)));
        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve", playerUuid, now)));
        assertNull(DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve",
                        UUID.nameUUIDFromBytes("OfflinePlayer:Steve".getBytes(StandardCharsets.UTF_8)), now)));

        UUID genuine = UUID.fromString("e63e8c93-52c1-4d2b-9a77-0c1d2e3f4a5b");
        assertEquals(genuine.toString(), DeviceFingerprint.informativeClientUuid(playerUuid,
                new DeviceFingerprint.PreLogin("srv", 25565, 769, "Steve", genuine, now)));
    }

    @Test
    void databaseRejectsAndIdempotentlyCleansPlaceholderClientUuids() throws Exception {
        Path dbPath = dir.resolve("placeholder-clean.db");
        long now = System.currentTimeMillis();
        String uNil = "u-nil";
        String uRep = "u-rep";
        String uGood = "u-good";
        String genuine = "e63e8c93-52c1-4d2b-9a77-0c1d2e3f4a5b";

        try (Database db = new Database(dbPath)) {
            db.recordFingerprint(uNil, "h1", "vanilla", "ru_ru", 12, "RIGHT", "1.2.3.0/24", now);
            db.recordFingerprint(uRep, "h2", "vanilla", "ru_ru", 12, "RIGHT", "1.2.3.0/24", now);
            db.recordFingerprint(uGood, "h3", "vanilla", "ru_ru", 12, "RIGHT", "1.2.3.0/24", now);

            // updateFingerprintExtras must refuse to store placeholder client UUIDs
            db.updateFingerprintExtras(uNil, "h1", "p1", "00000000-0000-0000-0000-000000000000", null, null, null);
            db.updateFingerprintExtras(uRep, "h2", "p2", "ffffffff-ffff-ffff-ffff-ffffffffffff", null, null, null);
            db.updateFingerprintExtras(uGood, "h3", "p3", genuine, null, null, null);

            assertNull(db.sightingsOfUuid(uNil).get(0).clientUuid());
            assertNull(db.sightingsOfUuid(uRep).get(0).clientUuid());
            assertEquals(genuine, db.sightingsOfUuid(uGood).get(0).clientUuid());
        }

        // Simulate legacy dirty rows directly in SQLite before startup migration runs
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("UPDATE device_fingerprints SET client_uuid = '00000000-0000-0000-0000-000000000000' WHERE uuid = 'u-nil'");
            st.executeUpdate("UPDATE device_fingerprints SET client_uuid = 'AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA' WHERE uuid = 'u-rep'");
            st.executeUpdate("INSERT INTO device_fingerprints(uuid, device_hash, first_seen, last_seen, client_uuid) "
                    + "VALUES('u-blank', 'h4', " + now + ", " + now + ", '   ')");
            st.executeUpdate("INSERT INTO device_fingerprints(uuid, device_hash, first_seen, last_seen, client_uuid) "
                    + "VALUES('u-ones', 'h5', " + now + ", " + now + ", '11111111-1111-1111-1111-111111111111')");
        }

        // Re-opening Database runs initSchema -> cleanPlaceholderClientUuids automatically
        try (Database db = new Database(dbPath)) {
            assertNull(db.sightingsOfUuid(uNil).get(0).clientUuid());
            assertNull(db.sightingsOfUuid(uRep).get(0).clientUuid());
            assertNull(db.sightingsOfUuid("u-blank").get(0).clientUuid());
            assertNull(db.sightingsOfUuid("u-ones").get(0).clientUuid());
            assertEquals(genuine, db.sightingsOfUuid(uGood).get(0).clientUuid(),
                    "genuine launcher UUID must remain intact");
            assertEquals(0, db.cleanPlaceholderClientUuids(),
                    "second cleanup run must be strictly idempotent (0 rows updated)");
        }
    }

    private static void insertUser(Database db, String uuid, String name, long createdAt, String regIp, String pwFp)
            throws Exception {
        db.insertUser(uuid, name, name.toLowerCase(java.util.Locale.ROOT),
                "$argon2id$v=19$m=65536,t=2,p=1$c2FsdA$aGFzaA", createdAt, regIp);
        db.updatePwFp(uuid, pwFp);
    }
}
