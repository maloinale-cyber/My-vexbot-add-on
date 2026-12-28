package com.example.vexbotfinder;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.world.Heightmap;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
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

    private static final class Detour { Direction dir; long until; }
    private static final Map<UUID, Detour> DETOURS = new ConcurrentHashMap<>();

    /** Can the bot break this with what it carries? */
    private static boolean suitable(ServerPlayerEntity bot, ServerWorld world, BlockPos p) {
        BlockState s = world.getBlockState(p);
        if (s.getHardness(world, p) < 0) return false;
        return !s.isToolRequired() || FinderManager.bestTool(bot, s).isSuitableFor(s);
    }

    /**
     * One tick of walking, from block centre to block centre so the body never clips into walls.
     * Returns false when the direct way is blocked.
     */
    static boolean step(ServerPlayerEntity bot, ServerWorld world, Vec3d target) {
        if (unstick(bot, world)) return true;
        Vec3d pos = bot.getEntityPos();
        BlockPos cell = BlockPos.ofFloored(pos.x, pos.y + 0.01, pos.z);
        double cx = cell.getX() + 0.5, cz = cell.getZ() + 0.5;

        // Never stay inside a block (falling gravel, sand, a bad spawn)
        if (!passable(world, cell.up())) { mine(bot, world, cell.up(), false); return true; }
        if (!passable(world, cell)) { mine(bot, world, cell, false); return true; }

        boolean inWater = !world.getFluidState(cell).isEmpty();
        BlockPos under = cell.down();
        if (!inWater && passable(world, under) && world.getFluidState(under).isEmpty()) {
            if (Math.abs(pos.x - cx) > 0.05 || Math.abs(pos.z - cz) > 0.05) towards(bot, cx, pos.y, cz);
            else move(bot, cx, Math.max(under.getY(), pos.y - 0.45), cz);
            return true;
        }

        double dx = target.x - cx, dz = target.z - cz;
        if (Math.abs(dx) < 0.5 && Math.abs(dz) < 0.5) {
            if (target.y < pos.y - 1) mine(bot, world, under, false);
            return target.y <= pos.y + 1.5;
        }

        Direction east = dx >= 0 ? Direction.EAST : Direction.WEST;
        Direction south = dz >= 0 ? Direction.SOUTH : Direction.NORTH;
        Direction main = Math.abs(dx) > Math.abs(dz) ? east : south;
        Direction side = main == east ? south : east;

        List<Direction> order = new ArrayList<>();
        Detour detour = DETOURS.get(bot.getUuid());
        if (detour != null && world.getTime() < detour.until) order.add(detour.dir);
        order.add(main);
        order.add(side);
        order.add(side.getOpposite());
        order.add(main.getOpposite());

        // First look for a way that needs no missing tool; punch stone only if boxed in
        for (int pass = 0; pass < 2; pass++) {
            for (Direction dir : order) {
                if (!attempt(bot, world, target, cell, dir, pass == 1)) continue;
                if (dir == main) return true;
                if (detour == null || world.getTime() >= detour.until) {
                    Detour d = new Detour();
                    d.dir = dir;
                    d.until = world.getTime() + 30;
                    DETOURS.put(bot.getUuid(), d);
                }
                return false;
            }
        }
        return false;
    }

    private static boolean attempt(ServerPlayerEntity bot, ServerWorld world, Vec3d target,
                                   BlockPos cell, Direction dir, boolean force) {
        Vec3d pos = bot.getEntityPos();
        BlockPos next = cell.offset(dir);
        Survival.plugLava(bot, world, next);
        if (!world.getFluidState(next).isEmpty() && !force) return false;

        BlockPos dig = null;
        boolean jump = false;
        if (passable(world, next) && passable(world, next.up())) {
            // staircase down when the target is below
            if (target.y < pos.y - 1.5 && !passable(world, next.down())) dig = next.down();
            // no long drops
            if (!force && passable(world, next.down()) && passable(world, next.down(2))
                    && passable(world, next.down(3)) && passable(world, next.down(4))) return false;
        } else if (target.y >= pos.y - 0.5 && !passable(world, next) && passable(world, next.up())
                && passable(world, next.up(2))) {
            if (passable(world, cell.up(2))) jump = true;
            else dig = cell.up(2);
        } else {
            dig = passable(world, next.up()) ? next : next.up();
        }

        if (dig != null && !(force ? world.getBlockState(dig).getHardness(world, dig) >= 0
                : suitable(bot, world, dig))) return false;

        // line up with the middle of the block before going anywhere
        double cx = cell.getX() + 0.5, cz = cell.getZ() + 0.5;
        double off = dir.getAxis() == Direction.Axis.X ? Math.abs(pos.z - cz) : Math.abs(pos.x - cx);
        if (off > 0.05) towards(bot, cx, pos.y, cz);
        else if (dig != null) mine(bot, world, dig, false);
        else if (jump) move(bot, next.getX() + 0.5, next.getY() + 1, next.getZ() + 0.5);
        else towards(bot, next.getX() + 0.5, pos.y, next.getZ() + 0.5);
        return true;
    }

    /** Frees a suffocating bot. Returns true if it had to. */
    static boolean unstick(ServerPlayerEntity bot, ServerWorld world) {
        if (!bot.isInsideWall()) return false;
        BlockPos head = BlockPos.ofFloored(bot.getEyePos());
        move(bot, head.getX() + 0.5, bot.getY(), head.getZ() + 0.5);
        FinderManager.breakBlock(bot, world, head, false);
        return true;
    }

    static boolean underground(ServerPlayerEntity bot, ServerWorld world) {
        return bot.getBlockY() < world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES,
                bot.getBlockX(), bot.getBlockZ()) - 1;
    }

    /** One tick of going straight up: break the ceiling, jump, put a block underneath. */
    static void climb(ServerPlayerEntity bot, ServerWorld world) {
        if (unstick(bot, world)) return;
        BlockPos cell = BlockPos.ofFloored(bot.getX(), bot.getY() + 0.01, bot.getZ());
        double cx = cell.getX() + 0.5, cz = cell.getZ() + 0.5;
        if (Math.abs(bot.getX() - cx) > 0.05 || Math.abs(bot.getZ() - cz) > 0.05) {
            towards(bot, cx, bot.getY(), cz);
            return;
        }
        BlockPos above = cell.up(2);
        Survival.plugLava(bot, world, above);
        if (!passable(world, above)) { mine(bot, world, above, false); return; }
        if (world.getTime() % 8 != 0) return;
        move(bot, cx, cell.getY() + 1, cz);
        world.setBlockState(cell, Blocks.COBBLESTONE.getDefaultState());
    }

    private static void towards(ServerPlayerEntity bot, double x, double y, double z) {
        double dx = x - bot.getX(), dz = z - bot.getZ();
        double len = Math.sqrt(dx * dx + dz * dz);
        double f = len <= SPEED ? 1 : SPEED / len;
        move(bot, bot.getX() + dx * f, y, bot.getZ() + dz * f);
    }

    private static void move(ServerPlayerEntity bot, double x, double y, double z) {
        float yaw = (float) Math.toDegrees(Math.atan2(-(x - bot.getX()), z - bot.getZ()));
        if (Math.abs(x - bot.getX()) + Math.abs(z - bot.getZ()) < 0.01) yaw = bot.getYaw();
        bot.setVelocity(Vec3d.ZERO);
        bot.fallDistance = 0;
        bot.refreshPositionAndAngles(x, y, z, yaw, 0);
    }
}
