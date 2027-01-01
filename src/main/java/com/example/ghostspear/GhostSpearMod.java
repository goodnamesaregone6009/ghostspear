package com.example.ghostspear;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.properties.Property;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Ghost Spear: a diamond spear (with vanilla Lunge) plus a hidden marker enchantment.
 *  - Vanilla lunge (left-click jab) with no ghost out: a ghost copy stays where you were, and you VANISH.
 *  - Lunge again: the ghost SNAPS to you (if left_click_snaps is on).
 *  - Hit something with the spear while a ghost is out: the ghost SNAPS to you, and ONLY the entity you hit
 *    takes snap damage, based on how fast the snap is. A charge-attack hit always snaps; a left-click jab hit
 *    snaps only if left_click_snaps is on.
 *  - Hold the charge attack and release: the ghost SNAPS to you (no damage).
 *  - Other players see the ghost fly to you, then you reappear. On YOUR screen the ghost stays still until it
 *    disappears a moment after the snap.
 *  - Other players can only hit your ghost: it reacts like a normal player but YOU take the damage.
 *  - Everything numeric/boolean is configurable in game: /ghostspear settings
 */
public class GhostSpearMod implements ModInitializer {
    private static final String MARKER = "ghostspear:ghost";
    private static final String LUNGE_TAG = "ghostspear_lunged";

    // ------------------------------------------------------------------ settings (see /ghostspear settings)
    private static int snapTicks = 1;
    private static int animSettleTicks = 3;
    private static int lingerTicks = 20;
    private static int chargeAutoSnapTicks = 5;
    private static double damagePerSpeed = 120.0;
    private static double minSnapDamage = 0.0;
    private static double maxSnapDamage = 0.0;
    private static boolean snapDamageEnabled = true;
    private static int ghostTimeLimitSeconds = 0;
    private static int snapCooldownTicks = 0;
    private static boolean silentInGhostState = true;
    private static boolean mobsIgnoreGhost = true;
    private static boolean canAttackInGhostState = false;
    private static boolean canBreakBlocks = true;
    private static boolean leftClickSnaps = true;

    private static final class Setting {
        final String name;
        final String description;
        final char kind; // 'i' int, 'd' double, 'b' boolean
        final double min;
        final double max;
        final Supplier<Object> get;
        final Consumer<Object> set;
        Object def;

        Setting(String name, String description, char kind, double min, double max,
                Supplier<Object> get, Consumer<Object> set) {
            this.name = name;
            this.description = description;
            this.kind = kind;
            this.min = min;
            this.max = max;
            this.get = get;
            this.set = set;
            this.def = get.get();
        }
    }

    private static final Map<String, Setting> SETTINGS = new LinkedHashMap<>();

    private static void register(Setting s) {
        SETTINGS.put(s.name, s);
    }

    private static void registerSettings() {
        register(new Setting("snap_ticks", "how fast a snap is, in ticks (also drives damage)", 'i', 1, 20,
            () -> snapTicks, v -> snapTicks = (Integer) v));
        register(new Setting("anim_settle_ticks", "ticks others' clients get to finish the ghost's flight", 'i', 0, 20,
            () -> animSettleTicks, v -> animSettleTicks = (Integer) v));
        register(new Setting("linger_ticks", "ticks the ghost stays on your screen after a snap (20 = 1s)", 'i', 1, 400,
            () -> lingerTicks, v -> lingerTicks = (Integer) v));
        register(new Setting("charge_auto_snap_ticks", "hold charge this long then release to auto-snap (0 = off)", 'i', 0, 400,
            () -> chargeAutoSnapTicks, v -> chargeAutoSnapTicks = (Integer) v));
        register(new Setting("damage_per_speed", "snap damage per block/tick of snap speed", 'd', 0, 1_000_000,
            () -> damagePerSpeed, v -> damagePerSpeed = (Double) v));
        register(new Setting("min_snap_damage", "minimum snap damage", 'd', 0, 1_000_000,
            () -> minSnapDamage, v -> minSnapDamage = (Double) v));
        register(new Setting("max_snap_damage", "maximum snap damage (0 = no cap)", 'd', 0, 1_000_000,
            () -> maxSnapDamage, v -> maxSnapDamage = (Double) v));
        register(new Setting("snap_damage_enabled", "false = a snap hit does the normal hit's damage", 'b', 0, 0,
            () -> snapDamageEnabled, v -> snapDamageEnabled = (Boolean) v));
        register(new Setting("ghost_time_limit_seconds", "the ghost auto-snaps after this long (0 = never)", 'i', 0, 3600,
            () -> ghostTimeLimitSeconds, v -> ghostTimeLimitSeconds = (Integer) v));
        register(new Setting("snap_cooldown_ticks", "ticks to wait after a snap before making a new ghost", 'i', 0, 1200,
            () -> snapCooldownTicks, v -> snapCooldownTicks = (Integer) v));
        register(new Setting("silent_in_ghost_state", "mute your sounds while vanished", 'b', 0, 0,
            () -> silentInGhostState, v -> silentInGhostState = (Boolean) v));
        register(new Setting("mobs_ignore_ghost", "mobs can't target you or the ghost", 'b', 0, 0,
            () -> mobsIgnoreGhost, v -> mobsIgnoreGhost = (Boolean) v));
        register(new Setting("can_attack_in_ghost_state", "let you damage things while vanished", 'b', 0, 0,
            () -> canAttackInGhostState, v -> canAttackInGhostState = (Boolean) v));
        register(new Setting("can_break_blocks", "false = you can't break blocks while vanished (the block is put back)", 'b', 0, 0,
            () -> canBreakBlocks, v -> canBreakBlocks = (Boolean) v));
        register(new Setting("left_click_snaps", "true = left click (lunge again or a jab hit) snaps the ghost; false = only the charge attack does", 'b', 0, 0,
            () -> leftClickSnaps, v -> leftClickSnaps = (Boolean) v));
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("ghostspear.json");
    }

    private static void loadSettings() {
        Path file = configFile();
        if (!Files.exists(file)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            for (Setting s : SETTINGS.values()) {
                if (root.has(s.name)) {
                    parseAndSet(s, root.get(s.name).getAsString());
                }
            }
        } catch (Exception ignored) {
            // a broken config file just means defaults are used
        }
    }

    private static void saveSettings() {
        try {
            JsonObject root = new JsonObject();
            for (Setting s : SETTINGS.values()) {
                root.addProperty(s.name, fmt(s.get.get()));
            }
            Files.createDirectories(configFile().getParent());
            Files.writeString(configFile(), root.toString());
        } catch (Exception ignored) {
            // not being able to save is not fatal
        }
    }

    /** Returns null on success, or an error message. */
    private static String parseAndSet(Setting s, String text) {
        try {
            switch (s.kind) {
                case 'b' -> {
                    if (!text.equalsIgnoreCase("true") && !text.equalsIgnoreCase("false")) {
                        return "Use true or false.";
                    }
                    s.set.accept(Boolean.parseBoolean(text));
                }
                case 'i' -> {
                    int v = Integer.parseInt(text);
                    if (v < s.min || v > s.max) return "Must be between " + fmt(s.min) + " and " + fmt(s.max) + ".";
                    s.set.accept(v);
                }
                default -> {
                    double v = Double.parseDouble(text);
                    if (v < s.min || v > s.max) return "Must be between " + fmt(s.min) + " and " + fmt(s.max) + ".";
                    s.set.accept(v);
                }
            }
            return null;
        } catch (NumberFormatException e) {
            return "That isn't a valid number.";
        }
    }

    private static String fmt(Object v) {
        if (v instanceof Double d) {
            return d == Math.floor(d) && !Double.isInfinite(d) ? String.valueOf((long) (double) d) : String.valueOf(d);
        }
        return String.valueOf(v);
    }

    private static int listSettings(CommandSourceStack source) {
        source.sendSystemMessage(Component.literal("Ghost Spear settings (change with /ghostspear settings <name> <value>):"));
        for (Setting s : SETTINGS.values()) {
            source.sendSystemMessage(Component.literal(s.name + " = " + fmt(s.get.get())
                + "   (default " + fmt(s.def) + ") - " + s.description));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int showSetting(CommandSourceStack source, String name) {
        Setting s = SETTINGS.get(name);
        if (s == null) {
            source.sendFailure(Component.literal("Unknown setting: " + name));
            return 0;
        }
        source.sendSystemMessage(Component.literal(s.name + " = " + fmt(s.get.get())
            + "   (default " + fmt(s.def) + ") - " + s.description));
        return Command.SINGLE_SUCCESS;
    }

    private static int setSetting(CommandSourceStack source, String name, String value) {
        Setting s = SETTINGS.get(name);
        if (s == null) {
            source.sendFailure(Component.literal("Unknown setting: " + name));
            return 0;
        }
        String error = parseAndSet(s, value);
        if (error != null) {
            source.sendFailure(Component.literal(name + ": " + error));
            return 0;
        }
        saveSettings();
        source.sendSystemMessage(Component.literal(name + " is now " + fmt(s.get.get())));
        return Command.SINGLE_SUCCESS;
    }

    private static int resetSettings(CommandSourceStack source) {
        for (Setting s : SETTINGS.values()) {
            s.set.accept(s.def);
        }
        saveSettings();
        source.sendSystemMessage(Component.literal("All Ghost Spear settings were reset to their defaults."));
        return Command.SINGLE_SUCCESS;
    }

    private static CompletableFuture<Suggestions> suggestValues(String name, SuggestionsBuilder builder) {
        Setting s = SETTINGS.get(name);
        if (s == null) return builder.buildFuture();
        if (s.kind == 'b') return SharedSuggestionProvider.suggest(List.of("true", "false"), builder);
        return SharedSuggestionProvider.suggest(List.of(fmt(s.get.get()), fmt(s.def)), builder);
    }

    // ------------------------------------------------------------------ state
    private static final class Snap {
        final UUID ghostId;
        int ticks = 0;
        Snap(UUID ghostId) {
            this.ghostId = ghostId;
        }
    }

    private static final Map<UUID, UUID> GHOST_OF = new HashMap<>();  // owner -> ghost entity (ghost standing still)
    private static final Map<UUID, UUID> OWNER_OF = new HashMap<>();  // ghost entity -> owner (also while snapping)
    private static final Map<UUID, Snap> SNAPS = new HashMap<>();     // owner -> ghost snapping / lingering
    private static final Map<UUID, Vec3> GHOST_POS = new HashMap<>(); // ghost entity -> the spot it is pinned to
    private static final Map<UUID, Integer> GHOST_AGE = new HashMap<>(); // owner -> ticks the ghost has been out
    private static final Map<UUID, Vec3> PREV_POS = new HashMap<>();
    private static final Map<UUID, Long> SNAP_TICK = new HashMap<>();
    private static final Map<UUID, Integer> CHARGE_HELD = new HashMap<>(); // ticks the charge has been held
    private static final Set<UUID> VANISHED = new HashSet<>();        // owners currently hidden from everyone else
    private static final Set<UUID> REFRESH = new HashSet<>();         // owners whose tracking needs re-evaluating
    private static boolean snapBusy = false;
    private static boolean forwarding = false;

    /** Used by the mixins. */
    public static boolean isVanished(UUID id) {
        return VANISHED.contains(id);
    }

    /** True for a player in ghost state and for their ghost: mobs must not be able to target either. */
    public static boolean isHiddenFromMobs(UUID id) {
        if (!mobsIgnoreGhost) return false;
        return VANISHED.contains(id) || OWNER_OF.containsKey(id);
    }

    @Override
    public void onInitialize() {
        registerSettings();
        loadSettings();

        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
            dispatcher.register(Commands.literal("ghostspear")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                // /ghostspear give : a diamond spear with Lunge III and the hidden marker enchantment
                .then(Commands.literal("give").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    run(ctx.getSource().getServer(), "give " + p.getStringUUID()
                        + " minecraft:diamond_spear[enchantments={\"minecraft:lunge\":3,\"" + MARKER + "\":1},"
                        + "tooltip_display={hidden_components:[\"minecraft:enchantments\"]}]");
                    return Command.SINGLE_SUCCESS;
                }))
                // /ghostspear settings [reset | <name> [<value>]]
                .then(Commands.literal("settings")
                    .executes(ctx -> listSettings(ctx.getSource()))
                    .then(Commands.literal("reset").executes(ctx -> resetSettings(ctx.getSource())))
                    .then(Commands.argument("name", StringArgumentType.word())
                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(SETTINGS.keySet(), builder))
                        .executes(ctx -> showSetting(ctx.getSource(), StringArgumentType.getString(ctx, "name")))
                        .then(Commands.argument("value", StringArgumentType.word())
                            .suggests((ctx, builder) ->
                                suggestValues(StringArgumentType.getString(ctx, "name"), builder))
                            .executes(ctx -> setSetting(ctx.getSource(),
                                StringArgumentType.getString(ctx, "name"),
                                StringArgumentType.getString(ctx, "value"))))))));

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            // (0) While you're in ghost state, other players can only hit your ghost, never you.
            if (!forwarding && entity instanceof ServerPlayer victim && VANISHED.contains(victim.getUUID())
                    && source.getEntity() instanceof ServerPlayer other && other != victim) {
                return false;
            }

            // (a) Someone (anyone, including you) hit a ghost: the OWNER takes the damage. The hit itself is
            //     allowed to succeed (red flash, crit particles, wind burst); the ghost has a huge health pool,
            //     is healed and pinned in place every tick, so it takes no real damage or knockback.
            UUID ownerId = OWNER_OF.get(entity.getUUID());
            if (ownerId != null) {
                MinecraftServer server = entity.level().getServer();
                if (server != null) {
                    ServerPlayer owner = server.getPlayerList().getPlayer(ownerId);
                    if (owner != null && amount > 0 && owner.level() instanceof ServerLevel ownerLevel) {
                        forwarding = true;
                        try {
                            owner.hurtServer(ownerLevel, source, amount);
                        } finally {
                            forwarding = false;
                        }
                    }
                }
                return entity.getHealth() - amount > 0.5f; // never let the ghost die
            }

            // (b) Attacks made by a player in ghost state / holding the ghost spear.
            if (!(source.getEntity() instanceof ServerPlayer attacker) || entity == attacker || snapBusy) return true;
            if (!(attacker.level() instanceof ServerLevel level)) return true;
            boolean spear = source.getDirectEntity() == attacker && isGhostSpear(attacker.getMainHandItem());

            // A hit with the spear while a ghost is out: snap, and ONLY this entity takes snap damage.
            // A charge-attack hit (you're using the item) always snaps; a left-click jab only if left_click_snaps.
            if (spear && GHOST_OF.containsKey(attacker.getUUID()) && (leftClickSnaps || attacker.isUsingItem())) {
                boolean creativeTarget = entity instanceof Player p && p.getAbilities().invulnerable;
                float damage = creativeTarget ? 0.0f
                    : (snapDamageEnabled ? snapDamage(level.getServer(), attacker) : amount);
                snapGhost(level.getServer(), attacker, level);
                if (damage > 0.0f) {
                    snapBusy = true;
                    try {
                        entity.hurtServer(level, source, damage);
                    } finally {
                        snapBusy = false;
                    }
                }
                return false; // the normal hit is replaced by the snap damage
            }

            // In ghost state, and while the ghost is still lingering after a snap, you can't hurt anyone.
            if (!canAttackInGhostState
                    && (VANISHED.contains(attacker.getUUID()) || SNAPS.containsKey(attacker.getUUID()))) {
                return false;
            }
            return true;
        });

        // Breaking blocks in ghost state: cancelled, and the server puts the block back (like WorldGuard).
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) ->
            canBreakBlocks || !VANISHED.contains(player.getUUID()));

        // Cleanup
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer p && p.level().getServer() != null) {
                endGhostNow(p.level().getServer(), p.getUUID(), p);
                CHARGE_HELD.remove(p.getUUID());
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer p = handler.getPlayer();
            endGhostNow(server, p.getUUID(), p);
            PREV_POS.remove(p.getUUID());
            CHARGE_HELD.remove(p.getUUID());
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer p = handler.getPlayer();
            if (!VANISHED.contains(p.getUUID())) {
                p.setSilent(false); // left over from before a restart
            }
            p.removeTag(LUNGE_TAG);
            discardOrphans(server, "ghostspear_" + p.getStringUUID());
        });

        // Per-tick work
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            List<ServerPlayer> players = server.getPlayerList().getPlayers();

            // Detect vanilla lunges (the hidden enchantment tags the player when one happens)
            for (ServerPlayer p : players) {
                if (p.entityTags().contains(LUNGE_TAG)) {
                    p.removeTag(LUNGE_TAG);
                    if (isGhostSpear(p.getMainHandItem())) {
                        onLunge(server, p);
                    }
                }
            }

            // Charge attack held, then released: snap automatically (no damage).
            for (ServerPlayer p : players) {
                UUID id = p.getUUID();
                boolean charging = GHOST_OF.containsKey(id) && p.isUsingItem() && isGhostSpear(p.getUseItem());
                if (charging) {
                    CHARGE_HELD.put(id, p.getTicksUsingItem());
                } else {
                    Integer held = CHARGE_HELD.remove(id);
                    if (held != null && chargeAutoSnapTicks > 0 && held >= chargeAutoSnapTicks
                            && GHOST_OF.containsKey(id) && p.level() instanceof ServerLevel l) {
                        snapGhost(server, p, l);
                    }
                }
            }

            // A ghost that has been out too long snaps by itself.
            if (ghostTimeLimitSeconds > 0) {
                for (UUID ownerId : new ArrayList<>(GHOST_OF.keySet())) {
                    int age = GHOST_AGE.merge(ownerId, 1, Integer::sum);
                    if (age >= ghostTimeLimitSeconds * 20) {
                        ServerPlayer p = server.getPlayerList().getPlayer(ownerId);
                        if (p != null && p.level() instanceof ServerLevel l) {
                            snapGhost(server, p, l);
                        }
                    }
                }
            }

            for (ServerPlayer p : players) {
                PREV_POS.put(p.getUUID(), p.position());
            }

            pinGhosts(server);
            tickSnaps(server);

            // Re-evaluate who can see players that just vanished / reappeared
            Iterator<UUID> it = REFRESH.iterator();
            while (it.hasNext()) {
                UUID id = it.next();
                it.remove();
                ServerPlayer p = server.getPlayerList().getPlayer(id);
                if (p != null && p.isAlive() && p.level() instanceof ServerLevel l) {
                    l.getChunkSource().move(p); // re-checks who can see this player; no chunk reload
                }
            }
        });
    }

    // ------------------------------------------------------------------ lunge
    private static void onLunge(MinecraftServer server, ServerPlayer p) {
        if (!(p.level() instanceof ServerLevel level)) return;
        Long snapped = SNAP_TICK.get(p.getUUID());
        if (snapped != null && level.getGameTime() - snapped <= 2) return; // this attack already snapped the ghost
        if (SNAPS.containsKey(p.getUUID())) return;                        // the old ghost is still lingering

        if (GHOST_OF.containsKey(p.getUUID())) {
            if (leftClickSnaps) {
                snapGhost(server, p, level);
            }
        } else {
            if (snapCooldownTicks > 0 && snapped != null && level.getGameTime() - snapped < snapCooldownTicks) return;
            startGhost(server, p, PREV_POS.getOrDefault(p.getUUID(), p.position()));
        }
    }

    // ------------------------------------------------------------------ ghost handling
    private static void startGhost(MinecraftServer server, ServerPlayer player, Vec3 where) {
        UUID ghostId = UUID.randomUUID();
        String owner = player.getStringUUID();
        String ghost = ghostId.toString();
        String name = player.getName().getString();

        String props = skinProperties(player);
        String nbt = "{UUID:" + intArray(ghostId)
            + ",Tags:[\"ghostspear_" + owner + "\"]"
            + ",profile:{name:\"" + name + "\",id:" + intArray(player.getUUID())
            + (props.isEmpty() ? "" : ",properties:[" + props + "]") + "}"
            + String.format(Locale.ROOT, ",Rotation:[%.2ff,%.2ff]", player.getYRot(), player.getXRot())
            + ",immovable:1b,hide_description:1b,Invulnerable:0b"
            + ",attributes:[{id:\"minecraft:max_health\",base:1000000.0d}],Health:1000000.0f"
            + ",CustomName:{text:\"" + name + "\"},CustomNameVisible:1b}";

        run(server, "execute as " + owner + " at @s run summon minecraft:mannequin ~ ~ ~ " + nbt);
        run(server, String.format(Locale.ROOT, "tp %s %.4f %.4f %.4f %.2f %.2f", ghost,
            where.x, where.y, where.z, player.getYRot(), player.getXRot()));
        for (String slot : new String[] { "armor.head", "armor.chest", "armor.legs", "armor.feet",
                                          "weapon.mainhand", "weapon.offhand" }) {
            run(server, "item replace entity " + ghost + " " + slot + " from entity " + owner + " " + slot);
        }

        // Vanish: never tracked by other players. (Still shown in the tab list.)
        VANISHED.add(player.getUUID());
        if (silentInGhostState) {
            player.setSilent(true);
        }
        REFRESH.add(player.getUUID());

        GHOST_OF.put(player.getUUID(), ghostId);
        OWNER_OF.put(ghostId, player.getUUID());
        GHOST_POS.put(ghostId, where);
        GHOST_AGE.put(player.getUUID(), 0);
    }

    /** Keeps every ghost perfectly still (no knockback) and at full health. */
    private static void pinGhosts(MinecraftServer server) {
        Iterator<Map.Entry<UUID, Vec3>> it = GHOST_POS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Vec3> entry = it.next();
            Entity ghost = findEntity(server, entry.getKey());
            if (ghost == null) {
                it.remove();
                continue;
            }
            Vec3 pos = entry.getValue();
            ghost.setDeltaMovement(Vec3.ZERO);
            if (ghost.position().distanceToSqr(pos) > 1.0E-6) {
                ghost.setPos(pos.x, pos.y, pos.z);
            }
            if (ghost instanceof LivingEntity living && living.getHealth() < living.getMaxHealth()) {
                living.setHealth(living.getMaxHealth());
            }
        }
    }

    /** Damage a snap would deal right now: proportional to how fast the ghost would fly to you. */
    private static float snapDamage(MinecraftServer server, ServerPlayer owner) {
        UUID ghostId = GHOST_OF.get(owner.getUUID());
        Entity ghost = ghostId == null ? null : findEntity(server, ghostId);
        if (ghost == null) return 0.0f;
        double speed = ghost.position().distanceTo(owner.position()) / snapTicks; // blocks per tick
        double damage = speed * damagePerSpeed;
        if (maxSnapDamage > 0) damage = Math.min(damage, maxSnapDamage);
        damage = Math.max(damage, minSnapDamage);
        return (float) damage;
    }

    /** Starts the snap. The animation and cleanup happen in tickSnaps. */
    private static void snapGhost(MinecraftServer server, ServerPlayer owner, ServerLevel level) {
        UUID ghostId = GHOST_OF.remove(owner.getUUID());
        if (ghostId == null) return;
        GHOST_AGE.remove(owner.getUUID());
        SNAPS.put(owner.getUUID(), new Snap(ghostId));
        SNAP_TICK.put(owner.getUUID(), level.getGameTime());
    }

    private static void tickSnaps(MinecraftServer server) {
        Iterator<Map.Entry<UUID, Snap>> it = SNAPS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Snap> entry = it.next();
            UUID ownerId = entry.getKey();
            Snap s = entry.getValue();
            ServerPlayer owner = server.getPlayerList().getPlayer(ownerId);
            Entity ghost = findEntity(server, s.ghostId);
            s.ticks++;

            if (owner == null || !owner.isAlive() || ghost == null || s.ticks >= lingerTicks) {
                finishSnap(server, ownerId, owner, s);
                it.remove();
                continue;
            }

            // Fly the ghost toward you on other players' screens only. The server's ghost never moves,
            // so on your own screen it stays where it is.
            if (s.ticks <= snapTicks) {
                Vec3 pos = ghost.position().lerp(owner.position(), (double) s.ticks / snapTicks);
                ClientboundEntityPositionSyncPacket move = new ClientboundEntityPositionSyncPacket(
                    ghost.getId(),
                    new PositionMoveRotation(pos, Vec3.ZERO, ghost.getYRot(), ghost.getXRot()),
                    false);
                for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                    if (other != owner && other.level() == ghost.level()) other.connection.send(move);
                }
            }

            // It has arrived: you reappear.
            if (s.ticks == snapTicks && VANISHED.remove(ownerId)) {
                owner.setSilent(false);
                REFRESH.add(ownerId);
            }

            // Remove the ghost for everyone but you.
            if (s.ticks == snapTicks + animSettleTicks) {
                ClientboundRemoveEntitiesPacket remove = new ClientboundRemoveEntitiesPacket(ghost.getId());
                for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                    if (other != owner) other.connection.send(remove);
                }
            }
        }
    }

    private static void finishSnap(MinecraftServer server, UUID ownerId, ServerPlayer owner, Snap s) {
        OWNER_OF.remove(s.ghostId);
        GHOST_POS.remove(s.ghostId);
        Entity ghost = findEntity(server, s.ghostId);
        if (ghost != null) ghost.discard();
        if (VANISHED.remove(ownerId) && owner != null) {
            owner.setSilent(false);
            REFRESH.add(ownerId);
        }
    }

    /** Ends everything immediately (death, disconnect). */
    private static void endGhostNow(MinecraftServer server, UUID ownerId, ServerPlayer player) {
        UUID ghostId = GHOST_OF.remove(ownerId);
        Snap s = SNAPS.remove(ownerId);
        GHOST_AGE.remove(ownerId);
        if (s != null) ghostId = s.ghostId;
        if (ghostId == null) return;
        OWNER_OF.remove(ghostId);
        GHOST_POS.remove(ghostId);
        Entity ghost = findEntity(server, ghostId);
        if (ghost != null) ghost.discard();
        if (VANISHED.remove(ownerId) && player != null) {
            player.setSilent(false);
            REFRESH.add(ownerId);
        }
    }

    private static Entity findEntity(MinecraftServer server, UUID id) {
        for (ServerLevel level : server.getAllLevels()) {
            Entity e = level.getEntity(id);
            if (e != null) return e;
        }
        return null;
    }

    private static void discardOrphans(MinecraftServer server, String tag) {
        List<Entity> found = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity e : level.getAllEntities()) {
                if (e.entityTags().contains(tag)) found.add(e);
            }
        }
        for (Entity e : found) e.discard();
    }

    // ------------------------------------------------------------------ helpers
    /** The player's skin, as SNBT property entries, so the ghost looks exactly like them. */
    private static String skinProperties(ServerPlayer player) {
        StringBuilder sb = new StringBuilder();
        for (Property prop : player.getGameProfile().properties().get("textures")) {
            if (sb.length() > 0) sb.append(',');
            sb.append("{name:\"textures\",value:\"").append(prop.value()).append('"');
            if (prop.signature() != null) {
                sb.append(",signature:\"").append(prop.signature()).append('"');
            }
            sb.append('}');
        }
        return sb.toString();
    }

    private static boolean isGhostSpear(ItemStack stack) {
        return level(stack, MARKER) > 0;
    }

    /** Level of the enchantment with the given id on a stack, 0 if absent. */
    private static int level(ItemStack stack, String id) {
        if (stack.isEmpty()) return 0;
        for (Object2IntMap.Entry<?> entry : stack.getEnchantments().entrySet()) {
            Object holder = entry.getKey();
            if (holder instanceof Holder<?> h && h.getRegisteredName().equals(id)) {
                return entry.getIntValue();
            }
        }
        return 0;
    }

    private static void run(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private static String intArray(UUID id) {
        long m = id.getMostSignificantBits();
        long l = id.getLeastSignificantBits();
        return "[I;" + (int) (m >> 32) + "," + (int) m + "," + (int) (l >> 32) + "," + (int) l + "]";
    }
}
