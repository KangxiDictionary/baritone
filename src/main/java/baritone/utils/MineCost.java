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
import baritone.api.utils.IPlayerContext;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * The single place that answers "how much does it cost to remove this block?".
 * <p>
 * Mining time is a function of the block's hardness and the best tool the player has, which is
 * exactly what {@link MovementHelper#getMiningDurationTicks} already computes for the pathfinder.
 * Keeping that formula here (instead of in the process and in the planner separately) means the
 * live miner and the stand planner cannot disagree about whether grass is cheap or expensive.
 */
public final class MineCost {

    /**
     * Vanilla's {@code MultiPlayerGameMode} sets {@code destroyDelay = 5} after a block breaks and
     * refuses to start progress on the next block while that counter runs down. A round that
     * clears several leaves or tunnels through several blocks therefore pays this delay once per
     * block; ignoring it made clearing look much cheaper than walking around and made the round
     * planner happily dig through half a canopy to reach one more log. Creative mode has no
     * tool/hardness cost and is deliberately left on the previous constant handling cost so that
     * aggressive multi-target rounds remain cheap there.
     */
    private static final double DESTROY_DELAY_TICKS = 5.0;

    private MineCost() {}

    /**
     * Ticks needed to break the block at {@code pos} with the current inventory.
     *
     * @param needDrop whether the block has to drop its item. For targets this is true: an ore
     *                 broken without a pickaxe is not progress. For a path or sight-clearing
     *                 block it is false; only the physical removal matters.
     * @return the break time in ticks, or {@link baritone.api.pathing.movement.ActionCosts#COST_INF}
     *         when the block may not be broken at all (protected, world border, unharvestable
     *         target, liquid, ...).
     */
    public static double breakTicks(CalculationContext context, BlockPos pos, boolean needDrop) {
        BlockState state = context.bsi.get0(pos);
        if (state.isAir()) {
            return 0;
        }
        if (!context.allowBreak && !context.allowBreakAnyway.contains(state.getBlock())) {
            return COST_INF;
        }
        if (needDrop && !canHarvest(state, context)) {
            return COST_INF;
        }
        double ticks = MovementHelper.getMiningDurationTicks(context, pos.getX(), pos.getY(), pos.getZ(), state, true);
        if (ticks == 0 && MovementHelper.avoidBreaking(context.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
            // getMiningDurationTicks returns 0 for walk-through blocks before checking the
            // protection lists. A grass-like block can still be on the "do not break" list.
            return COST_INF;
        }
        if (ticks == 0) {
            // Walk-through blocks are not mined at all (neither in survival nor in creative).
            return 0;
        }
        if (ticks >= COST_INF) {
            return COST_INF;
        }
        if (isCreative(context)) {
            // Creative removes any block it is allowed to remove as soon as the attack key is held.
            // Keep the same protection/unbreakable checks as survival, but do not charge tool speed
            // or hardness; only the per-block handling penalty distinguishes clearing one block
            // from clearing another.
            return context.breakBlockAdditionalCost;
        }
        return ticks + DESTROY_DELAY_TICKS;
    }

    /** Convenience overload for clearing blocks that do not need to drop anything. */
    public static double breakTicks(CalculationContext context, BlockPos pos) {
        return breakTicks(context, pos, false);
    }

    /**
     * Whether the player owns a tool that can make this block drop.
     */
    public static boolean canHarvest(BlockState state, CalculationContext context) {
        if (!state.requiresCorrectToolForDrops() || isCreative(context)) {
            return true;
        }
        IPlayerContext ctx = context.baritone.getPlayerContext();
        Player player = ctx.player();
        // The same ToolSet lookup answers what the miner and the pathfinder will actually hold:
        // it accounts for autoTool, assumeExternalAutoTool, toolSelection, itemSaver and
        // preferSilkTouch. Never infer harvestability from "some tool exists in the hotbar".
        int slot = context.toolSet.getBestSlot(
                state,
                Baritone.settings().preferSilkTouch.value,
                false
        );
        ItemStack selected = player.getInventory().getItem(slot);
        return !selected.isEmpty() && selected.isCorrectToolForDrops(state);
    }

    public static boolean isCreative(CalculationContext context) {
        return context.baritone.getPlayerContext().playerController().getGameType().isCreative();
    }

    /**
     * Number of blocks the player can actually place for pillaring or bridging. The pathfinder
     * uses the same acceptable-throwaway list, so this is the real budget and not the whole
     * inventory.
     */
    public static int availablePlaceBlocks(IPlayerContext ctx) {
        if (!Baritone.settings().allowPlace.value) {
            return 0;
        }
        List<Item> acceptable = Baritone.settings().acceptableThrowawayItems.value;
        Player player = ctx.player();
        int count = 0;
        // Match InventoryBehavior.throwaway: hotbar first and offhand, and the rest of the inventory
        // only when allowInventory is on.
        int limit = Baritone.settings().allowInventory.value ? 36 : 9;
        for (int i = 0; i < limit; i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!stack.isEmpty() && acceptable.contains(stack.getItem())) {
                count += stack.getCount();
            }
        }
        ItemStack offhand = player.getOffhandItem();
        if (!offhand.isEmpty() && acceptable.contains(offhand.getItem())) {
            count += offhand.getCount();
        }
        return count;
    }
}
