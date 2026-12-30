package com.example.ghostspear;

import com.mojang.authlib.properties.Property;
import com.mojang.brigadier.Command;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Ghost Spear: a diamond spear (with vanilla Lunge) plus a hidden marker enchantment.
 *  - Vanilla lunge (left-click jab) with no ghost out: a ghost copy stays where you were, and you VANISH
 *    (other players' clients are never told you exist; no sounds; you stay in the tab list).
 *  - Lunge again: the ghost SNAPS to you.
 *  - Hit something with the spear (jab or charge) while a ghost is out: the ghost SNAPS to you, and ONLY the
 *    entity you hit takes snap damage, based on how fast the snap is (distance / snap time).
 *  - Hold the charge attack and release: the ghost SNAPS to you (no damage).
 *  - Other players see the ghost fly to you, then you reappear. On YOUR screen the ghost does not
 *    move: it stands still until it disappears, about 1 second after the snap.
 *  - In ghost state you can't hurt anyone. Other players can only hit your ghost: it reacts like a normal
 *    player (red flash, crit particles, wind burst) but takes no knockback and no real damage; YOU take the damage.
 *  - Mobs can't target you or the ghost. Wind charges work normally in ghost state.
 */
public class GhostSpearMod implements ModInitializer {
    private static final String MARKER = "ghostspear:ghost";
    private static final String LUNGE_TAG = "ghostspear_lunged";

    private static final int LINGER_TICKS = 20;             // the ghost stays on your own screen for ~1 s
    private static final int SNAP_TICKS = 1;                // snap speed: what others see AND what damage uses
    private static final int ANIM_SETTLE = 3;               // lets their client finish smoothing before removal
    private static final int CHARGE_AUTO_SNAP_TICKS = 20;    // hold the charge attack this long, then release: auto snap
    private static final double DAMAGE_PER_SPEED = 120;     // health per (block per tick) of snap speed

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
        return VANISHED.contains(id) || OWNER_OF.containsKey(id);
    }

    @Override
    public void onInitialize() {
        // /ghostspear give : a diamond spear with Lunge III and the hidden marker enchantment
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
            dispatcher.register(Commands.literal("ghostspear")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("give").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    run(ctx.getSource().getServer(), "give " + p.getStringUUID()
                        + " minecraft:diamond_spear[enchantments={\"minecraft:lunge\":3,\"" + MARKER + "\":1},"
                        + "tooltip_display={hidden_components:[\"minecraft:enchantments\"]}]");
                    return Command.SINGLE_SUCCESS;
                }))));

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

            // Jab or charge hit with a ghost out: snap, and ONLY this entity takes snap damage.
            if (spear && GHOST_OF.containsKey(attacker.getUUID())) {
                boolean creativeTarget = entity instanceof Player p && p.getAbilities().invulnerable;
                float damage = creativeTarget ? 0.0f : snapDamage(level.getServer(), attacker);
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
            if (VANISHED.contains(attacker.getUUID()) || SNAPS.containsKey(attacker.getUUID())) return false;
            return true;
        });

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
                    if (held != null && held >= CHARGE_AUTO_SNAP_TICKS && GHOST_OF.containsKey(id)
                            && p.level() instanceof ServerLevel l) {
                        snapGhost(server, p, l);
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
            snapGhost(server, p, level);
        } else {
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

        // Vanish: never tracked by other players, and silent. (Still shown in the tab list.)
        VANISHED.add(player.getUUID());
        player.setSilent(true);
        REFRESH.add(player.getUUID());

        GHOST_OF.put(player.getUUID(), ghostId);
        OWNER_OF.put(ghostId, player.getUUID());
        GHOST_POS.put(ghostId, where);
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
        double speed = ghost.position().distanceTo(owner.position()) / SNAP_TICKS; // blocks per tick
        return (float) (speed * DAMAGE_PER_SPEED);
    }

    /** Starts the snap. The animation and cleanup happen in tickSnaps. */
    private static void snapGhost(MinecraftServer server, ServerPlayer owner, ServerLevel level) {
        UUID ghostId = GHOST_OF.remove(owner.getUUID());
        if (ghostId == null) return;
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

            if (owner == null || !owner.isAlive() || ghost == null || s.ticks >= LINGER_TICKS) {
                finishSnap(server, ownerId, owner, s);
                it.remove();
                continue;
            }

            // Fly the ghost toward you on other players' screens only. The server's ghost never moves,
            // so on your own screen it stays where it is.
            if (s.ticks <= SNAP_TICKS) {
                Vec3 pos = ghost.position().lerp(owner.position(), (double) s.ticks / SNAP_TICKS);
                ClientboundEntityPositionSyncPacket move = new ClientboundEntityPositionSyncPacket(
                    ghost.getId(),
                    new PositionMoveRotation(pos, Vec3.ZERO, ghost.getYRot(), ghost.getXRot()),
                    false);
                for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                    if (other != owner && other.level() == ghost.level()) other.connection.send(move);
                }
            }

            // It has arrived: you reappear.
            if (s.ticks == SNAP_TICKS && VANISHED.remove(ownerId)) {
                owner.setSilent(false);
                REFRESH.add(ownerId);
            }

            // Remove the ghost for everyone but you.
            if (s.ticks == SNAP_TICKS + ANIM_SETTLE) {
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
