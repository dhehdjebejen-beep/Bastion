package dev.bastionauth.core;

import dev.bastionauth.db.Database.Handover;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Server-thread window of authenticated departures. No player or connection references. */
final class SessionHandovers {
    private record Departure(long at, String ip, String subnet, boolean banned) {}
    private final LinkedHashMap<String, Departure> recent = new LinkedHashMap<>();

    void prune(long now) {
        recent.values().removeIf(d -> now - d.at > 180_000 || d.at > now);
    }

    void leave(String uuid, String ip, String subnet, boolean banned, long now) {
        if (ip == null) return;
        recent.remove(uuid);
        if (recent.size() >= 256) recent.pollFirstEntry();
        recent.put(uuid, new Departure(now, ip, subnet, banned));
    }

    List<Handover> join(String uuid, String ip, String subnet, Set<String> banned, long now) {
        recent.remove(uuid);
        prune(now);
        if (ip == null) return List.of();
        List<Handover> events = new ArrayList<>();
        recent.forEach((id, d) -> {
            long gap = now - d.at;
            if (gap >= 10_000) events.add(new Handover(now, id, uuid, (int) (gap / 1000),
                    ip.equals(d.ip), subnet != null && subnet.equals(d.subnet), d.banned || banned.contains(id)));
        });
        return List.copyOf(events);
    }
}
