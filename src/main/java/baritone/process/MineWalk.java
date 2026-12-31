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

package baritone.process;

import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.pathing.movement.CalculationContext;
import baritone.utils.MineCost;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;
import static baritone.api.pathing.movement.ActionCosts.FALL_N_BLOCKS_COST;
import static baritone.api.pathing.movement.ActionCosts.JUMP_ONE_BLOCK_COST;
import static baritone.api.pathing.movement.ActionCosts.SPRINT_ONE_BLOCK_COST;
import static baritone.api.pathing.movement.ActionCosts.WALK_ONE_BLOCK_COST;

/**
 * A small, bounded shortest-path search for "how much would it cost to stand there?".
 * <p>
 * The stand planner must be able to compare a stand that is two blocks away with one that is ten
 * blocks up and requires pillaring, and it must know about tunnels and the player's block budget.
 * Running the full pathfinder for every candidate stand is far too expensive, so this uses the
 * same actions that matter for mining stands (walk, step up/down, tunnel, pillar) with Baritone's
 * action costs and the break costs from {@link MineCost}. It is intentionally local: a caller
 * gives a start and goal and gets back the cheapest modelled route, or nothing when the route is
 * outside the local box or cost limit.
 */
final class MineWalk {

    /** A local search result. {@code arrivalYaw} is the direction of the last step into the stand. */
    record Result(double ticks, int places, float arrivalYaw) {
    }

    private record Node(BlockPos pos, int places) {
    }

    private record Entry(double cost, double estimate, Node node, float yaw) {
    }

    private static final int HORIZONTAL_MARGIN = 10;
    private static final int VERTICAL_MARGIN = 5;
    private static final int MAX_FALL = 3;
    private static final double MAX_COST = 1200.0;
    private static final int MAX_EXPANSIONS = 30000;
    private static final int MAX_PLACES = 64;
    private static final double SQRT_2 = Math.sqrt(2.0);
    private static final int[][] HORIZONTALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private MineWalk() {}

    static Optional<Result> find(CalculationContext context, BlockPos start, BlockPos goal) {
        return Optional.ofNullable(findMany(context, start, List.of(goal), List.of()).get(goal));
    }

    /**
     * Evaluate routes from start to every goal in one search. This is what the round planner uses:
     * whether to tunnel through a block from here or walk around it is decided from the same
     * shortest-path calculation, not from a Euclidean distance guess. Nothing is executed here.
     * {@code protectedTargets} are live vein blocks: a route may not break its way through them
     * because that would destroy a target without treating it as one.
     */
    static Map<BlockPos, Result> findMany(CalculationContext context, BlockPos start, Collection<BlockPos> goals,
                                          Collection<BlockPos> protectedTargets) {
        if (goals.isEmpty()) {
            return Map.of();
        }
        // Start can itself be one of the candidate stands. Record that zero-cost route up front
        // and drop it from the target set: keeping it in the heuristic would make every node
        // near the start look cheap and starve the search for the other stands.
        Map<BlockPos, Result> results = new HashMap<>();
        Set<BlockPos> remainingGoals = new LinkedHashSet<>(goals);
        float startYaw = context.baritone.getPlayerContext().playerRotations().getYaw();
        if (remainingGoals.remove(start)) {
            results.put(start, new Result(0, 0, startYaw));
            if (remainingGoals.isEmpty()) {
                return results;
            }
        }
        int availablePlaces = Math.min(MineCost.availablePlaceBlocks(context.baritone.getPlayerContext()), MAX_PLACES);
        double eyeHeight = context.baritone.getPlayerContext().player().getEyeHeight();
        int minX = start.getX();
        int maxX = start.getX();
        int minZ = start.getZ();
        int maxZ = start.getZ();
        int minY = start.getY();
        int maxY = start.getY();
        for (BlockPos goal : remainingGoals) {
            minX = Math.min(minX, goal.getX());
            maxX = Math.max(maxX, goal.getX());
            minZ = Math.min(minZ, goal.getZ());
            maxZ = Math.max(maxZ, goal.getZ());
            minY = Math.min(minY, goal.getY());
            maxY = Math.max(maxY, goal.getY());
        }
        minX -= HORIZONTAL_MARGIN;
        maxX += HORIZONTAL_MARGIN;
        minZ -= HORIZONTAL_MARGIN;
        maxZ += HORIZONTAL_MARGIN;
        minY -= VERTICAL_MARGIN;
        maxY += VERTICAL_MARGIN;

        Node startNode = new Node(start, 0);
        Map<Node, Double> best = new HashMap<>();
        best.put(startNode, 0.0);
        PriorityQueue<Entry> queue = new PriorityQueue<>(Comparator.comparingDouble(Entry::estimate));
        queue.add(new Entry(0, heuristic(start, remainingGoals, context), startNode, startYaw));
        int expansions = 0;

        while (!queue.isEmpty() && expansions++ < MAX_EXPANSIONS && !remainingGoals.isEmpty()) {
            Entry entry = queue.poll();
            if (entry.cost > best.getOrDefault(entry.node, Double.POSITIVE_INFINITY) + 1.0e-9) {
                continue;
            }
            if (entry.cost > MAX_COST) {
                continue;
            }
            if (remainingGoals.remove(entry.node.pos)) {
                results.put(entry.node.pos, new Result(entry.cost, entry.node.places, entry.yaw));
                if (remainingGoals.isEmpty()) {
                    break;
                }
            }
            BlockPos pos = entry.node.pos;
            for (int[] dir : HORIZONTALS) {
                for (int dy = 1; dy >= -MAX_FALL; dy--) {
                    if (dy < 0 && pos.getY() + dy < minY) {
                        continue;
                    }
                    tryMove(context, entry, pos, pos.getX() + dir[0], pos.getY() + dy, pos.getZ() + dir[1],
                            minX, maxX, minZ, maxZ, minY, maxY, remainingGoals, protectedTargets, availablePlaces,
                            eyeHeight, false, best, queue);
                }
            }
            // Diagonal movement matters underground and in forests: without it the local walk
            // search reports "unreachable" for stands the real pathfinder reaches easily, which
            // makes the miner dig through walls instead of walking around.
            for (int[] dir : DIAGONALS) {
                for (int dy = 1; dy >= -MAX_FALL; dy--) {
                    if (dy < 0 && pos.getY() + dy < minY) {
                        continue;
                    }
                    tryMove(context, entry, pos, pos.getX() + dir[0], pos.getY() + dy, pos.getZ() + dir[1],
                            minX, maxX, minZ, maxZ, minY, maxY, remainingGoals, protectedTargets, availablePlaces,
                            eyeHeight, true, best, queue);
                }
            }
            // Pillar straight up: place a block in the feet cell and jump on it.
            tryPillar(context, entry, pos, minX, maxX, minZ, maxZ, minY, maxY, remainingGoals, protectedTargets,
                    availablePlaces, eyeHeight, best, queue);
        }
        return results;
    }

    private static void tryMove(CalculationContext context, Entry entry, BlockPos from, int x, int y, int z,
                                int minX, int maxX, int minZ, int maxZ, int minY, int maxY, Set<BlockPos> goals,
                                Collection<BlockPos> protectedTargets, int availablePlaces, double eyeHeight,
                                boolean diagonal, Map<Node, Double> best,
                                PriorityQueue<Entry> queue) {
        BlockPos dest = new BlockPos(x, y, z);
        if (x < minX || x > maxX || z < minZ || z > maxZ || y < minY || y > maxY) {
            return;
        }
        if (!context.bsi.worldContainsLoadedChunk(x, z)) {
            return;
        }
        if (protectedTargets.contains(dest) || protectedTargets.contains(dest.above())
                || protectedTargets.contains(dest.below())) {
            return;
        }
        double horizontal = horizontalStepCost(context.canSprint);
        double cost = entry.cost;
        int places = entry.node.places;
        if (y == from.getY() + 1) {
            // MovementAscend charges one jump, not a walk plus a jump.
            cost += diagonal
                    ? horizontal * SQRT_2 + JUMP_ONE_BLOCK_COST + context.jumpPenalty
                    : ascendStepCost(context.jumpPenalty);
        } else {
            cost += diagonal ? horizontal * SQRT_2 : horizontal;
        }
        if (diagonal) {
            // A diagonal step passes between two corner columns. The real diagonal movement may
            // break blocks in those corners, so charge/forbid them consistently instead of
            // pretending a diagonal shortcut exists through a solid wall or a live target.
            for (int yOffset = 0; yOffset <= 1; yOffset++) {
                for (BlockPos corner : new BlockPos[]{
                        new BlockPos(x, from.getY() + yOffset, from.getZ()),
                        new BlockPos(from.getX(), from.getY() + yOffset, z)}) {
                    if (protectedTargets.contains(corner)) {
                        return;
                    }
                    double breakTicks = MineCost.breakTicks(context, corner);
                    if (breakTicks >= COST_INF) {
                        return;
                    }
                    cost += breakTicks;
                }
            }
        }
        if (y < from.getY()) {
            int fall = from.getY() - y;
            if (fall > MAX_FALL) {
                return;
            }
            cost += FALL_N_BLOCKS_COST[fall];
        }
        if (y < from.getY()) {
            // Blocks above the destination must already be clear to fall through. The destination
            // itself may be a breakable block (digging down one step), which is charged below.
            for (int yy = y; yy < from.getY(); yy++) {
                BlockPos cell = new BlockPos(x, yy, z);
                if (protectedTargets.contains(cell)) {
                    return;
                }
                if (yy == y) {
                    if (MineCost.breakTicks(context, cell) >= COST_INF) {
                        return;
                    }
                    continue;
                }
                double breakTicks = MineCost.breakTicks(context, cell);
                if (breakTicks > 1.0e-9) {
                    return;
                }
            }
        }
        for (BlockPos cell : new BlockPos[]{dest, dest.above()}) {
            double breakTicks = MineCost.breakTicks(context, cell);
            if (breakTicks >= COST_INF) {
                return;
            }
            cost += breakTicks;
        }
        Support support = supportCost(context, dest.below(), y < from.getY());
        if (support == null) {
            return;
        }
        cost += support.cost;
        places += support.places;
        if (places > availablePlaces) {
            return;
        }
        Node result = new Node(dest, places);
        relax(result, cost, arrivalYaw(from, dest, entry.yaw, eyeHeight), goals, context, best, queue);
    }

    private static void tryPillar(CalculationContext context, Entry entry, BlockPos from,
                                  int minX, int maxX, int minZ, int maxZ, int minY, int maxY, Set<BlockPos> goals,
                                  Collection<BlockPos> protectedTargets, int availablePlaces, double eyeHeight,
                                  Map<Node, Double> best,
                                  PriorityQueue<Entry> queue) {
        BlockPos dest = from.above();
        if (dest.getX() < minX || dest.getX() > maxX || dest.getZ() < minZ || dest.getZ() > maxZ
                || dest.getY() < minY || dest.getY() > maxY) {
            return;
        }
        if (!context.bsi.worldContainsLoadedChunk(dest.getX(), dest.getZ())) {
            return;
        }
        if (protectedTargets.contains(dest) || protectedTargets.contains(dest.above())
                || protectedTargets.contains(from)) {
            return;
        }
        double cost = entry.cost + pillarStepCost(context.jumpPenalty);
        for (BlockPos cell : new BlockPos[]{dest, dest.above()}) {
            double breakTicks = MineCost.breakTicks(context, cell);
            if (breakTicks >= COST_INF) {
                return;
            }
            cost += breakTicks;
        }
        Support support = supportCost(context, from, false);
        if (support == null) {
            return;
        }
        cost += support.cost;
        int places = entry.node.places + support.places;
        if (places > availablePlaces) {
            return;
        }
        Node result = new Node(dest, places);
        relax(result, cost, arrivalYaw(from, dest, entry.yaw, eyeHeight), goals, context, best, queue);
    }

    private static Support supportCost(CalculationContext context, BlockPos supportPos, boolean belowOnly) {
        BlockState state = context.bsi.get0(supportPos);
        if (!state.getFluidState().isEmpty()) {
            return null;
        }
        if (!state.getCollisionShape(context.world, supportPos).isEmpty()) {
            return new Support(0, 0);
        }
        if (belowOnly) {
            return null;
        }
        if (!state.canBeReplaced()) {
            return null;
        }
        double cost = context.costOfPlacingAt(supportPos.getX(), supportPos.getY(), supportPos.getZ(), state);
        if (cost >= COST_INF) {
            return null;
        }
        return new Support(cost, 1);
    }

    private record Support(double cost, int places) {
    }

    private static void relax(Node node, double cost, float yaw, Set<BlockPos> goals, CalculationContext context,
                              Map<Node, Double> best, PriorityQueue<Entry> queue) {
        if (cost >= best.getOrDefault(node, Double.POSITIVE_INFINITY) - 1.0e-9) {
            return;
        }
        best.put(node, cost);
        queue.add(new Entry(cost, cost + heuristic(node.pos, goals, context), node, yaw));
    }

    /**
     * A lower bound for our local action graph. Each upward move can also advance one horizontal
     * unit (an ascend), so the remaining horizontal units are the only ones that need a separate
     * horizontal move. Charging the full horizontal distance and the full vertical distance at the
     * same time would overestimate an ascend (walk + jump is charged as one jump move) and make A*
     * non-admissible.
     */
    static double heuristic(BlockPos from, Collection<BlockPos> goals, CalculationContext context) {
        return heuristic(from, goals, horizontalStepCost(context.canSprint), minimumUpStepCost(context.jumpPenalty));
    }

    static double heuristic(BlockPos from, Collection<BlockPos> goals, double horizontalCost, double upwardCost) {
        double best = Double.POSITIVE_INFINITY;
        for (BlockPos to : goals) {
            int dx = Math.abs(from.getX() - to.getX());
            int dz = Math.abs(from.getZ() - to.getZ());
            int up = Math.max(0, to.getY() - from.getY());
            // An upward move may cover both a horizontal x and z unit (diagonal ascend), so let
            // the upward cost pay for up units on each axis first. The remaining horizontal
            // distance is covered by diagonal moves where possible (sqrt(2) each) and cardinal
            // moves for the rest. This is a lower bound for the expanded action graph.
            int remainingX = Math.max(0, dx - up);
            int remainingZ = Math.max(0, dz - up);
            int diagonal = Math.min(remainingX, remainingZ);
            int straight = Math.abs(remainingX - remainingZ);
            double estimate = up * upwardCost
                    + diagonal * horizontalCost * SQRT_2
                    + straight * horizontalCost;
            best = Math.min(best, estimate);
        }
        return best;
    }

    static double horizontalStepCost(boolean canSprint) {
        return canSprint ? SPRINT_ONE_BLOCK_COST : WALK_ONE_BLOCK_COST;
    }

    static double ascendStepCost(double jumpPenalty) {
        return Math.max(0.0, Math.max(JUMP_ONE_BLOCK_COST, WALK_ONE_BLOCK_COST) + jumpPenalty);
    }

    static double pillarStepCost(double jumpPenalty) {
        return Math.max(0.0, JUMP_ONE_BLOCK_COST + jumpPenalty);
    }

    static double minimumUpStepCost(double jumpPenalty) {
        return Math.min(ascendStepCost(jumpPenalty), pillarStepCost(jumpPenalty));
    }

    private static float arrivalYaw(BlockPos from, BlockPos to, float startYaw, double eyeHeight) {
        if (from.getX() == to.getX() && from.getZ() == to.getZ()) {
            // Pillaring or falling does not turn the player. calcRotationFromVec3d would use yaw 0
            // for a purely vertical delta, which would fabricate a turn cost.
            return startYaw;
        }
        Vec3 eye = new Vec3(from.getX() + 0.5, from.getY() + eyeHeight, from.getZ() + 0.5);
        Vec3 dest = new Vec3(to.getX() + 0.5, to.getY() + eyeHeight, to.getZ() + 0.5);
        Rotation rotation = RotationUtils.calcRotationFromVec3d(eye, dest, new Rotation(startYaw, 0));
        return rotation.getYaw();
    }
}
