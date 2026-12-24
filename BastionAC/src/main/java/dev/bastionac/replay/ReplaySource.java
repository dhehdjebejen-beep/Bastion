package dev.bastionac.replay;

import dev.bastionac.argus.CaseFile;
import dev.bastionac.telemetry.TelemetryReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Capture mutable case fields on the server thread. All filesystem work runs on the reader thread. */
record ReplaySource(String file, String uuid, List<String> files, long from, long to) {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    static ReplaySource file(String file) {
        return new ReplaySource(file, "", List.of(), Long.MIN_VALUE, Long.MAX_VALUE);
    }

    static ReplaySource incident(CaseFile c) {
        long begin = c.windowFrom > 0 ? c.windowFrom : c.openedAt;
        long end = c.windowTo > 0 ? c.windowTo : Math.max(begin, c.lastSignalAt);
        return new ReplaySource(null, c.uuid, List.copyOf(c.sessionFiles), begin > 0 ? begin - 15_000 : Long.MIN_VALUE,
                end > 0 ? end + 15_000 : Long.MAX_VALUE);
    }

    private static long start(Path path) {
        String name = path.getFileName().toString();
        int i = name.lastIndexOf("__") + 2;
        if (i < 2) return 0;
        try {
            return LocalDateTime.parse(name.substring(i, i + 15), STAMP).atZone(ZoneId.systemDefault())
                    .toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            return 0; // Also accept archived sessions whose filenames have been changed.
        }
    }

    private boolean candidate(Path path) {
        String name = path.getFileName().toString();
        if (!name.endsWith(".btl.gz") || !Files.isRegularFile(path)) return false;
        if (file != null) return name.equals(file);
        return files.contains(name) || name.startsWith(uuid + "__") && start(path) <= to;
    }

    ReplaySequence read(Path root) throws IOException {
        Path base = root.toRealPath();
        List<Path> candidates;
        try (Stream<Path> paths = Files.walk(base, 2)) {
            candidates = paths.filter(this::candidate).sorted(Comparator.comparingLong(ReplaySource::start).reversed()).toList();
        }
        IOException failure = new IOException("No matching session in replay window");
        var recordings = new ArrayList<ReplayTimeline>();
        boolean foundPrefix = false;
        for (Path path : candidates) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Replay cancelled");
            // Only the last connection before the window can extend into it.
            // Keep explicitly listed archives even if their file dates changed.
            if (foundPrefix && start(path) > 0 && !files.contains(path.getFileName().toString())) continue;
            try {
                Path real = path.toRealPath();
                if (!real.startsWith(base)) continue;
                var data = TelemetryReader.read(real);
                if (file == null && !data.uuid.isBlank() && !data.uuid.equalsIgnoreCase(uuid)) continue;
                if (data.clockHistoryAvailable && data.startMs <= from && start(path) > 0) foundPrefix = true;
                if (data.lastT < from || data.firstT > to) continue;
                recordings.add(new ReplayTimeline(data, from, to));
                if (file != null) break;
            } catch (IOException | IllegalArgumentException e) {
                failure = new IOException("Could not read " + path.getFileName(), e);
            }
        }
        if (recordings.isEmpty()) throw failure;
        return new ReplaySequence(recordings);
    }
}
