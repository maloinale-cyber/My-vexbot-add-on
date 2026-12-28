package com.example.vexbotfinder;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;

import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Per-bot loop: find nearest matching block -> walk/tunnel to it -> break it -> repeat.
 * If nothing is in range the bot explores toward a preferred height until it finds some.
 */
public final class FinderManager {
    private FinderManager() {}

    public enum Mode { MINE, GRIND }

    public static final int SURFACE = Integer.MIN_VALUE; // explore along the ground
    public static final int KEEP_Y = Integer.MAX_VALUE;  // explore at current height

    static final int SCAN_RADIUS = 24;
    static final double REACH = 4.5;
    static final double STEP = 0.3;
    private static final Random RNG = new Random();

    private static final class Job {
        Object key;
        Predicate<BlockState> match;
        boolean keep;
        int prefY;
        BlockPos pos, waypoint;
        int progress, needed;
        long nextScan;
        BlockPos chasing;   // target currently being timed
        long since;
        final java.util.Set<BlockPos> skip = new java.util.HashSet<>(); // blocks it could not reach
    }

    private static final Map<UUID, Job> JOBS = new ConcurrentHashMap<>();

    static boolean busy(UUID id) { return JOBS.containsKey(id); }

    public static void start(MinecraftServer server, String team, Block block, Mode mode) {
        for (ServerPlayerEntity bot : TeamBots.botsOf(server, team)) {
            GearBrain.forget(bot.getUuid()); // a manual pick overrides auto-gear
            setGoal(bot.getUuid(), block, s -> s.isOf(block), mode == Mode.MINE, KEEP_Y);
        }
    }

    public static void setGoal(UUID id, Object key, Predicate<BlockState> match, boolean keep, int prefY) {
        Job old = JOBS.get(id);
        if (old != null && old.key.equals(key)) return; // same goal, keep progress
        Job j = new Job();
        j.key = key; j.match = match; j.keep = keep; j.prefY = prefY;
        JOBS.put(id, j);
    }

    public static void stop(MinecraftServer server, String team) {
        for (ServerPlayerEntity bot : TeamBots.botsOf(server, team)) {
            JOBS.remove(bot.getUuid());
            GearBrain.forget(bot.getUuid());
            Errands.forget(bot.getUuid());
        }
    }

    public static void stopBot(UUID id) { JOBS.remove(id); }

    public static void tick(MinecraftServer server) {
        GearBrain.tick(server);
        Errands.tick(server);
        if (JOBS.isEmpty()) return;
        for (Map.Entry<UUID, Job> e : JOBS.entrySet()) {
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(e.getKey());
            if (bot == null || bot.isDead()) continue; // keep the job so a respawned bot resumes
            tickBot(bot, e.getValue());
        }
    }

    private static void tickBot(ServerPlayerEntity bot, Job job) {
        ServerWorld world = bot.getEntityWorld();

        if (Errands.nearBorder(world, bot)) return; // Errands walks it back inside
        if (Survival.tick(bot, world)) return; // lava, drowning, food, mobs come first

        if (job.pos != null && !job.match.test(world.getBlockState(job.pos))) job.pos = null;

        if (job.pos == null && world.getTime() >= job.nextScan) {
            job.nextScan = world.getTime() + 40 + RNG.nextInt(20); // spread scans out to reduce lag
            job.pos = nearest(world, bot.getBlockPos(), job.match, job.skip);
        }
        if (job.pos == null) { explore(bot, world, job); return; }

        Vec3d center = Vec3d.ofCenter(job.pos);
        bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, center);

        if (!job.pos.equals(job.chasing)) { job.chasing = job.pos; job.since = world.getTime(); }

        if (bot.getEyePos().distanceTo(center) <= REACH) {
            job.since = world.getTime(); // mining counts as progress
            if (Walker.mine(bot, world, job.pos, job.keep)) {
                job.pos = null;
                job.nextScan = 0;
            }
            return;
        }
        // give up on blocks it is standing under, or has not reached after 20 seconds
        boolean tooHigh = center.y - bot.getEyeY() > REACH - 0.5
                && Math.abs(center.x - bot.getX()) < 1.5 && Math.abs(center.z - bot.getZ()) < 1.5;
        if (tooHigh || world.getTime() - job.since > 400) {
            if (job.skip.size() > 500) job.skip.clear();
            job.skip.add(job.pos);
            job.pos = null;
            job.nextScan = 0;
            return;
        }
        Walker.step(bot, world, center);
    }

    private static void explore(ServerPlayerEntity bot, ServerWorld world, Job job) {
        Vec3d here = bot.getEntityPos();
        if (job.waypoint == null || here.distanceTo(Vec3d.ofCenter(job.waypoint)) < 3) {
            double ang = RNG.nextDouble() * Math.PI * 2;
            double dist = 24 + RNG.nextInt(16);
            int x = (int) (here.x + Math.cos(ang) * dist);
            int z = (int) (here.z + Math.sin(ang) * dist);
            int y;
            if (job.prefY == SURFACE) y = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
            else if (job.prefY == KEEP_Y) y = bot.getBlockY();
            else y = Math.max(job.prefY, world.getBottomY() + 5);
            job.waypoint = new BlockPos(x, y, z);
        }
        if (!world.getWorldBorder().contains(job.waypoint)) {
            job.waypoint = BlockPos.ofFloored(world.getWorldBorder().getCenterX(), job.waypoint.getY(), world.getWorldBorder().getCenterZ());
        }
        // pick somewhere else now and then when the way is blocked
        if (!Walker.step(bot, world, Vec3d.ofCenter(job.waypoint)) && RNG.nextInt(40) == 0) job.waypoint = null;
    }

    static ItemStack bestTool(ServerPlayerEntity bot, BlockState state) {
        ItemStack best = bot.getMainHandStack();
        float bestSpeed = best.getMiningSpeedMultiplier(state);
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack s = bot.getInventory().getStack(i);
            float sp = s.getMiningSpeedMultiplier(state);
            if (sp > bestSpeed) { best = s; bestSpeed = sp; }
        }
        return best;
    }

    static void breakBlock(ServerPlayerEntity bot, ServerWorld world, BlockPos pos, boolean keepDrops) {
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || state.getHardness(world, pos) < 0) return;
        if (keepDrops) {
            ItemStack tool = bestTool(bot, state);
            for (ItemStack drop : Block.getDroppedStacks(state, world, pos, world.getBlockEntity(pos), bot, tool)) {
                bot.getInventory().offerOrDrop(drop);
            }
        }
        world.breakBlock(pos, false, bot);
        Survival.plugLava(bot, world, pos); // stop lava that was sitting behind the block
    }

    private static BlockPos nearest(ServerWorld world, BlockPos origin, Predicate<BlockState> match, java.util.Set<BlockPos> skip) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();
        int r = SCAN_RADIUS;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    m.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!world.isInBuildLimit(m) || !world.isChunkLoaded(m)) continue;
                    if (!match.test(world.getBlockState(m)) || skip.contains(m.toImmutable())) continue;
                    double d = dx * dx + dy * dy + dz * dz;
                    if (d < bestDist) { bestDist = d; best = m.toImmutable(); }
                }
            }
        }
        return best;
    }
}
