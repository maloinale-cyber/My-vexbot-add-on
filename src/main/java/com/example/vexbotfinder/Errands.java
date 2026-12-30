package com.example.vexbotfinder;

import net.minecraft.block.Blocks;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.border.WorldBorder;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Short opening jobs: loot a chest or run away. Gathering starts afterwards. */
public final class Errands {
    private Errands() {}

    private static final class Errand {
        boolean loot, hunt;
        BlockPos goal;
        long end;
        int looted;
        final java.util.Set<BlockPos> visited = new java.util.HashSet<>();
    }
    private static final java.util.Set<UUID> MANAGED = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Errand> ERRANDS = new ConcurrentHashMap<>();

    public static void start(MinecraftServer server, String team, boolean loot) {
        for (ServerPlayerEntity bot : TeamBots.botsOf(server, team)) {
            FinderManager.stopBot(bot.getUuid());
            GearBrain.forget(bot.getUuid());
            ServerWorld world = bot.getEntityWorld();
            Errand e = new Errand();
            e.loot = loot;
            e.end = world.getTime() + 600; // give up after 30 seconds
            e.goal = loot ? findChest(world, bot, e) : fleePoint(world, bot);
            ERRANDS.put(bot.getUuid(), e);
            MANAGED.add(bot.getUuid());
        }
    }

    /** Endgame: walk toward the closest opponent until VexBot can take over. */
    public static void hunt(MinecraftServer server, String team) {
        for (ServerPlayerEntity bot : TeamBots.botsOf(server, team)) {
            FinderManager.stopBot(bot.getUuid());
            GearBrain.forget(bot.getUuid());
            Errand e = new Errand();
            e.hunt = true;
            ERRANDS.put(bot.getUuid(), e);
            MANAGED.add(bot.getUuid());
        }
    }

    private static boolean opponentNear(ServerWorld world, ServerPlayerEntity bot) {
        for (ServerPlayerEntity o : world.getPlayers()) {
            if (o != bot && !o.isSpectator() && !o.isDead() && o.squaredDistanceTo(bot) < 144) return true;
        }
        return false;
    }

    /** Is the bot outside the border, or about to be? */
    static boolean nearBorder(ServerWorld world, ServerPlayerEntity bot) {
        WorldBorder b = world.getWorldBorder();
        double half = b.getSize() / 2;
        double far = Math.max(Math.abs(bot.getX() - b.getCenterX()), Math.abs(bot.getZ() - b.getCenterZ()));
        return far > half - Math.min(6, half * 0.3);
    }

    public static void forget(UUID id) { ERRANDS.remove(id); }

    public static void tick(MinecraftServer server) {
        // Every bot, busy or idle, gets away from the border first
        for (UUID id : MANAGED) {
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(id);
            if (bot == null || bot.isDead() || bot.isSpectator()) continue;
            ServerWorld world = bot.getEntityWorld();
            Survival.feed(bot, world.getTime()); // every bot eats, whatever it is doing
            if (!nearBorder(world, bot)) {
                // nothing left to do: come back up, unless someone is close enough to fight
                if (!ERRANDS.containsKey(id) && !FinderManager.busy(id) && !GearBrain.active(id)
                        && !opponentNear(world, bot)
                        && !Survival.tick(bot, world) // idle bots still gather food
                        && Walker.underground(bot, world)) {
                    Walker.climb(bot, world);
                }
                continue;
            }
            WorldBorder b = world.getWorldBorder();
            Walker.step(bot, world, new Vec3d(b.getCenterX(), bot.getY(), b.getCenterZ()));
        }
        for (Map.Entry<UUID, Errand> entry : ERRANDS.entrySet()) {
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(entry.getKey());
            if (bot == null || bot.isDead()) continue;
            ServerWorld world = bot.getEntityWorld();
            Errand e = entry.getValue();
            if (nearBorder(world, bot)) continue;
            if (e.hunt) {
                ServerPlayerEntity prey = null;
                for (ServerPlayerEntity o : world.getPlayers()) {
                    if (o == bot || o.isSpectator() || o.isCreative() || o.isDead()) continue;
                    if (prey == null || o.squaredDistanceTo(bot) < prey.squaredDistanceTo(bot)) prey = o;
                }
                if (prey != null && prey.squaredDistanceTo(bot) > 100) {
                    if (Walker.underground(bot, world)) Walker.climb(bot, world);
                    else Walker.step(bot, world, prey.getEntityPos());
                }
                continue;
            }
            boolean done = e.goal == null || world.getTime() > e.end;
            if (!done && !e.loot && Walker.underground(bot, world)) {
                Walker.climb(bot, world); // surface before running anywhere
                e.end = world.getTime() + 600;
                continue;
            }
            if (!done) {
                Vec3d target = Vec3d.ofCenter(e.goal);
                if (!e.loot) target = new Vec3d(target.x, bot.getEyeY(), target.z); // stay at ground level
                if (bot.getEyePos().distanceTo(target) <= (e.loot ? 3.5 : 3.0)) {
                    if (e.loot) takeSome(bot, world, e.goal);
                    done = true;
                    if (e.loot) done = !nextChest(world, bot, e);
                } else {
                    Walker.step(bot, world, target);
                }
            }
            // one chest it could not reach should not end the looting
            if (done && e.loot && e.goal != null && world.getTime() > e.end) done = !nextChest(world, bot, e);
            if (done) {
                ERRANDS.remove(entry.getKey());
                GearBrain.startOne(entry.getKey());
            }
        }
    }

    /** Moves on to another chest, up to four per bot. */
    private static boolean nextChest(ServerWorld world, ServerPlayerEntity bot, Errand e) {
        e.visited.add(e.goal);
        if (++e.looted >= 4) return false;
        e.goal = findChest(world, bot, e);
        e.end = world.getTime() + 300;
        return e.goal != null;
    }

    private static BlockPos findChest(ServerWorld world, ServerPlayerEntity bot, Errand e) {
        WorldBorder b = world.getWorldBorder();
        BlockPos c = BlockPos.ofFloored(b.getCenterX(), bot.getY(), b.getCenterZ());
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.iterate(c.add(-3, -6, -3), c.add(3, 8, 3))) {
            if (!world.getBlockState(p).isOf(Blocks.CHEST)) continue;
            if (!(world.getBlockEntity(p) instanceof Inventory inv) || inv.isEmpty()) continue;
            if (e.visited.contains(p)) continue;
            int claims = 0; // spread the bots over different chests
            for (Errand other : ERRANDS.values()) if (p.equals(other.goal)) claims++;
            double score = claims * 100 + p.getSquaredDistance(bot.getBlockPos()) + world.getRandom().nextInt(30);
            if (score < bestScore) { bestScore = score; best = p.toImmutable(); }
        }
        return best;
    }

    private static void takeSome(ServerPlayerEntity bot, ServerWorld world, BlockPos p) {
        if (!(world.getBlockEntity(p) instanceof Inventory inv)) return;
        int taken = 0;
        for (int i = 0; i < inv.size() && taken < 3; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            ItemStack got = inv.removeStack(i);
            if (!wear(bot, got)) bot.getInventory().offerOrDrop(got);
            taken++;
        }
        inv.markDirty();
    }

    private static boolean wear(ServerPlayerEntity bot, ItemStack s) {
        EquipmentSlot slot = null;
        if (s.isOf(Items.IRON_HELMET) || s.isOf(Items.DIAMOND_HELMET)) slot = EquipmentSlot.HEAD;
        if (s.isOf(Items.IRON_CHESTPLATE) || s.isOf(Items.DIAMOND_CHESTPLATE)) slot = EquipmentSlot.CHEST;
        if (s.isOf(Items.IRON_LEGGINGS) || s.isOf(Items.DIAMOND_LEGGINGS)) slot = EquipmentSlot.LEGS;
        if (s.isOf(Items.IRON_BOOTS) || s.isOf(Items.DIAMOND_BOOTS)) slot = EquipmentSlot.FEET;
        if (slot == null || !bot.getEquippedStack(slot).isEmpty()) return false;
        bot.equipStack(slot, s);
        return true;
    }

    private static BlockPos fleePoint(ServerWorld world, ServerPlayerEntity bot) {
        WorldBorder b = world.getWorldBorder();
        Vec3d here = bot.getEntityPos();
        Vec3d dir = new Vec3d(here.x - b.getCenterX(), 0, here.z - b.getCenterZ()).normalize();
        ServerPlayerEntity near = null;
        for (ServerPlayerEntity o : world.getPlayers()) {
            if (o == bot || o.isSpectator() || o.squaredDistanceTo(bot) > 400) continue;
            if (near == null || o.squaredDistanceTo(bot) < near.squaredDistanceTo(bot)) near = o;
        }
        if (near != null) dir = dir.add(new Vec3d(here.x - near.getX(), 0, here.z - near.getZ()).normalize()).normalize();
        for (int dist = 60; dist > 0; dist -= 15) {
            int x = (int) Math.floor(here.x + dir.x * dist), z = (int) Math.floor(here.z + dir.z * dist);
            BlockPos p = new BlockPos(x, bot.getBlockY(), z);
            if (b.contains(p)) return p;
        }
        return BlockPos.ofFloored(b.getCenterX(), here.y, b.getCenterZ());
    }
}
