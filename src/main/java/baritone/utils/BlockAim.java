/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.utils;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.RayTraceUtils;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.behavior.LookBehavior;
import baritone.utils.accessor.IPlayerControllerMP;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Chooses which reachable block to look at and which rotation to use.
 * <p>
 * The selector is deliberately separate from {@code Movement} and {@code MineProcess}: those only
 * need to know which block/rotation to aim at, while future look modes can supply another
 * {@link Cost} (for example a cost model that accounts for smoothing or mouse speed) without
 * touching the movement state machine.
 */
public final class BlockAim {

    /**
     * An eye position, a reference rotation and the world used for planning from a hypothetical
     * stand position. Keeping this explicit lets the cluster planner reuse the same ray-cover
     * logic as the live miner instead of maintaining a second, divergent estimate.
     */
    public record View(Vec3 eye, Rotation rotation, BlockGetter world) {
    }

    /**
     * A cheaper rotation must beat the current target by this much (in squared degrees) before
     * selection moves away from it. This keeps two visually equivalent blocks from fighting over
     * the crosshair as the smoothed rotation shifts by a fraction of a degree.
     */
    public static final double TURN_HYSTERESIS = 25.0; // 5 degrees

    private static final double COST_EPSILON = 1.0e-9;
    /**
     * Keeps the random aim point stable for a target within one session, while still varying
     * between launches instead of always using the block centre.
     */
    private static final long AIM_SALT = System.nanoTime();

    /**
     * A block together with the rotation that reaches it.
     */
    public record Aim(BlockPos pos, Rotation rotation, List<BlockPos> targets) {
        public Aim(BlockPos pos, Rotation rotation) {
            this(pos, rotation, List.of(pos));
        }
    }

    /**
     * The cost of turning to a target rotation. Lower is better.
     */
    @FunctionalInterface
    public interface Cost {
        double cost(IPlayerContext ctx, Rotation target);
    }

    /**
     * The default cost: the squared angular distance from the player's current rotation.
     * Yaw and pitch are treated equally; this is enough to make the selector prefer a block that
     * is already in front of the player or that requires the smallest turn.
     */
    public static final Cost MINIMAL_TURN = (ctx, target) -> turnCost(ctx.playerRotations(), target);

    private BlockAim() {}

    /**
     * The default cost used by block aiming. With smooth look enabled, the displayed client
     * rotation is the average of the recent targets, not the last raw target; measure the visible
     * turn from that rotation so target selection stays consistent with what the player sees.
     */
    public static Cost defaultCost() {
        return (ctx, target) -> turnCost(referenceRotation(ctx), target);
    }

    public static Optional<Aim> best(IPlayerContext ctx, Iterable<? extends BlockPos> blocks, double reach) {
        return best(ctx, blocks, reach, defaultCost(), null, 0);
    }

    /**
     * A planning-only variant: it does not let the block that happens to be under the crosshair
     * override the best ray, because this is used to compare complete ways of mining a cluster.
     */
    public static Optional<Aim> plan(IPlayerContext ctx, Iterable<? extends BlockPos> blocks, double reach) {
        Set<BlockPos> targets = new LinkedHashSet<>();
        for (BlockPos block : blocks) {
            targets.add(block);
        }
        return best(ctx, targets, reach, defaultCost(), null, 0, false, false);
    }

    /**
     * One line of sight that may require digging through non-target blocks first.
     * {@code chain} is the ordered list of solid blocks the ray passes through, including the
     * target blocks; {@code targets} is the subset of {@code chain} that the caller asked for.
     */
    public record Ray(Rotation rotation, List<BlockPos> chain, List<BlockPos> targets) {
    }

    /**
     * All target-centred rays that can reach a target, allowing intervening blocks to be removed.
     * Unlike {@link #plan(View, Collection, double)}, a non-target block does not terminate the
     * ray: it is added to the chain when {@code canBreak} accepts it. An unbreakable block still
     * terminates the ray, because nothing behind it can be reached.
     */
    public static List<Ray> raysThrough(View view, Collection<BlockPos> blocks, double reach, Predicate<BlockPos> canBreak) {
        Set<BlockPos> targetSet = new LinkedHashSet<>(blocks);
        List<Ray> rays = new ArrayList<>(targetSet.size());
        for (BlockPos block : targetSet) {
            if (eyeToBlockDistanceSq(view.eye(), block) > reach * reach) {
                continue;
            }
            Vec3 center = new Vec3(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5);
            Rotation rotation = RotationUtils.calcRotationFromVec3d(view.eye(), center, view.rotation());
            List<BlockPos> chain = new ArrayList<>();
            List<BlockPos> hits = new ArrayList<>();
            traceThrough(view.eye(), view.world(), rotation, reach, targetSet, canBreak, chain, hits);
            if (!hits.isEmpty()) {
                // Blocks behind the last target are irrelevant. Keeping them would make a ray
                // look more expensive (or even blocked) for no reason.
                int lastHit = chain.lastIndexOf(hits.get(hits.size() - 1));
                rays.add(new Ray(rotation, List.copyOf(chain.subList(0, lastHit + 1)), List.copyOf(hits)));
            }
        }
        return rays;
    }

    /**
     * Squared distance from the eye to the closest point of the block's bounding box. Minecraft
     * reach is measured against the box, not the centre, so a target whose centre is just over the
     * reach limit can still be aimed at from its near face.
     */
    public static double eyeToBlockDistanceSq(Vec3 eye, BlockPos pos) {
        double dx = Math.max(0, Math.max(pos.getX() - eye.x, eye.x - (pos.getX() + 1)));
        double dy = Math.max(0, Math.max(pos.getY() - eye.y, eye.y - (pos.getY() + 1)));
        double dz = Math.max(0, Math.max(pos.getZ() - eye.z, eye.z - (pos.getZ() + 1)));
        return dx * dx + dy * dy + dz * dz;
    }

    private static void traceThrough(Vec3 eye, BlockGetter world, Rotation rotation, double reach,
                                     Set<BlockPos> targets, Predicate<BlockPos> canBreak,
                                     List<BlockPos> chain, List<BlockPos> hits) {
        Vec3 direction = RotationUtils.calcLookDirectionFromRotation(rotation);
        Vec3 end = eye.add(direction.scale(reach));
        int x = (int) Math.floor(eye.x);
        int y = (int) Math.floor(eye.y);
        int z = (int) Math.floor(eye.z);
        int stepX = direction.x > 0 ? 1 : direction.x < 0 ? -1 : 0;
        int stepY = direction.y > 0 ? 1 : direction.y < 0 ? -1 : 0;
        int stepZ = direction.z > 0 ? 1 : direction.z < 0 ? -1 : 0;
        double deltaX = stepX == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.x);
        double deltaY = stepY == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.y);
        double deltaZ = stepZ == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.z);
        double maxX = stepX == 0 ? Double.POSITIVE_INFINITY
                : (stepX > 0 ? (x + 1 - eye.x) / direction.x : (x - eye.x) / direction.x);
        double maxY = stepY == 0 ? Double.POSITIVE_INFINITY
                : (stepY > 0 ? (y + 1 - eye.y) / direction.y : (y - eye.y) / direction.y);
        double maxZ = stepZ == 0 ? Double.POSITIVE_INFINITY
                : (stepZ > 0 ? (z + 1 - eye.z) / direction.z : (z - eye.z) / direction.z);
        double distance = 0;
        while (distance <= reach) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = world.getBlockState(pos);
            VoxelShape shape = state.getShape(world, pos);
            boolean intersects = !shape.isEmpty() && shape.clip(eye, end, pos) != null;
            if (intersects) {
                if (!canBreak.test(pos)) {
                    break;
                }
                chain.add(pos);
                if (targets.contains(pos)) {
                    hits.add(pos);
                }
            }
            double next = Math.min(maxX, Math.min(maxY, maxZ));
            if (next > reach) {
                break;
            }
            if (maxX <= maxY && maxX <= maxZ) {
                x += stepX;
                maxX += deltaX;
            } else if (maxY <= maxZ) {
                y += stepY;
                maxY += deltaY;
            } else {
                z += stepZ;
                maxZ += deltaZ;
            }
            distance = next;
        }
    }

    /**
     * Planning variant for an arbitrary stand position. It only uses block-centre rotations and
     * the same ray walk as live aiming, which is accurate enough for ordering rounds without
     * running full per-block reachability for every hypothetical stand.
     */
    public static Optional<Aim> plan(View view, Collection<BlockPos> blocks, double reach) {
        Set<BlockPos> targets = new LinkedHashSet<>(blocks);
        Aim best = null;
        int bestCount = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        for (BlockPos block : targets) {
            Vec3 center = new Vec3(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5);
            if (view.eye().distanceToSqr(center) > reach * reach) {
                continue;
            }
            Rotation rotation = RotationUtils.calcRotationFromVec3d(view.eye(), center, view.rotation());
            List<BlockPos> hits = targetsOnRay(view.eye(), view.world(), rotation, reach, targets);
            if (hits.isEmpty()) {
                continue;
            }
            int count = hits.size();
            double cost = turnCost(view.rotation(), rotation);
            if (count > bestCount || (count == bestCount
                    && (cost < bestCost - COST_EPSILON
                    || (Math.abs(cost - bestCost) <= COST_EPSILON
                    && (best == null || better(view.eye(), block, best.pos())))))) {
                best = new Aim(hits.get(0), rotation, List.copyOf(hits));
                bestCount = count;
                bestCost = cost;
            }
        }
        return Optional.ofNullable(best);
    }

    public static Optional<Aim> best(IPlayerContext ctx, Iterable<? extends BlockPos> blocks, double reach, Cost cost) {
        return best(ctx, blocks, reach, cost, null, 0);
    }

    /**
     * Select the cheapest reachable candidate. A block that the client is already in the middle
     * of breaking is kept if it is still one of the candidates, because switching targets throws
     * away the accumulated breaking progress (and therefore wastes ticks). If a preferred block
     * is supplied it is kept unless another block is cheaper by at least {@code hysteresis}.
     */
    public static Optional<Aim> best(IPlayerContext ctx, Iterable<? extends BlockPos> blocks, double reach,
                                     Cost cost, BlockPos preferred, double hysteresis) {
        Set<BlockPos> targets = new LinkedHashSet<>();
        for (BlockPos block : blocks) {
            targets.add(block);
        }
        return best(ctx, targets, reach, cost, preferred, hysteresis, true, true);
    }

    private static Optional<Aim> best(IPlayerContext ctx, Set<BlockPos> targets, double reach,
                                      Cost cost, BlockPos preferred, double hysteresis, boolean keepActive,
                                      boolean randomize) {
        BlockPos active = activeBreak(ctx);
        if (!keepActive) {
            active = null;
        }
        Aim bestAim = null;
        int bestCount = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        Aim activeAim = null;
        int activeCount = -1;
        double activeCost = Double.POSITIVE_INFINITY;
        Aim preferredAim = null;
        int preferredCount = -1;
        double preferredCost = Double.POSITIVE_INFINITY;
        for (BlockPos block : targets) {
            // A block can be blocked by another *candidate* in front of it. Do not require
            // RotationUtils.reachable here: aiming at the farther candidate is exactly how a
            // straight line through several blocks gets discovered. targetsOnRay rejects rays
            // whose first block is not a candidate.
            List<Rotation> rotations = new ArrayList<>();
            rotations.add(RotationUtils.calcRotationFromVec3d(ctx.playerHead(),
                    new Vec3(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5),
                    ctx.playerRotations()));
            RotationUtils.reachableForAiming(ctx, block, reach).ifPresent(rotations::add);
            for (Rotation rotation : rotations) {
                List<BlockPos> hits = targetsOnRay(ctx.playerHead(), ctx.world(), rotation, reach, targets);
                if (hits.isEmpty()) {
                    continue;
                }
                Aim aim = new Aim(hits.get(0), rotation, List.copyOf(hits));
                double candidateCost = cost.cost(ctx, rotation);
                int count = hits.size();
                if (active != null && active.equals(aim.pos())) {
                    if (count > activeCount || (count == activeCount && candidateCost < activeCost - COST_EPSILON)) {
                        activeAim = aim;
                        activeCount = count;
                        activeCost = candidateCost;
                    }
                    continue;
                }
                if (preferred != null && preferred.equals(aim.pos())) {
                    if (count > preferredCount || (count == preferredCount && candidateCost < preferredCost - COST_EPSILON)) {
                        preferredAim = aim;
                        preferredCount = count;
                        preferredCost = candidateCost;
                    }
                    continue;
                }
                if (count > bestCount
                        || (count == bestCount && better(ctx, aim, candidateCost, bestAim, bestCost))) {
                    bestAim = aim;
                    bestCount = count;
                    bestCost = candidateCost;
                }
            }
        }
        if (activeAim != null) {
            return Optional.of(finishAim(ctx, activeAim, targets, reach, randomize));
        }
        if (preferredAim != null) {
            if (preferredCount > bestCount) {
                return Optional.of(finishAim(ctx, preferredAim, targets, reach, randomize));
            }
            if (preferredCount == bestCount && (bestAim == null
                    || bestCost >= preferredCost - hysteresis - COST_EPSILON)) {
                return Optional.of(finishAim(ctx, preferredAim, targets, reach, randomize));
            }
        }
        return Optional.ofNullable(bestAim).map(aim -> finishAim(ctx, aim, targets, reach, randomize));
    }

    /**
     * Pick the actual aim point for a target. The base rotation selected above points at a
     * particular spot, often at the edge of the target when it was chosen to cover as many blocks
     * as possible. Instead of shaking the desired rotation every tick, choose one random rotation
     * inside the region that still produces the same hit list, and keep it for as long as this
     * target is being aimed at.
     */
    private static Aim finishAim(IPlayerContext ctx, Aim aim, Set<BlockPos> targets, double reach, boolean randomize) {
        if (!randomize || aim.targets().isEmpty()) {
            return aim;
        }
        double yawRange = Math.max(0, BaritoneAPI.getSettings().randomLooking113.value);
        double pitchRange = Math.max(0, BaritoneAPI.getSettings().randomLooking.value);
        if (yawRange <= 0 && pitchRange <= 0) {
            return aim;
        }
        Vec3 eye = ctx.playerHead();
        BlockGetter world = ctx.world();
        Rotation base = aim.rotation();
        long seed = AIM_SALT ^ aim.targets().get(0).asLong()
                ^ Double.doubleToLongBits(reach);
        Random random = new Random(seed);
        List<BlockPos> expected = aim.targets();
        for (int attempt = 0; attempt < 8; attempt++) {
            // A target selected for maximum ray coverage can be at the edge of its visible
            // region. Fall back to a smaller amplitude before giving up on adding any offset.
            double scale = attempt < 4 ? 1.0 : (attempt < 6 ? 0.5 : 0.25);
            float yawOffset = (random.nextFloat() - 0.5f) * (float) (yawRange * scale);
            float pitchOffset = (random.nextFloat() - 0.5f) * (float) (pitchRange * scale);
            Rotation candidate = new Rotation(base.getYaw() + yawOffset, base.getPitch() + pitchOffset).clamp();
            if (targetsOnRay(eye, world, candidate, reach, targets).equals(expected)) {
                return new Aim(aim.pos(), candidate, expected);
            }
        }
        return aim;
    }

    /**
     * Enumerate the rotations that reach each candidate block and keep the one whose ray crosses
     * the most candidates (then the cheapest one). This models holding the attack key: a block
     * behind the first hit is still in the same line and becomes reachable as soon as the first
     * one breaks. A ray stops at the first non-candidate block, because that is what the client
     * would hit instead.
     */
    private static List<BlockPos> targetsOnRay(Vec3 eye, BlockGetter world, Rotation rotation, double reach, Set<BlockPos> targets) {
        Vec3 direction = RotationUtils.calcLookDirectionFromRotation(rotation);
        Vec3 end = eye.add(direction.scale(reach));
        int x = (int) Math.floor(eye.x);
        int y = (int) Math.floor(eye.y);
        int z = (int) Math.floor(eye.z);
        int stepX = direction.x > 0 ? 1 : direction.x < 0 ? -1 : 0;
        int stepY = direction.y > 0 ? 1 : direction.y < 0 ? -1 : 0;
        int stepZ = direction.z > 0 ? 1 : direction.z < 0 ? -1 : 0;
        double deltaX = stepX == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.x);
        double deltaY = stepY == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.y);
        double deltaZ = stepZ == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / direction.z);
        double maxX = stepX == 0 ? Double.POSITIVE_INFINITY
                : (stepX > 0 ? (x + 1 - eye.x) / direction.x : (x - eye.x) / direction.x);
        double maxY = stepY == 0 ? Double.POSITIVE_INFINITY
                : (stepY > 0 ? (y + 1 - eye.y) / direction.y : (y - eye.y) / direction.y);
        double maxZ = stepZ == 0 ? Double.POSITIVE_INFINITY
                : (stepZ > 0 ? (z + 1 - eye.z) / direction.z : (z - eye.z) / direction.z);
        List<BlockPos> hits = new ArrayList<>();
        double distance = 0;
        while (distance <= reach) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = world.getBlockState(pos);
            VoxelShape shape = state.getShape(world, pos);
            boolean intersects = !shape.isEmpty() && shape.clip(eye, end, pos) != null;
            if (targets.contains(pos)) {
                if (!state.isAir() && (shape.isEmpty() || intersects)) {
                    hits.add(pos);
                }
            } else if (intersects) {
                break;
            }
            double next = Math.min(maxX, Math.min(maxY, maxZ));
            if (next > reach) {
                break;
            }
            if (maxX <= maxY && maxX <= maxZ) {
                x += stepX;
                maxX += deltaX;
            } else if (maxY <= maxZ) {
                y += stepY;
                maxY += deltaY;
            } else {
                z += stepZ;
                maxZ += deltaZ;
            }
            distance = next;
        }
        return hits;
    }

    private static boolean better(IPlayerContext ctx, Aim candidate, double candidateCost,
                                  Aim current, double currentCost) {
        if (current == null) {
            return true;
        }
        if (candidateCost < currentCost - COST_EPSILON) {
            return true;
        }
        if (candidateCost > currentCost + COST_EPSILON) {
            return false;
        }
        double candidateDistance = ctx.playerHead().distanceToSqr(
                candidate.pos().getX() + 0.5, candidate.pos().getY() + 0.5, candidate.pos().getZ() + 0.5);
        double currentDistance = ctx.playerHead().distanceToSqr(
                current.pos().getX() + 0.5, current.pos().getY() + 0.5, current.pos().getZ() + 0.5);
        if (candidateDistance < currentDistance - COST_EPSILON) {
            return true;
        }
        if (candidateDistance > currentDistance + COST_EPSILON) {
            return false;
        }
        return candidate.pos().asLong() < current.pos().asLong();
    }

    private static boolean better(Vec3 eye, BlockPos candidate, BlockPos current) {
        double candidateDistance = eye.distanceToSqr(
                candidate.getX() + 0.5, candidate.getY() + 0.5, candidate.getZ() + 0.5);
        double currentDistance = eye.distanceToSqr(
                current.getX() + 0.5, current.getY() + 0.5, current.getZ() + 0.5);
        if (candidateDistance < currentDistance - COST_EPSILON) {
            return true;
        }
        if (candidateDistance > currentDistance + COST_EPSILON) {
            return false;
        }
        return candidate.asLong() < current.asLong();
    }

    /**
     * The rotation the player is actually seeing. With smooth look enabled this is the average
     * currently shown by LookBehavior, not the last raw target the process asked for.
     */
    public static Rotation currentRotation(IPlayerContext ctx) {
        return referenceRotation(ctx);
    }

    public static Optional<Rotation> rotation(IPlayerContext ctx, BlockPos block, double reach) {
        return best(ctx, java.util.List.of(block), reach).map(Aim::rotation);
    }

    public static boolean isAimedAt(IPlayerContext ctx, Aim aim) {
        Rotation rotation = aim.rotation();
        IBaritone baritone = BaritoneAPI.getProvider().getBaritoneForPlayer(ctx.player());
        if (baritone != null && baritone.getLookBehavior() instanceof LookBehavior look) {
            rotation = look.previewRotation(aim.rotation());
        }
        HitResult hit = RayTraceUtils.rayTraceTowards(ctx.player(), rotation,
                ctx.playerController().getBlockReachDistance());
        return hit != null && hit.getType() == HitResult.Type.BLOCK
                && ((BlockHitResult) hit).getBlockPos().equals(aim.pos());
    }

    /**
     * The block the player will actually hit this tick. Uses the same previewed smooth rotation
     * that {@link #isAimedAt} uses, instead of the client's cached hit result from the previous
     * pick.
     */
    public static HitResult rayTrace(IPlayerContext ctx) {
        Rotation rotation = ctx.playerRotations();
        IBaritone baritone = BaritoneAPI.getProvider().getBaritoneForPlayer(ctx.player());
        if (baritone != null && baritone.getLookBehavior() instanceof LookBehavior look) {
            rotation = look.previewTargetRotation().orElse(rotation);
        }
        return RayTraceUtils.rayTraceTowards(ctx.player(), rotation,
                ctx.playerController().getBlockReachDistance());
    }

    public static Optional<BlockPos> selectedBlock(IPlayerContext ctx) {
        HitResult hit = rayTrace(ctx);
        if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
            return Optional.of(((BlockHitResult) hit).getBlockPos());
        }
        return Optional.empty();
    }

    public static double turnCost(Rotation from, Rotation to) {
        float yaw = Math.abs(Rotation.normalizeYaw(to.getYaw() - from.getYaw()));
        float pitch = Math.abs(to.getPitch() - from.getPitch());
        return yaw * yaw + pitch * pitch;
    }

    /** Heuristic time to perform a turn, using a modest mouse/aim speed. */
    public static double turnTicks(Rotation from, Rotation to) {
        return Math.sqrt(turnCost(from, to)) / 20.0;
    }

    private static Rotation referenceRotation(IPlayerContext ctx) {
        // LookBehavior applies the smoothed rotation to the real player rotation, so this is
        // exactly what the camera and hit ray trace use.
        return ctx.playerRotations();
    }

    private static BlockPos activeBreak(IPlayerContext ctx) {
        if (ctx.playerController() instanceof IPlayerControllerMP controller && controller.isHittingBlock()) {
            return controller.getCurrentBlock();
        }
        return null;
    }
}
