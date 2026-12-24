package dev.bastionac.core;

import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;

/**
 * Per-connection audit of plugin channels announced via raw
 * {@code minecraft:register}, {@code minecraft:unregister} and
 * {@code c:register} payloads across both Configuration and Play phases.
 *
 * <p>Keyed weakly by the underlying connection object (the same object lives
 * across configuration and play, and disappears automatically on disconnect).
 * Both the currently active set and the monotonic declared set (which retains
 * channels even if the client later sends {@code minecraft:unregister}) are
 * tracked under strict count and length bounds to prevent memory or CPU DoS.
 */
public final class ChannelLedger {

    public static final int MAX_CHANNELS = 256;
    public static final int MAX_CHANNEL_LEN = 128;
    public static final int MAX_RAW_BYTES = 32_768;
    public static final int MAX_PER_PACKET = 256;

    private static final String REGISTER_ID = "minecraft:register";
    private static final String UNREGISTER_ID = "minecraft:unregister";
    private static final String COMMON_REGISTER_ID = "c:register";

    private static final class Entry {
        final LinkedHashSet<String> declared = new LinkedHashSet<>();
        final LinkedHashSet<String> active = new LinkedHashSet<>();
    }

    private static final Map<Object, Entry> ENTRIES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final ClassValue<Optional<Method>> CHANNELS_ACCESSOR = new ClassValue<>() {
        @Override protected Optional<Method> computeValue(Class<?> type) { return findChannelsMethod(type); }
    };

    public static void forget(Object connection) {
        if (connection != null) ENTRIES.remove(connection);
    }

    public static void shutdown() {
        ENTRIES.clear();
    }

    private ChannelLedger() {}

    /**
     * Inspects a decoded {@link CustomPayload} before Fabric Networking API
     * consumes and cancels it, recording any {@code minecraft:register},
     * {@code minecraft:unregister} or {@code c:register} channels.
     */
    public static void notePayload(Object connection, CustomPayload payload) {
        if (connection == null || payload == null) return;
        CustomPayload.Id<?> pid = payload.getId();
        if (pid == null || pid.id() == null) return;
        String id = pid.id().toString();
        boolean register = REGISTER_ID.equals(id) || COMMON_REGISTER_ID.equals(id);
        boolean unregister = !register && UNREGISTER_ID.equals(id);
        if (!register && !unregister) return;
        List<String> channels = extractChannels(payload);
        if (channels.isEmpty()) return;
        if (register) {
            noteRegister(connection, channels);
        } else {
            noteUnregister(connection, channels);
        }
    }

    /** Records channels from a raw NUL-separated {@code minecraft:register} payload. */
    public static void noteRawRegister(Object connection, byte[] raw) {
        if (connection == null || raw == null || raw.length == 0) return;
        noteRegister(connection, parseRawChannels(raw));
    }

    /** Records channel removals from a raw NUL-separated {@code minecraft:unregister} payload. */
    public static void noteRawUnregister(Object connection, byte[] raw) {
        if (connection == null || raw == null || raw.length == 0) return;
        noteUnregister(connection, parseRawChannels(raw));
    }

    /** Records registered channels for a connection, enforcing per-connection bounds. */
    public static void noteRegister(Object connection, Collection<String> channels) {
        if (connection == null || channels == null || channels.isEmpty()) return;
        synchronized (ENTRIES) {
            Entry e = ENTRIES.computeIfAbsent(connection, k -> new Entry());
            int processed = 0;
            for (String raw : channels) {
                if (++processed > MAX_PER_PACKET) break;
                String norm = normalizeChannel(raw);
                if (norm == null) continue;
                if (e.declared.size() < MAX_CHANNELS) e.declared.add(norm);
                if (e.active.size() < MAX_CHANNELS || e.active.contains(norm)) e.active.add(norm);
            }
        }
    }

    /** Removes unregistered channels from the active set while retaining the monotonic declared set. */
    public static void noteUnregister(Object connection, Collection<String> channels) {
        if (connection == null || channels == null || channels.isEmpty()) return;
        synchronized (ENTRIES) {
            Entry e = ENTRIES.get(connection);
            if (e == null) return;
            int processed = 0;
            for (String raw : channels) {
                if (++processed > MAX_PER_PACKET) break;
                String norm = normalizeChannel(raw);
                if (norm != null) e.active.remove(norm);
            }
        }
    }

    /** Monotonic set of all valid channels registered on this connection so far (copy). */
    public static Set<String> declared(Object connection) {
        if (connection == null) return Set.of();
        synchronized (ENTRIES) {
            Entry e = ENTRIES.get(connection);
            return e == null ? Set.of() : new LinkedHashSet<>(e.declared);
        }
    }

    /** Currently active (registered and not subsequently unregistered) channels on this connection (copy). */
    public static Set<String> active(Object connection) {
        if (connection == null) return Set.of();
        synchronized (ENTRIES) {
            Entry e = ENTRIES.get(connection);
            return e == null ? Set.of() : new LinkedHashSet<>(e.active);
        }
    }

    /**
     * Merges raw declared channels for {@code connection} with Fabric's
     * {@code getSendable()} identifiers into a sorted set.
     */
    public static Set<String> merged(Object connection, Collection<Identifier> sendable, boolean stripMinecraft) {
        TreeSet<String> out = new TreeSet<>();
        addFiltered(out, declared(connection), stripMinecraft);
        if (sendable != null) {
            int processed = 0;
            for (Identifier id : sendable) {
                if (++processed > MAX_CHANNELS || out.size() >= MAX_CHANNELS) break;
                if (id == null) continue;
                String norm = normalizeChannel(id.toString());
                if (norm == null) continue;
                if (stripMinecraft && norm.startsWith("minecraft:")) continue;
                out.add(norm);
            }
        }
        return out;
    }

    /** Pure string overload of {@link #merged(Object, Collection, boolean)}. */
    public static Set<String> mergedStrings(Object connection, Collection<String> sendable, boolean stripMinecraft) {
        TreeSet<String> out = new TreeSet<>();
        addFiltered(out, declared(connection), stripMinecraft);
        if (sendable != null) {
            addFiltered(out, sendable, stripMinecraft);
        }
        return out;
    }

    private static void addFiltered(Set<String> out, Collection<String> source, boolean stripMinecraft) {
        int processed = 0;
        for (String raw : source) {
            if (++processed > MAX_CHANNELS || out.size() >= MAX_CHANNELS) break;
            String norm = normalizeChannel(raw);
            if (norm == null) continue;
            if (stripMinecraft && norm.startsWith("minecraft:")) continue;
            out.add(norm);
        }
    }

    /**
     * Parses NUL-separated ASCII channel identifiers from a raw
     * {@code minecraft:register} or {@code minecraft:unregister} byte payload
     * under strict byte, channel-count and string-length bounds.
     */
    public static List<String> parseRawChannels(byte[] raw) {
        if (raw == null || raw.length == 0) return List.of();
        int limit = Math.min(raw.length, MAX_RAW_BYTES);
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= limit && out.size() < MAX_PER_PACKET; i++) {
            if (i == limit && raw.length > limit) break; // never turn a truncated prefix into a channel
            if (i == limit || raw[i] == 0) {
                int len = i - start;
                if (len > 0 && len <= MAX_CHANNEL_LEN) {
                    String token = new String(raw, start, len, StandardCharsets.US_ASCII);
                    String norm = normalizeChannel(token);
                    if (norm != null) out.add(norm);
                }
                start = i + 1;
            }
        }
        return out;
    }

    /** Validates and normalizes a Minecraft channel identifier within {@link #MAX_CHANNEL_LEN}. */
    public static String normalizeChannel(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_CHANNEL_LEN) return null;
        Identifier id = Identifier.tryParse(raw);
        if (id == null) return null;
        String norm = id.toString();
        return norm.length() <= MAX_CHANNEL_LEN ? norm : null;
    }

    private static List<String> extractChannels(CustomPayload payload) {
        Optional<Method> accessor = CHANNELS_ACCESSOR.get(payload.getClass());
        if (accessor.isEmpty()) return List.of();
        try {
            Object val = accessor.get().invoke(payload);
            if (!(val instanceof Iterable<?> iterable)) return List.of();
            List<String> out = new ArrayList<>();
            int processed = 0;
            for (Object item : iterable) {
                if (++processed > MAX_PER_PACKET) break;
                if (item == null) continue;
                String norm = normalizeChannel(item.toString());
                if (norm != null) out.add(norm);
            }
            return out;
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private static Optional<Method> findChannelsMethod(Class<?> cls) {
        try {
            Method m = cls.getMethod("channels");
            if (Iterable.class.isAssignableFrom(m.getReturnType())) {
                return Optional.of(m);
            }
        } catch (NoSuchMethodException ignored) {
        }
        return Optional.empty();
    }
}
