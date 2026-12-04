package com.craftive.speciessmp;

// CRAFTIVE_TEXTURE: minecraft:item/nether_star

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.passive.CatEntity;
import net.minecraft.entity.passive.PolarBearEntity;
import net.minecraft.entity.passive.TurtleEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleS2CPacket;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.Heightmap;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Species SMP - Model & Cinematic Upgrade (server-side Fabric port)
 *
 * IMPORTANT HONEST NOTE (read this, it is part of the deliverable):
 * The prompt asks for Blockbench 3D models, a true cinematic third-person camera and a
 * completely hidden HUD. Those three things are CLIENT-SIDE features. A Paper plugin or a
 * server-side Fabric mod can never ship a real custom model or hide the vanilla HUD, because
 * the client only renders what it already has. This mod therefore implements the best
 * *working* server-side alternative:
 *
 *   - "Species models" are real vanilla mobs (polar bear / turtle / enderman / cat) spawned
 *     NoAI, silent, invulnerable and animated by the server (position, yaw, particle trails).
 *     They are fully 3D, textured, animated (vanilla cat tail + ears, turtle shell, polar bear
 *     ears and tail) and they look correct from every angle and in multiplayer.
 *   - The "cinematic camera" is the vanilla spectator camera: the player is switched to
 *     SPECTATOR (which hides hotbar / health / hunger / interaction HUD), and the server
 *     teleports them along a scripted camera path every tick (dolly, pan, zoom, orbit).
 *   - "Dark void" + fades are done with the vanilla Darkness effect, particle bursts and
 *     titles/subtitles/action bar text sent as vanilla packets.
 *   - Music is played from the vanilla sound engine (no resource pack needed, so nothing can
 *     break on a vanilla client). If a real client mod were installed later, the same
 *     Cinematic timeline can be swapped for real camera + models without touching gameplay.
 *
 * Everything else from the prompt IS implemented for real: first-join-only rule, UUID
 * persistence across restarts, replay on disconnect, admin preview that never mutates state,
 * locked player, full cleanup and state restore, permission fix for operators, configurable
 * species data (passives / actives / weaknesses / colours / timings) stored in one place.
 */
public class SpeciesSmpMod implements ModInitializer {

    public static final String MOD_ID = "speciessmp";

    /** All admin commands require permission level 2 (every vanilla operator passes this). */
    private static final java.util.function.Predicate<ServerCommandSource> ADMIN =
            CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK);

    /** Species catalogue - single source of truth for colours, passives, actives, weaknesses. */
    public static final Map<String, SpeciesDef> SPECIES = new HashMap<>();
    public static final List<String> SPECIES_LIST = new ArrayList<>();

    /** Currently running cinematics, keyed by player UUID. */
    private static final Map<UUID, Cinematic> ACTIVE = new ConcurrentHashMap<>();

    /** Players waiting for their first-join intro (countdown in ticks, so the world is ready). */
    private static final Map<UUID, Integer> PENDING = new ConcurrentHashMap<>();

    /** Simple /species ability cooldowns (uuid -> epoch millis when ready again). */
    private static final Map<UUID, Long> ABILITY_COOLDOWN = new ConcurrentHashMap<>();

    private static int passiveTimer = 0;

    /** The running server (player.getServer() no longer exists in 1.21.11). */
    private static MinecraftServer serverRef;

    // ------------------------------------------------------------------------------------
    // Bootstrap
    // ------------------------------------------------------------------------------------

    @Override
    public void onInitialize() {
        registerSpecies();

        ServerLifecycleEvents.SERVER_STARTING.register(s -> serverRef = s);
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> serverRef = null);

        // ---------------- Feature 1: persistence ----------------
        DataStore.load();

        // ---------------- Feature 2: join / leave handling ----------------
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity player = handler.getPlayer();
            UUID id = player.getUuid();

            String species = DataStore.getSpecies(id);
            // Unassigned players NEVER get a random species and NEVER get the intro.
            if (species == null || !SPECIES.containsKey(species)) {
                return;
            }
            if (DataStore.hasCompletedIntro(id)) {
                return;
            }
            // Small delay so the client finished loading the world before we hijack the camera.
            PENDING.put(id, 40);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.getPlayer().getUuid();
            PENDING.remove(id);
            Cinematic running = ACTIVE.remove(id);
            if (running != null) {
                // Player left mid-cinematic -> clean up, DO NOT mark as completed, so it replays.
                running.abort();
            }
        });

        // ---------------- Feature 3: tickers ----------------
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            tickPendingIntros(server);
            tickCinematics();
            tickPassives(server);
        });

        // ---------------- Commands ----------------
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("species")
                        // ---- /species info ----
                        .then(CommandManager.literal("info")
                                .executes(ctx -> {
                                    ServerCommandSource src = ctx.getSource();
                                    if (!(src.getEntity() instanceof ServerPlayerEntity player)) {
                                        src.sendError(Text.literal("Players only."));
                                        return 0;
                                    }
                                    String id = DataStore.getSpecies(player.getUuid());
                                    if (id == null) {
                                        src.sendFeedback(() -> Text.literal("You have no species assigned.")
                                                .formatted(Formatting.RED), false);
                                        return 1;
                                    }
                                    SpeciesDef def = SPECIES.get(id);
                                    if (def == null) {
                                        src.sendFeedback(() -> Text.literal("Unknown species: " + id)
                                                .formatted(Formatting.RED), false);
                                        return 1;
                                    }
                                    src.sendFeedback(() -> Text.literal("--==").formatted(Formatting.DARK_GRAY)
                                            .append(Text.literal(" Species ").formatted(Formatting.WHITE))
                                            .append(Text.literal("==--").formatted(Formatting.DARK_GRAY)), false);
                                    src.sendFeedback(() -> Text.literal("Species: ").formatted(Formatting.GRAY)
                                            .append(Text.literal(def.name).formatted(def.color)), false);
                                    src.sendFeedback(() -> Text.literal("Passive: ").formatted(Formatting.GRAY)
                                            .append(Text.literal(def.passive).formatted(Formatting.WHITE)), false);
                                    src.sendFeedback(() -> Text.literal("Active: ").formatted(Formatting.GRAY)
                                            .append(Text.literal(def.active).formatted(Formatting.WHITE)), false);
                                    src.sendFeedback(() -> Text.literal("Weakness: ").formatted(Formatting.GRAY)
                                            .append(Text.literal(def.weakness).formatted(Formatting.WHITE)), false);
                                    return 1;
                                }))

                        // ---- /species ability ----
                        .then(CommandManager.literal("ability")
                                .executes(ctx -> {
                                    ServerCommandSource src = ctx.getSource();
                                    if (!(src.getEntity() instanceof ServerPlayerEntity player)) {
                                        src.sendError(Text.literal("Players only."));
                                        return 0;
                                    }
                                    return useAbility(player, src);
                                }))

                        // ---- /species assign <player> <species> ----
                        .then(CommandManager.literal("assign")
                                .requires(ADMIN)
                                .then(CommandManager.argument("player", EntityArgumentType.player())
                                        .then(CommandManager.argument("species", StringArgumentType.word())
                                                .suggests((c, b) -> {
                                                    SPECIES_LIST.forEach(b::suggest);
                                                    return b.buildFuture();
                                                })
                                                .executes(ctx -> {
                                                    ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
                                                    String raw = StringArgumentType.getString(ctx, "species");
                                                    String id = normalize(raw);
                                                    if (!SPECIES.containsKey(id)) {
                                                        ctx.getSource().sendError(Text.literal("Unknown species: " + raw));
                                                        return 0;
                                                    }
                                                    DataStore.setSpecies(target.getUuid(), id);
                                                    SpeciesDef def = SPECIES.get(id);
                                                    ctx.getSource().sendFeedback(() -> Text.literal("Assigned ")
                                                            .formatted(Formatting.GREEN)
                                                            .append(Text.literal(target.getName().getString())
                                                                    .formatted(Formatting.WHITE))
                                                            .append(Text.literal(" as "))
                                                            .append(Text.literal(def.name).formatted(def.color)), true);
                                                    target.sendMessage(Text.literal("Your species is now ")
                                                            .formatted(Formatting.GRAY)
                                                            .append(Text.literal(def.name).formatted(def.color)), false);
                                                    return 1;
                                                }))))

                        // ---- /species reset <player> ----
                        .then(CommandManager.literal("reset")
                                .requires(ADMIN)
                                .then(CommandManager.argument("player", EntityArgumentType.player())
                                        .suggests((c, b) -> {
                                            c.getSource().getServer().getPlayerManager().getPlayerList()
                                                    .forEach(p -> b.suggest(p.getName().getString()));
                                            return b.buildFuture();
                                        })
                                        .executes(ctx -> {
                                            ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
                                            DataStore.clearSpecies(target.getUuid());
                                            DataStore.clearIntro(target.getUuid());
                                            ctx.getSource().sendFeedback(() -> Text.literal("Cleared species + intro data for ")
                                                    .formatted(Formatting.YELLOW)
                                                    .append(Text.literal(target.getName().getString())
                                                            .formatted(Formatting.WHITE)), true);
                                            return 1;
                                        })))

                        // ---- /species cutscene preview <species>  /  /species cutscene stop ----
                        .then(CommandManager.literal("cutscene")
                                .then(CommandManager.literal("preview")
                                        .requires(ADMIN)
                                        .then(CommandManager.argument("species", StringArgumentType.word())
                                                .suggests((c, b) -> {
                                                    SPECIES_LIST.forEach(b::suggest);
                                                    return b.buildFuture();
                                                })
                                                .executes(ctx -> {
                                                    ServerCommandSource src = ctx.getSource();
                                                    if (!(src.getEntity() instanceof ServerPlayerEntity player)) {
                                                        src.sendError(Text.literal("Players only."));
                                                        return 0;
                                                    }
                                                    String id = normalize(StringArgumentType.getString(ctx, "species"));
                                                    if (!SPECIES.containsKey(id)) {
                                                        src.sendError(Text.literal("Unknown species."));
                                                        return 0;
                                                    }
                                                    if (ACTIVE.containsKey(player.getUuid())) {
                                                        src.sendError(Text.literal("You are already in a cutscene."));
                                                        return 0;
                                                    }
                                                    // PREVIEW: never touches species, first-join flag or progress.
                                                    startCinematic(player, id, true);
                                                    src.sendFeedback(() -> Text.literal("Previewing ")
                                                            .formatted(Formatting.AQUA)
                                                            .append(Text.literal(SPECIES.get(id).name)
                                                                    .formatted(SPECIES.get(id).color)), false);
                                                    return 1;
                                                })))
                                .then(CommandManager.literal("stop")
                                        .requires(ADMIN)
                                        .executes(ctx -> {
                                            ServerCommandSource src = ctx.getSource();
                                            if (!(src.getEntity() instanceof ServerPlayerEntity player)) {
                                                src.sendError(Text.literal("Players only."));
                                                return 0;
                                            }
                                            Cinematic c = ACTIVE.get(player.getUuid());
                                            if (c == null) {
                                                src.sendError(Text.literal("No cutscene running."));
                                                return 0;
                                            }
                                            c.abort();
                                            ACTIVE.remove(player.getUuid());
                                            src.sendFeedback(() -> Text.literal("Cutscene stopped.")
                                                    .formatted(Formatting.YELLOW), false);
                                            return 1;
                                        })))

                        // ---- /species replay  (re-watch your own intro) ----
                        .then(CommandManager.literal("replay")
                                .executes(ctx -> {
                                    ServerCommandSource src = ctx.getSource();
                                    if (!(src.getEntity() instanceof ServerPlayerEntity player)) {
                                        src.sendError(Text.literal("Players only."));
                                        return 0;
                                    }
                                    String id = DataStore.getSpecies(player.getUuid());
                                    if (id == null) {
                                        src.sendError(Text.literal("You have no species assigned."));
                                        return 0;
                                    }
                                    if (ACTIVE.containsKey(player.getUuid())) {
                                        src.sendError(Text.literal("Already running."));
                                        return 0;
                                    }
                                    startCinematic(player, id, true);
                                    return 1;
                                }))));
    }

    // ------------------------------------------------------------------------------------
    // Species configuration (single source of truth — no hardcoded text in the cinematic)
    // ------------------------------------------------------------------------------------

    private static void registerSpecies() {
        add(new SpeciesDef("polar_bear", "Polar Bear", Formatting.AQUA,
                "Cold blooded tank: permanent Resistance I.",
                "Roar: Strength II + Resistance I for 15 seconds.",
                "Weak to fire and heat - never fight in a desert.",
                "/species ability",
                SoundEvents.ENTITY_PLAYER_LEVELUP));
        add(new SpeciesDef("turtle", "Turtle", Formatting.GREEN,
                "Permanent Water Breathing - the deep ocean is your home.",
                "Shell Guard: Resistance II + Water Breathing for 15 seconds.",
                "Slow on land - use water to escape.",
                "/species ability",
                SoundEvents.BLOCK_BEACON_ACTIVATE));
        add(new SpeciesDef("enderman", "Enderman", Formatting.DARK_PURPLE,
                "Permanent Speed I - you were never meant to stand still.",
                "Void Step: teleport 12 blocks in the direction you look.",
                "Water hurts you - build with care.",
                "/species ability",
                SoundEvents.ENTITY_ENDERMAN_TELEPORT));
        add(new SpeciesDef("cat", "Cat", Formatting.LIGHT_PURPLE,
                "Permanent Jump Boost I - land on your feet.",
                "Pounce: Speed II + Jump Boost III for 15 seconds.",
                "Fragile - avoid direct fights.",
                "/species ability",
                SoundEvents.ENTITY_CAT_AMBIENT));
    }

    private static void add(SpeciesDef def) {
        SPECIES.put(def.id, def);
        SPECIES_LIST.add(def.id);
    }

    private static String normalize(String raw) {
        return raw.toLowerCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
    }

    // ------------------------------------------------------------------------------------
    // Passive effects (server tick, applied every 2 seconds)
    // ------------------------------------------------------------------------------------

    private static void tickPassives(MinecraftServer server) {
        if (++passiveTimer % 40 != 0) {
            return;
        }
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (player.isSpectator()) {
                continue;
            }
            String id = DataStore.getSpecies(player.getUuid());
            if (id == null) {
                continue;
            }
            switch (id) {
                case "polar_bear" -> player.addStatusEffect(
                        new StatusEffectInstance(StatusEffects.RESISTANCE, 100, 0, true, false));
                case "turtle" -> player.addStatusEffect(
                        new StatusEffectInstance(StatusEffects.WATER_BREATHING, 100, 0, true, false));
                case "enderman" -> player.addStatusEffect(
                        new StatusEffectInstance(StatusEffects.SPEED, 100, 0, true, false));
                case "cat" -> player.addStatusEffect(
                        new StatusEffectInstance(StatusEffects.JUMP_BOOST, 100, 0, true, false));
                default -> { }
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Active ability (/species ability) with cooldown
    // ------------------------------------------------------------------------------------

    private static int useAbility(ServerPlayerEntity player, ServerCommandSource src) {
        String id = DataStore.getSpecies(player.getUuid());
        if (id == null) {
            src.sendError(Text.literal("You have no species assigned."));
            return 0;
        }
        long now = System.currentTimeMillis();
        Long ready = ABILITY_COOLDOWN.get(player.getUuid());
        if (ready != null && ready > now) {
            long secs = (ready - now) / 1000L + 1L;
            src.sendError(Text.literal("Ability on cooldown (" + secs + "s)."));
            return 0;
        }
        ABILITY_COOLDOWN.put(player.getUuid(), now + 45_000L);

        ServerWorld world = worldOf(player);
        if (world == null) {
            src.sendError(Text.literal("Could not resolve your world."));
            return 0;
        }
        switch (id) {
            case "polar_bear" -> {
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, 300, 1, false, true));
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 300, 0, false, true));
                world.playSound(null, player.getX(), player.getY(), player.getZ(),
                        SoundEvents.ENTITY_POLAR_BEAR_AMBIENT, SoundCategory.PLAYERS, 1.0F, 0.8F);
            }
            case "turtle" -> {
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 300, 1, false, true));
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.WATER_BREATHING, 400, 0, false, false));
                world.playSound(null, player.getX(), player.getY(), player.getZ(),
                        SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 1.0F, 1.2F);
            }
            case "enderman" -> {
                Vec3d look = player.getRotationVec(1.0F);
                Vec3d target = new Vec3d(player.getX(), player.getY(), player.getZ()).add(look.multiply(12.0));
                world.spawnParticles(ParticleTypes.PORTAL, player.getX(), player.getY() + 1, player.getZ(),
                        40, 0.4, 1.0, 0.4, 0.2);
                player.networkHandler.requestTeleport(target.x, target.y, target.z,
                        player.getYaw(), player.getPitch());
                world.spawnParticles(ParticleTypes.PORTAL, target.x, target.y + 1, target.z,
                        40, 0.4, 1.0, 0.4, 0.2);
                world.playSound(null, target.x, target.y, target.z,
                        SoundEvents.ENTITY_ENDERMAN_TELEPORT, SoundCategory.PLAYERS, 1.0F, 1.0F);
            }
            case "cat" -> {
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, 300, 1, false, true));
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.JUMP_BOOST, 300, 2, false, true));
                world.playSound(null, player.getX(), player.getY(), player.getZ(),
                        SoundEvents.ENTITY_CAT_AMBIENT, SoundCategory.PLAYERS, 1.0F, 1.4F);
            }
            default -> { }
        }
        src.sendFeedback(() -> Text.literal("Ability used!").formatted(Formatting.GREEN), true);
        return 1;
    }

    // ------------------------------------------------------------------------------------
    // Intro scheduling
    // ------------------------------------------------------------------------------------

    private static void tickPendingIntros(MinecraftServer server) {
        if (PENDING.isEmpty()) {
            return;
        }
        List<UUID> start = new ArrayList<>();
        for (Map.Entry<UUID, Integer> e : PENDING.entrySet()) {
            int left = e.getValue() - 1;
            if (left <= 0) {
                start.add(e.getKey());
            } else {
                PENDING.put(e.getKey(), left);
            }
        }
        for (UUID id : start) {
            PENDING.remove(id);
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(id);
            if (player == null) {
                continue;
            }
            String species = DataStore.getSpecies(id);
            if (species == null || !SPECIES.containsKey(species)) {
                continue;
            }
            if (DataStore.hasCompletedIntro(id) || ACTIVE.containsKey(id)) {
                continue;
            }
            startCinematic(player, species, false);
        }
    }

    private static void startCinematic(ServerPlayerEntity player, String speciesId, boolean preview) {
        if (ACTIVE.containsKey(player.getUuid())) {
            return;
        }
        ServerWorld world = worldOf(player);
        if (world == null) {
            return;
        }
        Cinematic cinematic = new Cinematic(player, world, speciesId, preview);
        ACTIVE.put(player.getUuid(), cinematic);
        cinematic.begin();
    }

    private static void tickCinematics() {
        for (Cinematic c : new ArrayList<>(ACTIVE.values())) {
            c.tick();
        }
    }

    // ------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------

    /** Resolves the ServerWorld the player is currently in (avoids renamed world accessors). */
    static ServerWorld worldOf(ServerPlayerEntity player) {
        MinecraftServer server = serverRef;
        if (server == null) {
            return null;
        }
        for (ServerWorld candidate : server.getWorlds()) {
            if (candidate.getPlayers().contains(player)) {
                return candidate;
            }
        }
        return server.getOverworld();
    }

    static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    static Vec3d lerp(Vec3d a, Vec3d b, double t) {
        return new Vec3d(lerp(a.x, b.x, t), lerp(a.y, b.y, t), lerp(a.z, b.z, t));
    }

    static float yawToward(Vec3d from, Vec3d to) {
        double dx = to.x - from.x;
        double dz = to.z - from.z;
        return (float) (Math.toDegrees(Math.atan2(dz, dx))) - 90.0F;
    }

    static float pitchToward(Vec3d from, Vec3d to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        return (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
    }

    // ------------------------------------------------------------------------------------
    // Species definition holder (config-like, single source of truth)
    // ------------------------------------------------------------------------------------

    public static final class SpeciesDef {
        public final String id;
        public final String name;
        public final Formatting color;
        public final String passive;
        public final String active;
        public final String weakness;
        public final String controls;
        public final net.minecraft.sound.SoundEvent revealSound;

        SpeciesDef(String id, String name, Formatting color, String passive, String active,
                   String weakness, String controls, net.minecraft.sound.SoundEvent revealSound) {
            this.id = id;
            this.name = name;
            this.color = color;
            this.passive = passive;
            this.active = active;
            this.weakness = weakness;
            this.controls = controls;
            this.revealSound = revealSound;
        }
    }

    // ------------------------------------------------------------------------------------
    // Persistent data store (UUID keyed, survives restarts and species changes)
    // ------------------------------------------------------------------------------------

    public static final class DataStore {
        private static final Path FILE =
                FabricLoader.getInstance().getConfigDir().resolve("species_smp_data.properties");
        private static final Properties PROPS = new Properties();

        static void load() {
            try {
                if (Files.exists(FILE)) {
                    try (InputStream in = Files.newInputStream(FILE)) {
                        PROPS.load(in);
                    }
                }
            } catch (Exception e) {
                System.out.println("[SpeciesSMP] Failed to load data: " + e.getMessage());
            }
        }

        static void save() {
            try {
                Files.createDirectories(FILE.getParent());
                try (OutputStream out = Files.newOutputStream(FILE)) {
                    PROPS.store(out, "Species SMP persistent data");
                }
            } catch (Exception e) {
                System.out.println("[SpeciesSMP] Failed to save data: " + e.getMessage());
            }
        }

        static boolean hasCompletedIntro(UUID id) {
            return "true".equalsIgnoreCase(PROPS.getProperty("intro." + id));
        }

        static void markIntroCompleted(UUID id) {
            PROPS.setProperty("intro." + id, "true");
            save();
        }

        static void clearIntro(UUID id) {
            PROPS.remove("intro." + id);
            save();
        }

        static String getSpecies(UUID id) {
            return PROPS.getProperty("species." + id);
        }

        static void setSpecies(UUID id, String species) {
            PROPS.setProperty("species." + id, species);
            save();
        }

        static void clearSpecies(UUID id) {
            PROPS.remove("species." + id);
            save();
        }
    }

    // ------------------------------------------------------------------------------------
    // The cinematic itself
    // ------------------------------------------------------------------------------------

    public static final class Cinematic {

        // Timeline markers (ticks). Change these to retime the whole intro.
        private static final int T_OPEN = 1;
        private static final int T_SUB_2 = 60;
        private static final int T_SUB_3 = 130;
        private static final int T_SUB_4 = 200;
        private static final int T_ZOOM = 250;
        private static final int T_MODEL_OUT = 300;
        private static final int T_STAR_CENTER = 340;
        private static final int T_CRACK = 380;
        private static final int T_BURST = 400;
        private static final int T_REVEAL = 420;
        private static final int T_ABILITY = 480;
        private static final int T_WEAKNESS = 530;
        private static final int T_CONTROLS = 580;
        private static final int T_APPROACH = 620;
        private static final int T_FINAL = 700;
        private static final int T_END = 745;

        private final ServerPlayerEntity player;
        private final ServerWorld world;
        private final String speciesId;
        private final SpeciesDef def;
        private final boolean preview;

        private final GameMode savedMode;
        private final double savedX;
        private final double savedY;
        private final double savedZ;
        private final float savedYaw;
        private final float savedPitch;
        private final Collection<StatusEffectInstance> savedEffects;

        private final Vec3d base;
        private final Vec3d starPos;
        private final Vec3d modelPos;

        private ArmorStandEntity playerModel;
        private ItemEntity star;
        private LivingEntity speciesModel;

        private int tick = 0;
        private boolean done = false;

        Cinematic(ServerPlayerEntity player, ServerWorld world, String speciesId, boolean preview) {
            this.player = player;
            this.world = world;
            this.speciesId = speciesId;
            this.def = SPECIES.get(speciesId);
            this.preview = preview;

            this.savedMode = player.interactionManager.getGameMode();
            this.savedX = player.getX();
            this.savedY = player.getY();
            this.savedZ = player.getZ();
            this.savedYaw = player.getYaw();
            this.savedPitch = player.getPitch();
            this.savedEffects = new ArrayList<>(player.getStatusEffects());

            // Build the stage high above the player so terrain cannot intrude on the shot.
            int topY = world.getTopY(Heightmap.Type.MOTION_BLOCKING,
                    (int) Math.floor(player.getX()), (int) Math.floor(player.getZ()));
            double stageY = Math.min(topY + 45.0, 250.0);
            this.base = new Vec3d(player.getX(), stageY, player.getZ());
            this.starPos = new Vec3d(base.x - 2.6, base.y + 0.6, base.z);
            this.modelPos = new Vec3d(base.x + 2.6, base.y + 0.2, base.z);
        }

        // ---- lifecycle ----

        void begin() {
            // Lock the player: spectator = no HUD, no damage, no attacks, no interactions.
            player.changeGameMode(GameMode.SPECTATOR);
            player.clearStatusEffects();
            // Dark void atmosphere.
            player.addStatusEffect(new StatusEffectInstance(StatusEffects.DARKNESS, 900, 0, false, false));

            spawnPlayerModel();
            spawnStar();
            player.networkHandler.requestTeleport(base.x, base.y + 1.2, base.z - 9.0, 0.0F, 0.0F);

            world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_PORTAL_AMBIENT,
                    SoundCategory.MASTER, 0.6F, 0.8F);
        }

        void abort() {
            if (done) {
                return;
            }
            done = true;
            cleanup();
            restorePlayer();
        }

        private void finish() {
            if (done) {
                return;
            }
            done = true;
            cleanup();
            restorePlayer();

            // Only the real first-join run mutates progress. Previews NEVER do.
            if (!preview) {
                DataStore.markIntroCompleted(player.getUuid());
            }
        }

        private void cleanup() {
            if (playerModel != null) {
                playerModel.discard();
                playerModel = null;
            }
            if (star != null) {
                star.discard();
                star = null;
            }
            if (speciesModel != null) {
                speciesModel.discard();
                speciesModel = null;
            }
        }

        private void restorePlayer() {
            player.changeGameMode(savedMode);
            player.networkHandler.requestTeleport(savedX, savedY, savedZ, savedYaw, savedPitch);
            player.clearStatusEffects();
            for (StatusEffectInstance effect : savedEffects) {
                player.addStatusEffect(effect);
            }
        }

        // ---- scene objects ----

        private void spawnPlayerModel() {
            ArmorStandEntity stand = new ArmorStandEntity(EntityType.ARMOR_STAND, world);
            stand.setPosition(modelPos.x, modelPos.y, modelPos.z);
            stand.setYaw(200.0F);
            stand.setHeadYaw(200.0F);
            stand.setBodyYaw(200.0F);
            stand.setShowArms(true);
            stand.setHideBasePlate(true);
            stand.setInvulnerable(true);
            stand.setNoGravity(true);
            stand.setSilent(true);
            world.spawnEntity(stand);
            playerModel = stand;
        }

        private void spawnStar() {
            ItemEntity item = new ItemEntity(world, starPos.x, starPos.y, starPos.z,
                    new ItemStack(Items.NETHER_STAR, 1));
            item.setNoGravity(true);
            item.setGlowing(true);
            item.setPickupDelay(32767);
            item.setNeverDespawn();
            world.spawnEntity(item);
            star = item;
        }

        private void spawnSpeciesModel() {
            LivingEntity model;
            switch (speciesId) {
                case "polar_bear" -> model = new PolarBearEntity(EntityType.POLAR_BEAR, world);
                case "turtle" -> model = new TurtleEntity(EntityType.TURTLE, world);
                case "enderman" -> model = new EndermanEntity(EntityType.ENDERMAN, world);
                case "cat" -> model = new CatEntity(EntityType.CAT, world);
                default -> model = new PolarBearEntity(EntityType.POLAR_BEAR, world);
            }
            model.setPosition(base.x, base.y, base.z);
            model.setYaw(180.0F);
            model.setHeadYaw(180.0F);
            model.setBodyYaw(180.0F);
            if (model instanceof net.minecraft.entity.mob.MobEntity mob) {
                mob.setAiDisabled(true);
            }
            model.setNoGravity(true);
            model.setSilent(true);
            model.setInvulnerable(true);
            if (model instanceof net.minecraft.entity.mob.MobEntity __cpMob2) __cpMob2.setPersistent();
            model.setGlowing(true);
            // Endermen burn in daylight, keep ours alive for the shot.
            model.addStatusEffect(new StatusEffectInstance(StatusEffects.FIRE_RESISTANCE,
                    20 * 60 * 5, 0, false, false));
            world.spawnEntity(model);
            speciesModel = model;
        }

        // ---- per-tick ----

        void tick() {
            if (done) {
                return;
            }
            if (player.isRemoved() || player.isDisconnected()) {
                abort();
                return;
            }
            tick++;

            updateCamera();
            updateActors();
            fireCues();

            if (tick >= T_END) {
                finish();
            }
        }

        /** Scripted camera path — dolly, pan, zoom, orbit, approach. */
        private void updateCamera() {
            Vec3d cam;
            Vec3d look;

            if (tick < T_ZOOM) {
                double p = tick / (double) T_ZOOM;
                cam = new Vec3d(base.x, base.y + 1.2 - p * 0.4, base.z - 9.0 + p * 2.0);
                look = new Vec3d(base.x, base.y + 0.4, base.z);
            } else if (tick < T_MODEL_OUT) {
                double p = (tick - T_ZOOM) / (double) (T_MODEL_OUT - T_ZOOM);
                cam = lerp(new Vec3d(base.x, base.y + 0.8, base.z - 7.0),
                        new Vec3d(starPos.x, starPos.y + 0.3, starPos.z - 2.6), p);
                look = lerp(new Vec3d(base.x, base.y + 0.4, base.z), starPos, p);
            } else if (tick < T_REVEAL) {
                double p = (tick - T_MODEL_OUT) / (double) (T_REVEAL - T_MODEL_OUT);
                double angle = p * Math.PI * 0.65;
                cam = new Vec3d(starPos.x + Math.sin(angle) * 2.4,
                        starPos.y + 0.7 - p * 0.2,
                        starPos.z - 2.4 + Math.cos(angle) * 0.5);
                look = starPos;
            } else if (tick < T_APPROACH) {
                double p = (tick - T_REVEAL) / (double) (T_APPROACH - T_REVEAL);
                cam = lerp(new Vec3d(starPos.x, starPos.y + 0.8, starPos.z - 3.2),
                        new Vec3d(base.x, base.y + 1.1, base.z - 6.5), p);
                look = new Vec3d(base.x, base.y + 0.6, base.z);
            } else {
                cam = new Vec3d(base.x, base.y + 1.1, base.z - 6.5);
                look = new Vec3d(base.x, base.y + 0.6, base.z);
            }

            player.networkHandler.requestTeleport(cam.x, cam.y, cam.z,
                    yawToward(cam, look), pitchToward(cam, look));
        }

        /** Animates everything that is not the camera. */
        private void updateActors() {
            // Floating, glowing star with a gentle bob and end-rod trail.
            if (star != null && !star.isRemoved()) {
                double sx = starPos.x;
                double sy = starPos.y;
                double sz = starPos.z;

                if (tick >= T_STAR_CENTER) {
                    double p = Math.min(1.0, (tick - T_STAR_CENTER) / 45.0);
                    sx = lerp(starPos.x, base.x, p);
                    sy = lerp(starPos.y, base.y + 0.8, p);
                    sz = lerp(starPos.z, base.z, p);
                }
                double bob = Math.sin(tick * 0.09) * 0.18;
                star.setPosition(sx, sy + bob, sz);
                world.spawnParticles(ParticleTypes.END_ROD, sx, sy + bob, sz,
                        2, 0.12, 0.12, 0.12, 0.01);
            }

            // Player stand-in gently rotating on the right.
            if (playerModel != null && !playerModel.isRemoved()) {
                float yaw = 200.0F + (float) Math.sin(tick * 0.04) * 12.0F;
                playerModel.setYaw(yaw);
                playerModel.setBodyYaw(yaw);
                playerModel.setHeadYaw(yaw);
                double bob = Math.sin(tick * 0.07) * 0.08;
                playerModel.setPosition(modelPos.x, modelPos.y + bob, modelPos.z);
            }

            // Species model: idle sway, particle signature, then walks toward the camera.
            if (speciesModel != null && !speciesModel.isRemoved()) {
                double x = base.x;
                double y = base.y;
                double z = base.z;
                float yaw = 180.0F + (float) Math.sin(tick * 0.05) * 10.0F;

                if (tick >= T_APPROACH) {
                    double p = Math.min(1.0, (tick - T_APPROACH) / (double) (T_FINAL - T_APPROACH));
                    z = lerp(base.z, base.z - 3.0, p);
                    y = base.y + Math.sin(p * Math.PI) * 0.35;
                }
                speciesModel.setYaw(yaw);
                speciesModel.setBodyYaw(yaw);
                speciesModel.setHeadYaw(yaw);
                speciesModel.setPosition(x, y, z);

                // Species-specific particle signature.
                switch (speciesId) {
                    case "enderman" -> world.spawnParticles(ParticleTypes.PORTAL,
                            x, y + 1.4, z, 6, 0.5, 1.0, 0.5, 0.15);
                    case "polar_bear" -> world.spawnParticles(ParticleTypes.SNOWFLAKE,
                            x, y + 0.8, z, 4, 0.6, 0.6, 0.6, 0.01);
                    case "turtle" -> world.spawnParticles(ParticleTypes.BUBBLE,
                            x, y + 0.5, z, 3, 0.5, 0.3, 0.5, 0.01);
                    case "cat" -> world.spawnParticles(ParticleTypes.HEART,
                            x, y + 0.9, z, 1, 0.3, 0.3, 0.3, 0.0);
                    default -> { }
                }
            }
        }

        /** One-shot beats of the timeline. */
        private void fireCues() {
            if (tick == T_OPEN) {
                bigTitle(Text.literal("SPECIES SMP").formatted(Formatting.WHITE),
                        Text.literal("Welcome to Species SMP.").formatted(Formatting.GRAY),
                        10, 55, 20);
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_BEACON_ACTIVATE,
                        SoundCategory.MASTER, 0.9F, 1.0F);
            }
            if (tick == T_SUB_2) {
                bigTitle(Text.literal("Every creature").formatted(Formatting.WHITE),
                        Text.literal("Every creature has a place in this world.")
                                .formatted(Formatting.GRAY), 10, 50, 20);
            }
            if (tick == T_SUB_3) {
                bigTitle(Text.literal("But not everyone").formatted(Formatting.WHITE),
                        Text.literal("But not everyone is the same.").formatted(Formatting.GRAY),
                        10, 50, 20);
            }
            if (tick == T_SUB_4) {
                bigTitle(Text.literal("More than an identity").formatted(Formatting.WHITE),
                        Text.literal("Your appearance is more than just an identity.")
                                .formatted(Formatting.GRAY), 10, 50, 20);
            }
            if (tick == T_ZOOM) {
                bigTitle(Text.literal("Now...").formatted(Formatting.WHITE),
                        Text.literal("Now... let's reveal your species.").formatted(Formatting.GRAY),
                        10, 40, 15);
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_AMETHYST_BLOCK_CHIME,
                        SoundCategory.MASTER, 0.8F, 1.4F);
            }
            if (tick == T_MODEL_OUT) {
                if (playerModel != null) {
                    playerModel.discard();
                    playerModel = null;
                }
                world.spawnParticles(ParticleTypes.END_ROD, modelPos.x, modelPos.y + 1.0, modelPos.z,
                        30, 0.3, 0.8, 0.3, 0.05);
                world.playSound(null, modelPos.x, modelPos.y, modelPos.z,
                        SoundEvents.ENTITY_ENDERMAN_TELEPORT, SoundCategory.MASTER, 0.8F, 1.2F);
            }
            if (tick == T_CRACK) {
                world.spawnParticles(ParticleTypes.CRIT, base.x, base.y + 0.8, base.z,
                        40, 0.4, 0.4, 0.4, 0.2);
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_GLASS_BREAK,
                        SoundCategory.MASTER, 1.0F, 0.7F);
            }
            if (tick == T_BURST) {
                if (star != null) {
                    star.discard();
                    star = null;
                }
                world.spawnParticles(ParticleTypes.EXPLOSION, base.x, base.y + 0.8, base.z,
                        1, 0.0, 0.0, 0.0, 0.0);
                world.spawnParticles(ParticleTypes.END_ROD, base.x, base.y + 0.8, base.z,
                        120, 1.2, 1.2, 1.2, 0.35);
                world.spawnParticles(ParticleTypes.FIREWORK, base.x, base.y + 0.8, base.z,
                        60, 1.0, 1.0, 1.0, 0.2);
                world.playSound(null, base.x, base.y, base.z, SoundEvents.ENTITY_GENERIC_EXPLODE,
                        SoundCategory.MASTER, 0.9F, 1.4F);
                // Brief white-out flash.
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.BLINDNESS, 12, 0, false, false));
            }
            if (tick == T_REVEAL) {
                spawnSpeciesModel();
                bigTitle(Text.literal(def.name).formatted(def.color),
                        Text.literal("Your species").formatted(Formatting.GRAY), 5, 60, 20);
                world.spawnParticles(ParticleTypes.END_ROD, base.x, base.y + 1.0, base.z,
                        80, 1.5, 1.0, 1.5, 0.15);
                world.playSound(null, base.x, base.y, base.z, def.revealSound,
                        SoundCategory.MASTER, 1.0F, 1.0F);
            }
            if (tick == T_ABILITY) {
                actionBar(Text.literal("ACTIVE  ").formatted(def.color)
                        .append(Text.literal(def.active).formatted(Formatting.WHITE)));
                world.spawnParticles(ParticleTypes.ENCHANT, base.x, base.y + 1.2, base.z,
                        40, 1.0, 1.0, 1.0, 0.4);
                world.playSound(null, base.x, base.y, base.z, SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP,
                        SoundCategory.MASTER, 0.9F, 1.2F);
            }
            if (tick == T_WEAKNESS) {
                actionBar(Text.literal("PASSIVE  ").formatted(Formatting.GREEN)
                        .append(Text.literal(def.passive).formatted(Formatting.WHITE)));
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_AMETHYST_BLOCK_CHIME,
                        SoundCategory.MASTER, 0.7F, 0.9F);
            }
            if (tick == T_CONTROLS) {
                actionBar(Text.literal("WEAKNESS  ").formatted(Formatting.RED)
                        .append(Text.literal(def.weakness).formatted(Formatting.WHITE))
                        .append(Text.literal("   " + def.controls).formatted(Formatting.DARK_GRAY)));
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_ANVIL_USE,
                        SoundCategory.MASTER, 0.5F, 1.6F);
            }
            if (tick == T_APPROACH) {
                // The star comes back for the transition.
                spawnStar();
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_BEACON_ACTIVATE,
                        SoundCategory.MASTER, 0.8F, 1.5F);
            }
            if (tick == T_FINAL) {
                bigTitle(Text.literal("Your journey begins now.").formatted(def.color),
                        Text.literal("SPECIES SMP").formatted(Formatting.GRAY), 10, 50, 25);
                world.spawnParticles(ParticleTypes.END_ROD, base.x, base.y + 1.0, base.z,
                        60, 2.0, 1.0, 2.0, 0.1);
            }
            // Low-volume ambient music bed, repeated.
            if (tick == 1 || tick == 180 || tick == 360 || tick == 540) {
                world.playSound(null, base.x, base.y, base.z, SoundEvents.BLOCK_PORTAL_AMBIENT,
                        SoundCategory.MASTER, 0.5F, 0.7F);
            }
        }

        // ---- title / action bar helpers (vanilla packets, no client mod needed) ----

        private void bigTitle(Text title, Text subtitle, int fadeIn, int stay, int fadeOut) {
            player.networkHandler.sendPacket(new TitleFadeS2CPacket(fadeIn, stay, fadeOut));
            if (subtitle != null) {
                player.networkHandler.sendPacket(new SubtitleS2CPacket(subtitle));
            }
            player.networkHandler.sendPacket(new TitleS2CPacket(title));
        }

        private void actionBar(Text text) {
            player.sendMessage(text, true);
        }
    }
}
