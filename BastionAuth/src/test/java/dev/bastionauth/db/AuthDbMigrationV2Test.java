package dev.bastionauth.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AuthDbMigrationV2Test {
    @TempDir Path dir;

    @Test void upgradesPopulatedLegacyTablesTwiceWithoutRewritingDecisionsOrPasswords() throws Exception {
        Path file = dir.resolve("auth.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE users(uuid TEXT PRIMARY KEY,username TEXT,username_lower TEXT UNIQUE,phc TEXT,
                    created_at INTEGER,reg_ip_hmac TEXT,last_login_at INTEGER,last_ip_hmac TEXT,last_ip_masked TEXT,
                    failed_attempts INTEGER,locked_until INTEGER,pw_fp TEXT)""");
            s.execute("INSERT INTO users VALUES('a','A','a','legacy-phc',8,'i',9,'j',NULL,2,14,'fp')");
            s.execute("""
                    CREATE TABLE account_links(pair_key TEXT PRIMARY KEY,uuid_a TEXT,uuid_b TEXT,name_a TEXT,name_b TEXT,
                    best_score INTEGER,best_grade TEXT,best_signals TEXT,last_score INTEGER,last_signals TEXT,
                    first_seen INTEGER,last_seen INTEGER,times INTEGER,verdict TEXT,verdict_by TEXT,verdict_at INTEGER,verdict_note TEXT)""");
            s.execute("INSERT INTO account_links VALUES('a|b','a','b','A','B',105,'CONFIRMED','ip',85,'ip',2,3,4,'WATCH','staff',77,'note')");
            s.execute("""
                    CREATE TABLE device_fingerprints(uuid TEXT,device_hash TEXT,brand TEXT,language TEXT,view_distance INTEGER,
                    main_arm TEXT,subnet TEXT,first_seen INTEGER,last_seen INTEGER,client_uuid TEXT,PRIMARY KEY(uuid,device_hash))""");
            s.execute("INSERT INTO device_fingerprints VALUES('a','h','x','ru_ru',12,'RIGHT',NULL,2,3,'00000000-0000-0000-0000-000000000000')");
        }
        for (int i = 0; i < 2; i++) try (Database db = new Database(file)) {
            assertEquals(1, db.countUsers());
            assertEquals("legacy-phc", db.getByUuid("a").phc());
            assertEquals(2, db.getByUuid("a").failedAttempts());
            assertEquals("fp", db.pwFpOf("a"));
            var row = db.linkBetween("b", "a");
            assertEquals(105, row.bestScore());
            assertEquals(85, row.lastScore());
            assertEquals(1, row.scorerVersion());
            assertEquals(0, row.clientScore() + row.netScore());
            assertEquals("WATCH", row.verdict());
            assertEquals("staff", row.verdictBy());
            assertEquals(77, row.verdictAt());
            assertEquals("note", row.verdictNote());
            var fp = db.sightingsOfUuid("a").getFirst();
            assertNull(fp.info().protocol());
            assertNull(fp.clientUuid());
            assertNull(fp.step());
            assertEquals(0, fp.samples());
        }
    }

    private static Database.SightingRow sight(long at, String mods) {
        return new Database.SightingRow("a", "hash", "profile", null, "host", mods, mods, "subnet", at, at,
                false, new Database.ClientInfo("fabric", "ru_ru", 17, "RIGHT", 769, 61, 2, 1), 9, null, null, 0);
    }

    @Test void repeatDeviceVisitsCountOncePerSessionAndKeepMedianAndModalChannels() throws Exception {
        try (Database db = new Database(dir.resolve("auth.db"))) {
            var first = new Database.Rotation(900, 9600, 50);
            db.saveSighting(sight(5, "a:sync"), "1", true, first);
            db.saveSighting(sight(6, "a:sync"), "1", true, first);
            db.saveSighting(sight(7, "a:sync"), "2", true, new Database.Rotation(920, 9800, 60));
            assertEquals(910, db.linkData(null).profiles().get("a").median());
            db.saveSighting(sight(8, "b:sync"), "3", true, new Database.Rotation(1500, 9500, 40));
            var p = db.linkData("a").profiles().get("a");
            assertEquals(920, p.median());
            assertEquals(3, p.sessions());
            assertEquals("a:sync", p.channels());
            assertEquals(1, db.sightingsOfUuid("a").size());
            var s = db.sightingsOfUuid("a").getFirst();
            assertEquals(sight(8, "b:sync").info(), s.info());
            assertEquals(9, s.rawCount());
            assertEquals(1500, s.step());
            assertEquals(9500, s.fitBp());
            assertEquals(40, s.samples());
            db.pruneFingerprints(7);
            assertEquals(2, db.linkData(null).profiles().get("a").sessions());
            db.purgeAccountFootprints("a", "test", 10);
            assertTrue(db.linkData(null).profiles().isEmpty());
            assertTrue(db.sightingsOfUuid("a").isEmpty());
        }
    }

    @Test void handoverTtlAndPurgeCoverBothSides() throws Exception {
        var h = new Database.Handover(2000, "a", "b", 10, false, true, true);
        var h2 = new Database.Handover(3000, "c", "a", 180, true, true, false);
        try (Database db = new Database(dir.resolve("auth.db"))) {
            db.saveHandovers(List.of(h, h2));
            assertEquals(2, db.handovers("a", 3000).size());
            assertEquals(List.of(h2), db.handovers(null, 2000 + Database.HANDOVER_TTL));
            db.pruneHandovers(2000 + Database.HANDOVER_TTL);
            assertEquals(List.of(h2), db.handovers(null, 3000));
            db.purgeAccountFootprints("a", "test", 4000);
            assertTrue(db.handovers(null, 4000).isEmpty());
        }
    }

    @Test void overflowWithdrawsOnlyThisSessionAndFailedBatchesRollBack() throws Exception {
        try (Database db = new Database(dir.resolve("auth.db"))) {
            var rotation = new Database.Rotation(930, 9800, 50);
            db.saveSighting(sight(10, "m:a"), "s1", true, rotation);
            db.saveSighting(sight(20, "m:b"), "s2", true, null);
            assertEquals("m:b", db.linkData("a").profiles().get("a").channels());
            db.saveSighting(sight(30, null), "s2", true, null);
            assertEquals("m:a", db.linkData("a").profiles().get("a").channels());
            db.saveSighting(sight(40, null), "s1", true, rotation);
            var profile = db.linkData("a").profiles().get("a");
            assertNull(profile.channels());
            assertEquals(930, profile.median());
            assertThrows(java.sql.SQLException.class, () -> db.saveHandovers(List.of(
                    new Database.Handover(2000, "a", "b", 10, true, true, false),
                    new Database.Handover(3000, "a", "c", 181, false, false, false))));
            assertTrue(db.handovers(null, 4000).isEmpty());
            db.insertUser("a", "a", "a", "old", 50, "ip");
            db.changePassword("a", "new", "new-fp");
            assertEquals("new", db.getByUuid("a").phc());
            assertEquals("new-fp", db.pwFpOf("a"));
        }
    }
}
