package com.example.ghostspear;

import com.mojang.authlib.properties.Property;
import com.mojang.brigadier.Command;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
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
 *  - Lunge again: the ghost disappears and you reappear.
 *  - Charge attack (hold right-click) with a ghost out: the first hit snaps the ghost and one-shots.
 *  - Jab hit while a ghost is out: the ghost snaps (no damage: you can't hurt anyone in ghost state).
 *  - Other players can only hit your ghost (which hurts you), never you. Mobs can't see you or the ghost.
 */
public class GhostSpearMod implements ModInitializer {
    private static final String MARKER = "ghostspear:ghost";
    private static final String LUNGE_TAG = "ghostspear_lunged";

    private static final Map<UUID, UUID> GHOST_OF = new HashMap<>(); // owner -> ghost entity
    private static final Map<UUID, UUID> OWNER_OF = new HashMap<>(); // ghost entity -> owner
    private static final Map<UUID, Vec3> PREV_POS = new HashMap<>();
    private static final Map<UUID, Long> SNAP_TICK = new HashMap<>();
    private static final Set<UUID> CHARGING = new HashSet<>();  // charge attacks that started with a ghost out
    private static final Set<UUID> VANISHED = new HashSet<>();  // owners currently hidden from everyone else
    private static final Set<UUID> REFRESH = new HashSet<>();   // owners whose tracking needs re-evaluating
    private static boolean oneShotBusy = false;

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

        // Charge attack (right-click and hold): remember that it started with a ghost out
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (hand != InteractionHand.MAIN_HAND || world.isClientSide()) return InteractionResult.PASS;
            if (!(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
            if (GHOST_OF.containsKey(sp.getUUID()) && isGhostSpear(sp.getMainHandItem())) {
                CHARGING.add(sp.getUUID());
            }
            return InteractionResult.PASS;
        });

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            // (0) While you're in ghost state, other players can only hit your ghost, never you.
            if (entity instanceof ServerPlayer victim && VANISHED.contains(victim.getUUID())
                    && source.getEntity() instanceof ServerPlayer other && other != victim) {
                return false;
            }

            // (a) Someone hit a ghost: the owner takes the damage instead.
            UUID ownerId = OWNER_OF.get(entity.getUUID());
            if (ownerId != null) {
                if (source.getEntity() != null && source.getEntity().getUUID().equals(ownerId)) return false;
                MinecraftServer server = entity.level().getServer();
                if (server != null) {
                    ServerPlayer owner = server.getPlayerList().getPlayer(ownerId);
                    if (owner != null && amount > 0 && owner.level() instanceof ServerLevel ownerLevel) {
                        owner.hurtServer(ownerLevel, source, amount);
                    }
                }
                return false; // the ghost itself never takes damage
            }

            // (b) Attacks made by a player holding the ghost spear / in ghost state.
            if (!(source.getEntity() instanceof ServerPlayer attacker) || entity == attacker || oneShotBusy) return true;
            if (!(attacker.level() instanceof ServerLevel level)) return true;
            boolean melee = source.getDirectEntity() == attacker;
            boolean spear = melee && isGhostSpear(attacker.getMainHandItem());
            boolean creativeTarget = entity instanceof Player p && p.getAbilities().invulnerable;

            // Charge attack that started with a ghost out: the hit snaps the ghost and one-shots.
            if (spear && attacker.isUsingItem() && CHARGING.contains(attacker.getUUID())) {
                if (creativeTarget) return true;
                if (GHOST_OF.containsKey(attacker.getUUID())) {
                    endGhost(level.getServer(), attacker.getUUID(), attacker);
                    SNAP_TICK.put(attacker.getUUID(), level.getGameTime());
                }
                oneShotBusy = true;
                try {
                    entity.hurtServer(level, source, entity.getMaxHealth() + 1000.0f);
                } finally {
                    oneShotBusy = false;
                }
                return false;
            }

            // In ghost state you can't hurt anyone. A jab with the spear still snaps the ghost back.
            if (VANISHED.contains(attacker.getUUID())) {
                if (spear) {
                    endGhost(level.getServer(), attacker.getUUID(), attacker);
                    SNAP_TICK.put(attacker.getUUID(), level.getGameTime());
                }
                return false;
            }
            return true;
        });

        // Cleanup
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer p && p.level().getServer() != null) {
                endGhost(p.level().getServer(), p.getUUID(), p);
                CHARGING.remove(p.getUUID());
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer p = handler.getPlayer();
            endGhost(server, p.getUUID(), p);
            PREV_POS.remove(p.getUUID());
            CHARGING.remove(p.getUUID());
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
            CHARGING.removeIf(id -> {
                ServerPlayer p = server.getPlayerList().getPlayer(id);
                return p == null || !p.isUsingItem();
            });
            for (ServerPlayer p : players) {
                PREV_POS.put(p.getUUID(), p.position());
            }

            // Re-evaluate who can see players that just vanished / reappeared
            Iterator<UUID> it = REFRESH.iterator();
            while (it.hasNext()) {
                UUID id = it.next();
                it.remove();
                ServerPlayer p = server.getPlayerList().getPlayer(id);
                if (p != null && p.isAlive() && p.level() instanceof ServerLevel l) {
                    l.getChunkSource().removeEntity(p);
                    l.getChunkSource().addEntity(p);
                }
            }
        });
    }

    // ------------------------------------------------------------------ lunge
    private static void onLunge(MinecraftServer server, ServerPlayer p) {
        long now = p.level() instanceof ServerLevel l ? l.getGameTime() : 0;
        Long snapped = SNAP_TICK.get(p.getUUID());
        if (snapped != null && now - snapped <= 2) return; // this attack already snapped the ghost

        if (GHOST_OF.containsKey(p.getUUID())) {
            endGhost(server, p.getUUID(), p);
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
            + ",immovable:1b,hide_description:1b,Invulnerable:0b"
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
    }

    private static boolean endGhost(MinecraftServer server, UUID ownerId, ServerPlayer player) {
        UUID ghostId = GHOST_OF.remove(ownerId);
        if (ghostId == null) return false;
        OWNER_OF.remove(ghostId);
        for (ServerLevel level : server.getAllLevels()) {
            Entity e = level.getEntity(ghostId);
            if (e != null) e.discard();
        }
        VANISHED.remove(ownerId);
        if (player != null) {
            player.setSilent(false);
            REFRESH.add(ownerId);
        }
        return true;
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
