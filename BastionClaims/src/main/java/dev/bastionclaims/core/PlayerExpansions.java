package dev.bastionclaims.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.bastionclaims.BastionClaims;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-player purchased claim block-limit expansions, persisted atomically to
 * {@code config/bastionclaims/expansions.json}. Writes synchronously on every
 * purchase so a crash right after taking payment never forgets the blocks.
 */
public final class PlayerExpansions {

    public static final class Entry {
        public String name = "";
        public int packs;
        public long bonusBlocks;
        public long spentKopecks;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Entry>>() {}.getType();

    private static final Map<UUID, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static volatile Path file;
    private static volatile boolean readFailed;

    public static boolean isReadFailed() {
        return readFailed;
    }

    public static synchronized void detach() {
        ENTRIES.clear();
        readFailed = false;
        file = null;
    }

    public static synchronized void init(Path configDir) {
        ENTRIES.clear();
        readFailed = false;
        if (configDir == null) {
            file = null;
            return;
        }
        try {
            Files.createDirectories(configDir);
        } catch (IOException e) {
            readFailed = true;
            BastionClaims.LOGGER.error("Не удалось создать папку настроек для expansions.json", e);
            return;
        }
        file = configDir.resolve("expansions.json");
        if (!Files.exists(file)) return;

        try {
            loadFrom(file);
            keepGoodCopy(file);
            BastionClaims.LOGGER.info("Игроков с загруженными расширениями приватов — {}", ENTRIES.size());
        } catch (Exception primaryFailure) {
            ENTRIES.clear();
            Path broken = preserveBrokenPrimary(file);
            Path backup = file.resolveSibling("expansions.json.bak");
            if (Files.isRegularFile(backup)) {
                try {
                    loadFrom(backup);
                    BastionClaims.LOGGER.warn(
                            "Не удалось прочитать expansions.json. Восстановлено записей — {}, из файла {}. Копия повреждённого файла — {}.",
                            ENTRIES.size(), backup.getFileName(), broken != null ? broken.getFileName() : "?");
                    return;
                } catch (Exception backupFailure) {
                    ENTRIES.clear();
                    readFailed = true;
                    BastionClaims.LOGGER.error(
                            "Не удалось прочитать expansions.json и expansions.json.bak. Запись и продажа расширений приостановлены.",
                            backupFailure);
                    return;
                }
            }
            readFailed = true;
            BastionClaims.LOGGER.error(
                    "expansions.json is unreadable and no expansions.json.bak exists; refusing writes/sales until fixed. Копия повреждённого файла — {}",
                    broken != null ? broken.getFileName() : "?", primaryFailure);
        }
    }

    private static void loadFrom(Path source) throws IOException {
        String json = Files.readString(source, StandardCharsets.UTF_8);
        Map<String, Entry> loaded = GSON.fromJson(json, MAP_TYPE);
        if (loaded == null) {
            throw new IOException(source.getFileName() + " должен содержать объект с данными расширений");
        }
        for (Map.Entry<String, Entry> e : loaded.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            UUID id;
            try {
                id = UUID.fromString(e.getKey());
            } catch (IllegalArgumentException badUuid) {
                throw new IOException("Некорректный идентификатор игрока в файле " + source.getFileName() + ": " + e.getKey(), badUuid);
            }
            Entry val = e.getValue();
            Entry clean = new Entry();
            clean.name = val.name == null ? "" : val.name;
            clean.packs = Math.max(0, val.packs);
            clean.bonusBlocks = Math.max(0L, val.bonusBlocks);
            clean.spentKopecks = Math.max(0L, val.spentKopecks);
            if (clean.bonusBlocks > 0 || clean.packs > 0) {
                ENTRIES.put(id, clean);
            }
        }
    }

    private static Path preserveBrokenPrimary(Path primary) {
        Path broken = primary.resolveSibling(primary.getFileName() + ".broken-" + System.currentTimeMillis());
        try {
            Files.copy(primary, broken, StandardCopyOption.REPLACE_EXISTING);
            return broken;
        } catch (IOException e) {
            BastionClaims.LOGGER.error("Не удалось сохранить повреждённый файл expansions.json", e);
            return null;
        }
    }

    private static void keepGoodCopy(Path target) {
        try {
            Files.copy(target, target.resolveSibling("expansions.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            BastionClaims.LOGGER.warn("Не удалось обновить expansions.json.bak. Причина — {}", e.toString());
        }
    }

    public static long bonusBlocks(UUID playerId) {
        if (playerId == null) return 0L;
        Entry e = ENTRIES.get(playerId);
        return e == null ? 0L : Math.max(0L, e.bonusBlocks);
    }

    public static int packsOf(UUID playerId) {
        if (playerId == null) return 0;
        Entry e = ENTRIES.get(playerId);
        return e == null ? 0 : Math.max(0, e.packs);
    }

    public static synchronized void grant(UUID playerId, String playerName, long addBlocks, long paidKopecks) {
        if (playerId == null || addBlocks <= 0 || readFailed) return;
        Entry e = ENTRIES.computeIfAbsent(playerId, id -> new Entry());
        if (playerName != null && !playerName.isBlank()) e.name = playerName;
        e.packs = e.packs >= Integer.MAX_VALUE ? Integer.MAX_VALUE : e.packs + 1;
        e.bonusBlocks = e.bonusBlocks > Long.MAX_VALUE - addBlocks ? Long.MAX_VALUE : e.bonusBlocks + addBlocks;
        if (paidKopecks > 0) {
            e.spentKopecks = e.spentKopecks > Long.MAX_VALUE - paidKopecks ? Long.MAX_VALUE : e.spentKopecks + paidKopecks;
        }
        saveNow();
    }

    public static synchronized void saveNow() {
        Path target = file;
        if (target == null || readFailed) return;
        Map<String, Entry> snapshot = new LinkedHashMap<>();
        ENTRIES.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(en -> snapshot.put(en.getKey().toString(), en.getValue()));
        String json = GSON.toJson(snapshot) + System.lineSeparator();
        writeAtomically(json, target);
    }

    private static void writeAtomically(String json, Path target) {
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
            BastionClaims.LOGGER.error("Не удалось записать expansions.json", e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private PlayerExpansions() {}
}
