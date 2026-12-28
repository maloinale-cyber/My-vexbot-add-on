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

    private static final class Errand { boolean loot; BlockPos goal; long end; }
    private static final Map<UUID, Errand> ERRANDS = new ConcurrentHashMap<>();

    public static void start(MinecraftServer server, String team, boolean loot) {
        for (ServerPlayerEntity bot : TeamBots.botsOf(server, team)) {
            FinderManager.stopBot(bot.getUuid());
            GearBrain.forget(bot.getUuid());
            ServerWorld world = bot.getEntityWorld();
            Errand e = new Errand();
            e.loot = loot;
            e.end = world.getTime() + 600; // give up after 30 seconds
            e.goal = loot ? findChest(world, bot) : fleePoint(world, bot);
            ERRANDS.put(bot.getUuid(), e);
        }
    }

    public static void forget(UUID id) { ERRANDS.remove(id); }

    public static void tick(MinecraftServer server) {
        for (Map.Entry<UUID, Errand> entry : ERRANDS.entrySet()) {
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(entry.getKey());
            if (bot == null || bot.isDead()) continue;
            ServerWorld world = bot.getEntityWorld();
            Errand e = entry.getValue();
            boolean done = e.goal == null || world.getTime() > e.end;
            if (!done) {
                Vec3d target = Vec3d.ofCenter(e.goal);
                if (bot.getEyePos().distanceTo(target) <= (e.loot ? 3.5 : 3.0)) {
                    if (e.loot) takeSome(bot, world, e.goal);
                    done = true;
                } else {
                    Walker.step(bot, world, target);
                }
            }
            if (done) {
                ERRANDS.remove(entry.getKey());
                GearBrain.startOne(entry.getKey());
            }
        }
    }

    private static BlockPos findChest(ServerWorld world, ServerPlayerEntity bot) {
        WorldBorder b = world.getWorldBorder();
        BlockPos c = BlockPos.ofFloored(b.getCenterX(), bot.getY(), b.getCenterZ());
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.iterate(c.add(-3, -6, -3), c.add(3, 8, 3))) {
            if (!world.getBlockState(p).isOf(Blocks.CHEST)) continue;
            if (!(world.getBlockEntity(p) instanceof Inventory inv) || inv.isEmpty()) continue;
            double score = p.getSquaredDistance(bot.getBlockPos()) + world.getRandom().nextInt(60);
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
