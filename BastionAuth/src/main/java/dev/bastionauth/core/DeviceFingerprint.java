package dev.bastionauth.core;

import dev.bastionauth.BastionAuth;
import dev.bastionauth.crypto.Secrets;
import net.minecraft.server.network.ServerPlayerEntity;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

/**
 * Device fingerprinting without any client modification: everything used
 * here is metadata the vanilla protocol already hands the server during the
 * configuration and play phases.
 *
 * <ul>
 *   <li><b>Client brand</b> — the string the client sends in its brand
 *       plugin message ("vanilla", "fabric", or a proxy's telltale). A
 *       modified launcher almost always leaks here.</li>
 *   <li><b>Synced client options</b> — language, view distance, chat
 *       visibility, main arm, model parts, particle status. Unique to a user
 *       profile; remarkably stable across sessions of the same human.</li>
 *   <li><b>Network /24</b> — the subnet of the connection address. Mobile
 *       carriers rotate the low octets but keep the /24 for weeks.</li>
 * </ul>
 *
 * <p>The three go through HMAC-SHA256 with the server's secret (the same
 * pepper store BastionAuth already keeps in {@code secrets.bin}), producing a
 * stable {@code DeviceHash}. Equal hashes across different UUIDs mean the
 * same installation profile — a strong twin signal, reported to staff as
 * {@code LinkedAccountDetected} without auto-punishing (
 * a technical link alone is grounds for a decision, not a verdict).
 */
public final class DeviceFingerprint {

    /** Cached hash per online player uuid. */
    private static final java.util.concurrent.ConcurrentHashMap<UUID, String> HASHES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Client brand per uuid, captured from the {@code minecraft:brand} custom
     * payload by the network-handler mixin. Vanilla 1.21.11 no longer stores
     * the brand server-side, so the payload tap is the only reliable source.
     */
    private static final java.util.concurrent.ConcurrentHashMap<UUID, String> BRANDS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Brands parked during the configuration phase, keyed by the CONNECTION
     * they arrived on. The brand plugin message arrives before the player
     * object and its UUID exist, and two players can be mid-handshake at the
     * same moment — a single shared slot let one connection's brand be
     * claimed by the other's join. Keying by the connection (the handler
     * instance the payload was read on) makes the handoff unambiguous: a
     * brand payload followed by a join on the same connection refers to the
     * same client by construction, and different connections can never
     * see each other's strings.
     */
    private static final java.util.Map<Object, String> PENDING_BRANDS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Called by the packet mixin when a brand payload arrives (any phase). */
    public static void noteBrandPayload(Object connection, String brand) {
        if (connection == null || brand == null || brand.length() > 128 || brand.isBlank()) return;
        PENDING_BRANDS.put(connection, brand);
    }

    /**
     * Binds the connection's parked brand payload to this player's uuid.
     * Called on join with the same connection object the payload arrived on.
     */
    public static String claimPendingBrand(Object connection, UUID uuid) {
        if (connection == null || uuid == null) return null;
        String brand = PENDING_BRANDS.remove(connection);
        if (brand != null && !brand.isBlank()) {
            BRANDS.put(uuid, brand);
            return brand;
        }
        return null;
    }

    /** Called by the packet mixin when the brand payload arrives. */
    public static void recordBrand(UUID uuid, String brand) {
        if (uuid == null || brand == null || brand.isBlank()) return;
        BRANDS.put(uuid, brand);
    }

    private DeviceFingerprint() {}

    // ------------------------------------------------------------------ pre-login material

    /**
     * What the handshake and login phases reveal before a player exists:
     * the address string the client connected with, its protocol version
     * and the profile UUID it claims. Parked by connection object.
     */
    public record PreLogin(String host, int port, int protocol, String helloName, UUID helloUuid, long atMillis) {}

    private static final java.util.Map<Object, PreLogin> PENDING_PRELOGIN =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** Claimed pre-login material per online uuid. */
    private static final java.util.concurrent.ConcurrentHashMap<UUID, PreLogin> PRELOGIN =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Handshake tap (netty thread). */
    public static void noteHandshake(Object connection, String address, int port, int protocol) {
        if (connection == null) return;
        String host = address == null ? "" : address.trim().toLowerCase(Locale.ROOT);
        // Forge/FML and some proxies append a NUL-separated marker; keep the host only.
        int nul = host.indexOf('\0');
        if (nul >= 0) host = host.substring(0, nul);
        if (host.length() > 255) host = host.substring(0, 255);
        PENDING_PRELOGIN.put(connection, new PreLogin(host, port, protocol, null, null, System.currentTimeMillis()));
    }

    /** Login-hello tap (netty thread). */
    public static void noteHello(Object connection, String name, UUID profileId) {
        if (connection == null) return;
        PENDING_PRELOGIN.compute(connection, (key, prev) -> new PreLogin(
                prev == null ? "" : prev.host(), prev == null ? 0 : prev.port(),
                prev == null ? 0 : prev.protocol(), name, profileId, System.currentTimeMillis()));
    }

    /** Binds the connection's parked pre-login material to the joined player. */
    public static PreLogin claimPreLogin(Object connection, UUID uuid) {
        if (connection == null || uuid == null) return null;
        PreLogin p = PENDING_PRELOGIN.remove(connection);
        if (p != null) PRELOGIN.put(uuid, p);
        return p;
    }

    public static PreLogin preLoginOf(UUID uuid) {
        return PRELOGIN.get(uuid);
    }

    public static void forgetConnection(Object connection) {
        PENDING_PRELOGIN.remove(connection);
        PENDING_BRANDS.remove(connection);
        PENDING_CHANNELS.remove(connection);
    }

    /** Via may already have rewritten the handshake to the server protocol. Its API is optional. */
    static Integer clientProtocol(UUID uuid, PreLogin pre) {
        try {
            Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
            Object api = via.getMethod("getAPI").invoke(null);
            Class<?> type = Class.forName("com.viaversion.viaversion.api.ViaAPI");
            int value = viaProtocol(type, api, uuid);
            if (value > 0) return value;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
        }
        return pre != null && pre.protocol() > 0 ? pre.protocol() : null;
    }

    static int viaProtocol(Class<?> type, Object api, UUID uuid) throws ReflectiveOperationException {
        try {
            Object version = type.getMethod("getPlayerProtocolVersion", UUID.class).invoke(api, uuid);
            if (version == null) return -1;
            return (int) version.getClass().getMethod("getVersion").invoke(version);
        } catch (NoSuchMethodException olderApi) {
            return (int) type.getMethod("getPlayerVersion", UUID.class).invoke(api, uuid);
        }
    }

    /**
     * The launcher-claimed UUID, or null when it carries no information: the
     * client sent nothing, sent the name-derived offline UUID (which every
     * vanilla-faithful launcher does — no identity in that), or sent a
     * placeholder UUID (nil {@code 00000000-...} or any single repeated hex
     * digit such as {@code 11111111-...} or {@code ffffffff-...}).
     */
    public static String informativeClientUuid(UUID playerUuid, PreLogin p) {
        if (p == null || p.helloUuid() == null) return null;
        if (p.helloUuid().equals(playerUuid)) return null;
        if (p.helloName() != null && p.helloUuid().equals(
                UUID.nameUUIDFromBytes(("OfflinePlayer:" + p.helloName()).getBytes(StandardCharsets.UTF_8)))) {
            return null;
        }
        String raw = p.helloUuid().toString();
        if (isPlaceholderUuid(raw)) return null;
        return raw;
    }

    /**
     * True when a UUID string is null, empty, nil ({@code 00000000-0000-0000-0000-000000000000}),
     * or consists entirely of one repeated hex digit (e.g. {@code 11111111-...}, {@code ffffffff-...}).
     */
    public static boolean isPlaceholderUuid(String clientUuid) {
        if (clientUuid == null) return true;
        String hex = clientUuid.trim().replace("-", "").toLowerCase(Locale.ROOT);
        if (hex.isEmpty()) return true;
        char first = hex.charAt(0);
        for (int i = 1; i < hex.length(); i++) {
            if (hex.charAt(i) != first) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ channel fingerprint

    /** Hard per-connection/player DoS bounds for raw {@code minecraft:register}/{@code minecraft:unregister} capture. */
    public static final int MAX_CHANNELS = 256;
    public static final int MAX_CHANNEL_LEN = 128;
    public static final int MAX_RAW_BYTES = 32_768;
    public static final int MAX_PER_PACKET = 256;

    private static final String REGISTER_ID = "minecraft:register";
    private static final String UNREGISTER_ID = "minecraft:unregister";
    private static final String COMMON_REGISTER_ID = "c:register";

    private static final class ChannelEntry {
        final java.util.LinkedHashSet<String> declared = new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> active = new java.util.LinkedHashSet<>();
        boolean overflow;
        ChannelSnapshot snapshot;
    }

    /** Channels parked during Configuration (before a player UUID exists), keyed weakly by connection. */
    private static final java.util.Map<Object, ChannelEntry> PENDING_CHANNELS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Raw channels declared by each online player across Configuration and Play phases. */
    private static final java.util.concurrent.ConcurrentHashMap<UUID, ChannelEntry> CHANNELS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Cached reflective accessor for Fabric's {@code RegistrationPayload}/{@code CommonRegisterPayload#channels()}. */
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.util.Optional<java.lang.reflect.Method>> CHANNELS_ACCESSOR =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Captures a Configuration-phase (or pre-join) {@code minecraft:register},
     * {@code minecraft:unregister} or {@code c:register} custom payload keyed
     * by the underlying connection object before Fabric Networking API consumes it.
     */
    public static void noteChannelPayload(Object connection, net.minecraft.network.packet.CustomPayload payload) {
        if (connection == null || payload == null) return;
        int kind = classifyChannelPayload(payload);
        if (kind == 0) return;
        java.util.List<String> channels = extractPayloadChannels(payload);
        if (channels == null) {
            if (kind > 0) markOverflow(PENDING_CHANNELS.computeIfAbsent(connection, k -> new ChannelEntry()));
            return;
        }
        if (channels.isEmpty()) return;
        if (kind > 0) {
            notePendingRegister(connection, channels);
        } else {
            notePendingUnregister(connection, channels);
        }
    }

    /**
     * Captures a Play-phase {@code minecraft:register}, {@code minecraft:unregister}
     * or {@code c:register} custom payload directly against the player's UUID
     * before Fabric Networking API consumes it.
     */
    public static void notePlayerChannelPayload(UUID uuid, net.minecraft.network.packet.CustomPayload payload) {
        if (uuid == null || payload == null) return;
        int kind = classifyChannelPayload(payload);
        if (kind == 0) return;
        java.util.List<String> channels = extractPayloadChannels(payload);
        if (channels == null) {
            if (kind > 0) markOverflow(CHANNELS.computeIfAbsent(uuid, k -> new ChannelEntry()));
            return;
        }
        if (channels.isEmpty()) return;
        if (kind > 0) {
            notePlayerRegister(uuid, channels);
        } else {
            notePlayerUnregister(uuid, channels);
        }
    }

    /** Records NUL-separated raw {@code minecraft:register} bytes against a pre-join connection. */
    public static void noteRawRegister(Object connection, byte[] raw) {
        if (connection == null || raw == null || raw.length == 0) return;
        var channels = parseBounded(raw, true);
        if (channels == null) markOverflow(PENDING_CHANNELS.computeIfAbsent(connection, k -> new ChannelEntry()));
        else notePendingRegister(connection, channels);
    }

    /** Records NUL-separated raw {@code minecraft:unregister} bytes against a pre-join connection. */
    public static void noteRawUnregister(Object connection, byte[] raw) {
        if (connection == null || raw == null || raw.length == 0) return;
        notePendingUnregister(connection, parseRawChannels(raw));
    }

    /** Records NUL-separated raw {@code minecraft:register} bytes against an online player UUID. */
    public static void noteRawPlayerRegister(UUID uuid, byte[] raw) {
        if (uuid == null || raw == null || raw.length == 0) return;
        var channels = parseBounded(raw, true);
        if (channels == null) markOverflow(CHANNELS.computeIfAbsent(uuid, k -> new ChannelEntry()));
        else notePlayerRegister(uuid, channels);
    }

    private static void markOverflow(ChannelEntry entry) {
        synchronized (entry) { entry.overflow = true; }
    }

    /** Records NUL-separated raw {@code minecraft:unregister} bytes against an online player UUID. */
    public static void noteRawPlayerUnregister(UUID uuid, byte[] raw) {
        if (uuid == null || raw == null || raw.length == 0) return;
        notePlayerUnregister(uuid, parseRawChannels(raw));
    }

    /** Records registered channel names against a pre-join connection under DoS bounds. */
    public static void notePendingRegister(Object connection, java.util.Collection<String> channels) {
        if (connection == null || channels == null || channels.isEmpty()) return;
        synchronized (PENDING_CHANNELS) {
            ChannelEntry e = PENDING_CHANNELS.computeIfAbsent(connection, k -> new ChannelEntry());
            synchronized (e) { applyRegister(e, channels); }
        }
    }

    /** Removes unregistered channels from a pre-join connection's active set (retaining monotonic declared set). */
    public static void notePendingUnregister(Object connection, java.util.Collection<String> channels) {
        if (connection == null || channels == null || channels.isEmpty()) return;
        synchronized (PENDING_CHANNELS) {
            ChannelEntry e = PENDING_CHANNELS.get(connection);
            if (e != null) synchronized (e) { applyUnregister(e, channels); }
        }
    }

    /** Records registered channel names against an online player UUID under DoS bounds. */
    public static void notePlayerRegister(UUID uuid, java.util.Collection<String> channels) {
        if (uuid == null || channels == null || channels.isEmpty()) return;
        ChannelEntry e = CHANNELS.computeIfAbsent(uuid, k -> new ChannelEntry());
        synchronized (e) {
            applyRegister(e, channels);
        }
    }

    /** Removes unregistered channels from an online player's active set (retaining monotonic declared set). */
    public static void notePlayerUnregister(UUID uuid, java.util.Collection<String> channels) {
        if (uuid == null || channels == null || channels.isEmpty()) return;
        ChannelEntry e = CHANNELS.get(uuid);
        if (e == null) return;
        synchronized (e) {
            applyUnregister(e, channels);
        }
    }

    /**
     * Attaches any channels parked for {@code connection} during the
     * configuration phase to {@code uuid} on join. Merges into any existing
     * per-UUID entry so Play-phase registrations are never clobbered.
     */
    public static void claimPendingChannels(Object connection, UUID uuid) {
        if (connection == null || uuid == null) return;
        synchronized (PENDING_CHANNELS) {
            // Keep a single ledger attached to the socket, including late Play packets.
            // A retired handler can never repopulate another connection's UUID cache.
            ChannelEntry pending = PENDING_CHANNELS.computeIfAbsent(connection, k -> new ChannelEntry());
            ChannelEntry target = CHANNELS.putIfAbsent(uuid, pending);
            if (target != null && target != pending) {
                synchronized (target) {
                    applyRegister(target, pending.declared);
                    target.overflow |= pending.overflow;
                    for (String ch : pending.declared) if (!pending.active.contains(ch)) target.active.remove(ch);
                }
                PENDING_CHANNELS.put(connection, target);
            }
        }
    }

    /** Monotonic set of valid channels declared by {@code uuid} across Config and Play (defensive copy). */
    public static java.util.Set<String> declaredChannelsOf(UUID uuid) {
        if (uuid == null) return java.util.Set.of();
        ChannelEntry e = CHANNELS.get(uuid);
        if (e == null) return java.util.Set.of();
        synchronized (e) {
            return new java.util.LinkedHashSet<>(e.declared);
        }
    }

    /** Currently active (not unregistered) raw channels for {@code uuid} (defensive copy). */
    public static java.util.Set<String> activeChannelsOf(UUID uuid) {
        if (uuid == null) return java.util.Set.of();
        ChannelEntry e = CHANNELS.get(uuid);
        if (e == null) return java.util.Set.of();
        synchronized (e) {
            return new java.util.LinkedHashSet<>(e.active);
        }
    }

    /**
     * Parses NUL-separated ASCII channel identifiers from a raw
     * {@code minecraft:register} or {@code minecraft:unregister} byte payload
     * under strict byte, channel-count and string-length bounds.
     */
    public static java.util.List<String> parseRawChannels(byte[] raw) {
        if (raw == null || raw.length == 0) return java.util.List.of();
        var channels = parseBounded(raw, false);
        return channels == null ? java.util.List.of() : channels;
    }

    private static java.util.List<String> parseBounded(byte[] raw, boolean requireCompleteSet) {
        if (raw.length > MAX_RAW_BYTES) return null;
        int limit = raw.length;
        java.util.List<String> out = new java.util.ArrayList<>();
        int start = 0;
        int tokens = 0;
        for (int i = 0; i <= limit; i++) {
            if (i == limit || raw[i] == 0) {
                if (start == limit) break;
                if (++tokens > MAX_PER_PACKET) return null;
                int len = i - start;
                String norm = len > 0 && len <= MAX_CHANNEL_LEN
                        ? normalizeChannel(new String(raw, start, len, StandardCharsets.US_ASCII)) : null;
                if (norm != null) out.add(norm);
                else if (requireCompleteSet) return null;
                start = i + 1;
            }
        }
        return out;
    }

    /** Validates and normalizes a Minecraft channel identifier within {@link #MAX_CHANNEL_LEN}. */
    public static String normalizeChannel(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_CHANNEL_LEN) return null;
        if (raw.startsWith(":") || raw.endsWith(":")) return null;
        net.minecraft.util.Identifier id = net.minecraft.util.Identifier.tryParse(raw);
        if (id == null) return null;
        String norm = id.toString();
        return norm.length() <= MAX_CHANNEL_LEN ? norm : null;
    }

    private static void applyRegister(ChannelEntry e, java.util.Collection<String> channels) {
        int processed = 0;
        for (String raw : channels) {
            if (++processed > MAX_PER_PACKET) { e.overflow = true; break; }
            String norm = normalizeChannel(raw);
            if (norm == null) { e.overflow = true; continue; }
            if (e.declared.size() < MAX_CHANNELS && e.declared.add(norm)) e.snapshot = null;
            if (e.declared.contains(norm)) e.active.add(norm);
            else e.overflow = true;
        }
    }

    private static void applyUnregister(ChannelEntry e, java.util.Collection<String> channels) {
        int processed = 0;
        for (String raw : channels) {
            if (++processed > MAX_PER_PACKET) break;
            String norm = normalizeChannel(raw);
            if (norm != null) e.active.remove(norm);
        }
    }

    /** Returns +1 for register/c:register, -1 for unregister, 0 for any other payload. */
    private static int classifyChannelPayload(net.minecraft.network.packet.CustomPayload payload) {
        var pid = payload.getId();
        if (pid == null || pid.id() == null) return 0;
        String id = pid.id().toString();
        if (REGISTER_ID.equals(id) || COMMON_REGISTER_ID.equals(id)) return 1;
        if (UNREGISTER_ID.equals(id)) return -1;
        return 0;
    }

    private static java.util.List<String> extractPayloadChannels(net.minecraft.network.packet.CustomPayload payload) {
        var accessor = CHANNELS_ACCESSOR.computeIfAbsent(payload.getClass(), DeviceFingerprint::findChannelsMethod);
        if (accessor.isEmpty()) return null;
        try {
            Object val = accessor.get().invoke(payload);
            if (!(val instanceof Iterable<?> iterable)) return null;
            java.util.List<String> out = new java.util.ArrayList<>();
            int visited = 0, bytes = 0;
            for (Object item : iterable) {
                if (++visited > MAX_PER_PACKET) return null;
                if (!(item instanceof net.minecraft.util.Identifier || item instanceof String)) return null;
                if (item instanceof net.minecraft.util.Identifier id
                        && id.getNamespace().length() + 1 + id.getPath().length() > MAX_CHANNEL_LEN) return null;
                String value = item.toString();
                bytes += value.length() + (visited == 1 ? 0 : 1);
                if (value.length() > MAX_CHANNEL_LEN || bytes > MAX_RAW_BYTES) return null;
                String norm = normalizeChannel(value);
                if (norm == null) return null;
                out.add(norm);
            }
            return out;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static java.util.Optional<java.lang.reflect.Method> findChannelsMethod(Class<?> cls) {
        try {
            java.lang.reflect.Method m = cls.getMethod("channels");
            if (Iterable.class.isAssignableFrom(m.getReturnType())) {
                return java.util.Optional.of(m);
            }
        } catch (NoSuchMethodException ignored) {
        }
        return java.util.Optional.empty();
    }

    record ChannelSnapshot(int rawCount, String mods) {}
    private static final ChannelSnapshot NO_CHANNELS = new ChannelSnapshot(0, null);

    /** Count and content are from one socket snapshot. Never hash a truncated set. */
    static ChannelSnapshot snapshotChannels(UUID uuid) {
        ChannelEntry e = CHANNELS.get(uuid);
        if (e == null) return NO_CHANNELS;
        synchronized (e) {
            if (e.overflow) return new ChannelSnapshot(e.declared.size(), null);
            if (e.snapshot == null) {
                java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
                for (String ch : e.declared) if (!channelsAreBaseline(ch)) sorted.add(ch);
                e.snapshot = new ChannelSnapshot(e.declared.size(), joinBoundedChannels(sorted));
            }
            return e.snapshot;
        }
    }

    public static String channelsOf(ServerPlayerEntity player) {
        return player == null ? null : snapshotChannels(player.getUuid()).mods();
    }

    /** Merges raw declared channel strings with Fabric {@code getSendable()} identifiers. */
    static String formatChannels(java.util.Collection<String> declared,
                                 java.util.Collection<net.minecraft.util.Identifier> sendable) {
        java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
        addFilteredChannels(sorted, declared);
        if (sendable != null) {
            int visited = 0;
            for (net.minecraft.util.Identifier id : sendable) {
                if (++visited > MAX_CHANNELS || sorted.size() >= MAX_CHANNELS) break;
                if (id == null) continue;
                String norm = normalizeChannel(id.toString());
                if (norm == null || norm.startsWith("minecraft:")) continue;
                sorted.add(norm);
            }
        }
        return joinBoundedChannels(sorted);
    }

    /** Pure string overload of {@link #formatChannels}, for unit tests. */
    static String formatChannelsStrings(java.util.Collection<String> declared,
                                        java.util.Collection<String> sendable) {
        java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
        addFilteredChannels(sorted, declared);
        addFilteredChannels(sorted, sendable);
        return joinBoundedChannels(sorted);
    }

    private static void addFilteredChannels(java.util.Set<String> out, java.util.Collection<String> source) {
        if (source == null) return;
        int visited = 0;
        for (String raw : source) {
            if (++visited > MAX_CHANNELS || out.size() >= MAX_CHANNELS) break;
            String norm = normalizeChannel(raw);
            if (norm == null || norm.startsWith("minecraft:")) continue;
            out.add(norm);
        }
    }

    private static String joinBoundedChannels(java.util.TreeSet<String> sorted) {
        if (sorted.isEmpty()) return null;
        String joined = String.join(",", sorted);
        // A truncated prefix would turn many distinct packs into one supposedly exact match.
        return joined.length() > 4000 ? null : joined;
    }

    /** True when the channel list is only Fabric API's own channels — every Fabric client has those. */
    public static boolean channelsAreBaseline(String channels) {
        if (channels == null || channels.isEmpty()) return true;
        for (String c : channels.split(",")) {
            if (!c.startsWith("minecraft:") && !c.startsWith("fabric") && !c.startsWith("c:")) return false;
        }
        return true;
    }

    /** HMAC of the brand + client options only — the install profile without the network. */
    public static String computeProfile(ServerPlayerEntity player, Secrets secrets) {
        try {
            return secrets.deviceHmac("profile|" + describe(player));
        } catch (Exception e) {
            return null;
        }
    }

    /** Marks the parted session-profile format (see {@link #sessionProfile}). */
    static final String SESSION_PROFILE_PREFIX = "s3:";
    /** Everyday settings that may differ by default ({@code session.settingChangesAllowed}). */
    public static final int SESSION_CHANGES_ALLOWED = 1;

    /**
     * The client profile a resumable session is bound to, kept in parts (1.12.2).
     * The single HMAC of every option (1.12.0) broke the session whenever a
     * player turned their render distance down for lag, toggled the cape or
     * changed particles before relogging — the password again, for nothing.
     *
     * <p>Now the install itself — brand, language, main hand — must match
     * exactly, and of the everyday settings (render distance, skin parts,
     * particles, chat options) at most {@code session.settingChangesAllowed}
     * may differ. Each part is its own HMAC, so nothing readable is stored.
     *
     * <h2>And the launcher's UUID (1.13)</h2>
     * On a Russian cracked launcher "vanilla or fabric, ru_ru, right hand" is
     * the default, not a device: the IP was the only real secret. A launcher
     * that mints its own profile UUID (not the one derived from the name)
     * now puts it into the exact part too — a stranger with the same defaults
     * behind the same NAT also has to have the owner's launcher. Whether the
     * address is shared at all is judged separately ({@link AddressSightings}).
     */
    public static String sessionProfile(ServerPlayerEntity player, Secrets secrets) {
        try {
            String launcher = informativeClientUuid(player.getUuid(), preLoginOf(player.getUuid()));
            return sessionProfile(brandOf(player), optionsOf(player), launcher, m -> secrets.deviceHmac("session|" + m));
        } catch (Exception e) {
            return null;
        }
    }

    /** Pure: the parted profile from the brand and options, with {@code hmac} for each part. */
    static String sessionProfile(String brand, SyncedClientOptionsView v, java.util.function.UnaryOperator<String> hmac) {
        return sessionProfile(brand, v, null, hmac);
    }

    /** Pure, with the informative launcher UUID or null when the launcher sent none. */
    static String sessionProfile(String brand, SyncedClientOptionsView v, String launcherUuid,
                                 java.util.function.UnaryOperator<String> hmac) {
        return SESSION_PROFILE_PREFIX
                + hmac.apply("stable|" + brand + "|" + v.language() + "|" + v.mainArm()
                        + "|" + (launcherUuid == null ? "-" : launcherUuid.toLowerCase(Locale.ROOT))) + ":"
                + hmac.apply("view|" + v.viewDistance()) + ":"
                + hmac.apply("skin|" + v.playerModelParts()) + ":"
                + hmac.apply("particles|" + v.particleStatus()) + ":"
                + hmac.apply("chat|" + v.chatVisibility() + "|" + v.chatColorsEnabled() + "|" + v.filtersText()
                        + "|" + v.allowsServerListing());
    }

    /**
     * Whether a rejoin's profile resumes a stored session: the same install,
     * and no more than {@link #SESSION_CHANGES_ALLOWED} everyday settings
     * changed. A profile in any other format (a session saved before 1.13, or
     * none) never matches — the password is asked once.
     */
    public static boolean sessionProfileMatches(String stored, String now) {
        return sessionProfileMatches(stored, now, SESSION_CHANGES_ALLOWED);
    }

    /** As above with the configured number of everyday settings that may differ. */
    public static boolean sessionProfileMatches(String stored, String now, int changesAllowed) {
        if (stored == null || now == null) return false;
        if (!stored.startsWith(SESSION_PROFILE_PREFIX) || !now.startsWith(SESSION_PROFILE_PREFIX)) return false;
        String[] a = stored.substring(SESSION_PROFILE_PREFIX.length()).split(":", -1);
        String[] b = now.substring(SESSION_PROFILE_PREFIX.length()).split(":", -1);
        if (a.length != 5 || b.length != 5) return false;
        if (!sameDevice(a[0], b[0])) return false;
        int changed = 0;
        for (int i = 1; i < a.length; i++) {
            if (!sameDevice(a[i], b[i])) changed++;
        }
        return changed <= changesAllowed;
    }

    /**
     * Whether every everyday setting is still the game's default: chat on,
     * colours on, every skin part, right hand, no text filter, listed, all
     * particles (1.13). Such a profile is what every fresh install sends — on
     * a mobile network it matched strangers to each other, so the link score
     * gives it less weight ({@link AccountLinker}).
     */
    public static boolean commonProfile(ServerPlayerEntity player) {
        return everydayDefaults(optionsOf(player));
    }

    /** Pure form of {@link #commonProfile}. */
    static boolean everydayDefaults(SyncedClientOptionsView v) {
        return v != null && "FULL".equals(v.chatVisibility()) && v.chatColorsEnabled() && v.playerModelParts() == 0x7F
                && "RIGHT".equals(v.mainArm()) && !v.filtersText() && v.allowsServerListing()
                && "ALL".equals(v.particleStatus());
    }

    /** Pure form of {@link #sessionProfile(ServerPlayerEntity, Secrets)} using claimed brand/pre-login state for {@code uuid}. */
    static String sessionProfile(UUID uuid, SyncedClientOptionsView view, Secrets secrets) {
        if (uuid == null || view == null || secrets == null) return null;
        String launcher = informativeClientUuid(uuid, preLoginOf(uuid));
        return sessionProfile(brandOf(uuid), view, launcher, m -> secrets.deviceHmac("session|" + m));
    }

    /** Computes and caches the player's device hash. Call on join (server thread). */
    public static String record(ServerPlayerEntity player, Secrets secrets) {
        String hash = compute(player, secrets);
        if (hash != null) HASHES.put(player.getUuid(), hash);
        return hash;
    }

    /** Pure form of {@link #record(ServerPlayerEntity, Secrets)} using claimed brand state for {@code uuid}. */
    static String record(UUID uuid, SyncedClientOptionsView view, String subnet, Secrets secrets) {
        if (uuid == null || view == null || subnet == null || secrets == null) return null;
        String hash = secrets.deviceHmac(describe(brandOf(uuid), view) + "|" + subnet);
        if (hash != null) HASHES.put(uuid, hash);
        return hash;
    }

    public static String cached(UUID uuid) {
        return HASHES.get(uuid);
    }

    public static void forget(UUID uuid) {
        HASHES.remove(uuid);
        BRANDS.remove(uuid);
        PRELOGIN.remove(uuid);
        CHANNELS.remove(uuid);
    }

    /** The composite fingerprint string (pre-hash), for audit logs. */
    public static String describe(ServerPlayerEntity player) {
        return describe(brandOf(player), optionsOf(player));
    }

    static String describe(String brand, SyncedClientOptionsView view) {
        StringBuilder sb = new StringBuilder();
        sb.append(brand == null || brand.isBlank() ? "unknown" : brand.toLowerCase(Locale.ROOT));
        sb.append('|').append(view.language())
          .append('|').append(view.viewDistance())
          .append('|').append(view.chatVisibility())
          .append('|').append(view.chatColorsEnabled())
          .append('|').append(view.playerModelParts())
          .append('|').append(view.mainArm())
          .append('|').append(view.filtersText())
          .append('|').append(view.allowsServerListing())
          .append('|').append(view.particleStatus());
        return sb.toString();
    }

    /** HMAC-SHA256(brand + client options + /24 subnet). Null if anything is missing. */
    public static String compute(ServerPlayerEntity player, Secrets secrets) {
        try {
            String subnet = subnetOf(player);
            if (subnet == null) return null;
            String material = describe(player) + "|" + subnet;
            return secrets.deviceHmac(material);
        } catch (Exception e) {
            BastionAuth.LOGGER.warn("DeviceFingerprint failed for {}: {}",
                    player.getGameProfile().name(), e.toString());
            return null;
        }
    }

    // ------------------------------------------------------------------ parts

    /** The client brand string ("vanilla" for an untouched client), as
     *  captured from the brand plugin message. */
    public static String brandOf(ServerPlayerEntity player) {
        return player == null ? "unknown" : brandOf(player.getUuid());
    }

    /** The client brand string claimed for an online uuid, or {@code "unknown"}. */
    public static String brandOf(UUID uuid) {
        String brand = uuid == null ? null : BRANDS.get(uuid);
        if (brand == null || brand.isBlank()) return "unknown";
        return brand.toLowerCase(Locale.ROOT);
    }

    /** The /24 (IPv4) or /64 (IPv6) subnet of the player's address. */
    public static String subnetOf(ServerPlayerEntity player) {
        try {
            SocketAddress address = player.networkHandler.getConnectionAddress();
            if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return subnetOf(inet.getAddress().getHostAddress());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Pure subnet derivation, for tests and audit lines. */
    public static String subnetOf(String ip) {
        if (ip == null || ip.equals("unknown")) return null;
        if (ip.contains(":")) {
            // IPv6: /64 prefix
            int cut = ip.indexOf("::") >= 0 ? indexOf64(ip) : -1;
            String[] parts = ip.split(":");
            if (parts.length >= 4) return parts[0] + ":" + parts[1] + ":" + parts[2] + ":" + parts[3] + "::/64";
            return ip + "/128";
        }
        // IPv4: /24
        String[] oct = ip.split("\\.");
        if (oct.length == 4) return oct[0] + "." + oct[1] + "." + oct[2] + ".0/24";
        return ip + "/32";
    }

    private static int indexOf64(String ip) {
        return ip.indexOf("::");
    }

    /** Accessor view over the vanilla SyncedClientOptions record. */
    public record SyncedClientOptionsView(
            String language, int viewDistance, String chatVisibility, boolean chatColorsEnabled,
            int playerModelParts, String mainArm, boolean filtersText, boolean allowsServerListing,
            String particleStatus) {}

    private static SyncedClientOptionsView optionsOf(ServerPlayerEntity player) {
        try {
            var o = player.getClientOptions();
            return new SyncedClientOptionsView(
                    o.language(), o.viewDistance(),
                    String.valueOf(o.chatVisibility()), o.chatColorsEnabled(),
                    o.playerModelParts(), String.valueOf(o.mainArm()),
                    o.filtersText(), o.allowsServerListing(),
                    String.valueOf(o.particleStatus()));
        } catch (Exception e) {
            return new SyncedClientOptionsView("?", -1, "?", false, -1, "?", false, false, "?");
        }
    }

    /** Constant-time comparison helper for two hashes. */
    public static boolean sameDevice(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
