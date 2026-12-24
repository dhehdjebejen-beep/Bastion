package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;
import dev.bastionauth.db.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.bastionauth.core.AccountLinker.Grade.LIKELY;
import static dev.bastionauth.core.AntiEvasionQuarantine.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class LinkScorerV2Test {
    @TempDir Path temp;
    private static final String LAUNCHER = "02b09687-7771-4d59-8dc3-a5e556267b9d";
    private static final Database.ClientInfo DEFAULTS = new Database.ClientInfo("vanilla", "ru_ru", 12,
            "RIGHT", 774, 127, 0, 0);

    private static Database.SightingRow sight(String id, String device, String launcher, String mods,
                                              Database.ClientInfo options) {
        return new Database.SightingRow(id, device, "profile-" + id, launcher, "domain", mods, mods,
                "subnet-" + id, 100, 100, true, options, 1, null, null, 0);
    }

    private static void user(Database db, String id, String ip) throws Exception {
        db.insertUser(id, id, id, "test", 1, ip);
    }

    private void population() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("""
                    WITH RECURSIVE seq(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM seq WHERE x<198)
                    INSERT INTO users(uuid,username,username_lower,phc,created_at)
                    SELECT 'n'||x,'n'||x,'n'||x,'test',1 FROM seq""");
        }
    }

    private static LinkScorerV2.Score pair(LinkScorerV2 s) {
        var a = s.accounts().stream().filter(u -> u.uuid().equals("a")).findFirst().orElseThrow();
        var b = s.accounts().stream().filter(u -> u.uuid().equals("b")).findFirst().orElseThrow();
        return s.stored(a, b);
    }

    @Test void idfClampsMassAndSmallPopulations() {
        assertEquals(0, LinkScorerV2.idf(35, 120, 2, 0.015));
        assertEquals(0, LinkScorerV2.idf(35, 1000, 15, 0.015));
        assertEquals(0, LinkScorerV2.idf(35, 1000, 0, 0.015));
        assertEquals(35, LinkScorerV2.idf(35, 1000, 2, 0.015));
        assertEquals(0, LinkScorerV2.idf(15, 1000, 50, 0.05));
        assertEquals(10, LinkScorerV2.idf(20, 1000, 10, 0.05));
    }

    @Test void countsDistinctOwnersAdjacentStepsAndSuppressesBotCluster() throws Exception {
        Path file = temp.resolve("test.db");
        try (Database db = new Database(file)) {
            population();
            user(db, "a", "ip-a");
            user(db, "b", "ip-b");
            var rare = new Database.ClientInfo("rare", "xx_xx", 21, "LEFT", 769, 61, 1, 2);
            for (String id : List.of("a", "b")) {
                for (int k = 0; k < 4; k++) db.saveSighting(sight(id, "d" + k, LAUNCHER, null, rare), "visit", true,
                        new Database.Rotation(id.equals("a") ? 942 : 943, 9700, 50));
            }
            // Supply a measured population, not a count of empty legacy records.
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = conn.createStatement()) {
                sql.execute("""
                        WITH RECURSIVE seq(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM seq WHERE x<198)
                        INSERT INTO device_fingerprints(uuid,device_hash,brand,language,view_distance,main_arm,protocol,
                        model_parts,particles,chat_mode,first_seen,last_seen)
                        SELECT 'n'||x,'d','vanilla','ru_ru',12,'RIGHT',774,127,0,0,1,1 FROM seq""");
                sql.execute("""
                        INSERT INTO player_client_profile(uuid,gcd_median_mdeg,gcd_sessions,updated_at)
                        SELECT uuid,1500,1,1 FROM device_fingerprints WHERE uuid LIKE 'n%'""");
            }
            LinkScorerV2 scorer = new LinkScorerV2(db);
            scorer.refresh(null, 100);
            assertEquals(145, pair(scorer).client());
            assertTrue(pair(scorer).pathB());
            assertEquals(0, pair(scorer).net());
            var live = scorer.live(sight("a", "d1", LAUNCHER, null, rare), "a", "ip-a", true, null, Map.of());
            assertEquals(110, live.getFirst().score().client(), "an old median alone is not current evidence");
            db.saveSighting(sight("c", "h", null, null, DEFAULTS), "s", true, new Database.Rotation(945, 9700, 50));
            db.saveSighting(sight("d", "h", null, null, DEFAULTS), "s", true, new Database.Rotation(940, 9700, 50));
            scorer.refresh("a", 200);
            assertEquals(145, pair(scorer).client(), "other owners still cached");
            scorer.refresh("a", 100 + LinkScorerV2.CACHE_MS);
            assertEquals(110, pair(scorer).client());
            assertFalse(pair(scorer).signals().contains("gcd"));
        }
    }

    @Test void crossIpBonusAndSecretEvidenceRequireTheirOwnPreconditions() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            population();
            for (String id : List.of("a", "b", "c")) {
                user(db, id, "ip" + id);
                db.updatePwFp(id, "shared");
                db.saveSighting(sight(id, "d", null, "fabric:base", DEFAULTS), "s", false, null);
            }
            db.saveHandovers(List.of(new Database.Handover(1000, "b", "a", 12, false, false, true)));
            var s = new LinkScorerV2(db);
            s.refresh(null, 1200);
            assertEquals(35, pair(s).client());
            assertEquals(15, pair(s).net());
            assertFalse(pair(s).pathB());
            assertTrue(s.live(sight("a", "d", null, null, DEFAULTS), "a", "ipa", false, null, Map.of()).isEmpty());
            user(db, "d", "ipd");
            db.updatePwFp("d", "shared");
            s.refresh("d", 1500);
            assertEquals(0, pair(s).total());
        }
    }

    @Test void softGateDoesNotCountNetworkBoostersOrSplitClientOptions() {
        assertFalse(LinkScorerV2.soft(80, 25, "launcher-uuid+client-info+cross-ip-handover+subnet"));
        assertFalse(LinkScorerV2.soft(85, 15, "client-info+cross-ip-handover"));
        assertFalse(LinkScorerV2.soft(35, 44, "ip+gcd"));
        assertTrue(LinkScorerV2.soft(35, 45, "ip+gcd"));
        assertTrue(LinkScorerV2.soft(0, 85, "ip+handover"));
        assertTrue(LinkScorerV2.soft(85, 0, "mods+gcd"));
        assertFalse(LinkScorerV2.soft(0, 110, "ip+reg-after-ban"));
    }

    @Test void liveAndRescanPreserveEveryManualVerdictAndShadowDoesNotWriteLinks() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            population();
            user(db, "a", "ia");
            user(db, "b", "ib");
            for (String id : List.of("a", "b")) {
                db.saveSighting(sight(id, "dev-" + id, LAUNCHER, "pack:alpha", DEFAULTS), "s", true, null);
            }
            var s = new LinkScorerV2(db);
            var legacy = new AccountLinker();
            assertEquals(1, LinkRescan.runV2(db, s, legacy, 1000, true, false).compared());
            assertTrue(db.allLinks().isEmpty());
            assertEquals("LINK_V2_COMPARE", db.auditOf("a", 2).getFirst().event());
            var sample = db.sightingsOfUuid("a").getFirst();
            LinkRescan.compareLive(db, legacy, s.account("a"), sample, "ia",
                    s.live(sample, "a", "ia", true, null, Map.of()), 1001, true);
            assertTrue(db.auditOf("a", 1).getFirst().detail().contains("shadow=true phase=live"));
            assertTrue(db.allLinks().isEmpty());
            assertEquals(1, LinkRescan.runV2(db, s, legacy, 1001, false, true).added());
            assertTrue(pair(s).pathB());
            for (String verdict : List.of("TRUSTED", "FAMILY", "ALT", "WATCH")) {
                assertTrue(db.setLinkVerdict("a", "b", verdict, "staff", "note", 33));
                db.storeLinkV2("b", "b", "a", "a", 50, 15, "POSSIBLE", "rare-password+cross-ip-handover", 2000, false);
                var live = db.linkBetween("a", "b");
                assertEquals(135, live.bestScore());
                assertEquals(65, live.lastScore());
                assertEquals(verdict.equals("ALT"), LinkScorerV2.gate(live, LIKELY, false));
                assertEquals(1, LinkRescan.runV2(db, s, legacy, 3000, false, false).updated());
                var row = db.linkBetween("a", "b");
                assertEquals(verdict, row.verdict());
                assertEquals(33, row.verdictAt());
                assertEquals("staff", row.verdictBy());
                assertEquals("note", row.verdictNote());
                assertEquals(2, row.scorerVersion());
                assertEquals(135, row.clientScore());
                assertEquals(0, row.netScore());
                assertEquals(Set.of("WATCH", "ALT").contains(verdict), LinkScorerV2.gate(row, LIKELY, false));
                assertEquals(!verdict.equals("FAMILY"), LinkScorerV2.gate(row, LIKELY, true));
                assertEquals(verdict.equals("ALT"), LinkScorerV2.gate(row, LIKELY, false, true));
            }
            db.saveSighting(sight("b", "dev-b", null, null, DEFAULTS), "s2", false, null);
            db.pruneFingerprints(101);
            LinkRescan.runV2(db, s, legacy, 4000, false, false);
            assertEquals("WATCH", db.linkBetween("a", "b").verdict());
            assertEquals(0, db.linkBetween("a", "b").bestScore());
            assertEquals(0, db.archivedLinkCount());
            assertTrue(db.deleteLink("a", "b", "test", 4001));
            assertEquals(1, db.archivedLinkCount());
        }
    }

    @Test void noRarityInTinySamplesAndNoPrimaryForPartialChannels() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            for (String id : List.of("a", "b")) {
                user(db, id, id);
                db.updatePwFp(id, "test");
                db.saveSighting(sight(id, "d", LAUNCHER, "m:a,m:b,m:c,m:d", DEFAULTS), "s", true, null);
            }
            var s = new LinkScorerV2(db);
            s.refresh(null, 1);
            assertEquals(0, pair(s).total());
            population();
            s.refresh(null, 2);
            assertEquals(185, pair(s).client());
            assertTrue(pair(s).pathB());
            var partial = s.live(sight("a", "d", null, "m:a,m:b,m:c,m:d,m:e", DEFAULTS), "a", "a", false,
                    null, Map.of()).getFirst().score();
            assertEquals(28, partial.client());
            assertTrue(partial.recordable());
            assertFalse(partial.primary());
            assertFalse(partial.pathB());
            assertTrue(s.live(sight("a", "d", "not-a-uuid", "m:a,m:b,m:c,m:d,!!!", DEFAULTS),
                    "a", "a", false, null, Map.of()).isEmpty());
        }
    }

    @Test void cgnatHistorySuppressesSameIpAndItsBoostersInBothPasses() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            user(db, "a", "shared");
            user(db, "b", "shared");
            var sample = sight("a", "d", null, null, DEFAULTS);
            db.saveHandovers(List.of(new Database.Handover(10000, "a", "b", 10, true, true, true),
                    new Database.Handover(20000, "b", "a", 10, true, true, false)));
            var s = new LinkScorerV2(db);
            s.refresh(null, 30000);
            assertEquals(85, pair(s).net());
            assertEquals(pair(s), s.live(sample, "a", "shared", true, null, Map.of()).getFirst().score());
            for (String id : List.of("a", "b", "c", "d")) db.recordIp(id, "shared", null, null, 100);
            s.refresh(null, 31000);
            assertEquals(0, pair(s).net());
            assertTrue(s.live(sample, "a", "shared", true, null, Map.of()).isEmpty());
        }
    }

    @Test void aVanillaPardonRemovesOnlyVanillaEvidenceAndUnreadableDecisionsCannotAct() {
        var q = new AntiEvasionQuarantine();
        var ban = new AntiEvasionQuarantine.Entry("ip", "a", "a", "cheat", 1, 300);
        q.replaceVanilla(List.of(ban));
        q.recordBan("ip", "b", "b", "cheat", 1, 300);
        assertEquals(2, q.activeForIp("ip", 200).size());
        assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 201, "ip", 2, 0, false, null,
                LinkScorerV2.Score.ZERO, new AuthConfig.AntiEvasionSection()));
        q.replaceVanilla(List.of());
        assertEquals(Set.of("b"), q.active("ip", 202).keySet());
    }

    @Test void incrementalRefreshKeepsOtherPairsAndAgesOutIndividualHandovers() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            user(db, "a", "shared");
            user(db, "b", "shared");
            user(db, "c", "third");
            db.saveHandovers(List.of(new Database.Handover(10000, "a", "b", 10, true, true, false),
                    new Database.Handover(20000, "b", "a", 10, true, true, false)));
            var s = new LinkScorerV2(db);
            long now = Database.HANDOVER_TTL;
            s.refresh("c", now);
            assertEquals(85, pair(s).net());
            s.refresh("c", now + 10000);
            assertEquals(70, pair(s).net());
            s.refresh("a", now + 15000);
            assertEquals(70, pair(s).net(), "reloading one side cannot duplicate an event");
            s.refresh("c", now + 20000);
            assertEquals(45, pair(s).net());
        }
    }

    @Test void onlyANewAccountInTheDirectedBanWindowCanCountTheSwitch() throws Exception {
        try (Database db = new Database(temp.resolve("test.db"))) {
            population();
            db.insertUser("a", "a", "a", "test", 12000, "ia");
            user(db, "b", "ib");
            String common = "m:a,m:b,m:c,m:d,m:e,m:f";
            var current = sight("a", "d", LAUNCHER, common, DEFAULTS);
            db.saveSighting(current, "s1", true, null);
            db.saveSighting(sight("b", "d", LAUNCHER, common + ",m:g", DEFAULTS), "s2", true, null);
            db.saveHandovers(List.of(new Database.Handover(11000, "a", "b", 10, false, false, true)));
            var s = new LinkScorerV2(db);
            s.refresh(null, 13000);
            var ban = new AntiEvasionQuarantine.Entry("ib", "b", "b", "cheat", 1000, 55000);
            var bans = Map.of("b", ban);
            var wrongDirection = s.live(current, "a", "ia", true, null, bans).getFirst().score();
            assertEquals(100, wrongDirection.client());
            assertEquals(15, wrongDirection.net());
            assertFalse(wrongDirection.pathB());
            db.saveHandovers(List.of(new Database.Handover(11000, "b", "a", 10, false, false, true)));
            s.refresh("a", 13001);
            var fresh = s.live(current, "a", "ia", true, null, bans).getFirst().score();
            assertEquals(100, fresh.client());
            assertTrue(fresh.pathB());
            assertFalse(pair(s).pathB(), "an archived kick alone must not stand in for an active ban");
            var newer = new AntiEvasionQuarantine.Entry("ib", "b", "b", "cheat", 1001, 55000);
            assertFalse(s.live(current, "a", "ia", true, null, Map.of("b", newer)).getFirst().score().pathB());
        }
    }

    @Test void fiveOwnersSuppressGcdEvenInALargePopulation() throws Exception {
        Path file = temp.resolve("test.db");
        try (Database db = new Database(file)) {
            user(db, "a", "ia");
            user(db, "b", "ib");
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = conn.createStatement()) {
                sql.execute("""
                        WITH RECURSIVE seq(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM seq WHERE x<498)
                        INSERT INTO users(uuid,username,username_lower,phc,created_at)
                        SELECT 'n'||x,'n'||x,'n'||x,'test',1 FROM seq""");
                sql.execute("""
                        INSERT INTO player_client_profile(uuid,gcd_median_mdeg,gcd_sessions,updated_at)
                        SELECT uuid,CASE WHEN uuid IN ('a','b','n1','n2') THEN 942 ELSE 1500 END,1,1 FROM users""");
                var s = new LinkScorerV2(db);
                s.refresh(null, 10);
                assertTrue(pair(s).client() > 0);
                sql.execute("UPDATE player_client_profile SET gcd_median_mdeg=943 WHERE uuid='n3'");
                s.refresh("n3", 11);
                assertEquals(0, pair(s).client());
            }
        }
    }

    @Test void onlyIndependentRareEvidenceCanQuarantineAcrossAddresses() {
        var cfg = new AuthConfig.AntiEvasionSection();
        var q = new AntiEvasionQuarantine();
        q.recordBan("a", "id", "n", "cheat", 100, 900);
        q.recordBan("b", "id", "n", "cheat", 100, 900);
        var ban = q.active("a", 200).get("id");
        assertEquals("a", ban.ipHmac());
        var link = new AntiEvasionQuarantine.LinkMatch("NEW", 99);
        var score = new LinkScorerV2.Score(100, 0, "mods+gcd", 2, true);
        assertEquals(B, AntiEvasionQuarantine.decide(ban, 200, "c", 2, 5, false, link, score, cfg));
        for (var weak : List.of(new LinkScorerV2.Score(99, 40, "", 2, true),
                new LinkScorerV2.Score(135, 0, "", 1, true), new LinkScorerV2.Score(105, 0, "", 2, false))) {
            assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 200, "c", 2, 0, false, link, weak, cfg));
        }
        assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 1000, "c", 2, 0, false, link, score, cfg));
        assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 200, "a", 4, 0, false, link, score, cfg));
        assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 200, "a", 2, 5, false, link, score, cfg));
        assertEquals(A, AntiEvasionQuarantine.decide(ban, 200, "a", 3, 101, false, link, score, cfg));
        assertEquals(A, AntiEvasionQuarantine.decide(ban, 200, "a", 3, 5, false,
                new AntiEvasionQuarantine.LinkMatch("WATCH", 100), score, cfg));
        for (String ip : List.of("a", "c")) {
            var family = new AntiEvasionQuarantine.LinkMatch("FAMILY", 200);
            assertEquals(FAMILY_SAME_CLIENT_HINT, AntiEvasionQuarantine.decide(ban, 200, ip, 2, 0, false, family, score, cfg));
            assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 200, ip, 2, 0, false, family, LinkScorerV2.Score.ZERO, cfg));
            assertEquals(NONE, AntiEvasionQuarantine.decide(ban, 200, ip, 2, 0, false,
                    new AntiEvasionQuarantine.LinkMatch("TRUSTED", 200), score, cfg));
        }
        q.clearForAccount("id");
        assertTrue(q.active("b", 201).isEmpty());
    }
}
