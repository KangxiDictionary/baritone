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

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.behavior.PathingBehavior;
import baritone.api.pathing.goals.*;
import baritone.api.process.IMineProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.*;
import baritone.api.utils.SeedOrePrediction;
import baritone.api.utils.input.Input;
import baritone.command.defaults.SeedCommand;
import baritone.utils.seed.SeedOrePredictor;
import baritone.cache.CachedChunk;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockAim;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * Mine blocks of a certain type
 *
 * @author leijurv
 */
public final class MineProcess extends BaritoneProcessHelper implements IMineProcess {

    private BlockOptionalMetaLookup filter;
    private List<BlockPos> knownOreLocations;
    private List<BlockPos> blacklist; // inaccessible
    private Map<BlockPos, Long> anticipatedDrops;
    private BlockPos branchPoint;
    private GoalRunAway branchPointRunaway;
    private int desiredQuantity;
    private int tickCount;
    private int seedTick;

    /** Predicted ore positions of the current seed, merged into the ordinary known locations. */
    private final Set<BlockPos> seedTargets = new HashSet<>();

    /**
     * Targets discovered by the local rescan around broken blocks. This is kept separate from
     * knownOreLocations because the asynchronous rescan replaces that list and would otherwise
     * discard a target that was only found locally. Written on the main thread, read by the
     * asynchronous rescan, hence the concurrent set.
     */
    private final Set<BlockPos> localTargets = ConcurrentHashMap.newKeySet();

    /** Minimum time to wait for a drop to appear before checking whether it has settled. */
    private static final long MIN_SETTLE_MS = 100L;
    /** Longest to wait for the drops of a vein to stop moving. */
    private static final long MAX_SETTLE_MS = 2500L;
    /** A drop counts as settled after this many ticks without moving. */
    private static final int STABLE_TICKS = 5;
    /** Ticks of distance a drop may move and still count as settled. */
    private static final double DROP_STABLE_DISTANCE_SQ = 0.05D * 0.05D;
    /** How long to spend walking to the drops of a vein. */
    private static final long COLLECT_WALK_MS = 4000L;
    /** Sprinting speed, used only for the direct-vs-walk heuristic. */
    private static final double WALK_BLOCKS_PER_TICK = 5.612 / 20.0;
    private static final double WALK_DETOUR_FACTOR = 1.2;
    /** Do not let the heuristic make the player walk for a tiny theoretical gain. */
    private static final double WALK_MARGIN_TICKS = 5.0;
    /** Above this, skip the greedy ray plan and keep the old "mine what is reachable" behaviour. */
    private static final int DIRECT_PLAN_MAX_TARGETS = 32;
    /** At most this many rounds in a planned cluster route. */
    private static final int MAX_PLAN_ROUNDS = 6;
    /** Per-target stand candidates kept for planning. */
    private static final int STANDS_PER_TARGET = 3;
    /** Total candidate stands evaluated in one greedy round. */
    private static final int MAX_STAND_CANDIDATES = 24;
    /** Cap on greedy aim changes in a single planned round. */
    private static final int MAX_AIMS_PER_ROUND = 32;

    /** The ore the crosshair was on last tick, watched to notice when it actually breaks. */
    private BlockPos breakingOre;
    /** The reachable target the direct-mining shortcut chose last tick. */
    private BlockPos aimTarget;
    private boolean directPlanResult = true;
    private int directPlanHash;
    private int directPlanSeedTick = -1;
    private long directPlanFeet = Long.MIN_VALUE;
    /** First round of the currently cached plan, if it starts by mining right here. */
    private Set<BlockPos> plannedDirectTargets;
    /** First walking round of the currently cached plan, if it has one. */
    private PlannedRound plannedWalkRound;
    /** After a walk to a mining stand fails, finish only what is reachable and drop the rest. */
    private boolean finishReachableOnly;
    private int walkFailures;
    /**
     * AUTO decides between DIRECT and WALK with {@link #chooseApproach}. Once WALK is chosen the
     * process keeps following the path until it is idle at its goal, so direct mining cannot
     * steal control halfway through a movement. DIRECT similarly finishes the reachable blocks
     * of the current cluster before moving again.
     */
    private enum MiningApproach {
        AUTO,
        DIRECT,
        WALK
    }
    /**
     * One planned stand-and-mine round. Targets are the blocks the planner expects to finish from
     * this feet position; turn/mine ticks are the planner's cost estimate, not a runtime promise.
     */
    private record PlannedRound(BlockPos stand, Set<BlockPos> targets, Rotation endRotation,
                                double travelTicks, double turnTicks, double mineTicks) {
        double totalTicks() {
            return travelTicks + turnTicks + mineTicks;
        }
    }
    private record ClusterPlan(List<PlannedRound> rounds, double totalTicks, boolean complete) {
    }
    private record RoundChoice(PlannedRound directRound, PlannedRound walkRound) {
    }
    private RoundChoice lastRoundChoice;
    private MiningApproach approach = MiningApproach.AUTO;
    /**
     * Snapshot of the cluster blocks that actually need walking to. The walk goal must not
     * include blocks that are already in reach, otherwise a composite goal is "satisfied" as soon
     * as the player stands under one of them and the path stops before the rest is reached.
     */
    private final Set<BlockPos> walkTargets = new HashSet<>();
    /** Feet position of the next planned round, or null when using the legacy target walk. */
    private BlockPos walkStand;
    /** Planned stands that pathing failed to reach; do not pick them again in this cluster. */
    private final Set<BlockPos> rejectedWalkStands = new HashSet<>();
    /** Targets assigned to the planned round at {@link #walkStand}. */
    private final Set<BlockPos> walkRoundTargets = new HashSet<>();
    /** Targets assigned to the current direct round while the player keeps standing still. */
    private final Set<BlockPos> directRoundTargets = new HashSet<>();
    private volatile List<BlockPos> renderActiveTargets = List.of();
    private volatile List<BlockPos> renderPendingTargets = List.of();
    private long collectQuietUntil;
    private long collectDeadline;

    /**
     * Blocks of the vein (connected target blocks) that are still there. The drops of a vein are
     * collected once this is empty, not after every single block: a tree or an ore vein is one
     * round, and stopping between its blocks only wastes time.
     */
    private final Set<BlockPos> veinRemaining = new HashSet<>();
    private volatile boolean veinActive;

    /** The blocks of the current vein that have already been broken, i.e. the source of this round's drops. */
    private final Set<BlockPos> roundMined = new HashSet<>();

    /** True while the goal last handed to pathing is a drop, not an ore. */
    private boolean collectingDrops;

    /** Where each nearby drop was last tick, to tell when the drops have stopped moving. */
    private final Map<Integer, Vec3> lastDropPositions = new HashMap<>();
    private int dropStableTicks;
    private long settleDeadline;

    /**
     * A calculation that was already running when the vein ended can fail a few ticks later, after
     * the collection has finished and its own deadline is gone. Ignore failures for a while after
     * collecting so that stale calculation is never blamed on the closest ore.
     */
    private long ignoreCalcFailureUntil;

    public MineProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public boolean isActive() {
        return filter != null;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (desiredQuantity > 0) {
            int curr = ctx.player().getInventory().getNonEquipmentItems().stream()
                    .filter(stack -> filter.has(stack))
                    .mapToInt(ItemStack::getCount).sum();
            if (curr >= desiredQuantity) {
                logDirect("Have " + curr + " valid items");
                cancel();
                return null;
            }
        }
        if (calcFailed) {
            if (collectingDrops || System.currentTimeMillis() <= collectDeadline
                    || System.currentTimeMillis() <= ignoreCalcFailureUntil) {
                // the goal that failed was a drop (or a leftover calculation that was already
                // being thrown away for the pause); give up on the drop and keep mining instead
                // of blacklisting the closest ore, which has nothing to do with it
                collectingDrops = false;
                collectDeadline = 0;
                collectQuietUntil = 0;
            } else if (approach == MiningApproach.WALK) {
                walkFailures++;
                if (walkStand != null) {
                    // The failed path was to a planned stand, not to an ore. Reject that stand
                    // and replan instead of blaming and blacklisting a reachable target.
                    rejectedWalkStands.add(walkStand);
                    walkStand = null;
                    walkRoundTargets.clear();
                    plannedWalkRound = null;
                    directPlanSeedTick = -1;
                    approach = MiningApproach.AUTO;
                    if (walkFailures >= 2) {
                        finishReachableOnly = true;
                    }
                } else {
                    // There is no reachable stand for the legacy "stand below the target" walk
                    // (for example the top of a tree after the lower logs are gone, or a floating
                    // cluster with nothing to pillar up with). Turning and mining what is in
                    // reach is then the only progress; give up the rest instead of looping.
                    walkTargets.clear();
                    plannedWalkRound = null;
                    directPlanSeedTick = -1;
                    approach = MiningApproach.AUTO;
                    finishReachableOnly = true;
                    logDirect("No reachable stand for the remaining targets; mining what is reachable and giving up the rest");
                }
            } else if (finishReachableOnly) {
                // A stale path failure while finishing the reachable remainder; the direct round
                // below decides when to abandon the rest.
            } else if (!knownOreLocations.isEmpty() && Baritone.settings().blacklistClosestOnFailure.value) {
                logDirect("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...");
                if (Baritone.settings().notificationOnMineFail.value) {
                    logNotification("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...", true);
                }
                knownOreLocations.stream().min(Comparator.comparingDouble(ctx.playerFeet()::distSqr)).ifPresent(blacklist::add);
                knownOreLocations.removeIf(blacklist::contains);
            } else {
                logDirect("Unable to find any path to " + filter + ", canceling mine");
                if (Baritone.settings().notificationOnMineFail.value) {
                    logNotification("Unable to find any path to " + filter + ", canceling mine", true);
                }
                cancel();
                return null;
            }
        }

        updateLoucaSystem();
        if (++seedTick % 20 == 0) {
            refreshSeedTargets();
        }
        updateRenderTargets();
        PathingCommand collect = collectDrops();
        if (collect != null) {
            return collect;
        }
        int mineGoalUpdateInterval = Baritone.settings().mineGoalUpdateInterval.value;
        List<BlockPos> curr = collectTargets();
        // rescan does nothing in legit mode, so don't copy the chunk provider and spin up a thread for it to do nothing
        if (mineGoalUpdateInterval != 0 && tickCount++ % mineGoalUpdateInterval == 0 && !Baritone.settings().legitMine.value) { // big brain
            CalculationContext context = new CalculationContext(baritone, true);
            Baritone.getExecutor().execute(() -> rescan(curr, context));
        }
        if (Baritone.settings().legitMine.value) {
            if (!addNearby()) {
                cancel();
                return null;
            }
        }
        if (!veinActive) {
            ensureActiveCluster();
            if (veinActive) {
                updateRenderTargets();
            }
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        if (approach == MiningApproach.WALK) {
            if (walkStand != null) {
                walkRoundTargets.removeIf(pos -> !targetStillValid(pos));
                if (walkRoundTargets.isEmpty()) {
                    approach = MiningApproach.AUTO;
                    walkStand = null;
                }
            } else {
                walkTargets.removeIf(pos -> !targetStillValid(pos));
                if (walkTargets.isEmpty()) {
                    approach = MiningApproach.AUTO;
                }
            }
        }
        if (approach == MiningApproach.DIRECT) {
            directRoundTargets.removeIf(pos -> !targetStillValid(pos));
            if (directRoundTargets.isEmpty() && veinActive && !veinRemaining.isEmpty()) {
                approach = MiningApproach.AUTO;
            }
        }
        if (approach == MiningApproach.WALK) {
            Goal walkGoal = baritone.getPathingBehavior().getGoal();
            boolean idle = baritone.getPathingBehavior().getCurrent() == null
                    && baritone.getPathingBehavior().getInProgress().isEmpty();
            if (idle && walkGoal != null && walkGoal.isInGoal(ctx.playerFeet())) {
                approach = MiningApproach.AUTO;
                walkTargets.clear();
                walkStand = null;
                walkRoundTargets.clear();
            }
        }
        RoundChoice choice = null;
        if (approach == MiningApproach.AUTO) {
            approach = veinActive ? chooseApproach(veinRemaining) : MiningApproach.DIRECT;
            choice = lastRoundChoice;
            if (approach == MiningApproach.WALK) {
                if (plannedWalkRound != null) {
                    enterWalk(plannedWalkRound.stand(), plannedWalkRound.targets());
                } else {
                    enterWalk(veinActive ? veinRemaining : List.of());
                }
            } else {
                walkTargets.clear();
                walkStand = null;
                walkRoundTargets.clear();
                directRoundTargets.clear();
                if (plannedDirectTargets != null) {
                    directRoundTargets.addAll(plannedDirectTargets);
                } else if (veinActive) {
                    directRoundTargets.addAll(veinRemaining);
                }
            }
        }
        List<BlockPos> directCandidates;
        if (veinActive) {
            directCandidates = new ArrayList<>(directRoundTargets);
        } else {
            directCandidates = new ArrayList<>(curr);
        }
        Optional<BlockAim.Aim> direct = Optional.empty();
        if (approach == MiningApproach.DIRECT) {
            direct = pickReachableTarget(directCandidates);
            if (direct.isEmpty() && !directCandidates.isEmpty()) {
                if (finishReachableOnly && veinActive) {
                    abandonRemainingTargets();
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                // The live aim check disagreed with the plan (or a planned block is now hidden).
                // Use the planned walk round when available; otherwise re-plan next tick.
                if (choice != null && choice.walkRound() != null
                        && !choice.walkRound().stand().equals(ctx.playerFeet())) {
                    enterWalk(choice.walkRound().stand(), choice.walkRound().targets());
                } else {
                    approach = MiningApproach.AUTO;
                    directRoundTargets.clear();
                }
            }
        }
        aimTarget = direct.map(BlockAim.Aim::pos).orElse(null);
        if (direct.isPresent() && isSafeToCancel) {
            BlockPos pos = direct.get().pos();
            baritone.getLookBehavior().updateTarget(direct.get().rotation(), true);
            MovementHelper.switchToBestToolFor(ctx, ctx.world().getBlockState(pos));
            if (BlockAim.isAimedAt(ctx, direct.get())) {
                baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        PathingCommand command = updateGoal();
        if (command == null) {
            // none in range
            // maybe say something in chat? (ahem impact)
            cancel();
            return null;
        }
        return command;
    }

    /**
     * Pick a target block that can be mined from where the player is standing right now. The old
     * "shaft" shortcut only handled blocks directly above the player, which made every target
     * one block off-axis fall back to pathing (and sometimes to trying to stand inside the
     * target or pillar up to it). Reach is what matters, not the column the player is standing in.
     */
    private Optional<BlockAim.Aim> pickReachableTarget(Collection<BlockPos> candidates) {
        double reach = ctx.playerController().getBlockReachDistance();
        Vec3 eye = ctx.playerHead();
        double limit = (reach + 2.0) * (reach + 2.0);
        List<BlockPos> close = new ArrayList<>();
        for (BlockPos pos : candidates) {
            if (blacklist.contains(pos)) {
                continue;
            }
            double distSq = eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (distSq > limit) {
                continue;
            }
            BlockState state = baritone.bsi.get0(pos);
            if (state.isAir() || !filter.has(state)) {
                continue;
            }
            if (MovementHelper.avoidBreaking(baritone.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
                continue;
            }
            close.add(pos);
        }
        close.sort(Comparator.comparingDouble(pos ->
                eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)));
        if (close.size() > 32) {
            close = new ArrayList<>(close.subList(0, 32));
        }
        Optional<BlockAim.Aim> aim = BlockAim.best(ctx, close, reach, BlockAim.defaultCost(), aimTarget,
                BlockAim.TURN_HYSTERESIS);
        if (aim.isPresent()) {
            return aim;
        }
        // The ray sweep above is deliberately conservative about partial blocks such as slabs,
        // signs and ladders. Fall back to vanilla line-of-sight reachability so a target that is
        // genuinely visible straight above / beside the player is never rejected just because
        // the sweep started inside a non-full shape.
        BlockAim.Cost cost = BlockAim.defaultCost();
        double bestCost = Double.POSITIVE_INFINITY;
        for (BlockPos pos : close) {
            Optional<Rotation> rotation = RotationUtils.reachableForAiming(ctx, pos, reach);
            if (rotation.isEmpty()) {
                continue;
            }
            double candidateCost = cost.cost(ctx, rotation.get());
            if (candidateCost < bestCost) {
                bestCost = candidateCost;
                aim = Optional.of(new BlockAim.Aim(pos, rotation.get()));
            }
        }
        return aim;
    }

    /**
     * Commit to walking only to the blocks that are not already reachable. Using the whole vein
     * here is what makes a traffic jam: GoalComposite reports success as soon as the player
     * stands under any one target, so the walk ends while other targets are still untouched.
     */
    private void enterWalk(Collection<BlockPos> targets) {
        walkStand = null;
        walkRoundTargets.clear();
        walkTargets.clear();
        if (filter != null) {
            double reach = ctx.playerController().getBlockReachDistance();
            for (BlockPos pos : targets) {
                if (!targetStillValid(pos)) {
                    continue;
                }
                if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
                        || RotationUtils.reachableForAiming(ctx, pos, reach).isEmpty()) {
                    walkTargets.add(pos);
                }
            }
        }
        approach = walkTargets.isEmpty() ? MiningApproach.DIRECT : MiningApproach.WALK;
    }

    /**
     * Planned walking round: go to a specific feet position, then aim at the target subset that
     * the planner assigned to that position. A later round is planned when the player arrives.
     */
    private void enterWalk(BlockPos stand, Collection<BlockPos> targets) {
        walkTargets.clear();
        walkRoundTargets.clear();
        walkStand = stand;
        for (BlockPos pos : targets) {
            if (targetStillValid(pos)) {
                walkRoundTargets.add(pos);
            }
        }
        approach = walkRoundTargets.isEmpty() ? MiningApproach.AUTO : MiningApproach.WALK;
    }

    /**
     * Update the render snapshot on the main thread. PathRenderer runs on the render thread, so
     * it must never iterate veinRemaining / knownOreLocations directly.
     */
    private void updateRenderTargets() {
        List<BlockPos> active = List.of();
        List<BlockPos> pending = List.of();
        if (filter != null) {
            Set<BlockPos> activeSet = veinActive ? new HashSet<>(veinRemaining) : Set.of();
            if (!activeSet.isEmpty()) {
                active = List.copyOf(activeSet);
            }
            Set<BlockPos> others = new LinkedHashSet<>(collectTargets());
            others.removeAll(activeSet);
            List<BlockPos> visible = new ArrayList<>();
            for (BlockPos pos : others) {
                if (visible.size() >= 512) {
                    break;
                }
                if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                    continue;
                }
                BlockState state = baritone.bsi.get0(pos);
                if (!state.isAir() && filter.has(state)) {
                    visible.add(pos);
                }
            }
            pending = List.copyOf(visible);
        }
        renderActiveTargets = active;
        renderPendingTargets = pending;
    }

    /**
     * One place that assembles all target sources. Every consumer (the goal, the direct picker,
     * the renderer and the next async scan) must see the same set; assembling it differently in
     * each place is how targets used to disappear or reappear between the mining, pathing and
     * rendering code.
     */
    private List<BlockPos> collectTargets() {
        if (filter != null) {
            for (BlockPos pos : new ArrayList<>(localTargets)) {
                if ((blacklist != null && blacklist.contains(pos))
                        || (baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
                        && !filter.has(baritone.bsi.get0(pos)))) {
                    localTargets.remove(pos);
                }
            }
        }
        List<BlockPos> locs = new ArrayList<>();
        if (knownOreLocations != null) {
            locs.addAll(knownOreLocations);
        }
        locs.addAll(localTargets);
        if (Baritone.settings().seedOrePrediction.value != SeedOrePrediction.OFF) {
            locs.addAll(seedTargets);
        }
        return locs;
    }

    /**
     * A cached target in an unloaded chunk cannot be inspected yet; keep it instead of treating
     * the placeholder air block as proof that it was mined. Once its chunk loads, normal pruning
     * will remove it if it is gone or no longer matches the filter.
     */
    private boolean targetStillValid(BlockPos pos) {
        if (filter == null || (blacklist != null && blacklist.contains(pos))) {
            return false;
        }
        if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
            return true;
        }
        BlockState state = baritone.bsi.get0(pos);
        return !state.isAir() && filter.has(state);
    }

    /**
     * Choose the nearest connected cluster when no cluster is active. Pathing used to receive
     * every known target in one GoalComposite, so its heuristic (which discounts going down) could
     * prefer deep ores over a coal pile right in front of the player. Selecting the nearest block
     * makes the cluster choice explicit and keeps pending clusters for the renderer.
     */
    private void ensureActiveCluster() {
        if (veinActive || filter == null) {
            return;
        }
        List<BlockPos> targets = new ArrayList<>();
        for (BlockPos pos : collectTargets()) {
            if (targetStillValid(pos)) {
                targets.add(pos);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        Set<BlockPos> unvisited = new LinkedHashSet<>(targets);
        Vec3 eye = ctx.playerHead();
        Set<BlockPos> best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        while (!unvisited.isEmpty()) {
            BlockPos seed = unvisited.iterator().next();
            Set<BlockPos> cluster = new HashSet<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            queue.add(seed);
            unvisited.remove(seed);
            while (!queue.isEmpty()) {
                BlockPos pos = queue.poll();
                cluster.add(pos);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) {
                                continue;
                            }
                            BlockPos neighbour = pos.offset(dx, dy, dz);
                            if (unvisited.remove(neighbour)) {
                                queue.add(neighbour);
                            }
                        }
                    }
                }
            }
            double distance = cluster.stream()
                    .mapToDouble(pos -> eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5))
                    .min()
                    .orElse(Double.POSITIVE_INFINITY);
            if (distance < bestDistance - 1.0e-9) {
                bestDistance = distance;
                best = cluster;
            }
        }
        if (best == null || best.isEmpty()) {
            return;
        }
        // Keep the same 256 block cap as veinAround so one huge component cannot dominate the
        // whole mining round.
        if (best.size() > 256) {
            best = best.stream()
                    .sorted(Comparator.comparingDouble(pos -> eye.distanceToSqr(
                            pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)))
                    .limit(256)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        veinRemaining.clear();
        veinRemaining.addAll(best);
        roundMined.clear();
        finishReachableOnly = false;
        walkFailures = 0;
        walkTargets.clear();
        walkStand = null;
        walkRoundTargets.clear();
        rejectedWalkStands.clear();
        directRoundTargets.clear();
        approach = MiningApproach.AUTO;
        veinActive = true;
    }

    /**
     * Pending target clusters for the renderer. This includes targets other than the active
     * cluster, and stays populated while walking to drops after a cluster finishes.
     */
    public List<BlockPos> getPendingRenderTargets() {
        return renderPendingTargets;
    }

    public List<BlockPos> getActiveRenderTargets() {
        return renderActiveTargets;
    }

    /**
     * Plan the whole vein as greedy stand-and-mine rounds. Each round is scored by
     * {@code (walking ticks + turning ticks) / mining benefit}, where mining ticks include the
     * selected tool's real break time, turning ticks use angular distance at a modest aim speed
     * (plus the smooth-look averaging delay), and walking ticks use a detoured distance/speed
     * estimate. The direct-first plan (mine what this stand can hit, then walk) is compared with a
     * walk-first plan, and the cheaper complete plan is kept. This is an estimate rather than a
     * path search, because running a full pathfinder for every candidate stand would cost more
     * than the mining itself. Buried or unplannable clusters fall back to the old comparison.
     */
    private MiningApproach chooseApproach(Set<BlockPos> targets) {
        if (finishReachableOnly) {
            plannedDirectTargets = null;
            plannedWalkRound = null;
            lastRoundChoice = null;
            directPlanSeedTick = seedTick;
            directPlanHash = targets.hashCode();
            directPlanFeet = ctx.playerFeet().asLong();
            directPlanResult = true;
            return MiningApproach.DIRECT;
        }
        if (targets.isEmpty()) {
            plannedDirectTargets = null;
            plannedWalkRound = null;
            lastRoundChoice = null;
            return MiningApproach.DIRECT;
        }
        int hash = targets.hashCode();
        long feet = ctx.playerFeet().asLong();
        if (directPlanSeedTick >= 0 && seedTick - directPlanSeedTick < 20
                && directPlanHash == hash && directPlanFeet == feet) {
            return directPlanResult ? MiningApproach.DIRECT : MiningApproach.WALK;
        }
        boolean result;
        plannedDirectTargets = null;
        plannedWalkRound = null;
        lastRoundChoice = null;
        boolean canPlan = targets.size() <= DIRECT_PLAN_MAX_TARGETS;
        if (canPlan) {
            for (BlockPos pos : targets) {
                if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                    canPlan = false;
                    break;
                }
            }
        }
        if (canPlan) {
            ClusterPlan directPlan = planCluster(targets, true);
            ClusterPlan walkPlan = planCluster(targets, false);
            if (directPlan.complete() && walkPlan.complete()) {
                PlannedRound directRound = directPlan.rounds().isEmpty()
                        || !directPlan.rounds().get(0).stand().equals(ctx.playerFeet())
                        ? null : directPlan.rounds().get(0);
                PlannedRound walkRound = walkPlan.rounds().isEmpty() ? null : walkPlan.rounds().get(0);
                boolean chooseDirect = directRound != null
                        && (walkPlan.rounds().isEmpty()
                        || directPlan.totalTicks() <= walkPlan.totalTicks() + WALK_MARGIN_TICKS);
                result = chooseDirect;
                plannedDirectTargets = chooseDirect ? directRound.targets() : null;
                plannedWalkRound = walkRound;
                lastRoundChoice = new RoundChoice(directRound, walkRound);
            } else {
                // A cluster that is buried or partially unloaded is not plannable from stand
                // positions alone; fall back to the reachable-vs-walk heuristic.
                result = compareClusterPlans(targets);
            }
        } else {
            // Huge veins would make the greedy ray planning quadratic; at this size keep the old
            // behaviour and mine whatever the current position can reach.
            result = compareClusterPlans(targets);
        }
        directPlanSeedTick = seedTick;
        directPlanHash = hash;
        directPlanFeet = feet;
        directPlanResult = result;
        return result ? MiningApproach.DIRECT : MiningApproach.WALK;
    }

    private ClusterPlan planCluster(Set<BlockPos> targets, boolean allowCurrentRound) {
        double reach = ctx.playerController().getBlockReachDistance();
        CalculationContext context = new CalculationContext(baritone);
        Set<BlockPos> remaining = new LinkedHashSet<>(targets);
        List<PlannedRound> rounds = new ArrayList<>();
        BlockPos position = ctx.playerFeet();
        Rotation rotation = ctx.playerRotations();
        double total = 0;
        if (allowCurrentRound) {
            PlannedRound round = evaluateRound(position, new BlockAim.View(ctx.playerHead(), rotation, ctx.world()),
                    remaining, rotation, context, reach);
            if (round != null && !round.targets().isEmpty()) {
                rounds.add(round);
                remaining.removeAll(round.targets());
                rotation = round.endRotation();
                total += round.totalTicks();
            }
        }
        while (!remaining.isEmpty() && rounds.size() < MAX_PLAN_ROUNDS) {
            PlannedRound best = null;
            double bestScore = Double.POSITIVE_INFINITY;
            double bestBenefit = -1;
            for (BlockPos stand : candidateStands(remaining, position)) {
                if (stand.equals(position)) {
                    continue;
                }
                BlockAim.View view = viewAt(stand, rotation);
                PlannedRound evaluated = evaluateRound(stand, view, remaining, rotation, context, reach);
                if (evaluated == null || evaluated.targets().isEmpty()) {
                    continue;
                }
                double travel = walkTicks(position, stand);
                PlannedRound round = new PlannedRound(evaluated.stand(), evaluated.targets(),
                        evaluated.endRotation(), travel, evaluated.turnTicks(), evaluated.mineTicks());
                double benefit = round.mineTicks() > 1.0e-9 ? round.mineTicks() : round.targets().size();
                // Mining time is constant across plans; minimize the walking plus turning
                // overhead paid per unit of ore actually removed in this round.
                double score = (travel + round.turnTicks()) / benefit;
                if (score < bestScore - 1.0e-9
                        || (Math.abs(score - bestScore) <= 1.0e-9 && benefit > bestBenefit)) {
                    best = round;
                    bestScore = score;
                    bestBenefit = benefit;
                }
            }
            if (best == null) {
                break;
            }
            rounds.add(best);
            remaining.removeAll(best.targets());
            position = best.stand();
            rotation = best.endRotation();
            total += best.totalTicks();
        }
        return new ClusterPlan(rounds, total, remaining.isEmpty());
    }

    private PlannedRound evaluateRound(BlockPos stand, BlockAim.View view, Collection<BlockPos> targets,
                                       Rotation startRotation, CalculationContext context, double reach) {
        Set<BlockPos> remaining = new LinkedHashSet<>(targets);
        Set<BlockPos> covered = new LinkedHashSet<>();
        Rotation rotation = startRotation;
        double turn = 0;
        double mining = 0;
        for (int i = 0; i < MAX_AIMS_PER_ROUND && !remaining.isEmpty(); i++) {
            BlockAim.View aimView = new BlockAim.View(view.eye(), rotation, view.world());
            Optional<BlockAim.Aim> aim = BlockAim.plan(aimView, remaining, reach);
            if (aim.isEmpty()) {
                break;
            }
            turn += plannedTurnTicks(rotation, aim.get().rotation());
            for (BlockPos hit : aim.get().targets()) {
                BlockState state = view.world().getBlockState(hit);
                double speed = context.toolSet.getStrVsBlock(state);
                if (speed > 0) {
                    mining += 1.0 / speed + context.breakBlockAdditionalCost;
                }
                covered.add(hit);
            }
            if (!remaining.removeAll(aim.get().targets())) {
                break;
            }
            rotation = aim.get().rotation();
        }
        if (covered.isEmpty()) {
            return null;
        }
        return new PlannedRound(stand, Set.copyOf(covered), rotation, 0, turn, mining);
    }

    private List<BlockPos> candidateStands(Collection<BlockPos> targets, BlockPos from) {
        Map<BlockPos, List<BlockPos>> perTarget = new LinkedHashMap<>();
        Set<BlockPos> all = new LinkedHashSet<>();
        for (BlockPos target : targets) {
            List<BlockPos> candidates = new ArrayList<>();
            addStandCandidate(candidates, target.below());
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    addStandCandidate(candidates, target.offset(dx, -1, dz));
                    addStandCandidate(candidates, target.offset(dx, 0, dz));
                }
            }
            candidates.sort(Comparator.comparingDouble(pos -> distanceSq(from, pos)));
            List<BlockPos> limited = candidates.size() > STANDS_PER_TARGET
                    ? candidates.subList(0, STANDS_PER_TARGET) : candidates;
            perTarget.put(target, limited);
            all.addAll(limited);
        }
        Set<BlockPos> selected = new LinkedHashSet<>();
        // Make sure each target has at least its nearest stand before spending the remaining
        // candidate budget on positions that may cover several targets.
        for (List<BlockPos> candidates : perTarget.values()) {
            if (!candidates.isEmpty()) {
                selected.add(candidates.get(0));
            }
        }
        List<BlockPos> rest = new ArrayList<>(all);
        rest.sort(Comparator.comparingDouble(pos -> distanceSq(from, pos)));
        for (BlockPos pos : rest) {
            if (selected.size() >= MAX_STAND_CANDIDATES) {
                break;
            }
            selected.add(pos);
        }
        return new ArrayList<>(selected);
    }

    private void addStandCandidate(List<BlockPos> candidates, BlockPos pos) {
        if (standable(pos) && !candidates.contains(pos)) {
            candidates.add(pos);
        }
    }

    private boolean standable(BlockPos feet) {
        if (blacklist.contains(feet)) {
            return false;
        }
        if (rejectedWalkStands.contains(feet)) {
            return false;
        }
        if (!baritone.bsi.worldContainsLoadedChunk(feet.getX(), feet.getZ())) {
            return false;
        }
        if (!passableForStanding(feet) || !passableForStanding(feet.above())) {
            return false;
        }
        // Never plan a stand on top of a block we are about to mine: after the trunk below is
        // gone that stand is floating and the pathfinder has no way to reach it.
        if (veinRemaining.contains(feet.below())) {
            return false;
        }
        BlockState below = ctx.world().getBlockState(feet.below());
        if (filter != null && filter.has(below)) {
            return false;
        }
        // Leaf canopies look like support but are usually unreachable from the ground.
        if (below.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock) {
            return false;
        }
        return !below.getCollisionShape(ctx.world(), feet.below()).isEmpty();
    }

    private boolean passableForStanding(BlockPos pos) {
        BlockState state = ctx.world().getBlockState(pos);
        return state.getFluidState().isEmpty()
                && state.getCollisionShape(ctx.world(), pos).isEmpty()
                && !(state.getBlock() instanceof net.minecraft.world.level.block.BaseFireBlock);
    }

    private BlockAim.View viewAt(BlockPos stand, Rotation rotation) {
        double eyeHeight = ctx.player().getEyeHeight();
        return new BlockAim.View(new Vec3(stand.getX() + 0.5, stand.getY() + eyeHeight, stand.getZ() + 0.5),
                rotation, ctx.world());
    }

    private double plannedTurnTicks(Rotation from, Rotation to) {
        double ticks = BlockAim.turnTicks(from, to);
        if (!from.equals(to) && Baritone.settings().smoothLook.value) {
            // Smooth look averages recent targets before the mouse-speed limit; a new target is
            // consequently reached a little later than the plain angular estimate suggests.
            ticks += Baritone.settings().smoothLookTicks.value / 2.0;
        }
        return ticks;
    }

    private static double distanceSq(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static double walkTicks(BlockPos from, BlockPos to) {
        return Math.sqrt(distanceSq(from, to)) / WALK_BLOCKS_PER_TICK * WALK_DETOUR_FACTOR;
    }

    private boolean compareClusterPlans(Set<BlockPos> targets) {
        double reach = ctx.playerController().getBlockReachDistance();
        CalculationContext context = new CalculationContext(baritone);
        Set<BlockPos> all = new LinkedHashSet<>();
        double miningAll = 0;
        for (BlockPos pos : targets) {
            BlockState state = baritone.bsi.get0(pos);
            if (state.isAir()) {
                continue;
            }
            double speed = context.toolSet.getStrVsBlock(state);
            if (speed <= 0) {
                return false;
            }
            miningAll += 1.0 / speed + context.breakBlockAdditionalCost;
            all.add(pos);
        }
        if (all.isEmpty()) {
            return true;
        }

        // Best effort to finish the cluster without moving: greedily pick the ray that crosses
        // the most remaining blocks, break those, then pick the next ray.
        Set<BlockPos> remaining = new LinkedHashSet<>(all);
        Rotation start = BlockAim.currentRotation(ctx);
        Rotation from = start;
        double directTicks = 0;
        while (!remaining.isEmpty()) {
            Optional<BlockAim.Aim> aim = BlockAim.plan(ctx, remaining, reach);
            if (aim.isEmpty()) {
                break;
            }
            directTicks += BlockAim.turnTicks(from, aim.get().rotation());
            for (BlockPos hit : aim.get().targets()) {
                BlockState state = baritone.bsi.get0(hit);
                double speed = context.toolSet.getStrVsBlock(state);
                if (speed > 0) {
                    directTicks += 1.0 / speed + context.breakBlockAdditionalCost;
                }
            }
            if (!remaining.removeAll(aim.get().targets())) {
                break;
            }
            from = aim.get().rotation();
        }
        if (remaining.isEmpty()) {
            return true;
        }
        if (remaining.size() == all.size()) {
            // Nothing at all is reachable from the current stand; walking is the only option.
            return false;
        }

        double travelRemaining = walkTicks(remaining, reach);
        double miningRemaining = 0;
        for (BlockPos pos : remaining) {
            BlockState state = baritone.bsi.get0(pos);
            double speed = context.toolSet.getStrVsBlock(state);
            if (speed > 0) {
                miningRemaining += 1.0 / speed + context.breakBlockAdditionalCost;
            }
        }
        double first = BlockAim.plan(ctx, all, reach)
                .map(a -> BlockAim.turnTicks(start, a.rotation()))
                .orElse(0.0);
        // Option A: finish the reachable part now, then walk to the rest.
        double directFirst = directTicks + travelRemaining + miningRemaining;
        // Option B: walk to the rest first, then handle the whole cluster from there.
        double walkFirst = travelRemaining + miningAll + first;
        return directFirst <= walkFirst + WALK_MARGIN_TICKS;
    }

    /**
     * The remaining targets of this cluster have no reachable stand and cannot be finished by
     * turning from the current position either. Blacklist the leftover so neither this cluster nor
     * a later rescan keeps retrying something the current inventory cannot reach, then collect
     * the drops of what was actually mined.
     */
    private void abandonRemainingTargets() {
        if (!veinActive || veinRemaining.isEmpty()) {
            finishReachableOnly = false;
            walkFailures = 0;
            return;
        }
        int abandoned = veinRemaining.size();
        boolean minedSomething = !roundMined.isEmpty();
        blacklist.addAll(veinRemaining);
        knownOreLocations.removeAll(veinRemaining);
        localTargets.removeAll(veinRemaining);
        seedTargets.removeAll(veinRemaining);
        veinRemaining.clear();
        veinActive = false;
        approach = MiningApproach.AUTO;
        walkTargets.clear();
        walkStand = null;
        walkRoundTargets.clear();
        directRoundTargets.clear();
        rejectedWalkStands.clear();
        finishReachableOnly = false;
        walkFailures = 0;
        plannedDirectTargets = null;
        plannedWalkRound = null;
        lastRoundChoice = null;
        directPlanSeedTick = -1;
        updateRenderTargets();
        logDirect("Unable to reach " + abandoned + " remaining target blocks; giving up on them");
        if (minedSomething) {
            beginCollect(System.currentTimeMillis());
        }
    }

    private double walkTicks(Collection<BlockPos> targets, double reach) {
        Vec3 eye = ctx.playerHead();
        double nearest = Double.POSITIVE_INFINITY;
        for (BlockPos pos : targets) {
            nearest = Math.min(nearest, eye.distanceToSqr(
                    pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
        }
        if (!Double.isFinite(nearest)) {
            return 0;
        }
        double distance = Math.sqrt(nearest) - reach;
        if (distance <= 0) {
            return 0;
        }
        return distance / WALK_BLOCKS_PER_TICK * WALK_DETOUR_FACTOR;
    }

    private boolean isMiningTarget(BlockPos pos) {
        if (blacklist.contains(pos)) {
            return false;
        }
        boolean predicted = Baritone.settings().seedOrePrediction.value != SeedOrePrediction.OFF
                && seedTargets.contains(pos);
        if (!knownOreLocations.contains(pos) && !localTargets.contains(pos) && !predicted) {
            return false;
        }
        BlockState state = baritone.bsi.get0(pos);
        if (state.isAir()) {
            return false;
        }
        return filter.has(state) || predicted;
    }

    /**
     * While a vein round is active, drops are handled by {@link #collectDrops()} after the whole
     * vein is gone. Treating them as ordinary mining targets meanwhile makes a tall tree walk
     * away to pick up drops between its logs.
     */
    private List<BlockPos> droppedTargets() {
        return veinActive ? Collections.emptyList() : droppedItemsScan();
    }


    /**
     * Stops for a moment after a block breaks, then walks over to the drops it made before the
     * next ore is considered. Drops already within reach are simply picked up by the pause.
     *
     * @return a command to pause or collect, or null to carry on mining
     */
    private PathingCommand collectDrops() {
        if (!Baritone.settings().mineScanDroppedItems.value || filter == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now < collectQuietUntil) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (now < settleDeadline && !dropsSettled()) {
            // wait for the items to land instead of a fixed delay: a drop that is still falling
            // cannot be picked up, and a drop that is already still should not be waited for
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (now > collectDeadline) {
            return null;
        }
        List<BlockPos> drops = realDropsNearby();
        if (drops.isEmpty()) {
            collectingDrops = false;
            collectDeadline = 0;
            roundMined.clear();
            return null;
        }
        // the drop's own block, not an area around it: a goal that accepts an adjacent block can
        // leave the player one block away from an item lying against the far edge of its block
        Goal[] goals = drops.stream()
                .map(pos -> (Goal) new GoalBlock(pos.getX(), pos.getY(), pos.getZ()))
                .toArray(Goal[]::new);
        collectingDrops = true;
        return new PathingCommand(new GoalComposite(goals), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    /**
     * True once every matching drop around the player has stayed in the same place for a few
     * ticks, or once the settle deadline has passed.
     */
    private boolean dropsSettled() {
        Map<Integer, Vec3> current = new HashMap<>();
        double max = 8 * 8;
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (entity instanceof ItemEntity item && filter.has(item.getItem())
                    && fromThisRound(item.blockPosition())
                    && item.blockPosition().distSqr(ctx.playerFeet()) <= max) {
                current.put(item.getId(), item.position());
            }
        }
        boolean anticipated = anticipatedDrops.keySet().stream().anyMatch(this::fromThisRound);
        if (current.isEmpty() && ! anticipated) {
            return true; // nothing from this round is left, no reason to keep waiting
        }
        if (current.isEmpty() && System.currentTimeMillis() < collectQuietUntil + 400L) {
            // the block was just broken but the item entity has not been sent yet
            lastDropPositions.clear();
            dropStableTicks = 0;
            return false;
        }
        boolean same = current.keySet().equals(lastDropPositions.keySet());
        if (same) {
            for (Map.Entry<Integer, Vec3> entry : current.entrySet()) {
                Vec3 last = lastDropPositions.get(entry.getKey());
                if (last == null || last.distanceToSqr(entry.getValue()) > DROP_STABLE_DISTANCE_SQ) {
                    same = false;
                    break;
                }
            }
        }
        lastDropPositions.clear();
        lastDropPositions.putAll(current);
        dropStableTicks = same ? dropStableTicks + 1 : 0;
        return dropStableTicks >= STABLE_TICKS;
    }

    /**
     * Only the drops made by the blocks of this round (the vein that was just finished), not every
     * matching item that happens to be near the player. Drops from earlier rounds are not a reason
     * to wait before starting the next one.
     */
    private boolean fromThisRound(BlockPos pos) {
        for (BlockPos mined : roundMined) {
            if (Math.abs(pos.getX() - mined.getX()) <= 3
                    && Math.abs(pos.getY() - mined.getY()) <= 3
                    && Math.abs(pos.getZ() - mined.getZ()) <= 3) {
                return true;
            }
        }
        return false;
    }

    private List<BlockPos> realDropsNearby() {
        List<BlockPos> ret = new ArrayList<>();
        double max = 8 * 8;
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (entity instanceof ItemEntity item && filter.has(item.getItem())) {
                BlockPos pos = entity.blockPosition();
                if (fromThisRound(pos) && pos.distSqr(ctx.playerFeet()) <= max) {
                    ret.add(pos);
                }
            }
        }
        return ret;
    }

    /**
     * A block of the target type just disappeared. Track the rest of the connected vein; when the
     * last block of it is gone, stop and collect the drops.
     */
    private void onTargetBroken(BlockPos broken, Set<BlockPos> nearby, long now) {
        if (!veinActive) {
            veinRemaining.clear();
            roundMined.clear();
            veinActive = true;
            if (approach == MiningApproach.DIRECT) {
                // The direct turn just finished one block; let the cost comparison decide how to
                // continue with the rest of the newly opened cluster.
                approach = MiningApproach.AUTO;
            }
        }
        // Add to the live round rather than replacing it. A target broken out of order (for
        // example a log found by the path executor or a nearby scan before the flood fill saw it)
        // must not make the rest of the current vein disappear.
        roundMined.add(broken);
        walkTargets.remove(broken);
        walkRoundTargets.remove(broken);
        directRoundTargets.remove(broken);
        veinRemaining.remove(broken);
        veinRemaining.addAll(veinAround(broken));
        veinRemaining.addAll(nearby);
        if (approach == MiningApproach.DIRECT && directRoundTargets.isEmpty()) {
            approach = MiningApproach.AUTO;
        }
        if (approach == MiningApproach.WALK) {
            if (walkStand != null && walkRoundTargets.isEmpty()) {
                approach = MiningApproach.AUTO;
                walkStand = null;
            } else if (walkStand == null && walkTargets.isEmpty()) {
                approach = MiningApproach.AUTO;
            }
        }
        if (veinRemaining.isEmpty()) {
            veinActive = false;
            walkTargets.clear();
            walkStand = null;
            walkRoundTargets.clear();
            directRoundTargets.clear();
            approach = MiningApproach.AUTO;
            beginCollect(now);
        }
    }

    /**
     * Flood fill the connected target blocks around a position that just became air. Twenty-six
     * neighbours, like VeinMiner's default, so diagonally touching logs count as one vein.
     */
    private Set<BlockPos> veinAround(BlockPos origin) {
        Set<BlockPos> found = new HashSet<>();
        Set<BlockPos> seen = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dy != 0 || dz != 0) {
                        queue.add(origin.offset(dx, dy, dz));
                    }
                }
            }
        }
        while (!queue.isEmpty() && found.size() < 256) {
            BlockPos pos = queue.poll();
            if (!seen.add(pos)) {
                continue;
            }
            if (blacklist.contains(pos)) {
                continue;
            }
            if (Math.abs(pos.getX() - origin.getX()) > 24
                    || Math.abs(pos.getY() - origin.getY()) > 24
                    || Math.abs(pos.getZ() - origin.getZ()) > 24) {
                continue;
            }
            BlockState state = baritone.bsi.get0(pos);
            if (state.isAir() || !filter.has(state)) {
                continue;
            }
            found.add(pos);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx != 0 || dy != 0 || dz != 0) {
                            queue.add(pos.offset(dx, dy, dz));
                        }
                    }
                }
            }
        }
        return found;
    }

    /**
     * Ask the seed predictor for ores around the player and use them as extra mining targets.
     * AUTO only keeps positions whose actual client block matches the filter; ALWAYS trusts the
     * prediction even if the client sees something else.
     */
    private void refreshSeedTargets() {
        SeedOrePrediction mode = Baritone.settings().seedOrePrediction.value;
        if (mode == SeedOrePrediction.OFF) {
            seedTargets.clear();
            return;
        }
        Long seed = SeedCommand.currentSeed();
        BlockOptionalMetaLookup filter = filterFilter();
        if (seed == null || filter == null || !(ctx.world() instanceof net.minecraft.client.multiplayer.ClientLevel level)) {
            seedTargets.clear();
            return;
        }
        int radius = 6;
        int centerX = ctx.playerFeet().getX() >> 4;
        int centerZ = ctx.playerFeet().getZ() >> 4;
        List<BlockPos> found = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (SeedOrePredictor.PredictedOre ore : SeedOrePredictor.predictChunk(level,
                        new net.minecraft.world.level.ChunkPos(centerX + dx, centerZ + dz), seed)) {
                    if (ore.states().stream().noneMatch(filter::has)) {
                        continue;
                    }
                    if (mode == SeedOrePrediction.AUTO) {
                        if (!filter.has(level.getBlockState(ore.pos()))) {
                            continue;
                        }
                    }
                    found.add(ore.pos());
                }
            }
        }
        BlockPos feet = ctx.playerFeet();
        found.sort(Comparator.comparingDouble(feet::distSqr));
        int max = Baritone.settings().seedOrePredictionMaxLocations.value;
        seedTargets.clear();
        for (int i = 0; i < found.size() && i < max; i++) {
            seedTargets.add(found.get(i));
        }
    }

    /**
     * A target block was just broken. The normal world scan can miss neighbours (its result
     * limit or its early stop), and those are exactly the blocks of the vein that end up left
     * behind. Re-check the small cube around the broken block, remember anything the scan
     * skipped, and return every target found there so the caller can fold them into the current
     * vein round before deciding that the round is finished. The regular prune is still what
     * rejects blocks that are not actually mineable.
     */
    private Set<BlockPos> rescanAround(BlockPos broken) {
        Set<BlockPos> found = new HashSet<>();
        int radius = Baritone.settings().mineLocalRescanRadius.value;
        if (radius <= 0 || filter == null) {
            return found;
        }
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = broken.offset(dx, dy, dz);
                    if (blacklist.contains(pos)) {
                        continue;
                    }
                    BlockState state = baritone.bsi.get0(pos);
                    if (!filter.has(state)) {
                        continue;
                    }
                    found.add(pos);
                    localTargets.add(pos);
                }
            }
        }
        return found;
    }

    /**
     * The vein is finished: stop the current path outright (a safe pause can wait for a movement
     * that is busy breaking and keep digging through blocks that were not targets) and pause long
     * enough for the drops to appear and settle.
     */
    private void beginCollect(long now) {
        if (collectDeadline > now) {
            return;
        }
        collectQuietUntil = now + MIN_SETTLE_MS;
        settleDeadline = now + MAX_SETTLE_MS;
        collectDeadline = now + COLLECT_WALK_MS;
        ignoreCalcFailureUntil = now + 5000L;
        lastDropPositions.clear();
        dropStableTicks = 0;
        ((PathingBehavior) baritone.getPathingBehavior()).secretInternalSegmentCancel();
        baritone.getInputOverrideHandler().clearAllKeys();
        baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
    }

    private void updateLoucaSystem() {
        Map<BlockPos, Long> copy = new HashMap<>(anticipatedDrops);
        long now = System.currentTimeMillis();
        // check the block watched last tick first: the crosshair may already be on the next ore
        // of the vein, and the one that just broke still needs to be noticed
        if (breakingOre != null && baritone.bsi.get0(breakingOre).isAir()) {
            BlockPos broken = breakingOre;
            breakingOre = null;
            // Discover neighbours before deciding that the round is over. A scan miss here must
            // not turn into a premature drop-collection pause.
            Set<BlockPos> nearby = rescanAround(broken);
            onTargetBroken(broken, nearby, now);
        }
        BlockPos selected = BlockAim.selectedBlock(ctx).orElse(null);
        if (selected != null && isMiningTarget(selected)) {
            breakingOre = selected;
            copy.put(selected, now + Baritone.settings().mineDropLoiterDurationMSThanksLouca.value);
        } else if (breakingOre != null && !baritone.bsi.get0(breakingOre).isAir()) {
            breakingOre = null; // looked away before breaking it
        }
        if (veinActive) {
            // blocks of the vein can also be broken by the path executor while the crosshair is
            // elsewhere; a vein is finished when nothing of it is left standing
            Iterator<BlockPos> left = veinRemaining.iterator();
            Set<BlockPos> nearby = new HashSet<>();
            while (left.hasNext()) {
                BlockPos pos = left.next();
                if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                    continue;
                }
                BlockState state = baritone.bsi.get0(pos);
                if (state.isAir()) {
                    left.remove();
                    roundMined.add(pos);
                    nearby.addAll(rescanAround(pos));
                    directRoundTargets.remove(pos);
                    walkRoundTargets.remove(pos);
                    walkTargets.remove(pos);
                } else if (!targetStillValid(pos)) {
                    // This block can no longer be mined (blacklisted, or replaced by something
                    // else). Do not let it keep the round open forever.
                    left.remove();
                    directRoundTargets.remove(pos);
                    walkRoundTargets.remove(pos);
                    walkTargets.remove(pos);
                }
            }
            if (!nearby.isEmpty()) {
                veinRemaining.addAll(nearby);
            }
            if (approach == MiningApproach.DIRECT && directRoundTargets.isEmpty()) {
                approach = MiningApproach.AUTO;
            }
            if (approach == MiningApproach.WALK) {
                if (walkStand != null && walkRoundTargets.isEmpty()) {
                    approach = MiningApproach.AUTO;
                    walkStand = null;
                } else if (walkStand == null && walkTargets.isEmpty()) {
                    approach = MiningApproach.AUTO;
                }
            }
            if (veinRemaining.isEmpty()) {
                veinActive = false;
                walkTargets.clear();
                walkStand = null;
                walkRoundTargets.clear();
                directRoundTargets.clear();
                approach = MiningApproach.AUTO;
                beginCollect(now);
            }
        }
        // elaborate dance to avoid concurrentmodificationexcepption since rescan thread reads this
        // don't want to slow everything down with a gross lock do we now
        for (BlockPos pos : anticipatedDrops.keySet()) {
            if (copy.get(pos) < System.currentTimeMillis()) {
                copy.remove(pos);
            }
        }
        anticipatedDrops = copy;
    }

    @Override
    public void onLostControl() {
        mine(0, (BlockOptionalMetaLookup) null);
    }

    @Override
    public String displayName0() {
        return "Mine " + filter;
    }

    private PathingCommand updateGoal() {
        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return null;
        }

        boolean legit = Baritone.settings().legitMine.value;
        if (approach == MiningApproach.WALK && walkStand != null) {
            return new PathingCommand(new GoalBlock(walkStand),
                    legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }
        List<BlockPos> locs = collectTargets();
        List<BlockPos> goalLocs;
        if (approach == MiningApproach.WALK && !walkTargets.isEmpty()) {
            goalLocs = new ArrayList<>(walkTargets);
        } else if (approach == MiningApproach.DIRECT && veinActive && !directRoundTargets.isEmpty()) {
            goalLocs = new ArrayList<>(directRoundTargets);
        } else {
            goalLocs = veinActive ? new ArrayList<>(veinRemaining) : locs;
        }
        if (!goalLocs.isEmpty()) {
            CalculationContext context = new CalculationContext(baritone);
            List<BlockPos> allLocs = prune(context, new ArrayList<>(locs), filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, droppedTargets(), seedTargets);
            List<BlockPos> locs2 = veinActive
                    ? prune(context, new ArrayList<>(goalLocs), filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, droppedTargets(), goalLocs)
                    : allLocs;
            // can't reassign locs, gotta make a new var locs2, because we use it in a lambda right here, and variables you use in a lambda must be effectively final
            Goal goal = new GoalComposite(locs2.stream().map(loc -> coalesce(loc, locs2, context)).toArray(Goal[]::new));
            knownOreLocations = allLocs;
            return new PathingCommand(goal, legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }
        // we don't know any ore locations at the moment
        if (!legit && !Baritone.settings().exploreForBlocks.value) {
            return null;
        }
        // only when we should explore for blocks or are in legit mode we do this
        int y = Baritone.settings().legitMineYLevel.value;
        if (branchPoint == null) {
            /*if (!baritone.getPathingBehavior().isPathing() && playerFeet().y == y) {
                // cool, path is over and we are at desired y
                branchPoint = playerFeet();
                branchPointRunaway = null;
            } else {
                return new GoalYLevel(y);
            }*/
            branchPoint = ctx.playerFeet();
        }
        // TODO shaft mode, mine 1x1 shafts to either side
        // TODO also, see if the GoalRunAway with maintain Y at 11 works even from the surface
        if (branchPointRunaway == null) {
            branchPointRunaway = new GoalRunAway(1, y, branchPoint) {
                @Override
                public boolean isInGoal(int x, int y, int z) {
                    return false;
                }

                @Override
                public double heuristic() {
                    return Double.NEGATIVE_INFINITY;
                }
            };
        }
        return new PathingCommand(branchPointRunaway, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private void rescan(List<BlockPos> already, CalculationContext context) {
        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return;
        }
        if (Baritone.settings().legitMine.value) {
            return;
        }
        List<BlockPos> dropped = droppedTargets();
        List<BlockPos> locs = searchWorld(context, filter, Baritone.settings().mineMaxOreLocationsCount.value, already, blacklist, dropped);
        locs.addAll(dropped);
        locs.addAll(localTargets);
        if (locs.isEmpty() && !Baritone.settings().exploreForBlocks.value) {
            logDirect("No locations for " + filter + " known, cancelling");
            if (Baritone.settings().notificationOnMineFail.value) {
                logNotification("No locations for " + filter + " known, cancelling", true);
            }
            cancel();
            return;
        }
        knownOreLocations = locs;
    }

    private boolean internalMiningGoal(BlockPos pos, CalculationContext context, List<BlockPos> locs) {
        // Here, BlockStateInterface is used because the position may be in a cached chunk (the targeted block is one that is kept track of)
        if (locs.contains(pos)) {
            return true;
        }
        BlockState state = context.bsi.get0(pos);
        if (Baritone.settings().internalMiningAirException.value && state.getBlock() instanceof AirBlock) {
            return true;
        }
        return filter.has(state) && plausibleToBreak(context, pos);
    }

    private Goal coalesce(BlockPos loc, List<BlockPos> locs, CalculationContext context) {
        boolean assumeVerticalShaftMine = !(baritone.bsi.get0(loc.above()).getBlock() instanceof FallingBlock);
        if (!Baritone.settings().forceInternalMining.value) {
            if (assumeVerticalShaftMine) {
                // we can get directly below the block
                return new GoalThreeBlocks(loc);
            } else {
                // we need to get feet or head into the block
                return new GoalTwoBlocks(loc);
            }
        }
        boolean upwardGoal = internalMiningGoal(loc.above(), context, locs);
        boolean downwardGoal = internalMiningGoal(loc.below(), context, locs);
        boolean doubleDownwardGoal = internalMiningGoal(loc.below(2), context, locs);
        if (upwardGoal == downwardGoal) { // symmetric
            if (doubleDownwardGoal && assumeVerticalShaftMine) {
                // we have a checkerboard like pattern
                // this one, and the one two below it
                // therefore it's fine to path to immediately below this one, since your feet will be in the doubleDownwardGoal
                // but only if assumeVerticalShaftMine
                return new GoalThreeBlocks(loc);
            } else {
                // this block has nothing interesting two below, but is symmetric vertically so we can get either feet or head into it
                return new GoalTwoBlocks(loc);
            }
        }
        if (upwardGoal) {
            // downwardGoal known to be false
            // ignore the gap then potential doubleDownward, because we want to path feet into this one and head into upwardGoal
            return new GoalBlock(loc);
        }
        // upwardGoal known to be false, downwardGoal known to be true
        if (doubleDownwardGoal && assumeVerticalShaftMine) {
            // this block and two below it are goals
            // path into the center of the one below, because that includes directly below this one
            return new GoalTwoBlocks(loc.below());
        }
        // upwardGoal false, downwardGoal true, doubleDownwardGoal false
        // just this block and the one immediately below, no others
        return new GoalBlock(loc.below());
    }

    private static class GoalThreeBlocks extends GoalTwoBlocks {

        public GoalThreeBlocks(BlockPos pos) {
            super(pos);
        }

        @Override
        public boolean isInGoal(int x, int y, int z) {
            return x == this.x && (y == this.y || y == this.y - 1 || y == this.y - 2) && z == this.z;
        }

        @Override
        public double heuristic(int x, int y, int z) {
            int xDiff = x - this.x;
            int yDiff = y - this.y;
            int zDiff = z - this.z;
            return GoalBlock.calculate(xDiff, yDiff < -1 ? yDiff + 2 : yDiff == -1 ? 0 : yDiff, zDiff);
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode() * 393857768;
        }

        @Override
        public String toString() {
            return String.format(
                    "GoalThreeBlocks{x=%s,y=%s,z=%s}",
                    SettingsUtil.maybeCensor(x),
                    SettingsUtil.maybeCensor(y),
                    SettingsUtil.maybeCensor(z)
            );
        }
    }

    public List<BlockPos> droppedItemsScan() {
        if (!Baritone.settings().mineScanDroppedItems.value) {
            return Collections.emptyList();
        }
        List<BlockPos> ret = new ArrayList<>();
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (entity instanceof ItemEntity) {
                ItemEntity ei = (ItemEntity) entity;
                if (filter.has(ei.getItem())) {
                    ret.add(entity.blockPosition());
                }
            }
        }
        ret.addAll(anticipatedDrops.keySet());
        return ret;
    }

    public static List<BlockPos> searchWorld(CalculationContext ctx, BlockOptionalMetaLookup filter, int max, List<BlockPos> alreadyKnown, List<BlockPos> blacklist, List<BlockPos> dropped) {
        List<BlockPos> locs = new ArrayList<>();
        List<Block> untracked = new ArrayList<>();
        for (BlockOptionalMeta bom : filter.blocks()) {
            Block block = bom.getBlock();
            if (CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block)) {
                BetterBlockPos pf = ctx.baritone.getPlayerContext().playerFeet();

                // maxRegionDistanceSq 2 means adjacent directly or adjacent diagonally; nothing further than that
                locs.addAll(ctx.worldData.getCachedWorld().getLocationsOf(
                        BlockUtils.blockToString(block),
                        Baritone.settings().maxCachedWorldScanCount.value,
                        pf.x,
                        pf.z,
                        2
                ));
            } else {
                untracked.add(block);
            }
        }

        locs = prune(ctx, locs, filter, max, blacklist, dropped, Collections.emptyList());

        if (!untracked.isEmpty() || (Baritone.settings().extendCacheOnThreshold.value && locs.size() < max)) {
            locs.addAll(BaritoneAPI.getProvider().getWorldScanner().scanChunkRadius(
                    ctx.getBaritone().getPlayerContext(),
                    filter,
                    max,
                    10,
                    32
            )); // maxSearchRadius is NOT sq
        }

        // The chunk scanner applies its cap per chunk. A nearby cluster in the next chunk can
        // still lose to a dense layer of deep ores in the player's own chunk, so check the local
        // neighbourhood directly before sorting and pruning.
        int nearbyRadius = Baritone.settings().mineNearbySearchRadius.value;
        if (nearbyRadius > 0) {
            BlockPos feet = ctx.getBaritone().getPlayerContext().playerFeet();
            for (BlockPos pos : BlockPos.betweenClosed(
                    feet.offset(-nearbyRadius, -nearbyRadius, -nearbyRadius),
                    feet.offset(nearbyRadius, nearbyRadius, nearbyRadius))) {
                if (ctx.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
                        && filter.has(ctx.bsi.get0(pos))) {
                    locs.add(pos.immutable());
                }
            }
        }

        locs.addAll(alreadyKnown);

        return prune(ctx, locs, filter, max, blacklist, dropped, Collections.emptyList());
    }

    private boolean addNearby() {
        List<BlockPos> dropped = droppedTargets();
        knownOreLocations.addAll(dropped);
        BlockPos playerFeet = ctx.playerFeet();
        BlockStateInterface bsi = new BlockStateInterface(ctx);


        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return false;
        }

        int searchDist = 10;
        double fakedBlockReachDistance = 20; // at least 10 * sqrt(3) with some extra space to account for positioning within the block
        // ores we already know about were getting raytraced again every tick (up to 7 rays each) just to be added a
        // second time and deduplicated by prune. longs because BetterBlockPos and BlockPos don't agree on hashCode
        LongOpenHashSet alreadyKnown = new LongOpenHashSet();
        for (BlockPos known : knownOreLocations) {
            alreadyKnown.add(known.asLong());
        }
        for (int x = playerFeet.getX() - searchDist; x <= playerFeet.getX() + searchDist; x++) {
            for (int y = playerFeet.getY() - searchDist; y <= playerFeet.getY() + searchDist; y++) {
                for (int z = playerFeet.getZ() - searchDist; z <= playerFeet.getZ() + searchDist; z++) {
                    // crucial to only add blocks we can see because otherwise this
                    // is an x-ray and it'll get caught
                    if (filter.has(bsi.get0(x, y, z)) && !alreadyKnown.contains(BlockPos.asLong(x, y, z))) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if ((Baritone.settings().legitMineIncludeDiagonals.value && knownOreLocations.stream().anyMatch(ore -> ore.distSqr(pos) <= 2 /* sq means this is pytha dist <= sqrt(2) */)) || RotationUtils.reachable(ctx, pos, fakedBlockReachDistance).isPresent()) {
                            knownOreLocations.add(pos);
                        }
                    }
                }
            }
        }
        knownOreLocations = prune(new CalculationContext(baritone), knownOreLocations, filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, dropped, seedTargets);
        return true;
    }

    private static List<BlockPos> prune(CalculationContext ctx, List<BlockPos> locs2, BlockOptionalMetaLookup filter, int max, List<BlockPos> blacklist, List<BlockPos> dropped, Collection<BlockPos> keep) {
        dropped.removeIf(drop -> {
            for (BlockPos pos : locs2) {
                if (pos.distSqr(drop) <= 9 && filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ())) && MineProcess.plausibleToBreak(ctx, pos)) { // TODO maybe drop also has to be supported? no lava below?
                    return true;
                }
            }
            return false;
        });
        List<BlockPos> locs = locs2
                .stream()
                .distinct()

                // remove any that are within loaded chunks that aren't actually what we want
                .filter(pos -> !ctx.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ()) || filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ())) || dropped.contains(pos) || keep.contains(pos))

                .filter(pos -> eligible(ctx, pos, blacklist))

                .sorted(Comparator.comparingDouble(ctx.getBaritone().getPlayerContext().player().blockPosition()::distSqr))
                .collect(Collectors.toList());

        if (locs.size() > max) {
            return locs.subList(0, max);
        }
        return locs;
    }

    private static boolean eligible(CalculationContext ctx, BlockPos pos, List<BlockPos> blacklist) {
        return pos.getY() >= Baritone.settings().minYLevelWhileMining.value + ctx.world.dimensionType().minY()
                && pos.getY() <= Baritone.settings().maxYLevelWhileMining.value
                && !blacklist.contains(pos)
                && MineProcess.plausibleToBreak(ctx, pos)
                && (!Baritone.settings().allowOnlyExposedOres.value || isNextToAir(ctx, pos));
    }

    public static boolean isNextToAir(CalculationContext ctx, BlockPos pos) {
        int radius = Baritone.settings().allowOnlyExposedOresDistance.value;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) <= radius
                            && MovementHelper.isTransparent(ctx.getBlock(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }


    public static boolean plausibleToBreak(CalculationContext ctx, BlockPos pos) {
        BlockState state = ctx.bsi.get0(pos);
        if (MovementHelper.getMiningDurationTicks(ctx, pos.getX(), pos.getY(), pos.getZ(), state, true) >= COST_INF) {
            return false;
        }
        if (MovementHelper.avoidBreaking(ctx.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
            return false;
        }

        // bedrock above and below makes it implausible, otherwise we're good
        return !(ctx.bsi.get0(pos.above()).getBlock() == Blocks.BEDROCK && ctx.bsi.get0(pos.below()).getBlock() == Blocks.BEDROCK);
    }

    @Override
    public void mineByName(int quantity, String... blocks) {
        mine(quantity, new BlockOptionalMetaLookup(blocks));
    }

    @Override
    public void mine(int quantity, BlockOptionalMetaLookup filter) {
        this.filter = filter;
        if (this.filterFilter() == null) {
            this.filter = null;
        }
        this.desiredQuantity = quantity;
        this.breakingOre = null;
        this.aimTarget = null;
        this.collectQuietUntil = 0;
        this.collectDeadline = 0;
        this.veinRemaining.clear();
        this.veinActive = false;
        this.approach = MiningApproach.AUTO;
        this.finishReachableOnly = false;
        this.walkFailures = 0;
        this.walkTargets.clear();
        this.walkStand = null;
        this.walkRoundTargets.clear();
        this.rejectedWalkStands.clear();
        this.directRoundTargets.clear();
        this.plannedDirectTargets = null;
        this.plannedWalkRound = null;
        this.lastRoundChoice = null;
        this.directPlanSeedTick = -1;
        this.renderActiveTargets = List.of();
        this.renderPendingTargets = List.of();
        this.collectingDrops = false;
        this.ignoreCalcFailureUntil = 0;
        this.lastDropPositions.clear();
        this.dropStableTicks = 0;
        this.settleDeadline = 0;
        this.roundMined.clear();
        this.localTargets.clear();
        this.knownOreLocations = new ArrayList<>();
        this.blacklist = new ArrayList<>();
        this.branchPoint = null;
        this.branchPointRunaway = null;
        this.anticipatedDrops = new HashMap<>();
        if (filter != null) {
            rescan(new ArrayList<>(), new CalculationContext(baritone));
        }
    }

    private BlockOptionalMetaLookup filterFilter() {
        if (this.filter == null) {
            return null;
        }
        if (!Baritone.settings().allowBreak.value) {
            BlockOptionalMetaLookup f = new BlockOptionalMetaLookup(this.filter.blocks()
                    .stream()
                    .filter(e -> Baritone.settings().allowBreakAnyway.value.contains(e.getBlock()))
                    .toArray(BlockOptionalMeta[]::new));
            if (f.blocks().isEmpty()) {
                logDirect("Unable to mine when allowBreak is false and target block is not in allowBreakAnyway!");
                return null;
            }
            return f;
        }
        return filter;
    }
}
