package dev.bastionauth.db;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SQLite persistence. WAL journaling with {@code synchronous=FULL} for crash
 * durability. All access goes through the single auth worker thread; methods
 * are additionally synchronized as a second line of defence. Every statement
 * is parameterised — no SQL is ever concatenated from user input.
 */
public final class Database implements AutoCloseable {
    private final Connection conn;

    public Database(Path file) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        config.setBusyTimeout(5000);
        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
        this.conn = ds.getConnection();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS users (
                      uuid TEXT PRIMARY KEY,
                      username TEXT NOT NULL,
                      username_lower TEXT NOT NULL UNIQUE,
                      phc TEXT NOT NULL,
                      created_at INTEGER NOT NULL,
                      reg_ip_hmac TEXT,
                      last_login_at INTEGER NOT NULL DEFAULT 0,
                      last_ip_hmac TEXT,
                      last_ip_masked TEXT,
                      failed_attempts INTEGER NOT NULL DEFAULT 0,
                      locked_until INTEGER NOT NULL DEFAULT 0
                    )""");
            // Twin-detection schema (v1.2): a deterministic, keyed password
            // fingerprint column. Nullable on purpose — accounts created
            // before this migration get theirs on the next successful login.
            migrateColumn("users", "pw_fp", "TEXT");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_users_reg_ip ON users(reg_ip_hmac)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_users_pw_fp ON users(pw_fp)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS audit_log (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      at INTEGER NOT NULL,
                      event TEXT NOT NULL,
                      uuid TEXT,
                      username TEXT,
                      ip_masked TEXT,
                      detail TEXT
                    )""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_at ON audit_log(at)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS sessions (
                      uuid TEXT PRIMARY KEY,
                      ip_hmac TEXT NOT NULL,
                      expires_at INTEGER NOT NULL
                    )""");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS device_fingerprints (
                      uuid TEXT NOT NULL,
                      device_hash TEXT NOT NULL,
                      brand TEXT,
                      language TEXT,
                      view_distance INTEGER,
                      main_arm TEXT,
                      subnet TEXT,
                      first_seen INTEGER NOT NULL,
                      last_seen INTEGER NOT NULL,
                      PRIMARY KEY (uuid, device_hash)
                    )""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_devhash ON device_fingerprints(device_hash)");
            // v1.4 twin-detection material: install profile without the
            // network (survives Wi-Fi → mobile), the launcher-claimed UUID,
            // the address the client typed, and its declared plugin channels.
            migrateColumn("device_fingerprints", "profile_hash", "TEXT");
            migrateColumn("sessions", "profile", "TEXT");
            migrateColumn("device_fingerprints", "client_uuid", "TEXT");
            migrateColumn("device_fingerprints", "host_used", "TEXT");
            migrateColumn("device_fingerprints", "channels_hash", "TEXT");
            migrateColumn("device_fingerprints", "channels", "TEXT");
            migrateColumn("device_fingerprints", "common_profile", "INTEGER");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_profhash ON device_fingerprints(profile_hash)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_clientuuid ON device_fingerprints(client_uuid)");
            migrateColumn("device_fingerprints", "protocol", "INTEGER");
            migrateColumn("device_fingerprints", "model_parts", "INTEGER");
            migrateColumn("device_fingerprints", "particles", "INTEGER");
            migrateColumn("device_fingerprints", "chat_mode", "INTEGER");
            migrateColumn("device_fingerprints", "channels_raw_count", "INTEGER DEFAULT 0");
            migrateColumn("device_fingerprints", "gcd_step_mdeg", "INTEGER");
            migrateColumn("device_fingerprints", "gcd_fit_bp", "INTEGER");
            migrateColumn("device_fingerprints", "gcd_samples", "INTEGER DEFAULT 0");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_fp_channels_hash ON device_fingerprints(channels_hash)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_fp_protocol ON device_fingerprints(protocol)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_fp_gcd_step ON device_fingerprints(gcd_step_mdeg)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS player_client_profile (
                      uuid TEXT PRIMARY KEY, gcd_median_mdeg INTEGER, gcd_sessions INTEGER NOT NULL DEFAULT 0,
                      stable_channels_hash TEXT, stable_channels TEXT, last_protocol INTEGER, last_model_parts INTEGER,
                      last_main_arm TEXT, last_locale TEXT, updated_at INTEGER NOT NULL)""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pcp_gcd ON player_client_profile(gcd_median_mdeg)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pcp_ch ON player_client_profile(stable_channels_hash)");
            // A sighting is keyed by device, not by session. Repeated visits must still vote independently.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS client_samples (
                      uuid TEXT NOT NULL, session_id TEXT NOT NULL, at INTEGER NOT NULL,
                      step INTEGER, channels_hash TEXT, channels TEXT, PRIMARY KEY(uuid,session_id))""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_sample_time ON client_samples(uuid,at DESC)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS session_handovers (
                      id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, left_uuid TEXT NOT NULL,
                      joined_uuid TEXT NOT NULL, gap_sec INTEGER NOT NULL CHECK(gap_sec BETWEEN 10 AND 180),
                      same_ip INTEGER NOT NULL, same_subnet INTEGER NOT NULL, after_ban_or_kick INTEGER NOT NULL DEFAULT 0)""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ho_pair ON session_handovers(left_uuid,joined_uuid)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ho_at ON session_handovers(at)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ho_join ON session_handovers(joined_uuid,at)");
            cleanPlaceholderClientUuids();
            // Permanent per-account link ledger: the best grade ever reached
            // for a pair, never pruned. The audit log keeps 90 days and the
            // anti-cheat's network tab keeps 90 days; this is the long memory.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS account_links (
                      pair_key TEXT PRIMARY KEY,
                      uuid_a TEXT NOT NULL,
                      uuid_b TEXT NOT NULL,
                      name_a TEXT,
                      name_b TEXT,
                      best_score INTEGER NOT NULL,
                      best_grade TEXT NOT NULL,
                      best_signals TEXT,
                      last_score INTEGER NOT NULL,
                      last_signals TEXT,
                      first_seen INTEGER NOT NULL,
                      last_seen INTEGER NOT NULL,
                      times INTEGER NOT NULL DEFAULT 1
                    )""");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_links_a ON account_links(uuid_a)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_links_b ON account_links(uuid_b)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS device_links (
                      hash_a TEXT NOT NULL,
                      hash_b TEXT NOT NULL,
                      link_count INTEGER NOT NULL DEFAULT 1,
                      first_seen INTEGER NOT NULL,
                      last_seen INTEGER NOT NULL,
                      PRIMARY KEY (hash_a, hash_b)
                    )""");
            // 1.6: second factor (seed encrypted under the master key) and the
            // codeword — a second Argon2 hash on the user row, nullable.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS totp (
                      uuid TEXT PRIMARY KEY,
                      secret_enc TEXT NOT NULL,
                      enabled_at INTEGER NOT NULL,
                      last_step INTEGER NOT NULL DEFAULT 0,
                      backup_json TEXT
                    )""");
            migrateColumn("users", "codeword_phc", "TEXT");
            // 1.8: the human verdict on a pair. Added as columns rather than a
            // side table so a link and the decision about it are one row and
            // can never drift apart. The default keeps every pre-existing link
            // at NEW, which is exactly the behaviour those links had before.
            migrateColumn("account_links", "verdict", "TEXT NOT NULL DEFAULT 'NEW'");
            migrateColumn("account_links", "verdict_by", "TEXT");
            migrateColumn("account_links", "verdict_at", "INTEGER NOT NULL DEFAULT 0");
            migrateColumn("account_links", "verdict_note", "TEXT");
            migrateColumn("account_links", "client_score", "INTEGER NOT NULL DEFAULT 0");
            migrateColumn("account_links", "net_score", "INTEGER NOT NULL DEFAULT 0");
            migrateColumn("account_links", "scorer_version", "INTEGER NOT NULL DEFAULT 1");
            // 1.9: an operator's own choice to always type the password.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS op_prefs (
                      uuid TEXT PRIMARY KEY,
                      strict_login INTEGER NOT NULL DEFAULT 0,
                      set_at INTEGER NOT NULL DEFAULT 0
                    )""");
            // 1.15 (owner 12.11): the full address of every login, for the staff dossier and for
            // address bans. Until now only an HMAC and a mask were kept: two players of one carrier
            // look alike in the first two numbers, and the last two are what tells them apart.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS ip_history (
                      uuid TEXT NOT NULL,
                      ip_hmac TEXT NOT NULL,
                      ip TEXT,
                      ip_masked TEXT,
                      first_seen INTEGER NOT NULL,
                      last_seen INTEGER NOT NULL,
                      logins INTEGER NOT NULL DEFAULT 1,
                      PRIMARY KEY (uuid, ip_hmac)
                    )""");
            // Bans of addresses. Keyed by the HMAC so an address only ever stored as an HMAC
            // (every login before 1.15) can be banned too.
            // 12.11: pairs the current model no longer links leave the ledger for here — kept,
            // never deleted, but no longer shown or counted.
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS account_links_archive (
                      pair_key TEXT NOT NULL,
                      uuid_a TEXT NOT NULL,
                      uuid_b TEXT NOT NULL,
                      name_a TEXT,
                      name_b TEXT,
                      best_score INTEGER NOT NULL,
                      best_grade TEXT NOT NULL,
                      best_signals TEXT,
                      last_score INTEGER NOT NULL,
                      last_signals TEXT,
                      first_seen INTEGER NOT NULL,
                      last_seen INTEGER NOT NULL,
                      times INTEGER NOT NULL,
                      verdict TEXT,
                      verdict_by TEXT,
                      verdict_at INTEGER NOT NULL DEFAULT 0,
                      verdict_note TEXT,
                      archived_at INTEGER NOT NULL,
                      archived_reason TEXT
                    )""");
            migrateColumn("account_links_archive", "client_score", "INTEGER NOT NULL DEFAULT 0");
            migrateColumn("account_links_archive", "net_score", "INTEGER NOT NULL DEFAULT 0");
            migrateColumn("account_links_archive", "scorer_version", "INTEGER NOT NULL DEFAULT 1");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_users_last_ip ON users(last_ip_hmac)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_history_ip ON ip_history(ip_hmac,uuid)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS ip_bans (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      ip_hmac TEXT NOT NULL,
                      ip TEXT,
                      uuid TEXT,
                      name TEXT,
                      reason TEXT,
                      banned_by TEXT,
                      created_at INTEGER NOT NULL,
                      expires_at INTEGER NOT NULL DEFAULT 0,
                      lifted_at INTEGER NOT NULL DEFAULT 0
                    )""");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS bot_signatures (
                      kind TEXT NOT NULL,
                      sig TEXT NOT NULL,
                      reason TEXT,
                      added_at INTEGER NOT NULL,
                      added_by TEXT,
                      PRIMARY KEY (kind, sig)
                    )""");
        }
    }

    // ------------------------------------------------------------------
    // 1.15: full addresses and address bans
    // ------------------------------------------------------------------

    public record IpRow(String ipHmac, String ip, String ipMasked, long firstSeen, long lastSeen, int logins) {}

    /** One login from an address: inserted, or its last-seen and counter moved on. */
    public synchronized void recordIp(String uuid, String ipHmac, String ip, String ipMasked, long now) {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO ip_history (uuid, ip_hmac, ip, ip_masked, first_seen, last_seen, logins)
                VALUES (?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(uuid, ip_hmac) DO UPDATE SET
                  ip = COALESCE(excluded.ip, ip_history.ip),
                  ip_masked = COALESCE(excluded.ip_masked, ip_history.ip_masked),
                  last_seen = excluded.last_seen,
                  logins = ip_history.logins + 1""")) {
            ps.setString(1, uuid);
            ps.setString(2, ipHmac);
            ps.setString(3, ip);
            ps.setString(4, ipMasked);
            ps.setLong(5, now);
            ps.setLong(6, now);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /**
     * Every address known for an account, newest first. Addresses older than 1.15 come from the
     * registration, the last login and the saved session: HMAC and mask only, no full address.
     */
    public synchronized java.util.List<IpRow> ipHistoryOf(String uuid) {
        java.util.Map<String, IpRow> out = new java.util.LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT ip_hmac, ip, ip_masked, first_seen, last_seen, logins FROM ip_history WHERE uuid = ? ORDER BY last_seen DESC")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), new IpRow(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getLong(5), rs.getInt(6)));
                }
            }
        } catch (SQLException ignored) {
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT reg_ip_hmac, created_at, last_ip_hmac, last_login_at, last_ip_masked FROM users WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String reg = rs.getString(1);
                    if (reg != null && !out.containsKey(reg)) {
                        out.put(reg, new IpRow(reg, null, null, rs.getLong(2), rs.getLong(2), 0));
                    }
                    String last = rs.getString(3);
                    if (last != null && !out.containsKey(last)) {
                        out.put(last, new IpRow(last, null, rs.getString(5), rs.getLong(4), rs.getLong(4), 0));
                    }
                }
            }
        } catch (SQLException ignored) {
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT ip_hmac, expires_at FROM sessions WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String h = rs.getString(1);
                    if (h != null && !out.containsKey(h)) out.put(h, new IpRow(h, null, null, 0, 0, 0));
                }
            }
        } catch (SQLException ignored) {
        }
        return new java.util.ArrayList<>(out.values());
    }

    public record IpBanRow(long id, String ipHmac, String ip, String uuid, String name, String reason,
                           String bannedBy, long createdAt, long expiresAt) {}

    public synchronized void addIpBan(String ipHmac, String ip, String uuid, String name, String reason,
                                      String by, long createdAt, long expiresAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO ip_bans (ip_hmac, ip, uuid, name, reason, banned_by, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")) {
            ps.setString(1, ipHmac);
            ps.setString(2, ip);
            ps.setString(3, uuid);
            ps.setString(4, name);
            ps.setString(5, reason);
            ps.setString(6, by);
            ps.setLong(7, createdAt);
            ps.setLong(8, expiresAt);
            ps.executeUpdate();
        }
    }

    /** Bans in force: not lifted, and forever or not yet expired. */
    public synchronized java.util.List<IpBanRow> activeIpBans(long now) {
        java.util.List<IpBanRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, ip_hmac, ip, uuid, name, reason, banned_by, created_at, expires_at FROM ip_bans
                WHERE lifted_at = 0 AND (expires_at = 0 OR expires_at > ?)""")) {
            ps.setLong(1, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new IpBanRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9)));
                }
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Lifts every address ban taken out against an account. Returns how many were lifted. */
    public synchronized int liftIpBansOf(String uuid, long now) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE ip_bans SET lifted_at = ? WHERE uuid = ? AND lifted_at = 0")) {
            ps.setLong(1, now);
            ps.setString(2, uuid);
            return ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------
    // 1.9: operator strict login (opt-in)
    // ------------------------------------------------------------------

    public synchronized java.util.Set<String> strictOpUuids() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT uuid FROM op_prefs WHERE strict_login = 1");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        } catch (SQLException e) {
            dev.bastionauth.BastionAuth.LOGGER.error("op_prefs read failed", e);
        }
        return out;
    }

    public synchronized void setStrictOp(String uuid, boolean on, long at) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO op_prefs(uuid, strict_login, set_at) VALUES(?,?,?) "
                        + "ON CONFLICT(uuid) DO UPDATE SET strict_login = excluded.strict_login, set_at = excluded.set_at")) {
            ps.setString(1, uuid);
            ps.setInt(2, on ? 1 : 0);
            ps.setLong(3, at);
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------
    // 1.6: second factor and codeword
    // ------------------------------------------------------------------

    public record TotpRow(String secretEnc, long enabledAt, long lastStep, String backupJson) {}

    public synchronized TotpRow totpOf(String uuid) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT secret_enc, enabled_at, last_step, backup_json FROM totp WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new TotpRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4)) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    public synchronized void saveTotp(String uuid, String secretEnc, long enabledAt, long lastStep, String backupJson) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO totp(uuid, secret_enc, enabled_at, last_step, backup_json) VALUES(?,?,?,?,?)
                ON CONFLICT(uuid) DO UPDATE SET secret_enc = excluded.secret_enc, enabled_at = excluded.enabled_at,
                  last_step = excluded.last_step, backup_json = excluded.backup_json""")) {
            ps.setString(1, uuid);
            ps.setString(2, secretEnc);
            ps.setLong(3, enabledAt);
            ps.setLong(4, lastStep);
            ps.setString(5, backupJson);
            ps.executeUpdate();
        }
    }

    public synchronized void updateTotpStep(String uuid, long lastStep) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE totp SET last_step = ? WHERE uuid = ?")) {
            ps.setLong(1, lastStep);
            ps.setString(2, uuid);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized void updateTotpBackup(String uuid, String backupJson) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE totp SET backup_json = ? WHERE uuid = ?")) {
            ps.setString(1, backupJson);
            ps.setString(2, uuid);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized boolean deleteTotp(String uuid) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM totp WHERE uuid = ?")) {
            ps.setString(1, uuid);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    /** Every account that has a second factor — for the in-memory set. */
    public synchronized java.util.Set<String> totpUuids() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT uuid FROM totp"); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        } catch (SQLException ignored) {
        }
        return out;
    }

    public synchronized String codewordOf(String uuid) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT codeword_phc FROM users WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    public synchronized void updateCodeword(String uuid, String phcOrNull) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET codeword_phc = ? WHERE uuid = ?")) {
            ps.setString(1, phcOrNull);
            ps.setString(2, uuid);
            ps.executeUpdate();
        }
    }

    public synchronized java.util.Set<String> codewordUuids() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT uuid FROM users WHERE codeword_phc IS NOT NULL");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        } catch (SQLException ignored) {
        }
        return out;
    }

    public record AuditRow(long at, String event, String ipMasked, String detail) {}

    /** The account's own trail, newest first — what {@code /auth история} shows the player. */
    public synchronized java.util.List<AuditRow> auditOf(String uuid, int limit) {
        java.util.List<AuditRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT at, event, ip_masked, detail FROM audit_log WHERE uuid = ? ORDER BY id DESC LIMIT ?")) {
            ps.setString(1, uuid);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new AuditRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Resumable sessions (survive restarts; IP-bound + TTL-limited)
    // ------------------------------------------------------------------

    public record SessionRow(String uuid, String ipHmac, long expiresAt, String profile) {}

    /** Best-effort: session persistence must never break auth. */
    public synchronized void saveSession(String uuid, String ipHmac, long expiresAt, String profile) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO sessions(uuid, ip_hmac, expires_at, profile) VALUES(?,?,?,?)")) {
            ps.setString(1, uuid);
            ps.setString(2, ipHmac);
            ps.setLong(3, expiresAt);
            ps.setString(4, profile);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized java.util.List<SessionRow> loadSessions() {
        java.util.List<SessionRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT uuid, ip_hmac, expires_at, profile FROM sessions");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new SessionRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)));
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** An account's last successful login: when, and from which address (HMAC). */
    public record RecentLogin(String uuid, String ipHmac, long at) {}

    /** Accounts last logged into at or after {@code since}, for {@code AddressSightings}. */
    public synchronized java.util.List<RecentLogin> recentLogins(long since) {
        java.util.List<RecentLogin> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, last_ip_hmac, last_login_at FROM users WHERE last_login_at >= ? AND last_ip_hmac IS NOT NULL")) {
            ps.setLong(1, since);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new RecentLogin(rs.getString(1), rs.getString(2), rs.getLong(3)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    public synchronized void pruneSessions(long now) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM sessions WHERE expires_at <= ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized void deleteSession(String uuid) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM sessions WHERE uuid = ?")) {
            ps.setString(1, uuid);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized void clearSessions() {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM sessions")) {
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized int countUsers() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** username_lower → exact username, for the in-memory name cache. */
    public synchronized Map<String, String> allNames() throws SQLException {
        Map<String, String> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT username_lower, username FROM users");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) map.put(rs.getString(1), rs.getString(2));
        }
        return map;
    }

    private static final String USER_COLUMNS =
            "uuid, username, phc, created_at, last_login_at, last_ip_hmac, last_ip_masked, failed_attempts, locked_until";

    public synchronized UserRecord getByUuid(String uuid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + USER_COLUMNS + " FROM users WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readUser(rs) : null;
            }
        }
    }

    public synchronized UserRecord getByNameLower(String nameLower) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + USER_COLUMNS + " FROM users WHERE username_lower = ?")) {
            ps.setString(1, nameLower);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readUser(rs) : null;
            }
        }
    }

    public synchronized void insertUser(String uuid, String username, String usernameLower, String phc,
                                        long createdAt, String regIpHmac) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO users(uuid, username, username_lower, phc, created_at, reg_ip_hmac) VALUES(?,?,?,?,?,?)")) {
            ps.setString(1, uuid);
            ps.setString(2, username);
            ps.setString(3, usernameLower);
            ps.setString(4, phc);
            ps.setLong(5, createdAt);
            ps.setString(6, regIpHmac);
            ps.executeUpdate();
        }
    }

    public synchronized void updatePhc(String uuid, String phc) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET phc = ? WHERE uuid = ?")) {
            ps.setString(1, phc);
            ps.setString(2, uuid);
            ps.executeUpdate();
        }
    }

    /** Keep the linkage fingerprint consistent with the verifier on a password change. */
    public synchronized void changePassword(String uuid, String phc, String fingerprint) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET phc=?,pw_fp=? WHERE uuid=?")) {
            ps.setString(1, phc);
            ps.setString(2, fingerprint);
            ps.setString(3, uuid);
            if (ps.executeUpdate() != 1) throw new SQLException("Account no longer exists");
        }
    }

    public synchronized void recordLoginSuccess(String uuid, long at, String ipHmac, String ipMasked) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE users SET last_login_at = ?, last_ip_hmac = ?, last_ip_masked = ?, failed_attempts = 0, locked_until = 0 WHERE uuid = ?")) {
            ps.setLong(1, at);
            ps.setString(2, ipHmac);
            ps.setString(3, ipMasked);
            ps.setString(4, uuid);
            ps.executeUpdate();
        }
    }

    /** Increments the account's failure counter. @return the new counter value. */
    public synchronized int addFailure(String uuid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE users SET failed_attempts = failed_attempts + 1 WHERE uuid = ?")) {
            ps.setString(1, uuid);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT failed_attempts FROM users WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public synchronized void lockAccount(String uuid, long untilMillis) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE users SET locked_until = ?, failed_attempts = 0 WHERE uuid = ?")) {
            ps.setLong(1, untilMillis);
            ps.setString(2, uuid);
            ps.executeUpdate();
        }
    }

    public synchronized void unlock(String uuid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE users SET locked_until = 0, failed_attempts = 0 WHERE uuid = ?")) {
            ps.setString(1, uuid);
            ps.executeUpdate();
        }
    }

    public synchronized boolean deleteByNameLower(String nameLower) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM users WHERE username_lower = ?")) {
            ps.setString(1, nameLower);
            return ps.executeUpdate() > 0;
        }
    }

    /** When the latest account registered from this IP was created (0 if none). */
    public synchronized long lastRegistrationByRegIp(String regIpHmac) throws SQLException {
        return lastRegistrationByRegIp(regIpHmac, 0L);
    }

    /** As above, among accounts last logged into at or after {@code activeSince}. */
    public synchronized long lastRegistrationByRegIp(String regIpHmac, long activeSince) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT MAX(created_at) FROM users WHERE reg_ip_hmac = ? AND last_login_at >= ?")) {
            ps.setString(1, regIpHmac);
            ps.setLong(2, activeSince);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /** Accounts registered from this IP and last logged into at or after {@code activeSince}. */
    public synchronized int countActiveByRegIp(String regIpHmac, long activeSince) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM users WHERE reg_ip_hmac = ? AND last_login_at >= ?")) {
            ps.setString(1, regIpHmac);
            ps.setLong(2, activeSince);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public synchronized int countByRegIp(String regIpHmac) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users WHERE reg_ip_hmac = ?")) {
            ps.setString(1, regIpHmac);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    // ------------------------------------------------------------------
    // Device fingerprints & account links (anti-abuse)
    // ------------------------------------------------------------------

    /** Adds a nullable column if it does not exist yet (lightweight migration). */
    private void migrateColumn(String table, String column, String type) throws SQLException {
        try (PreparedStatement probe = conn.prepareStatement(
                "SELECT " + column + " FROM " + table + " LIMIT 1")) {
            probe.executeQuery();
            return; // column already present
        } catch (SQLException missing) {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
            }
        }
    }

    /** Link-analysis row: everything the casino-grade scorer needs about one account. */
    public record LinkRow(String uuid, String username, long createdAt,
                          String regIpHmac, String lastIpHmac, String pwFp) {}

    /** Link rows for a set of uuids (the device-sighting candidates). */
    public synchronized java.util.List<LinkRow> linkRowsForUuids(java.util.List<String> uuids) {
        java.util.List<LinkRow> out = new java.util.ArrayList<>();
        if (uuids == null || uuids.isEmpty()) return out;
        StringBuilder in = new StringBuilder("?");
        for (int i = 1; i < uuids.size(); i++) in.append(",?");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, username, created_at, reg_ip_hmac, last_ip_hmac, pw_fp "
                        + "FROM users WHERE uuid IN (" + in + ")")) {
            for (int i = 0; i < uuids.size(); i++) ps.setString(i + 1, uuids.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new LinkRow(rs.getString(1), rs.getString(2),
                        rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Every account (the daily re-check of the links, 08.11). */
    public synchronized java.util.List<LinkRow> allLinkRows() {
        java.util.List<LinkRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, username, created_at, reg_ip_hmac, last_ip_hmac, pw_fp FROM users");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new LinkRow(rs.getString(1), rs.getString(2),
                    rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6)));
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Accounts registered from, or last seen at, the given address (keyed hash). */
    public synchronized java.util.List<LinkRow> rowsWithIpHmac(String ipHmac, String excludeUuid) {
        java.util.List<LinkRow> out = new java.util.ArrayList<>();
        if (ipHmac == null) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, username, created_at, reg_ip_hmac, last_ip_hmac, pw_fp "
                        + "FROM users WHERE (reg_ip_hmac = ? OR last_ip_hmac = ?) AND uuid <> ?")) {
            ps.setString(1, ipHmac);
            ps.setString(2, ipHmac);
            ps.setString(3, excludeUuid == null ? "" : excludeUuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new LinkRow(rs.getString(1), rs.getString(2),
                        rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** The last thing the audit log saw of an account at or before {@code at}, or 0. */
    public synchronized long lastActivityBefore(String uuid, long at) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT MAX(at) FROM audit_log WHERE uuid = ? AND at <= ?")) {
            ps.setString(1, uuid);
            ps.setLong(2, at);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (SQLException ignored) {
        }
        return 0;
    }

    /** Every pair in the ledger. */
    public synchronized java.util.List<LinkLedgerRow> allLinks() {
        java.util.List<LinkLedgerRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + LINK_COLUMNS + " FROM account_links");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(readLink(rs));
        } catch (SQLException ignored) {
        }
        return out;
    }

    /**
     * A pair nobody has decided on, scored again by a corrected model: its best is what the model
     * says now. A pair staff decided on keeps its numbers — the decision is what counts there.
     */
    public synchronized void rescoreUndecidedLink(String uuidA, String uuidB, int score, String grade, String signals, long now) {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE account_links SET best_score = ?, best_grade = ?, best_signals = ?,
                       last_score = ?, last_signals = ?, last_seen = ?
                WHERE pair_key = ? AND (verdict IS NULL OR verdict = 'NEW')""")) {
            ps.setInt(1, score);
            ps.setString(2, grade);
            ps.setString(3, signals);
            ps.setInt(4, score);
            ps.setString(5, signals);
            ps.setLong(6, now);
            ps.setString(7, pairKey(uuidA, uuidB));
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /**
     * The full recount (12.11): a pair nobody decided for good (NEW, or WATCH — "looked at, keep
     * restricted") takes what the model says now, up or down. The reviewer's mark stays.
     */
    public synchronized void rescoreOpenLink(String uuidA, String uuidB, int score, String grade, String signals, long now) {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE account_links SET best_score = ?, best_grade = ?, best_signals = ?,
                       last_score = ?, last_signals = ?, last_seen = ?
                WHERE pair_key = ? AND (verdict IS NULL OR verdict IN ('NEW', 'WATCH'))""")) {
            ps.setInt(1, score);
            ps.setString(2, grade);
            ps.setString(3, signals);
            ps.setInt(4, score);
            ps.setString(5, signals);
            ps.setLong(6, now);
            ps.setString(7, pairKey(uuidA, uuidB));
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /**
     * Moves a pair the model no longer links out of the ledger into {@code account_links_archive}
     * (12.11), in one transaction. Only an open pair (NEW / WATCH): TRUSTED and ALT are a human's
     * decision and stay. Returns whether a row moved.
     */
    public synchronized boolean archiveOpenLink(String uuidA, String uuidB, String reason, long now) {
        String key = pairKey(uuidA, uuidB);
        boolean auto = true;
        try {
            auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            int moved;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO account_links_archive(pair_key, " + LINK_COLUMNS + ", archived_at, archived_reason) "
                            + "SELECT pair_key, " + LINK_COLUMNS + ", ?, ? FROM account_links "
                            + "WHERE pair_key = ? AND (verdict IS NULL OR verdict IN ('NEW', 'WATCH'))")) {
                ps.setLong(1, now);
                ps.setString(2, reason);
                ps.setString(3, key);
                moved = ps.executeUpdate();
            }
            if (moved == 1) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM account_links WHERE pair_key = ? AND (verdict IS NULL OR verdict IN ('NEW', 'WATCH'))")) {
                    ps.setString(1, key);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        return false;
                    }
                }
            }
            conn.commit();
            return moved == 1;
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
            }
            return false;
        } finally {
            try {
                conn.setAutoCommit(auto);
            } catch (SQLException ignored) {
            }
        }
    }

    /** How many pairs the recount has archived so far (admin view). */
    public synchronized int archivedLinkCount() {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM account_links_archive");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    /**
     * Archives and removes one pair from {@code account_links} regardless of its verdict
     * (including {@code TRUSTED} and {@code ALT}). If the same client rejoins later, the pair
     * may be detected again.
     */
    public synchronized boolean deleteLink(String uuidA, String uuidB, String reason, long now) {
        String key = pairKey(uuidA, uuidB);
        boolean auto = true;
        try {
            auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            int moved;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO account_links_archive(pair_key, " + LINK_COLUMNS + ", archived_at, archived_reason) "
                            + "SELECT pair_key, " + LINK_COLUMNS + ", ?, ? FROM account_links WHERE pair_key = ?")) {
                ps.setLong(1, now);
                ps.setString(2, reason);
                ps.setString(3, key);
                moved = ps.executeUpdate();
            }
            if (moved > 0) {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM account_links WHERE pair_key = ?")) {
                    ps.setString(1, key);
                    ps.executeUpdate();
                }
            }
            conn.commit();
            return moved > 0;
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
            }
            return false;
        } finally {
            try {
                conn.setAutoCommit(auto);
            } catch (SQLException ignored) {
            }
        }
    }

    /** Archives and removes every link involving {@code uuid}. Returns rows removed. */
    public synchronized int deleteAllLinksOf(String uuid, String reason, long now) {
        if (uuid == null || uuid.isBlank()) return 0;
        boolean auto = true;
        try {
            auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            int moved;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO account_links_archive(pair_key, " + LINK_COLUMNS + ", archived_at, archived_reason) "
                            + "SELECT pair_key, " + LINK_COLUMNS + ", ?, ? FROM account_links "
                            + "WHERE uuid_a = ? OR uuid_b = ?")) {
                ps.setLong(1, now);
                ps.setString(2, reason);
                ps.setString(3, uuid);
                ps.setString(4, uuid);
                moved = ps.executeUpdate();
            }
            if (moved > 0) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM account_links WHERE uuid_a = ? OR uuid_b = ?")) {
                    ps.setString(1, uuid);
                    ps.setString(2, uuid);
                    ps.executeUpdate();
                }
            }
            conn.commit();
            return moved;
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
            }
            return 0;
        } finally {
            try {
                conn.setAutoCommit(auto);
            } catch (SQLException ignored) {
            }
        }
    }

    /**
     * Archives all links of {@code uuid} and wipes its stored device/IP/password-fp footprints so
     * daily {@link dev.bastionauth.core.LinkRescan} does not re-link a banned or retired alt.
     */
    public synchronized int purgeAccountFootprints(String uuid, String reason, long now) {
        int removed = deleteAllLinksOf(uuid, reason, now);
        if (uuid == null || uuid.isBlank()) return removed;
        for (String sql : new String[]{
                "DELETE FROM device_fingerprints WHERE uuid = ?",
                "DELETE FROM player_client_profile WHERE uuid = ?",
                "DELETE FROM client_samples WHERE uuid = ?",
                "DELETE FROM session_handovers WHERE ? IN (left_uuid, joined_uuid)",
                "DELETE FROM ip_history WHERE uuid = ?",
                "DELETE FROM sessions WHERE uuid = ?",
                "UPDATE users SET pw_fp = NULL, reg_ip_hmac = NULL, last_ip_hmac = NULL WHERE uuid = ?"
        }) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid);
                ps.executeUpdate();
            } catch (SQLException ignored) {
            }
        }
        return removed;
    }

    /** Finds a UUID by username directly in {@code account_links} (handles unregistered ghost entries). */
    public synchronized String findUuidInLinksByName(String username) {
        if (username == null || username.isBlank()) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT CASE WHEN lower(name_a) = lower(?) THEN uuid_a ELSE uuid_b END "
                        + "FROM account_links WHERE lower(name_a) = lower(?) OR lower(name_b) = lower(?) LIMIT 1")) {
            ps.setString(1, username);
            ps.setString(2, username);
            ps.setString(3, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    /** All accounts sharing the given password fingerprint (twin signal). */
    public synchronized java.util.List<LinkRow> rowsWithPwFp(String pwFp, String excludeUuid) {
        java.util.List<LinkRow> out = new java.util.ArrayList<>();
        if (pwFp == null) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, username, created_at, reg_ip_hmac, last_ip_hmac, pw_fp "
                        + "FROM users WHERE pw_fp = ? AND uuid <> ?")) {
            ps.setString(1, pwFp);
            ps.setString(2, excludeUuid == null ? "" : excludeUuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new LinkRow(rs.getString(1), rs.getString(2),
                        rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Writes/refreshes the password fingerprint (registration, change, login). */
    public synchronized void updatePwFp(String uuid, String pwFp) {
        if (pwFp == null) return;
        try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET pw_fp = ? WHERE uuid = ?")) {
            ps.setString(1, pwFp);
            ps.setString(2, uuid);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /** The password fingerprint of one account, or null. */
    public synchronized String pwFpOf(String uuid) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pw_fp FROM users WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    public record DeviceRow(String uuid, String deviceHash, String brand, String language,
                            int viewDistance, String mainArm, String subnet,
                            long firstSeen, long lastSeen) {}

    /** Inserts or refreshes a fingerprint sighting. */
    public synchronized void recordFingerprint(String uuid, String deviceHash, String brand,
                                                String language, int viewDistance, String mainArm,
                                                String subnet, long now) {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO device_fingerprints(uuid, device_hash, brand, language, view_distance, main_arm, subnet, first_seen, last_seen)
                VALUES(?,?,?,?,?,?,?,?,?)
                ON CONFLICT(uuid, device_hash) DO UPDATE SET last_seen = excluded.last_seen""")) {
            ps.setString(1, uuid);
            ps.setString(2, deviceHash);
            ps.setString(3, brand);
            ps.setString(4, language);
            ps.setInt(5, viewDistance);
            ps.setString(6, mainArm);
            ps.setString(7, subnet);
            ps.setLong(8, now);
            ps.setLong(9, now);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /**
     * v1.4 material for a sighting, written right after {@link #recordFingerprint}
     * (same primary key). Nulls leave the existing value untouched, so the
     * channel list — which arrives seconds after the join — can be filled
     * in by a later call without erasing the pre-login fields.
     */
    public synchronized void updateFingerprintExtras(String uuid, String deviceHash, String profileHash,
                                                     String clientUuid, String hostUsed,
                                                     String channelsHash, String channels) {
        updateFingerprintExtras(uuid, deviceHash, profileHash, clientUuid, hostUsed, channelsHash, channels, null);
    }

    /**
     * Overload of {@link #updateFingerprintExtras} that also persists whether the
     * sighting's client options matched the everyday defaults ({@code common_profile}).
     * Placeholder {@code clientUuid} values (nil UUID or repeated hex digit) are
     * rejected before storage.
     */
    public synchronized void updateFingerprintExtras(String uuid, String deviceHash, String profileHash,
                                                     String clientUuid, String hostUsed,
                                                     String channelsHash, String channels,
                                                     Boolean commonProfile) {
        String safeClientUuid = (clientUuid == null || isPlaceholderClientUuid(clientUuid)) ? null : clientUuid;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE device_fingerprints SET
                  profile_hash = COALESCE(?, profile_hash),
                  client_uuid = COALESCE(?, client_uuid),
                  host_used = COALESCE(?, host_used),
                  channels_hash = COALESCE(?, channels_hash),
                  channels = COALESCE(?, channels),
                  common_profile = COALESCE(?, common_profile)
                WHERE uuid = ? AND device_hash = ?""")) {
            ps.setString(1, profileHash);
            ps.setString(2, safeClientUuid);
            ps.setString(3, hostUsed);
            ps.setString(4, channelsHash);
            ps.setString(5, channels);
            if (commonProfile == null) ps.setNull(6, java.sql.Types.INTEGER);
            else ps.setInt(6, commonProfile ? 1 : 0);
            ps.setString(7, uuid);
            ps.setString(8, deviceHash);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /**
     * Idempotent startup cleanup: nulls out empty, nil ({@code 00000000-...})
     * and repeated-hex-digit ({@code 11111111-...}, {@code ffffffff-...})
     * placeholder {@code client_uuid} values in {@code device_fingerprints}.
     */
    public synchronized int cleanPlaceholderClientUuids() throws SQLException {
        try (Statement st = conn.createStatement()) {
            return st.executeUpdate("""
                    UPDATE device_fingerprints
                    SET client_uuid = NULL
                    WHERE client_uuid IS NOT NULL
                      AND REPLACE(
                            LOWER(REPLACE(TRIM(client_uuid), '-', '')),
                            SUBSTR(LOWER(REPLACE(TRIM(client_uuid), '-', '')), 1, 1),
                            ''
                          ) = ''""");
        }
    }

    private static boolean isPlaceholderClientUuid(String clientUuid) {
        String hex = clientUuid.trim().replace("-", "").toLowerCase(java.util.Locale.ROOT);
        if (hex.isEmpty()) return true;
        char first = hex.charAt(0);
        for (int i = 1; i < hex.length(); i++) {
            if (hex.charAt(i) != first) return false;
        }
        return true;
    }

    /** Profile hashes shared by at least {@code minDistinctUuids} distinct accounts. */
    public synchronized java.util.Set<String> commonProfileHashes(int minDistinctUuids) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (minDistinctUuids <= 1) return out;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT profile_hash FROM device_fingerprints
                WHERE profile_hash IS NOT NULL AND profile_hash <> ''
                GROUP BY profile_hash
                HAVING COUNT(DISTINCT uuid) >= ?""")) {
            ps.setInt(1, minDistinctUuids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    public record ClientInfo(String brand, String language, Integer viewDistance, String mainArm,
                             Integer protocol, Integer modelParts, Integer particles, Integer chatMode) {}

    public record Profile(Integer median, int sessions, String channelsHash, String channels) {}

    public record Rotation(int step, int fitBp, int samples) {
        public Rotation {
            if (step < 96 || step > 6144 || fitBp < 9000 || fitBp > 10000 || samples < 30)
                throw new IllegalArgumentException("Unusable rotation sample");
        }
    }

    /** One immutable snapshot, including nullable fields on migrated sightings. */
    public record SightingRow(String uuid, String deviceHash, String profileHash, String clientUuid,
                              String hostUsed, String channelsHash, String channels, String subnet,
                              long firstSeen, long lastSeen, Boolean commonProfile, ClientInfo info,
                              int rawCount, Integer step, Integer fitBp, int samples) {
        public SightingRow(String uuid, String deviceHash, String profileHash, String clientUuid,
                           String hostUsed, String channelsHash, String channels, String subnet,
                           long firstSeen, long lastSeen) {
            this(uuid, deviceHash, profileHash, clientUuid, hostUsed, channelsHash, channels, subnet,
                    firstSeen, lastSeen, null, null, 0, null, null, 0);
        }
    }

    private static final String SIGHTING_COLUMNS =
            "uuid, device_hash, profile_hash, client_uuid, host_used, channels_hash, channels, subnet, first_seen, last_seen, common_profile, "
            + "brand, language, view_distance, main_arm, protocol, model_parts, particles, chat_mode, "
            + "channels_raw_count, gcd_step_mdeg, gcd_fit_bp, gcd_samples";

    private static Integer nullableInt(ResultSet rs, int column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static SightingRow readSighting(ResultSet rs) throws SQLException {
        int rawCommon = rs.getInt(11);
        Boolean commonProfile = rs.wasNull() ? null : rawCommon != 0;
        return new SightingRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getLong(9), rs.getLong(10),
                commonProfile, new ClientInfo(rs.getString(12), rs.getString(13), nullableInt(rs, 14), rs.getString(15),
                        nullableInt(rs, 16), nullableInt(rs, 17), nullableInt(rs, 18), nullableInt(rs, 19)),
                rs.getInt(20), nullableInt(rs, 21), nullableInt(rs, 22), rs.getInt(23));
    }

    /** Keep device, session votes and the materialized profile in the same commit. */
    public synchronized void saveSighting(SightingRow s, String sessionId, boolean settled, Rotation rotation)
            throws SQLException {
        conn.setAutoCommit(false);
        try {
            ClientInfo i = s.info();
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO device_fingerprints(uuid,device_hash,profile_hash,client_uuid,host_used,channels_hash,
                      channels,subnet,first_seen,last_seen,common_profile,brand,language,view_distance,main_arm,
                      protocol,model_parts,particles,chat_mode,channels_raw_count,gcd_step_mdeg,gcd_fit_bp,gcd_samples)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(uuid,device_hash) DO UPDATE SET last_seen=excluded.last_seen,
                      brand=excluded.brand,language=excluded.language,view_distance=excluded.view_distance,
                      main_arm=excluded.main_arm,subnet=excluded.subnet,profile_hash=excluded.profile_hash,
                      client_uuid=excluded.client_uuid,host_used=excluded.host_used,
                      channels_hash=excluded.channels_hash,channels=excluded.channels,channels_raw_count=excluded.channels_raw_count,
                      common_profile=excluded.common_profile,protocol=excluded.protocol,model_parts=excluded.model_parts,
                      particles=excluded.particles,chat_mode=excluded.chat_mode,
                      gcd_step_mdeg=COALESCE(excluded.gcd_step_mdeg,gcd_step_mdeg),
                      gcd_fit_bp=COALESCE(excluded.gcd_fit_bp,gcd_fit_bp),
                      gcd_samples=CASE WHEN excluded.gcd_step_mdeg IS NULL THEN gcd_samples ELSE excluded.gcd_samples END""")) {
                Object[] args = {s.uuid(), s.deviceHash(), s.profileHash(),
                        s.clientUuid() == null || isPlaceholderClientUuid(s.clientUuid()) ? null : s.clientUuid(),
                        s.hostUsed(), s.channelsHash(), s.channels(), s.subnet(), s.firstSeen(), s.lastSeen(),
                        Boolean.TRUE.equals(s.commonProfile()) ? 1 : 0, i.brand(), i.language(), i.viewDistance(),
                        i.mainArm(), i.protocol(), i.modelParts(), i.particles(), i.chatMode(), s.rawCount(),
                        rotation == null ? null : rotation.step(), rotation == null ? null : rotation.fitBp(),
                        rotation == null ? 0 : rotation.samples()};
                for (int k = 0; k < args.length; k++) ps.setObject(k + 1, args[k]);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO player_client_profile(uuid,last_protocol,last_model_parts,last_main_arm,last_locale,updated_at)
                    VALUES(?,?,?,?,?,?) ON CONFLICT(uuid) DO UPDATE SET last_protocol=excluded.last_protocol,
                    last_model_parts=excluded.last_model_parts,last_main_arm=excluded.last_main_arm,
                    last_locale=excluded.last_locale,updated_at=excluded.updated_at""")) {
                ps.setString(1, s.uuid());
                ps.setObject(2, i.protocol());
                ps.setObject(3, i.modelParts());
                ps.setString(4, i.mainArm());
                ps.setString(5, i.language());
                ps.setLong(6, s.lastSeen());
                ps.executeUpdate();
            }
            if (rotation != null || settled && s.channelsHash() != null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO client_samples(uuid,session_id,at,step,channels_hash,channels) VALUES(?,?,?,?,?,?)
                        ON CONFLICT(uuid,session_id) DO UPDATE SET step=COALESCE(excluded.step,step),at=excluded.at,
                        channels_hash=CASE WHEN ? THEN excluded.channels_hash ELSE channels_hash END,
                        channels=CASE WHEN ? THEN excluded.channels ELSE channels END""")) {
                    ps.setString(1, s.uuid());
                    ps.setString(2, sessionId);
                    ps.setLong(3, s.lastSeen());
                    ps.setObject(4, rotation == null ? null : rotation.step());
                    ps.setString(5, settled ? s.channelsHash() : null);
                    ps.setString(6, settled ? s.channels() : null);
                    ps.setBoolean(7, settled);
                    ps.setBoolean(8, settled);
                    ps.executeUpdate();
                }
                aggregate(s.uuid());
            } else if (settled) {
                // A late overflow invalidates this session's earlier channel vote, even without a GCD sample.
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE client_samples SET channels_hash=NULL,channels=NULL
                        WHERE uuid=? AND session_id=? AND channels_hash IS NOT NULL""")) {
                    ps.setString(1, s.uuid());
                    ps.setString(2, sessionId);
                    if (ps.executeUpdate() > 0) aggregate(s.uuid());
                }
            }
            conn.commit();
        } catch (SQLException | RuntimeException ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private void aggregate(String uuid) throws SQLException {
        List<Integer> steps = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT step FROM client_samples WHERE uuid=? AND step IS NOT NULL ORDER BY step")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) steps.add(rs.getInt(1));
            }
        }
        int n = steps.size();
        Integer median = n == 0 ? null : (steps.get((n - 1) / 2) + steps.get(n / 2) + 1) / 2;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE player_client_profile SET gcd_median_mdeg=?,gcd_sessions=?,
                (stable_channels_hash,stable_channels)=(SELECT channels_hash,channels FROM client_samples
                WHERE uuid=? AND channels_hash IS NOT NULL GROUP BY channels_hash,channels
                ORDER BY COUNT(*) DESC, MAX(at) DESC, channels_hash LIMIT 1) WHERE uuid=?""")) {
            ps.setObject(1, median);
            ps.setInt(2, n);
            ps.setString(3, uuid);
            ps.setString(4, uuid);
            ps.executeUpdate();
        }
    }

    public record LinkData(List<LinkRow> users, List<SightingRow> sightings, Map<String, Profile> profiles,
                           Map<String, List<String>> addresses) {}

    /** Full IDF snapshot or one player's incremental replacement. Never return partial counts on an SQL error. */
    public synchronized LinkData linkData(String uuid) throws SQLException {
        List<LinkRow> users = new ArrayList<>();
        List<SightingRow> sightings = new ArrayList<>();
        Map<String, Profile> profiles = new HashMap<>();
        String where = uuid == null ? "" : " WHERE uuid=?";
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid,username,created_at,reg_ip_hmac,last_ip_hmac,pw_fp FROM users" + where)) {
            if (uuid != null) ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) users.add(new LinkRow(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)));
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + SIGHTING_COLUMNS + " FROM device_fingerprints" + where
                + " ORDER BY last_seen DESC,device_hash")) {
            if (uuid != null) ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sightings.add(readSighting(rs));
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid,gcd_median_mdeg,gcd_sessions,stable_channels_hash,stable_channels FROM player_client_profile" + where)) {
            if (uuid != null) ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) profiles.put(rs.getString(1), new Profile(nullableInt(rs, 2), rs.getInt(3),
                        rs.getString(4), rs.getString(5)));
            }
        }
        Map<String, List<String>> addresses = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT uuid,ip_hmac FROM ip_history" + where)) {
            if (uuid != null) ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) addresses.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
            }
        }
        return new LinkData(users, sightings, profiles, addresses);
    }

    public synchronized int addressFrequency(String ip, String joining) {
        return addressFrequency(ip, joining, joining);
    }

    /** Include both live endpoints even when the ban notification arrived before the first IP write. */
    public synchronized int addressFrequency(String ip, String joining, String owner) {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*) FROM (SELECT uuid FROM users WHERE reg_ip_hmac=? OR last_ip_hmac=?
                UNION SELECT uuid FROM ip_history WHERE ip_hmac=? UNION SELECT ? UNION SELECT ?)""")) {
            for (int k = 1; k <= 3; k++) ps.setString(k, ip);
            ps.setString(4, joining);
            ps.setString(5, owner);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException ignored) {
        }
        return Integer.MAX_VALUE;
    }

    public static final long HANDOVER_TTL = 30L * 86_400_000L;
    public record Handover(long at, String left, String joined, int gap, boolean sameIp, boolean sameSubnet,
                           boolean afterBan) {}

    public synchronized void saveHandovers(List<Handover> events) throws SQLException {
        if (events.isEmpty()) return;
        conn.setAutoCommit(false);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO session_handovers(at,left_uuid,joined_uuid,gap_sec,same_ip,same_subnet,after_ban_or_kick)
                VALUES(?,?,?,?,?,?,?)""")) {
            for (Handover h : events) {
                ps.setLong(1, h.at());
                ps.setString(2, h.left());
                ps.setString(3, h.joined());
                ps.setInt(4, h.gap());
                ps.setBoolean(5, h.sameIp());
                ps.setBoolean(6, h.sameSubnet());
                ps.setBoolean(7, h.afterBan());
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    public synchronized List<Handover> handovers(String uuid, long now) throws SQLException {
        List<Handover> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT at,left_uuid,joined_uuid,gap_sec,same_ip,same_subnet,after_ban_or_kick "
                + "FROM session_handovers WHERE at>? AND at<=?" + (uuid == null ? "" : " AND (left_uuid=? OR joined_uuid=?)"))) {
            ps.setLong(1, now - HANDOVER_TTL);
            ps.setLong(2, now);
            if (uuid != null) {
                ps.setString(3, uuid);
                ps.setString(4, uuid);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Handover(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getBoolean(5), rs.getBoolean(6), rs.getBoolean(7)));
            }
        }
        return out;
    }

    public synchronized void pruneHandovers(long now) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM session_handovers WHERE at<=?")) {
            ps.setLong(1, now - HANDOVER_TTL);
            ps.executeUpdate();
        }
    }

    /** Sightings of other accounts matching one indexed column (device/profile/client_uuid/channels hash). */
    private java.util.List<SightingRow> sightingsWhere(String column, String value, String excludeUuid) {
        java.util.List<SightingRow> out = new java.util.ArrayList<>();
        if (value == null || value.isEmpty()) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + SIGHTING_COLUMNS + " FROM device_fingerprints WHERE " + column + " = ? AND uuid <> ?")) {
            ps.setString(1, value);
            ps.setString(2, excludeUuid == null ? "" : excludeUuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readSighting(rs));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    public synchronized java.util.List<SightingRow> sightingsOfProfile(String profileHash, String excludeUuid) {
        return sightingsWhere("profile_hash", profileHash, excludeUuid);
    }

    public synchronized java.util.List<SightingRow> sightingsOfClientUuid(String clientUuid, String excludeUuid) {
        return sightingsWhere("client_uuid", clientUuid, excludeUuid);
    }

    public synchronized java.util.List<SightingRow> sightingsOfChannels(String channelsHash, String excludeUuid) {
        return sightingsWhere("channels_hash", channelsHash, excludeUuid);
    }

    /** All sightings of one account, newest first (admin view). */
    public synchronized java.util.List<SightingRow> sightingsOfUuid(String uuid) {
        java.util.List<SightingRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + SIGHTING_COLUMNS + " FROM device_fingerprints WHERE uuid = ? ORDER BY last_seen DESC")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readSighting(rs));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    // ------------------------------------------------------------------ permanent link ledger

    public record LinkLedgerRow(String uuidA, String uuidB, String nameA, String nameB,
                                int bestScore, String bestGrade, String bestSignals,
                                int lastScore, String lastSignals, long firstSeen, long lastSeen, int times,
                                String verdict, String verdictBy, long verdictAt, String verdictNote,
                                int clientScore, int netScore, int scorerVersion) {

        /** The other side of the pair, given one side's uuid. */
        public String otherUuid(String mine) {
            return uuidA.equals(mine) ? uuidB : uuidA;
        }

        /** The other side's last known name, given one side's uuid. */
        public String otherName(String mine) {
            String n = uuidA.equals(mine) ? nameB : nameA;
            return n == null || n.isBlank() ? "?" : n;
        }
    }

    /** The column list every link query selects, in the order {@link #readLink} expects. */
    private static final String LINK_COLUMNS =
            "uuid_a, uuid_b, name_a, name_b, best_score, best_grade, best_signals, last_score, last_signals, "
                    + "first_seen, last_seen, times, verdict, verdict_by, verdict_at, verdict_note, "
                    + "client_score, net_score, scorer_version";

    private static LinkLedgerRow readLink(ResultSet rs) throws SQLException {
        return new LinkLedgerRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getInt(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getString(9),
                rs.getLong(10), rs.getLong(11), rs.getInt(12),
                rs.getString(13), rs.getString(14), rs.getLong(15), rs.getString(16),
                rs.getInt(17), rs.getInt(18), rs.getInt(19));
    }

    /** Order-independent key so A↔B and B↔A are one row. */
    public static String pairKey(String uuidA, String uuidB) {
        return uuidA.compareTo(uuidB) <= 0 ? uuidA + "|" + uuidB : uuidB + "|" + uuidA;
    }

    /** The verdict and all review metadata are deliberately absent from both write paths. */
    public synchronized void storeLinkV2(String a, String nameA, String b, String nameB, int client, int net,
                                         String grade, String signals, long now, boolean rescan) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO account_links(pair_key,uuid_a,uuid_b,name_a,name_b,best_score,best_grade,best_signals,
                  last_score,last_signals,first_seen,last_seen,times,client_score,net_score,scorer_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,2)
                ON CONFLICT(pair_key) DO UPDATE SET
                  (best_score,best_grade,best_signals)=(SELECT
                    CASE WHEN replace_best THEN excluded.best_score ELSE account_links.best_score END,
                    CASE WHEN replace_best THEN excluded.best_grade ELSE account_links.best_grade END,
                    CASE WHEN replace_best THEN excluded.best_signals ELSE account_links.best_signals END
                    FROM (SELECT ? OR account_links.scorer_version<2 OR excluded.best_score>=account_links.best_score AS replace_best)),
                  last_score=excluded.last_score,last_signals=excluded.last_signals,
                  last_seen=CASE WHEN ? THEN account_links.last_seen ELSE excluded.last_seen END,
                  times=account_links.times+?,client_score=excluded.client_score,net_score=excluded.net_score,scorer_version=2""")) {
            Object[] args = {pairKey(a, b), a, b, nameA, nameB, client + net, grade, signals, client + net, signals,
                    now, now, client, net, rescan ? 1 : 0, rescan ? 1 : 0, rescan ? 0 : 1};
            for (int k = 0; k < args.length; k++) ps.setObject(k + 1, args[k]);
            ps.executeUpdate();
        }
    }

    /**
     * Records one analysis result for a pair. The best score/grade ever seen
     * is kept forever; last_* tracks the most recent verdict so a pair that
     * used to look linked and stopped is still visible as such.
     */
    public synchronized void upsertLink(String uuidA, String nameA, String uuidB, String nameB,
                                        int score, String grade, String signals, long now) {
        String key = pairKey(uuidA, uuidB);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO account_links(pair_key, uuid_a, uuid_b, name_a, name_b, best_score, best_grade, best_signals,
                                          last_score, last_signals, first_seen, last_seen, times)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,1)
                ON CONFLICT(pair_key) DO UPDATE SET
                  name_a = CASE WHEN account_links.uuid_a = excluded.uuid_a THEN excluded.name_a ELSE excluded.name_b END,
                  name_b = CASE WHEN account_links.uuid_b = excluded.uuid_b THEN excluded.name_b ELSE excluded.name_a END,
                  best_score = CASE WHEN excluded.best_score > account_links.best_score THEN excluded.best_score ELSE account_links.best_score END,
                  best_grade = CASE WHEN excluded.best_score > account_links.best_score THEN excluded.best_grade ELSE account_links.best_grade END,
                  best_signals = CASE WHEN excluded.best_score > account_links.best_score THEN excluded.best_signals ELSE account_links.best_signals END,
                  last_score = excluded.last_score,
                  last_signals = excluded.last_signals,
                  last_seen = excluded.last_seen,
                  times = account_links.times + 1""")) {
            ps.setString(1, key);
            ps.setString(2, uuidA);
            ps.setString(3, uuidB);
            ps.setString(4, nameA);
            ps.setString(5, nameB);
            ps.setInt(6, score);
            ps.setString(7, grade);
            ps.setString(8, signals);
            ps.setInt(9, score);
            ps.setString(10, signals);
            ps.setLong(11, now);
            ps.setLong(12, now);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /** Every pair the account has ever been part of, strongest first. */
    public synchronized java.util.List<LinkLedgerRow> linksOf(String uuid) {
        java.util.List<LinkLedgerRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + LINK_COLUMNS + " FROM account_links WHERE uuid_a = ? OR uuid_b = ? "
                        + "ORDER BY best_score DESC, last_seen DESC")) {
            ps.setString(1, uuid);
            ps.setString(2, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readLink(rs));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /**
     * The whole ledger for the admin panel: unreviewed pairs first (they are
     * the ones a human still owes a decision), then by strength. Capped
     * because the panel paginates and nobody scrolls past a few hundred.
     */
    public synchronized java.util.List<LinkLedgerRow> allLinks(int limit) {
        java.util.List<LinkLedgerRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + LINK_COLUMNS + " FROM account_links "
                        + "ORDER BY CASE verdict WHEN 'NEW' THEN 0 ELSE 1 END, best_score DESC, last_seen DESC "
                        + "LIMIT ?")) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readLink(rs));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** One pair, or null when the ledger has never recorded it. */
    public synchronized LinkLedgerRow linkBetween(String uuidA, String uuidB) {
        try {
            return requireLinkRead(uuidA, uuidB);
        } catch (SQLException e) {
            return null;
        }
    }

    /** Quarantine must distinguish a missing pair from an unreadable staff verdict. */
    public synchronized LinkLedgerRow requireLinkRead(String uuidA, String uuidB) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + LINK_COLUMNS + " FROM account_links WHERE pair_key = ?")) {
            ps.setString(1, pairKey(uuidA, uuidB));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readLink(rs) : null;
            }
        }
    }

    /**
     * Files a human decision about a pair, creating the row when the analysis
     * never produced one. That second case is the whole point of the manual
     * path: staff can bind two accounts the score never reached 50 on (or,
     * far more often, pre-clear a pair before it ever trips a gate). A row
     * born this way carries score 0 and the signal {@code manual}, so the UI
     * never pretends the model found it.
     */
    public synchronized boolean setLinkVerdict(String uuidA, String uuidB, String verdict,
                                               String by, String note, long now) {
        String key = pairKey(uuidA, uuidB);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE account_links SET verdict = ?, verdict_by = ?, verdict_at = ?, verdict_note = ? "
                        + "WHERE pair_key = ?")) {
            ps.setString(1, verdict);
            ps.setString(2, by);
            ps.setLong(3, now);
            ps.setString(4, note);
            ps.setString(5, key);
            if (ps.executeUpdate() > 0) return true;
        } catch (SQLException e) {
            return false;
        }
        return false;
    }

    /** Creates a manual, score-less pair row carrying the given verdict. */
    public synchronized boolean declareLink(String uuidA, String nameA, String uuidB, String nameB,
                                            String verdict, String by, String note, long now) {
        String key = pairKey(uuidA, uuidB);
        // pairKey orders the two sides; the names must follow them, or the
        // row would show A's name against B's uuid.
        boolean flipped = !key.startsWith(uuidA);
        String lowUuid = flipped ? uuidB : uuidA;
        String lowName = flipped ? nameB : nameA;
        String highUuid = flipped ? uuidA : uuidB;
        String highName = flipped ? nameA : nameB;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO account_links(pair_key, uuid_a, uuid_b, name_a, name_b, best_score, best_grade,
                                          best_signals, last_score, last_signals, first_seen, last_seen, times,
                                          verdict, verdict_by, verdict_at, verdict_note)
                VALUES(?,?,?,?,?,0,'NONE','manual',0,'manual',?,?,0,?,?,?,?)
                ON CONFLICT(pair_key) DO UPDATE SET
                  verdict = excluded.verdict,
                  verdict_by = excluded.verdict_by,
                  verdict_at = excluded.verdict_at,
                  verdict_note = excluded.verdict_note""")) {
            ps.setString(1, key);
            ps.setString(2, lowUuid);
            ps.setString(3, highUuid);
            ps.setString(4, lowName);
            ps.setString(5, highName);
            ps.setLong(6, now);
            ps.setLong(7, now);
            ps.setString(8, verdict);
            ps.setString(9, by);
            ps.setLong(10, now);
            ps.setString(11, note);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    /** Applies one verdict to every pair the account is part of. Returns how many rows changed. */
    public synchronized int setVerdictForAllLinksOf(String uuid, String verdict, String by, String note, long now) {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE account_links SET verdict = ?, verdict_by = ?, verdict_at = ?, verdict_note = ? "
                        + "WHERE uuid_a = ? OR uuid_b = ?")) {
            ps.setString(1, verdict);
            ps.setString(2, by);
            ps.setLong(3, now);
            ps.setString(4, note);
            ps.setString(5, uuid);
            ps.setString(6, uuid);
            return ps.executeUpdate();
        } catch (SQLException e) {
            return 0;
        }
    }

    /** How many pairs still carry no human decision. */
    public synchronized int unreviewedLinkCount() {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM account_links WHERE verdict = 'NEW' AND best_score >= 80");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    /** All sightings of the given device hash (excluding the named uuid). */
    public synchronized java.util.List<DeviceRow> sightingsOfDevice(String deviceHash, String excludeUuid) {
        java.util.List<DeviceRow> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, device_hash, brand, language, view_distance, main_arm, subnet, first_seen, last_seen "
                        + "FROM device_fingerprints WHERE device_hash = ? AND uuid <> ?")) {
            ps.setString(1, deviceHash);
            ps.setString(2, excludeUuid == null ? "" : excludeUuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new DeviceRow(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9)));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Every hash the uuid has been seen with. */
    public synchronized java.util.List<String> hashesOfUuid(String uuid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT device_hash FROM device_fingerprints WHERE uuid = ?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Names (from users) for the given uuids, for admin-facing link reports. */
    public synchronized java.util.Map<String, String> namesForUuids(java.util.List<String> uuids) {
        java.util.Map<String, String> out = new HashMap<>();
        if (uuids == null || uuids.isEmpty()) return out;
        StringBuilder in = new StringBuilder("?");
        for (int i = 1; i < uuids.size(); i++) in.append(",?");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT uuid, username FROM users WHERE uuid IN (" + in + ")")) {
            for (int i = 0; i < uuids.size(); i++) ps.setString(i + 1, uuids.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    /** Prunes fingerprint sightings older than the given horizon (TTL policy, section 8.4). */
    public synchronized void pruneFingerprints(long olderThanMillis) {
        try (PreparedStatement samples = conn.prepareStatement("SELECT DISTINCT uuid FROM client_samples WHERE at<?");
             PreparedStatement delete = conn.prepareStatement("DELETE FROM client_samples WHERE at<?");
             PreparedStatement profiles = conn.prepareStatement("DELETE FROM player_client_profile WHERE updated_at<?")) {
            samples.setLong(1, olderThanMillis);
            List<String> affected = new ArrayList<>();
            try (ResultSet rs = samples.executeQuery()) {
                while (rs.next()) affected.add(rs.getString(1));
            }
            delete.setLong(1, olderThanMillis);
            delete.executeUpdate();
            profiles.setLong(1, olderThanMillis);
            profiles.executeUpdate();
            for (String id : affected) aggregate(id);
        } catch (SQLException ignored) {
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM device_fingerprints WHERE last_seen < ?")) {
            ps.setLong(1, olderThanMillis);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    /** Audit writes must never break the auth flow — errors are swallowed. */
    public synchronized void audit(long at, String event, String uuid, String username, String ipMasked, String detail) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO audit_log(at, event, uuid, username, ip_masked, detail) VALUES(?,?,?,?,?,?)")) {
            ps.setLong(1, at);
            ps.setString(2, event);
            ps.setString(3, uuid);
            ps.setString(4, username);
            ps.setString(5, ipMasked);
            ps.setString(6, detail);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized void pruneAudit(long olderThanMillis) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM audit_log WHERE at < ?")) {
            ps.setLong(1, olderThanMillis);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private static UserRecord readUser(ResultSet rs) throws SQLException {
        return new UserRecord(
                rs.getString("uuid"),
                rs.getString("username"),
                rs.getString("phc"),
                rs.getLong("created_at"),
                rs.getLong("last_login_at"),
                rs.getString("last_ip_hmac"),
                rs.getString("last_ip_masked"),
                rs.getInt("failed_attempts"),
                rs.getLong("locked_until"));
    }

    public synchronized void addBotSignature(String kind, String sig, String reason, String by, long now) {
        if (kind == null || sig == null || sig.isBlank()) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO bot_signatures (kind, sig, reason, added_at, added_by) VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, kind);
            ps.setString(2, sig);
            ps.setString(3, reason);
            ps.setLong(4, now);
            ps.setString(5, by);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    public synchronized boolean hasBotSignature(String kind, String sig) {
        if (kind == null || sig == null || sig.isBlank()) return false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM bot_signatures WHERE kind = ? AND sig = ? LIMIT 1")) {
            ps.setString(1, kind);
            ps.setString(2, sig);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException ignored) {
            return false;
        }
    }

    public synchronized Map<String, java.util.Set<String>> loadBotSignatures() {
        Map<String, java.util.Set<String>> out = new java.util.HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT kind, sig FROM bot_signatures");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.computeIfAbsent(rs.getString(1), k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(rs.getString(2));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    public synchronized java.util.List<String> deviceHashesOf(String uuid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (uuid == null || uuid.isBlank()) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT DISTINCT device_hash FROM device_fingerprints WHERE uuid = ? AND device_hash IS NOT NULL")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException ignored) {
        }
        return out;
    }

    @Override
    public synchronized void close() {
        try {
            conn.close();
        } catch (SQLException ignored) {
        }
    }
}
