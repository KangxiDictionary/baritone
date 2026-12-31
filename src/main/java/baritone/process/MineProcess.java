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
import baritone.api.cache.IWorldScanner;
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
import baritone.cache.FasterWorldScanner;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockAim;
import baritone.utils.MineCost;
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
import java.util.stream.Collectors;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * Mine blocks of a certain type
 *
 * @author leijurv
 */
public final class MineProcess extends BaritoneProcessHelper implements IMineProcess {

    private BlockOptionalMetaLookup filter;
    private List<BlockPos> blacklist; // inaccessible
    private Map<BlockPos, Long> anticipatedDrops;
    private BlockPos branchPoint;
    private GoalRunAway branchPointRunaway;
    private int desiredQuantity;
    private int tickCount;
    private int seedTick;

    /** All target sources in one place: world scan, local rescans and seed predictions. */
    private final MineTargetPool targetPool = new MineTargetPool();

    /** Minimum time to wait for a drop to appear before checking whether it has settled. */
    private static final long MIN_SETTLE_MS = 100L;
    /** Longest to wait for the drops of a vein to stop moving. */
    private static final long MAX_SETTLE_MS = 2500L;
    /** A drop counts as settled after this many ticks without moving. */
    private static final int STABLE_TICKS = 5;
    /** Ticks of distance a drop may move and still count as settled. */
    private static final double DROP_STABLE_DISTANCE_SQ = 0.05D * 0.05D;
    /** Do not walk for a predicted gain smaller than this (keeps two equal stands from flapping). */
    private static final double PLAN_HYSTERESIS = 2.0;
    /** Targets planned in one batch; a larger vein is planned again after this batch is done. */
    private static final int PLAN_MAX_TARGETS = 32;
    /** Per-target stand candidates kept for planning. */
    private static final int STANDS_PER_TARGET = 4;
    /** Highest-coverage geometric stands always evaluated, before the per-target diverse batch. */
    private static final int COVERAGE_STAND_CANDIDATES = 40;
    /** Total candidate stands evaluated in one planning pass. */
    private static final int MAX_STAND_CANDIDATES = 64;
    /** Cap on greedy aim changes in a single planned round. */
    private static final int MAX_AIMS_PER_ROUND = 32;

    /** The ore the crosshair was on last tick, watched to notice when it actually breaks. */
    private BlockPos breakingOre;
    /** The reachable target the direct-mining shortcut chose last tick. */
    private BlockPos aimTarget;
    /**
     * The stand and targets of the round currently being executed. Null means the planner should
     * choose the next round. There is deliberately no separate "direct" or "walk" mode: standing
     * still and aiming through a few blocks is just a standing position with a zero walk cost.
     */
    private PlannedRound currentRound;
    /**
     * True after a path to {@link #currentRound}'s stand has been requested. Until that path ends
     * and the player is actually standing on the ground at the stand, a momentary feet coordinate
     * (for example at the top of a pillar jump) must not be treated as arrival.
     */
    private boolean travelingToRoundStand;
    /** Planned stands the actual pathfinder could not reach in this cluster. */
    private final Set<BlockPos> rejectedStands = new HashSet<>();
    /** Tick of the last "planner has no local answer" message. */
    private int lastNoPlanLogTick = -200;
    /** While the fallback pathfinder is trying, do not rerun the local planner every tick. */
    private int fallbackUntilTick;
    /**
     * One planned stand-and-mine round. {@code targets} are the blocks the planner expects to
     * finish from this feet position; the estimate is not a runtime promise. {@code clearTicks}
     * is the part of {@code mineTicks} spent on non-target blocks, kept for diagnostics.
     */
    private record PlannedRound(BlockPos stand, Set<BlockPos> targets, Rotation endRotation,
                                double walkTicks, double turnTicks, double mineTicks, double clearTicks,
                                boolean cleanOnly) {
        double totalTicks() {
            return walkTicks + turnTicks + mineTicks;
        }
    }
    /** One candidate ray for a round, with its cost broken down so the planner can compare rays. */
    private record RayChoice(BlockAim.Ray ray, double turnTicks, double targetTicks, double clearTicks, int progress) {
    }
    /** A stand candidate plus the cheap estimates used to pick a few stands to evaluate exactly. */
    private record StandCandidate(BlockPos pos, double accessCost, double aimDistanceSq) {
    }
    /** How many targets a stand can geometrically reach, plus the ranking hints for it. */
    private static final class StandStats {
        final BlockPos pos;
        double accessCost = Double.POSITIVE_INFINITY;
        double minAimDistanceSq = Double.POSITIVE_INFINITY;
        int coverage;

        StandStats(BlockPos pos) {
            this.pos = pos;
        }

        void add(double access, double aimDistanceSq) {
            coverage++;
            accessCost = Math.min(accessCost, access);
            minAimDistanceSq = Math.min(minAimDistanceSq, aimDistanceSq);
        }
    }
    /** A candidate round with its total score, kept for diagnostics. */
    private record ScoredRound(PlannedRound round, double score) {
    }
    /** A round plus the cost of mining each target by itself from that stand. */
    private record RoundEvaluation(PlannedRound round, Map<BlockPos, Double> singleTargetCosts) {
    }
    private volatile List<BlockPos> renderActiveTargets = List.of();
    private volatile List<BlockPos> renderPendingTargets = List.of();
    private long collectQuietUntil;
    /** The drop block the current path is trying to reach; null when no drop path is active. */
    private BlockPos collectTarget;
    /**
     * Drops whose path calculation failed while collecting. They are skipped instead of waiting
     * for a walk timeout, so a large cluster can take as long as its reachable drops need while an
     * item in a wall/lava/void does not hold the whole process hostage.
     */
    private final Set<BlockPos> unreachableDrops = new HashSet<>();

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
        // Every pause/early-return path below must start from a clean input state. Previously
        // collectDrops() returned REQUEST_PAUSE before clearAllKeys(), so an already-paused
        // process left the previous tick's CLICK_LEFT down while it waited for drops to settle.
        baritone.getInputOverrideHandler().clearAllKeys();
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
            if (collectTarget != null || collectingDrops) {
                // The path to a drop failed. That is the reachability check: skip this drop and
                // try the next one instead of waiting for a walk timeout (or blacklisting an ore).
                if (collectTarget != null) {
                    logDebug("Drop at " + collectTarget.toShortString() + " is not reachable; skipping");
                    unreachableDrops.add(collectTarget);
                }
                collectTarget = null;
                collectingDrops = false;
            } else if (System.currentTimeMillis() <= ignoreCalcFailureUntil) {
                // A leftover calculation from the drop-collection pause failed after collection was
                // already finished; ignore it instead of blaming the closest ore.
            } else if (currentRound != null) {
                // A failed path was to a planned stand, not to an ore. Reject that stand and
                // replan instead of blaming the target. This is the old "walkFailures" branch
                // without the irreversible finishReachableOnly switch.
                BlockPos stand = currentRound.stand();
                if (!stand.equals(ctx.playerFeet())) {
                    rejectedStands.add(stand);
                    logDirect("Could not reach planned mining stand " + stand.toShortString() + "; trying another stand");
                }
                currentRound = null;
                travelingToRoundStand = false;
            } else if (!targetPool.known().isEmpty() && Baritone.settings().blacklistClosestOnFailure.value) {
                logDirect("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...");
                if (Baritone.settings().notificationOnMineFail.value) {
                    logNotification("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...", true);
                }
                targetPool.known().stream().min(Comparator.comparingDouble(ctx.playerFeet()::distSqr)).ifPresent(blacklist::add);
                targetPool.removeIf(blacklist::contains);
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

        if (veinActive && !veinRemaining.isEmpty() && (currentRound != null || seedTick >= fallbackUntilTick)) {
            // The planner already accepted "stay here and dig through the grass" as a normal
            // round. There is no approach lock: if the current stand runs out of rays, replan.
            boolean legit = Baritone.settings().legitMine.value;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (currentRound == null || rejectedStands.contains(currentRound.stand())) {
                    currentRound = planNextRound(veinRemaining);
                    travelingToRoundStand = currentRound != null && !currentRound.stand().equals(ctx.playerFeet());
                }
                if (currentRound == null) {
                    travelingToRoundStand = false;
                    if (remainingTargetsUnbreakable()) {
                        abandonRemainingTargets();
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    // The local search may have hit its bounds (unloaded chunk, a movement this
                    // small search does not model, ...). Let the full pathfinder try the targets
                    // for a while instead of blacklisting something the planner did not find.
                    if (seedTick - lastNoPlanLogTick > 100) {
                        lastNoPlanLogTick = seedTick;
                        logDirect("No local stand/ray plan for the remaining targets; letting pathing try");
                    }
                    fallbackUntilTick = seedTick + 20;
                    break;
                }
                if (!currentRound.stand().equals(ctx.playerFeet())) {
                    travelingToRoundStand = true;
                    return new PathingCommand(new GoalBlock(currentRound.stand()),
                            legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
                }
                if (!arrivedAtRoundStand()) {
                    if (baritone.getPathingBehavior().isPathing()) {
                        // The feet block matched the stand while the path was still finishing
                        // (jump apex, pillar, edge of a fall). Let the path finish; do not switch
                        // to mining and pause it halfway.
                        return new PathingCommand(new GoalBlock(currentRound.stand()),
                                legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
                    }
                    // The path already ended in mid-air (for example MovementAscend succeeds at
                    // the jump apex). Hold still until gravity puts us on the stand.
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                Optional<BlockAim.Ray> ray = findMiningRay();
                if (ray.isEmpty()) {
                    // This stand no longer has a target it can reach, even through breakable
                    // blocks. If the round still has live targets, reject the stand instead of
                    // replanning the same position every tick; if the round simply ran out of
                    // targets, keep the stand and plan the next batch.
                    boolean hadLiveTarget = currentRound.targets().stream()
                            .anyMatch(pos -> targetStillValid(pos) && baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ()));
                    BlockPos stand = currentRound.stand();
                    if (hadLiveTarget && currentRound.cleanOnly()) {
                        // A clean ray that was available at plan time is now blocked. Do not
                        // permanently reject this stand: the full fallback may still want it.
                        logDirect("Clean ray from planned stand " + stand.toShortString()
                                + " is now blocked; replanning");
                    } else if (hadLiveTarget && rejectedStands.add(stand)) {
                        logDirect("Planned mining stand " + stand.toShortString() + " cannot reach its targets from here; trying another stand");
                    }
                    currentRound = null;
                    travelingToRoundStand = false;
                    continue;
                }
                if (!isSafeToCancel) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                BlockAim.Ray chosen = ray.get();
                BlockPos next = chosen.chain().get(0);
                aimTarget = next;
                Rotation aimRotation = chosen.rotation();
                // Keep the exact angle the plan/chain was built from. Re-aiming at the blocker's
                // centre here could pick a different ray, dig extra blocks, or break the support
                // the stand was planned around. If the smoothed camera is not on it yet, keep
                // turning and only click once the preview ray actually hits the chain head.
                baritone.getLookBehavior().updateTarget(aimRotation, true);
                MovementHelper.switchToBestToolFor(ctx, ctx.world().getBlockState(next));
                if (BlockAim.isAimedAt(ctx, new BlockAim.Aim(next, aimRotation))) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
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
     * Update the render snapshot on the main thread. PathRenderer runs on the render thread, so
     * it must never iterate veinRemaining or the target pool directly.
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
                if (!state.isAir() && filter.has(state)
                        && isTargetEnvironmentAllowed(baritone.bsi, pos, state)) {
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
            for (BlockPos pos : targetPool.localSnapshot()) {
                boolean loaded = baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ());
                BlockState state = loaded ? baritone.bsi.get0(pos) : null;
                if ((blacklist != null && blacklist.contains(pos))
                        || (loaded && (!filter.has(state)
                        || !isTargetEnvironmentAllowed(baritone.bsi, pos, state)))) {
                    targetPool.removeLocal(pos);
                }
            }
        }
        if (Baritone.settings().seedOrePrediction.value == SeedOrePrediction.OFF) {
            targetPool.clearSeed();
        }
        return targetPool.all();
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
        return !state.isAir() && filter.has(state)
                && isTargetEnvironmentAllowed(baritone.bsi, pos, state);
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
        Set<BlockPos> best = MineClusters.nearestCluster(targets, ctx.playerHead(), 256);
        if (best.isEmpty()) {
            return;
        }
        veinRemaining.clear();
        veinRemaining.addAll(best);
        roundMined.clear();
        currentRound = null;
        travelingToRoundStand = false;
        rejectedStands.clear();
        fallbackUntilTick = 0;
        aimTarget = null;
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
     * Choose the next round. In survival, first try a round whose rays never clear a non-target
     * block; if none can reach any target (for example a target enclosed on all six sides), fall
     * back to the full comparison. Within either pass every stand, including the current one, is
     * evaluated the same way: the current stand is simply the candidate with a zero walk cost, so
     * "look up and mine" and "walk somewhere and mine" compete on the same score.
     * <p>
     * The score is the estimated time to finish the whole set: this round's walk, aim, clear and
     * break time, plus for each target left for later the real cost of the cheapest evaluated
     * alternative (dig it from the current stand, or walk to another stand and aim from there).
     * Every candidate stand pays for a real local route search; the current stand is evaluated
     * directly and never passed to the walk search as a goal, so it cannot poison the route search
     * for the other candidates.
     */
    private PlannedRound planNextRound(Set<BlockPos> targets) {
        if (targets.isEmpty()) {
            return null;
        }
        CalculationContext context = new CalculationContext(baritone);
        double reach = ctx.playerController().getBlockReachDistance();
        BlockPos feet = ctx.playerFeet();
        Rotation currentRotation = ctx.playerRotations();

        // Keep the working set bounded. The remaining targets are planned again after this batch.
        List<BlockPos> sortedTargets = new ArrayList<>(targets);
        sortedTargets.sort(Comparator.comparingDouble(feet::distSqr));
        Set<BlockPos> planTargets = new LinkedHashSet<>();
        for (BlockPos pos : sortedTargets) {
            if (planTargets.size() >= PLAN_MAX_TARGETS) {
                break;
            }
            if (targetStillValid(pos)
                    && baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
                    && MineCost.breakTicks(context, pos, true) < COST_INF) {
                planTargets.add(pos);
            }
        }
        if (planTargets.isEmpty()) {
            return null;
        }

        int availablePlaces = MineCost.availablePlaceBlocks(ctx);
        // Generate stands around every target in this batch. Limiting this to the nearest few
        // targets hid elevated or far targets from the walk search until the near ones were gone.
        List<BlockPos> orderedTargets = new ArrayList<>(planTargets);
        List<BlockPos> stands = candidateStances(orderedTargets, feet, context, reach, availablePlaces, targets);
        stands.remove(feet);
        // Evaluate every candidate stand with an actual local route search. The route search is
        // shared across all candidates and is only a cost calculation; nothing is executed until
        // the winning round is picked.
        Map<BlockPos, MineWalk.Result> walks = stands.isEmpty()
                ? Map.of()
                : MineWalk.findMany(context, feet, stands, targets);
        // In survival, first look for a round whose rays never pass through a non-target block.
        // The round can leave targets behind (they will be handled from the next best stand); it
        // only uses a clearing ray when no clean ray exists anywhere, e.g. a target enclosed on
        // all six sides. Creative keeps the full cost comparison because extra blocks are free.
        if (!MineCost.isCreative(context)) {
            PlannedRound clean = selectRound(planTargets, feet, currentRotation, stands, walks,
                    context, reach, true);
            if (clean != null) {
                return clean;
            }
        }
        return selectRound(planTargets, feet, currentRotation, stands, walks, context, reach, false);
    }

    /**
     * Evaluate the current stand and all candidate stands for one policy and pick the cheapest.
     * {@code cleanOnly} forbids clearing non-target blocks; the caller tries it first and falls
     * back to the full comparison only when no clean round can reach any target.
     */
    private PlannedRound selectRound(Set<BlockPos> planTargets, BlockPos feet, Rotation currentRotation,
                                     List<BlockPos> stands, Map<BlockPos, MineWalk.Result> walks,
                                     CalculationContext context, double reach, boolean cleanOnly) {
        String mode = cleanOnly ? "clean" : "full";
        // Do not build a round around a mid-air position: a jump apex can share the same feet
        // block as a solid stand, and the "stand" would disappear as soon as the player lands.
        List<RoundEvaluation> evaluations = new ArrayList<>();
        RoundEvaluation currentEvaluation = ctx.player().onGround() && !rejectedStands.contains(feet)
                ? evaluateRound(feet, 0, currentRotation, planTargets, context, reach, cleanOnly)
                : null;
        if (currentEvaluation != null) {
            evaluations.add(currentEvaluation);
        }
        for (BlockPos stand : stands) {
            MineWalk.Result walk = walks.get(stand);
            if (walk == null) {
                continue;
            }
            Rotation arrival = new Rotation(walk.arrivalYaw(), currentRotation.getPitch());
            RoundEvaluation evaluation = evaluateRound(stand, walk.ticks(), arrival, planTargets,
                    context, reach, cleanOnly);
            if (evaluation != null) {
                evaluations.add(evaluation);
            }
        }

        // For every target, find the real cost of the cheapest alternative we evaluated: either
        // digging it from the current stand or walking to another stand and aiming from there.
        // A target is only kept in a round when that round actually pays less than the best
        // alternative, so stone/leaves are not dug through just because they are breakable.
        Map<BlockPos, Double> bestAlternative = new HashMap<>();
        for (RoundEvaluation evaluation : evaluations) {
            double walk = evaluation.round().walkTicks();
            for (Map.Entry<BlockPos, Double> entry : evaluation.singleTargetCosts().entrySet()) {
                bestAlternative.merge(entry.getKey(), walk + entry.getValue(), Math::min);
            }
        }

        List<ScoredRound> options = new ArrayList<>();
        PlannedRound current = currentEvaluation == null ? null : currentEvaluation.round();
        PlannedRound best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        double currentScore = Double.POSITIVE_INFINITY;
        for (RoundEvaluation evaluation : evaluations) {
            double score = scoreRound(evaluation.round(), planTargets, bestAlternative, context);
            options.add(new ScoredRound(evaluation.round(), score));
            if (evaluation == currentEvaluation) {
                currentScore = score;
            }
            if (score < bestScore - 1.0e-9) {
                best = evaluation.round();
                bestScore = score;
            }
        }

        // Hysteresis: do not walk for a gain that is within estimation noise. This also keeps the
        // player from oscillating between two nearly equal stands when the look buffer moves.
        PlannedRound chosen;
        if (current != null && !current.targets().isEmpty()
                && currentScore <= bestScore + PLAN_HYSTERESIS) {
            chosen = current;
        } else {
            chosen = best;
        }
        if (chosen == null) {
            return null;
        }
        if (Baritone.settings().chatDebug.value) {
            logDebug("Mine plan: mode=" + mode
                    + " targets=" + planTargets.size()
                    + " stands=" + stands.size()
                    + " routes=" + walks.size()
                    + " current=" + describeRound(current, currentScore)
                    + " chosen=" + describeRound(chosen, chosen == current ? currentScore : bestScore));
            options.sort(Comparator.comparingDouble(ScoredRound::score));
            StringBuilder ranked = new StringBuilder();
            for (int i = 0; i < Math.min(5, options.size()); i++) {
                ScoredRound option = options.get(i);
                if (i > 0) {
                    ranked.append(" | ");
                }
                ranked.append(option.round().stand().toShortString())
                        .append(" targets=").append(option.round().targets().size())
                        .append(" score=").append(String.format(Locale.ROOT, "%.1f", option.score()))
                        .append(" walk=").append(String.format(Locale.ROOT, "%.1f", option.round().walkTicks()))
                        .append(" clear=").append(String.format(Locale.ROOT, "%.1f", option.round().clearTicks()));
            }
            logDebug("Mine options: " + ranked);
        }
        return chosen;
    }

    /**
     * True only when the player is genuinely standing at the round's stand. A feet coordinate that
     * happens to equal the stand while the player is airborne (jump apex, pillaring, falling past
     * the block) is not arrival.
     */
    private boolean arrivedAtRoundStand() {
        if (currentRound == null) {
            return false;
        }
        boolean arrived = arrivedAtStand(
                ctx.playerFeet(),
                currentRound.stand(),
                ctx.player().onGround(),
                travelingToRoundStand,
                baritone.getPathingBehavior().isPathing()
        );
        if (arrived) {
            travelingToRoundStand = false;
        }
        return arrived;
    }

    static boolean arrivedAtStand(BlockPos playerFeet, BlockPos stand, boolean onGround,
                                  boolean travelPending, boolean pathing) {
        if (!stand.equals(playerFeet) || !onGround) {
            return false;
        }
        // If this stand was chosen while the player was already standing there, an unrelated old
        // path may still be active; pausing it is fine. After a real walk, wait for that walk to
        // finish so the player is centered and every movement (including pillar placement) is done.
        return !travelPending || !pathing;
    }

    private static String describeRound(PlannedRound round, double score) {
        if (round == null) {
            return "none";
        }
        return round.stand().toShortString()
                + " score=" + String.format(Locale.ROOT, "%.1f", score)
                + " targets=" + round.targets().size()
                + " walk=" + String.format(Locale.ROOT, "%.1f", round.walkTicks())
                + " turn=" + String.format(Locale.ROOT, "%.1f", round.turnTicks())
                + " mine=" + String.format(Locale.ROOT, "%.1f", round.mineTicks())
                + " clear=" + String.format(Locale.ROOT, "%.1f", round.clearTicks());
    }

    /**
     * Estimate the time to finish {@code targets}: this round's real walk/aim/break time, plus for
     * each target left for later the real cost of the cheapest alternative stand (or digging from
     * the current stand) that we evaluated. No fixed per-target relocation penalty is added: a
     * round that digs through blockers has to pay its actual clear time, and a round that moves
     * has to pay its actual walk time.
     */
    private double scoreRound(PlannedRound round, Set<BlockPos> targets,
                              Map<BlockPos, Double> bestAlternative, CalculationContext context) {
        Set<BlockPos> remaining = new LinkedHashSet<>(targets);
        remaining.removeAll(round.targets());
        double score = round.totalTicks();
        for (BlockPos pos : remaining) {
            Double alternative = bestAlternative.get(pos);
            if (alternative != null) {
                score += alternative;
            } else {
                // No evaluated stand can see this target. It still has to be broken eventually;
                // use its bare break time rather than inventing a relocation cost.
                double breakTicks = MineCost.breakTicks(context, pos, true);
                if (breakTicks < COST_INF) {
                    score += breakTicks;
                }
            }
        }
        return score;
    }

    /**
     * A round from one stand: pick rays through breakable blocks until no more targets are
     * reachable, charging the real aim and break time for each ray. The arrival rotation is the
     * direction the walk ends in (or the current rotation for the current stand), so the target
     * turn only costs the remaining angle; the part of the turn the walk already did is free.
     */
    private RoundEvaluation evaluateRound(BlockPos stand, double walkTicks, Rotation arrival,
                                          Set<BlockPos> targets, CalculationContext context, double reach,
                                          boolean cleanOnly) {
        Set<BlockPos> remaining = new LinkedHashSet<>(targets);
        Rotation rotation = arrival;
        Set<BlockPos> covered = new LinkedHashSet<>();
        Set<BlockPos> broken = new HashSet<>();
        // Never dig out the block the stand is standing on. If that support block is also a live
        // target, it stays out of this round entirely and is left for a later round from another
        // stand: within one round the support can never also be a target. Without this the ray
        // clear list can include it and the miner drops through its own stand, then repillars.
        BlockPos support = stand.below();
        // Ray chains do not depend on the current rotation; only the turn cost does. Compute the
        // local angle candidates once per stand and keep choosing among them as targets are
        // covered, instead of re-tracing every target for every aim step.
        List<BlockAim.Ray> rays = BlockAim.raysThroughSampled(viewAt(stand, arrival), targets, reach,
                pos -> !pos.equals(support)
                        && !(veinRemaining.contains(pos) && !targets.contains(pos))
                        // In a clean round, a non-target block ends the ray instead of being a
                        // possible clearing target. The plan and the live miner then both refuse
                        // to dig extra blocks for this round.
                        && (!cleanOnly || targets.contains(pos))
                        && MineCost.breakTicks(context, pos, targets.contains(pos)) < COST_INF);
        // Cost to break each target on its own from this stand (including the turn and any blocks
        // in front of it). Used as the real "what if we leave this target for later" alternative.
        Map<BlockPos, Double> singleTargetCosts = new HashMap<>();
        for (BlockAim.Ray ray : rays) {
            double running = plannedTurnTicks(arrival, ray.rotation());
            Set<BlockPos> rayTargets = new HashSet<>(ray.targets());
            for (BlockPos pos : ray.chain()) {
                boolean isTarget = targets.contains(pos);
                double breakTicks = MineCost.breakTicks(context, pos, isTarget);
                if (breakTicks >= COST_INF) {
                    break;
                }
                running += breakTicks;
                if (rayTargets.contains(pos)) {
                    singleTargetCosts.merge(pos, running, Math::min);
                }
            }
        }
        double turn = 0;
        double mine = 0;
        double clear = 0;
        for (int i = 0; i < MAX_AIMS_PER_ROUND && !remaining.isEmpty(); i++) {
            RayChoice choice = chooseRay(rays, remaining, rotation, context, broken, null);
            if (choice == null) {
                break;
            }
            turn += choice.turnTicks();
            mine += choice.targetTicks() + choice.clearTicks();
            clear += choice.clearTicks();
            for (BlockPos pos : choice.ray().chain()) {
                broken.add(pos);
            }
            for (BlockPos pos : choice.ray().targets()) {
                if (remaining.remove(pos)) {
                    covered.add(pos);
                }
            }
            rotation = choice.ray().rotation();
        }
        if (covered.isEmpty()) {
            return null;
        }
        return new RoundEvaluation(
                new PlannedRound(stand, Set.copyOf(covered), rotation, walkTicks, turn, mine, clear, cleanOnly),
                singleTargetCosts
        );
    }

    /**
     * Pick the ray with the best overhead per target: turning plus breaking non-target blocks,
     * divided by the number of target blocks it reaches. Clearing a blocker once is charged only
     * once even if later rays pass through it again.
     */
    private RayChoice chooseRay(List<BlockAim.Ray> rays, Set<BlockPos> remaining, Rotation currentRotation,
                                CalculationContext context, Set<BlockPos> broken, BlockPos preferred) {
        RayChoice best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockAim.Ray ray : rays) {
            double turn = plannedTurnTicks(currentRotation, ray.rotation());
            double targetTicks = 0;
            double clearTicks = 0;
            int progress = 0;
            boolean valid = true;
            for (BlockPos pos : ray.chain()) {
                if (broken.contains(pos)) {
                    continue;
                }
                boolean isTarget = remaining.contains(pos);
                double breakTicks = MineCost.breakTicks(context, pos, isTarget);
                if (breakTicks >= COST_INF) {
                    valid = false;
                    break;
                }
                if (isTarget) {
                    progress++;
                    targetTicks += breakTicks;
                } else {
                    clearTicks += breakTicks;
                }
            }
            if (!valid || progress == 0) {
                continue;
            }
            double score = (turn + clearTicks) / progress;
            if (preferred != null && !ray.chain().isEmpty() && ray.chain().get(0).equals(preferred)) {
                // Keep the block already under the crosshair: switching throws away break progress.
                score *= 0.85;
            }
            if (best == null || score < bestScore - 1.0e-9
                    || (Math.abs(score - bestScore) <= 1.0e-9 && progress > best.progress())
                    || (Math.abs(score - bestScore) <= 1.0e-9 && progress == best.progress()
                    && turn < best.turnTicks() - 1.0e-9)) {
                best = new RayChoice(ray, turn, targetTicks, clearTicks, progress);
                bestScore = score;
            }
        }
        return best;
    }

    /**
     * The ray the live miner should aim at this tick. It uses the targets assigned to the current
     * round, filtered against the live world, so a block that disappeared while walking is not
     * aimed at. Newly discovered targets are picked up by the next round.
     */
    private Optional<BlockAim.Ray> findMiningRay() {
        if (currentRound == null) {
            return Optional.empty();
        }
        Set<BlockPos> targets = new LinkedHashSet<>();
        for (BlockPos pos : currentRound.targets()) {
            if (targetStillValid(pos) && baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                targets.add(pos);
            }
        }
        if (targets.isEmpty()) {
            return Optional.empty();
        }
        CalculationContext context = new CalculationContext(baritone);
        double reach = ctx.playerController().getBlockReachDistance();
        Set<BlockPos> protectedSupport = new HashSet<>();
        protectedSupport.add(ctx.playerFeet().below());
        protectedSupport.add(currentRound.stand().below());
        List<BlockAim.Ray> rays = BlockAim.raysThroughSampled(
                new BlockAim.View(ctx.playerHead(), ctx.playerRotations(), ctx.world()),
                targets, reach,
                pos -> !protectedSupport.contains(pos)
                        && !(veinRemaining.contains(pos) && !targets.contains(pos))
                        && (!currentRound.cleanOnly() || targets.contains(pos))
                        && MineCost.breakTicks(context, pos, targets.contains(pos)) < COST_INF);
        RayChoice choice = chooseRay(rays, targets, ctx.playerRotations(), context, Collections.emptySet(), aimTarget);
        return choice == null ? Optional.empty() : Optional.of(choice.ray());
    }

    /**
     * Feet positions that can reach a target and are worth a walk search. This walks outward up to
     * four blocks horizontally and includes stands below a floating target. A stand does not have
     * to be air in advance: the tunnel cost is paid when the walk search carves it.
     * <p>
     * Every generated stand gets a geometric coverage count (how many targets it is within reach
     * of). The highest-coverage stands are always kept, then a round-robin batch of per-target
     * nearest/aim-nearest stands fills the rest. This is what lets a mid-trunk stand that can hit
     * the whole remaining tree compete with the nearest stand that only hits the bottom log.
     * The current stand is omitted here because the planner evaluates it separately.
     */
    private List<BlockPos> candidateStances(Collection<BlockPos> targets, BlockPos from,
                                            CalculationContext context, double reach, int availablePlaces,
                                            Collection<BlockPos> protectedTargets) {
        Set<BlockPos> candidates = new LinkedHashSet<>();
        Map<BlockPos, StandStats> stats = new LinkedHashMap<>();
        Map<BlockPos, Double> accessCache = new HashMap<>();
        List<List<BlockPos>> perTargetStands = new ArrayList<>();
        double eyeHeight = ctx.player().getEyeHeight();
        for (BlockPos target : targets) {
            List<StandCandidate> perTarget = new ArrayList<>();
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    if (dx * dx + dz * dz > 20) {
                        continue;
                    }
                    // Reach is measured from the eye, not the feet: a full block four and a half
                    // blocks away vertically is roughly six feet-levels below the target, and the
                    // same reach also permits stands up to three levels above it.
                    for (int dy = -6; dy <= 3; dy++) {
                        BlockPos feet = target.offset(dx, dy, dz);
                        if (feet.equals(from) || blacklist.contains(feet) || rejectedStands.contains(feet)
                                || !baritone.bsi.worldContainsLoadedChunk(feet.getX(), feet.getZ())) {
                            continue;
                        }
                        Vec3 eye = new Vec3(feet.getX() + 0.5, feet.getY() + eyeHeight, feet.getZ() + 0.5);
                        double aimDistanceSq = BlockAim.eyeToBlockDistanceSq(eye, target);
                        if (aimDistanceSq > reach * reach) {
                            continue;
                        }
                        double accessCost = accessCache.computeIfAbsent(feet,
                                pos -> standAccessCost(pos, context, protectedTargets, availablePlaces));
                        if (Double.isNaN(accessCost)) {
                            continue;
                        }
                        perTarget.add(new StandCandidate(feet, accessCost, aimDistanceSq));
                        stats.computeIfAbsent(feet, StandStats::new).add(accessCost, aimDistanceSq);
                    }
                }
            }
            if (perTarget.isEmpty()) {
                continue;
            }
            // Prefer stands that are already open (no tunnel block, no support placement). Within
            // those, take a mix of the closest stands to the player and the closest stands to the
            // target: the first keeps walking short, the second avoids missing a clear shot because
            // four tunnel-through blocks happened to be nearer to the player. Only when fewer than
            // STANDS_PER_TARGET open stands exist do we fill with tunnels/unsupported stands.
            List<StandCandidate> ready = new ArrayList<>();
            List<StandCandidate> blocked = new ArrayList<>();
            for (StandCandidate candidate : perTarget) {
                (candidate.accessCost() <= 1.0e-9 ? ready : blocked).add(candidate);
            }
            List<BlockPos> chosen = new ArrayList<>();
            addDiverseCandidates(chosen, ready, from);
            if (chosen.size() < STANDS_PER_TARGET) {
                addDiverseCandidates(chosen, blocked, from);
            }
            if (!chosen.isEmpty()) {
                perTargetStands.add(chosen);
            }
        }
        // First keep the stands with the widest geometric coverage (ready stands first on ties),
        // so a stand that can mine several targets at once is never crowded out by four nearby
        // single-target stands.
        List<StandStats> ranked = new ArrayList<>(stats.values());
        ranked.sort(Comparator
                .comparingInt((StandStats stand) -> stand.coverage).reversed()
                .thenComparingDouble(stand -> stand.accessCost)
                .thenComparingDouble(stand -> stand.minAimDistanceSq)
                .thenComparingDouble(stand -> distanceSq(from, stand.pos)));
        for (StandStats stand : ranked) {
            if (candidates.size() >= COVERAGE_STAND_CANDIDATES) {
                break;
            }
            candidates.add(stand.pos);
        }
        // Fill the remaining budget round-robin across targets: nearest-to-player and nearest-to-
        // aim stands for every target, so isolated targets still get local candidates.
        for (int rank = 0; rank < STANDS_PER_TARGET && candidates.size() < MAX_STAND_CANDIDATES; rank++) {
            for (List<BlockPos> perTarget : perTargetStands) {
                if (rank >= perTarget.size()) {
                    continue;
                }
                candidates.add(perTarget.get(rank));
                if (candidates.size() >= MAX_STAND_CANDIDATES) {
                    break;
                }
            }
        }
        List<BlockPos> result = new ArrayList<>(candidates);
        result.sort(Comparator.comparingDouble(pos -> distanceSq(from, pos)));
        return result;
    }

    private static void addDiverseCandidates(List<BlockPos> out, List<StandCandidate> pool, BlockPos from) {
        if (pool.isEmpty() || out.size() >= STANDS_PER_TARGET) {
            return;
        }
        List<StandCandidate> byPlayer = new ArrayList<>(pool);
        byPlayer.sort(Comparator.comparingDouble(candidate -> distanceSq(from, candidate.pos())));
        List<StandCandidate> byAim = new ArrayList<>(pool);
        byAim.sort(Comparator.comparingDouble(StandCandidate::aimDistanceSq));
        int playerIndex = 0;
        int aimIndex = 0;
        boolean takePlayer = true;
        while (out.size() < STANDS_PER_TARGET && (playerIndex < byPlayer.size() || aimIndex < byAim.size())) {
            StandCandidate next;
            if (takePlayer && playerIndex < byPlayer.size()) {
                next = byPlayer.get(playerIndex++);
            } else if (!takePlayer && aimIndex < byAim.size()) {
                next = byAim.get(aimIndex++);
            } else if (playerIndex < byPlayer.size()) {
                next = byPlayer.get(playerIndex++);
            } else {
                next = byAim.get(aimIndex++);
            }
            takePlayer = !takePlayer;
            if (!out.contains(next.pos())) {
                out.add(next.pos());
            }
        }
    }

    /**
     * A candidate stand is only rejected for hard reasons: protected/bedrock cells, a liquid, or
     * the feet/head cells themselves being live targets. Missing air or missing support is a cost
     * (dig or place), not a rejection. The block under the feet MAY be a live target: it becomes
     * the support block for this round, so the round simply excludes it from its targets and
     * leaves it for a later round from a different stand. The returned access cost is only a
     * ranking hint; the real route cost is computed by {@link MineWalk}.
     */
    private double standAccessCost(BlockPos feet, CalculationContext context, Collection<BlockPos> protectedTargets,
                                   int availablePlaces) {
        if (blacklist.contains(feet) || rejectedStands.contains(feet)
                || !baritone.bsi.worldContainsLoadedChunk(feet.getX(), feet.getZ())) {
            return Double.NaN;
        }
        if (protectedTargets.contains(feet) || protectedTargets.contains(feet.above())) {
            return Double.NaN;
        }
        double breakFeet = MineCost.breakTicks(context, feet);
        double breakAbove = MineCost.breakTicks(context, feet.above());
        if (breakFeet >= COST_INF || breakAbove >= COST_INF) {
            return Double.NaN;
        }
        BlockState below = context.bsi.get0(feet.below());
        if (!below.getFluidState().isEmpty()) {
            return Double.NaN;
        }
        if (!below.getCollisionShape(context.world, feet.below()).isEmpty()) {
            return breakFeet + breakAbove;
        }
        return availablePlaces > 0 && below.canBeReplaced() ? breakFeet + breakAbove + 1.0 : Double.NaN;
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

    /**
     * True when every remaining target is unbreakable (protected or missing a harvesting tool).
     * That is the only case the local planner can conclusively give up on; anything else may just
     * be a limit of the small walk search.
     */
    private boolean remainingTargetsUnbreakable() {
        if (!veinActive || veinRemaining.isEmpty()) {
            return false;
        }
        CalculationContext context = new CalculationContext(baritone);
        for (BlockPos pos : veinRemaining) {
            if (!baritone.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                return false;
            }
            if (MineCost.breakTicks(context, pos, true) < COST_INF) {
                return false;
            }
        }
        return true;
    }

    /**
     * Skip the remaining targets after proving no harvesting tool can remove any of them, or after
     * the full pathfinder itself failed. A single path failure was already enough to drop the
     * rest in the old code; this only runs after the local search and pathing both had a chance.
     */
    private void abandonRemainingTargets() {
        if (!veinActive || veinRemaining.isEmpty()) {
            currentRound = null;
            travelingToRoundStand = false;
            return;
        }
        int abandoned = veinRemaining.size();
        boolean minedSomething = !roundMined.isEmpty();
        CalculationContext context = new CalculationContext(baritone);
        int noTool = 0;
        for (BlockPos pos : veinRemaining) {
            if (MineCost.breakTicks(context, pos, true) >= COST_INF) {
                noTool++;
            }
        }
        logDirect("No local plan for " + abandoned + " remaining target block(s)"
                + (noTool > 0 ? " (" + noTool + " lack a harvesting tool or are protected)" : "")
                + "; skipping them");
        blacklist.addAll(veinRemaining);
        targetPool.removeIf(veinRemaining::contains);
        veinRemaining.clear();
        veinActive = false;
        currentRound = null;
        travelingToRoundStand = false;
        rejectedStands.clear();
        updateRenderTargets();
        if (minedSomething) {
            beginCollect(System.currentTimeMillis());
        }
    }

    private boolean isMiningTarget(BlockPos pos) {
        if (blacklist.contains(pos)) {
            return false;
        }
        boolean predicted = Baritone.settings().seedOrePrediction.value != SeedOrePrediction.OFF
                && targetPool.isSeed(pos);
        if (!targetPool.contains(pos)) {
            return false;
        }
        BlockState state = baritone.bsi.get0(pos);
        if (state.isAir()) {
            return false;
        }
        return (filter.has(state) || predicted)
                && isTargetEnvironmentAllowed(baritone.bsi, pos, state);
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
     * <p>
     * There is deliberately no fixed walking timeout: a large vein can leave drops spread over a
     * wide area and walking to them legitimately takes longer than a few seconds. Instead one drop
     * is targeted at a time and its path calculation doubles as the reachability test; a drop whose
     * path fails is added to {@link #unreachableDrops} and skipped, so an item that fell somewhere
     * genuinely unreachable does not stall the rest of the collection.
     *
     * @return a command to pause or collect, or null to carry on mining
     */
    private PathingCommand collectDrops() {
        if (!Baritone.settings().mineScanDroppedItems.value || filter == null) {
            return null;
        }
        // A vein is one job. Collecting its drops halfway through makes the player walk away from
        // the stand it just chose, abandoning the rest of the cluster (and often the stand plan
        // with it). Wait until every target of the vein is gone; onTargetBroken starts the timer
        // when the last one breaks.
        if (veinActive && !veinRemaining.isEmpty()) {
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
        List<BlockPos> drops = realDropsNearby();
        BlockPos target = collectTarget;
        if (target == null || !drops.contains(target)) {
            target = drops.stream()
                    .min(Comparator.comparingDouble(ctx.playerFeet()::distSqr))
                    .orElse(null);
        }
        if (target == null) {
            if (!unreachableDrops.isEmpty()) {
                logDebug("No reachable drops left; skipped " + unreachableDrops.size() + " unreachable drop(s)");
            }
            finishCollect();
            return null;
        }
        collectTarget = target;
        collectingDrops = true;
        // Target one drop at a time: when its path cannot be calculated, calcFailed tells us
        // exactly which drop is unreachable and lets us move on to the next one.
        return new PathingCommand(new GoalBlock(target), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private void finishCollect() {
        collectingDrops = false;
        collectTarget = null;
        unreachableDrops.clear();
        collectQuietUntil = 0;
        settleDeadline = 0;
        roundMined.clear();
    }

    /**
     * True once every matching drop around the player has stayed in the same place for a few
     * ticks, or once the settle deadline has passed.
     */
    private boolean dropsSettled() {
        Map<Integer, Vec3> current = new HashMap<>();
        for (ItemEntity item : roundDropEntities()) {
            current.put(item.getId(), item.position());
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
     * <p>
     * Vertical tolerance is deliberately larger than horizontal: a log or ore high in a tree/cliff
     * drops to the ground many blocks below the block that produced it, and the old ±3 box made
     * those drops invisible to the collection pass.
     */
    private boolean fromThisRound(BlockPos pos) {
        for (BlockPos mined : roundMined) {
            if (Math.abs(pos.getX() - mined.getX()) <= 4
                    && pos.getY() <= mined.getY() + 3
                    && pos.getY() >= mined.getY() - 16
                    && Math.abs(pos.getZ() - mined.getZ()) <= 4) {
                return true;
            }
        }
        return false;
    }

    private List<BlockPos> realDropsNearby() {
        Set<BlockPos> ret = new LinkedHashSet<>();
        for (ItemEntity item : roundDropEntities()) {
            BlockPos pos = item.blockPosition();
            if (!unreachableDrops.contains(pos)) {
                ret.add(pos);
            }
        }
        return new ArrayList<>(ret);
    }

    /**
     * Every matching item dropped by this vein. There is no 8-block radius: a large tree or ore
     * cluster can leave drops at opposite ends of the cluster, and the old radius silently left
     * them behind (or made the collection finish before the player had walked over them).
     */
    private List<ItemEntity> roundDropEntities() {
        List<ItemEntity> ret = new ArrayList<>();
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (entity instanceof ItemEntity item && filter.has(item.getItem())
                    && fromThisRound(item.blockPosition())) {
                ret.add(item);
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
            currentRound = null;
            travelingToRoundStand = false;
        }
        // Add to the live round rather than replacing it. A target broken out of order (for
        // example a log found by the path executor or a nearby scan before the flood fill saw it)
        // must not make the rest of the current vein disappear.
        roundMined.add(broken);
        veinRemaining.remove(broken);
        veinRemaining.addAll(veinAround(broken));
        veinRemaining.addAll(nearby);
        if (veinRemaining.isEmpty()) {
            veinActive = false;
            currentRound = null;
            travelingToRoundStand = false;
            rejectedStands.clear();
            beginCollect(now);
        }
    }

    /**
     * Flood fill the connected target blocks around a position that just became air. Twenty-six
     * neighbours, like VeinMiner's default, so diagonally touching logs count as one vein.
     */
    private Set<BlockPos> veinAround(BlockPos origin) {
        return MineClusters.flood(origin, 256, 24, pos -> {
            if (blacklist.contains(pos)) {
                return false;
            }
            BlockState state = baritone.bsi.get0(pos);
            return !state.isAir() && filter.has(state)
                    && isTargetEnvironmentAllowed(baritone.bsi, pos, state);
        });
    }

    /**
     * Ask the seed predictor for ores around the player and use them as extra mining targets.
     * AUTO only keeps positions whose actual client block matches the filter; ALWAYS trusts the
     * prediction even if the client sees something else.
     */
    private void refreshSeedTargets() {
        SeedOrePrediction mode = Baritone.settings().seedOrePrediction.value;
        if (mode == SeedOrePrediction.OFF) {
            targetPool.clearSeed();
            return;
        }
        Long seed = SeedCommand.currentSeed();
        BlockOptionalMetaLookup filter = filterFilter();
        if (seed == null || filter == null || !(ctx.world() instanceof net.minecraft.client.multiplayer.ClientLevel level)) {
            targetPool.clearSeed();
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
                    if (baritone.bsi.worldContainsLoadedChunk(ore.pos().getX(), ore.pos().getZ())) {
                        BlockState state = baritone.bsi.get0(ore.pos());
                        if (!isTargetEnvironmentAllowed(baritone.bsi, ore.pos(), state)) {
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
        targetPool.replaceSeed(found.subList(0, Math.min(max, found.size())));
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
                    if (!isTargetEnvironmentAllowed(baritone.bsi, pos, state)) {
                        continue;
                    }
                    found.add(pos);
                    targetPool.addLocal(pos);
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
        collectQuietUntil = now + MIN_SETTLE_MS;
        settleDeadline = now + MAX_SETTLE_MS;
        ignoreCalcFailureUntil = now + 5000L;
        collectingDrops = false;
        collectTarget = null;
        unreachableDrops.clear();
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
                } else if (!targetStillValid(pos)) {
                    // This block can no longer be mined (blacklisted, or replaced by something
                    // else). Do not let it keep the round open forever.
                    left.remove();
                }
            }
            if (!nearby.isEmpty()) {
                veinRemaining.addAll(nearby);
            }
            if (veinRemaining.isEmpty()) {
                veinActive = false;
                currentRound = null;
                travelingToRoundStand = false;
                rejectedStands.clear();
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
        List<BlockPos> locs = collectTargets();
        List<BlockPos> goalLocs = veinActive ? new ArrayList<>(veinRemaining) : locs;
        if (!goalLocs.isEmpty()) {
            CalculationContext context = new CalculationContext(baritone);
            List<BlockPos> allLocs = prune(context, new ArrayList<>(locs), filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, droppedTargets(), targetPool.seedSnapshot());
            List<BlockPos> locs2 = veinActive
                    ? prune(context, new ArrayList<>(goalLocs), filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, droppedTargets(), goalLocs)
                    : allLocs;
            // can't reassign locs, gotta make a new var locs2, because we use it in a lambda right here, and variables you use in a lambda must be effectively final
            Goal goal = new GoalComposite(locs2.stream().map(loc -> coalesce(loc, locs2, context)).toArray(Goal[]::new));
            targetPool.replaceKnown(allLocs);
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
        locs.addAll(targetPool.localSnapshot());
        if (locs.isEmpty() && !Baritone.settings().exploreForBlocks.value) {
            logDirect("No locations for " + filter + " known, cancelling");
            if (Baritone.settings().notificationOnMineFail.value) {
                logNotification("No locations for " + filter + " known, cancelling", true);
            }
            cancel();
            return;
        }
        targetPool.replaceKnown(locs);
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

        boolean saturated = false;
        if (!untracked.isEmpty() || (Baritone.settings().extendCacheOnThreshold.value && locs.size() < max)) {
            IWorldScanner scanner = BaritoneAPI.getProvider().getWorldScanner();
            FasterWorldScanner.ScanResult scan;
            if (scanner instanceof FasterWorldScanner faster) {
                scan = faster.scanChunkRadiusResult(
                        ctx.getBaritone().getPlayerContext(),
                        filter,
                        max,
                        10,
                        32
                ); // maxSearchRadius is NOT sq
            } else {
                List<BlockPos> hits = scanner.scanChunkRadius(
                        ctx.getBaritone().getPlayerContext(),
                        filter,
                        max,
                        10,
                        32
                );
                scan = new FasterWorldScanner.ScanResult(hits, max >= 0 && hits.size() >= max);
            }
            locs.addAll(scan.hits());
            saturated = scan.saturated();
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

        List<BlockPos> targets = prune(ctx, locs, filter, max, blacklist, dropped, Collections.emptyList());
        if (saturated && targets.isEmpty()) {
            // The first max hits were all unusable (protected, out of the Y range, ...). Re-scan
            // sequentially and run eligibility before counting, so the next valid blocks are not
            // permanently hidden behind a saturated prefix.
            IWorldScanner scanner = BaritoneAPI.getProvider().getWorldScanner();
            List<BlockPos> retry;
            if (scanner instanceof FasterWorldScanner faster) {
                retry = faster.scanChunkRadiusMatching(
                        ctx.getBaritone().getPlayerContext(),
                        filter,
                        max,
                        32,
                        pos -> eligible(ctx, pos, blacklist)
                );
            } else {
                retry = scanner.scanChunkRadius(
                        ctx.getBaritone().getPlayerContext(),
                        filter,
                        max,
                        10,
                        32
                );
            }
            locs.addAll(retry);
            targets = prune(ctx, locs, filter, max, blacklist, dropped, Collections.emptyList());
        }
        return targets;
    }

    private boolean addNearby() {
        List<BlockPos> dropped = droppedTargets();
        List<BlockPos> known = new ArrayList<>(targetPool.known());
        known.addAll(dropped);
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
        for (BlockPos knownPos : known) {
            alreadyKnown.add(knownPos.asLong());
        }
        for (int x = playerFeet.getX() - searchDist; x <= playerFeet.getX() + searchDist; x++) {
            for (int y = playerFeet.getY() - searchDist; y <= playerFeet.getY() + searchDist; y++) {
                for (int z = playerFeet.getZ() - searchDist; z <= playerFeet.getZ() + searchDist; z++) {
                    // crucial to only add blocks we can see because otherwise this
                    // is an x-ray and it'll get caught
                    if (filter.has(bsi.get0(x, y, z)) && !alreadyKnown.contains(BlockPos.asLong(x, y, z))) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if ((Baritone.settings().legitMineIncludeDiagonals.value && known.stream().anyMatch(ore -> ore.distSqr(pos) <= 2 /* sq means this is pytha dist <= sqrt(2) */)) || RotationUtils.reachable(ctx, pos, fakedBlockReachDistance).isPresent()) {
                            known.add(pos);
                        }
                    }
                }
            }
        }
        targetPool.replaceKnown(prune(new CalculationContext(baritone), known, filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, dropped, targetPool.seedSnapshot()));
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
        if (!isTargetEnvironmentAllowed(ctx.bsi, pos, state)) {
            return false;
        }
        if (MovementHelper.getMiningDurationTicks(ctx, pos.getX(), pos.getY(), pos.getZ(), state, true) >= COST_INF) {
            return false;
        }
        if (MovementHelper.avoidBreaking(ctx.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
            return false;
        }

        // bedrock above and below makes it implausible, otherwise we're good
        return !(ctx.bsi.get0(pos.above()).getBlock() == Blocks.BEDROCK && ctx.bsi.get0(pos.below()).getBlock() == Blocks.BEDROCK);
    }

    /**
     * Targets that are pressed by a falling block or liquid, and targets Baritone would otherwise
     * refuse to break because of adjacent liquids/unsupported falling blocks, are not usable
     * targets. Filtering them here (scan, local rescan, vein expansion, cached target validation)
     * keeps them out of clusters and plans instead of discovering the problem only when the round
     * fails to find any plan for them. A falling block or liquid directly above a target is enough:
     * breaking the target would drop that material onto the player or flood the hole.
     */
    private static boolean isTargetEnvironmentAllowed(BlockStateInterface bsi, BlockPos pos, BlockState state) {
        if (!state.getFluidState().isEmpty()) {
            return false;
        }
        BlockState above = bsi.get0(pos.above());
        if (!above.getFluidState().isEmpty() || above.getBlock() instanceof FallingBlock) {
            return false;
        }
        return !MovementHelper.avoidBreaking(bsi, pos.getX(), pos.getY(), pos.getZ(), state);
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
        this.collectTarget = null;
        this.unreachableDrops.clear();
        this.veinRemaining.clear();
        this.veinActive = false;
        this.currentRound = null;
        this.travelingToRoundStand = false;
        this.rejectedStands.clear();
        this.fallbackUntilTick = 0;
        this.lastNoPlanLogTick = -200;
        this.renderActiveTargets = List.of();
        this.renderPendingTargets = List.of();
        this.collectingDrops = false;
        this.ignoreCalcFailureUntil = 0;
        this.lastDropPositions.clear();
        this.dropStableTicks = 0;
        this.settleDeadline = 0;
        this.roundMined.clear();
        this.targetPool.clear();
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
