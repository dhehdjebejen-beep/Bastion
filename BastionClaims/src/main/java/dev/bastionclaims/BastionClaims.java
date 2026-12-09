package dev.bastionclaims;

import dev.bastionclaims.command.ClaimAdminCommands;
import dev.bastionclaims.command.ClaimCommands;
import dev.bastionclaims.command.WorldEditCommands;
import dev.bastionclaims.config.ClaimConfig;
import dev.bastionclaims.core.ClaimEvents;
import dev.bastionclaims.core.ClaimManager;
import dev.bastionclaims.core.ProtectionService;
import dev.bastionclaims.core.WorldEdit;
import dev.bastionclaims.util.Lang;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Entry point (dedicated servers). Loads config + claims, wires protection and
 * wand events, and registers the {@code /claim} and {@code /claims} commands.
 */
public final class BastionClaims implements DedicatedServerModInitializer {

    public static final String MOD_ID = "bastionclaims";
    public static final Logger LOGGER = LoggerFactory.getLogger("BastionClaims");

    private static volatile ClaimConfig config;
    private static volatile Path configFile;

    public static ClaimConfig config() {
        return config;
    }

    /** Reloads config.json in place (used by {@code /claims reload}). */
    public static void reloadConfig() throws IOException {
        if (configFile == null) return;
        config = ClaimConfig.loadOrCreate(configFile, w -> LOGGER.warn("{}", w));
        applyLanguage();
    }

    /** Switches to the configured language; a language that does not exist leaves the current one. */
    private static void applyLanguage() {
        if (!Lang.use(config.language, w -> LOGGER.warn("{}", w))) config.language = Lang.code();
    }

    /**
     * Switches the language live and writes it to config.json. Returns false
     * when there is no such language.
     */
    public static boolean setLanguage(String code) throws IOException {
        if (!Lang.use(code, w -> LOGGER.warn("{}", w))) return false;
        config.language = Lang.code();
        if (configFile != null) config.save(configFile);
        return true;
    }

    @Override
    public void onInitializeServer() {
        LOGGER.info("BastionClaims loading...");

        // The language comes first: command argument names are translated
        // when the commands are registered, before the server starts.
        Path langDir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
        Lang.setDir(langDir);
        Lang.use(ClaimConfig.peekLanguage(langDir.resolve("config.json")), w -> LOGGER.warn("{}", w));

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            try {
                Path dir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
                Files.createDirectories(dir);
                configFile = dir.resolve("config.json");
                config = ClaimConfig.loadOrCreate(configFile, w -> LOGGER.warn("{}", w));
                applyLanguage();
                ClaimManager.init(dir);
                dev.bastionclaims.core.PlayerExpansions.init(dir);
                LOGGER.info("BastionClaims ready ({} claim(s), {} tier(s))",
                        ClaimManager.all().size(), config.progression.tiers.size());
            } catch (Exception e) {
                // Claims is a protection boundary. Continuing with an empty or
                // unverified registry would expose every claimed block to grief.
                LOGGER.error("BastionClaims initialisation failed; refusing to start without verified claim data", e);
                throw new IllegalStateException("BastionClaims could not load verified protection data", e);
            }
        });

        ClaimEvents.register();
        // Fires frozen on spawn and in claims before the fire fix go out once their chunk loads.
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents.CHUNK_LOAD.register(
                dev.bastionclaims.core.StaleFireSweep::onChunkLoad);
        ServerTickEvents.END_SERVER_TICK.register(dev.bastionclaims.core.StaleFireSweep::tick);
        // A copper golem belongs to the claim it was built in. See ProtectionService#adoptGolem.
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents.ENTITY_LOAD.register(
                (entity, world) -> dev.bastionclaims.core.ProtectionService.adoptGolem(entity));

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            ClaimCommands.register(dispatcher);
            ClaimAdminCommands.register(dispatcher);
            WorldEditCommands.register(dispatcher);
        });

        // WorldEdit operations are spread over ticks instead of freezing the
        // server for one huge write.
        ServerTickEvents.END_SERVER_TICK.register(WorldEdit::tick);

        // Border crossings and the owner's outline particles.
        ServerTickEvents.END_SERVER_TICK.register(new ServerTickEvents.EndTick() {
            private long tick;

            @Override
            public void onEndTick(net.minecraft.server.MinecraftServer server) {
                dev.bastionclaims.core.ClaimPresence.tick(server, ++tick);
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                WorldEdit.markOnline(handler.getPlayer().getUuid()));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            java.util.UUID id = handler.getPlayer().getUuid();
            ProtectionService.forget(id);
            dev.bastionclaims.core.ClaimPresence.forget(id);
            dev.bastionclaims.core.ClaimEvents.forgetTrace(id);
            dev.bastionclaims.wand.ClaimWand.forget(id);
            // The selection, clipboard and undo history deliberately survive a
            // reconnect — losing a selection because the client dropped was one
            // of the most annoying things about the old behaviour. They are
            // released on a timer instead (worldEditSessionKeepMinutes); an undo
            // stack is tens of megabytes and used to be held forever.
            WorldEdit.markOffline(id);
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ClaimManager.attach(server);
            ClaimManager.repairOrphanMembers();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ClaimManager.saveNow();
            dev.bastionclaims.core.PlayerExpansions.saveNow();
        });

        LOGGER.info("BastionClaims loaded");
    }
}
