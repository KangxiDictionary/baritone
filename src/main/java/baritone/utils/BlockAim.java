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

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.behavior.LookBehavior;
import baritone.utils.accessor.IPlayerControllerMP;
import net.minecraft.core.BlockPos;

import java.util.Optional;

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
     * A cheaper rotation must beat the current target by this much (in squared degrees) before
     * selection moves away from it. This keeps two visually equivalent blocks from fighting over
     * the crosshair as the smoothed rotation shifts by a fraction of a degree.
     */
    public static final double TURN_HYSTERESIS = 25.0; // 5 degrees

    private static final double COST_EPSILON = 1.0e-9;

    /**
     * A block together with the rotation that reaches it.
     */
    public record Aim(BlockPos pos, Rotation rotation) {}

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
        BlockPos active = activeBreak(ctx);
        Aim bestOther = null;
        double bestOtherCost = Double.POSITIVE_INFINITY;
        Aim preferredAim = null;
        double preferredCost = Double.POSITIVE_INFINITY;
        for (BlockPos block : blocks) {
            Optional<Rotation> rotation = RotationUtils.reachable(ctx, block, reach);
            if (rotation.isEmpty()) {
                continue;
            }
            Aim aim = new Aim(block, rotation.get());
            if (active != null && active.equals(block)) {
                return Optional.of(aim);
            }
            double candidateCost = cost.cost(ctx, rotation.get());
            if (block.equals(preferred)) {
                preferredAim = aim;
                preferredCost = candidateCost;
            } else if (better(ctx, aim, candidateCost, bestOther, bestOtherCost)) {
                bestOther = aim;
                bestOtherCost = candidateCost;
            }
        }
        if (preferredAim != null && (bestOther == null
                || bestOtherCost >= preferredCost - hysteresis - COST_EPSILON)) {
            return Optional.of(preferredAim);
        }
        return Optional.ofNullable(bestOther);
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

    public static Optional<Rotation> rotation(IPlayerContext ctx, BlockPos block, double reach) {
        return best(ctx, java.util.List.of(block), reach).map(Aim::rotation);
    }

    public static boolean isAimedAt(IPlayerContext ctx, Aim aim) {
        return ctx.isLookingAt(aim.pos()) || ctx.playerRotations().isReallyCloseTo(aim.rotation());
    }

    public static double turnCost(Rotation from, Rotation to) {
        float yaw = Math.abs(Rotation.normalizeYaw(to.getYaw() - from.getYaw()));
        float pitch = Math.abs(to.getPitch() - from.getPitch());
        return yaw * yaw + pitch * pitch;
    }

    private static Rotation referenceRotation(IPlayerContext ctx) {
        Rotation fallback = ctx.playerRotations();
        boolean smoothing = ctx.player().isFallFlying()
                ? Baritone.settings().elytraSmoothLook.value
                : Baritone.settings().smoothLook.value;
        if (!smoothing) {
            return fallback;
        }
        IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
        if (baritone != null && baritone.getLookBehavior() instanceof LookBehavior look) {
            return look.getSmoothedRotation(fallback);
        }
        return fallback;
    }

    private static BlockPos activeBreak(IPlayerContext ctx) {
        if (ctx.playerController() instanceof IPlayerControllerMP controller && controller.isHittingBlock()) {
            return controller.getCurrentBlock();
        }
        return null;
    }
}
