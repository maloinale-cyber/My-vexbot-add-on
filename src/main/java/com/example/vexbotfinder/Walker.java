package com.example.vexbotfinder;

import net.minecraft.block.BlockState;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Walking with gravity, one-block jumps and timed block breaking. */
public final class Walker {
    private Walker() {}

    private static final double SPEED = 0.21;

    private static final class Dig { BlockPos pos; int done, needed; long last; }
    private static final Map<UUID, Dig> DIGS = new ConcurrentHashMap<>();

    static boolean passable(ServerWorld world, BlockPos p) {
        return world.getBlockState(p).getCollisionShape(world, p).isEmpty();
    }

    /** Mines one tick of the block. Returns true once it has broken. */
    static boolean mine(ServerPlayerEntity bot, ServerWorld world, BlockPos p, boolean keep) {
        BlockState s = world.getBlockState(p);
        if (s.isAir() || s.getHardness(world, p) < 0) return false;
        Dig d = DIGS.computeIfAbsent(bot.getUuid(), k -> new Dig());
        if (!p.equals(d.pos) || world.getTime() - d.last > 5) {
            hold(bot, FinderManager.bestTool(bot, s));
            ItemStack tool = bot.getMainHandStack();
            float speed = Math.max(1f, tool.getMiningSpeedMultiplier(s));
            float factor = (s.isToolRequired() && !tool.isSuitableFor(s)) ? 100f : 30f;
            d.pos = p.toImmutable();
            d.done = 0;
            d.needed = Math.max(1, Math.round(s.getHardness(world, p) * factor / speed));
        }
        d.last = world.getTime();
        if (d.done % 5 == 0) bot.swingHand(Hand.MAIN_HAND);
        if (++d.done < d.needed) {
            world.setBlockBreakingInfo(bot.getId(), p, d.done * 10 / d.needed);
            return false;
        }
        world.setBlockBreakingInfo(bot.getId(), p, -1);
        DIGS.remove(bot.getUuid());
        FinderManager.breakBlock(bot, world, p, keep);
        return true;
    }

    private static void hold(ServerPlayerEntity bot, ItemStack best) {
        for (int i = 0; i < bot.getInventory().size(); i++) {
            if (bot.getInventory().getStack(i) == best && best != bot.getMainHandStack()) {
                ItemStack tool = best.copy();
                bot.getInventory().setStack(i, bot.getMainHandStack().copy());
                bot.equipStack(EquipmentSlot.MAINHAND, tool);
                return;
            }
        }
    }

    static void step(ServerPlayerEntity bot, ServerWorld world, Vec3d target) {
        Vec3d pos = bot.getEntityPos();
        BlockPos under = BlockPos.ofFloored(pos.x, pos.y - 0.05, pos.z);
        boolean inWater = !world.getFluidState(bot.getBlockPos()).isEmpty();
        if (!inWater && passable(world, under) && world.getFluidState(under).isEmpty()) {
            move(bot, pos.x, Math.max(under.getY(), pos.y - 0.45), pos.z);
            return;
        }
        double dx = target.x - pos.x, dz = target.z - pos.z;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 0.5) {
            if (target.y < pos.y - 1) mine(bot, world, under, false);
            return;
        }
        double nx = pos.x + dx / len * SPEED, nz = pos.z + dz / len * SPEED;
        BlockPos next = BlockPos.ofFloored(nx, pos.y + 0.01, nz);
        Survival.plugLava(bot, world, next);
        if (passable(world, next) && passable(world, next.up())) {
            if (target.y < pos.y - 1.5 && !passable(world, next.down())) mine(bot, world, next.down(), false);
            else move(bot, nx, pos.y, nz);
        } else if (target.y >= pos.y - 0.5 && passable(world, next.up()) && passable(world, next.up(2))
                && passable(world, bot.getBlockPos().up(2))) {
            move(bot, nx, next.getY() + 1, nz);
        } else {
            mine(bot, world, passable(world, next.up()) ? next : next.up(), false);
        }
    }

    private static void move(ServerPlayerEntity bot, double x, double y, double z) {
        float yaw = (float) Math.toDegrees(Math.atan2(-(x - bot.getX()), z - bot.getZ()));
        if (Math.abs(x - bot.getX()) + Math.abs(z - bot.getZ()) < 0.01) yaw = bot.getYaw();
        bot.setVelocity(Vec3d.ZERO);
        bot.fallDistance = 0;
        bot.refreshPositionAndAngles(x, y, z, yaw, 0);
    }
}
