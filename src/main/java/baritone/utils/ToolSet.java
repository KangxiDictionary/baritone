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
import baritone.api.utils.ToolSelectionMode;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Repairable;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.enchantment.effects.EnchantmentAttributeEffect;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.ToDoubleFunction;

/**
 * A cached list of the best tools on the hotbar for any block
 *
 * @author Avery, Brady, leijurv
 */
public class ToolSet {

    /**
     * A cache mapping a {@link Block} to how long it will take to break
     * with this toolset, given the optimum tool is used.
     */
    private final Object2DoubleOpenHashMap<BlockState> breakStrengthCache;

    /**
     * My buddy leijurv owned me so we have this to not create a new lambda instance.
     */
    private final ToDoubleFunction<BlockState> backendCalculation;

    private final LocalPlayer player;

    /**
     * Used for evaluating the material cost of a tool.
     * see {@link #getMaterialCost(ItemStack)}
     * Prefer tools with lower material cost (lower index in this list).
     */
    private static final List<TagKey<Item>> materialTagsPriorityList = List.of(
        ItemTags.WOODEN_TOOL_MATERIALS,
        ItemTags.STONE_TOOL_MATERIALS,
        ItemTags.COPPER_TOOL_MATERIALS,
        ItemTags.IRON_TOOL_MATERIALS,
        ItemTags.GOLD_TOOL_MATERIALS,
        ItemTags.DIAMOND_TOOL_MATERIALS,
        ItemTags.NETHERITE_TOOL_MATERIALS
    );

    public ToolSet(LocalPlayer player) {
        breakStrengthCache = new Object2DoubleOpenHashMap<>();
        this.player = player;

        if (Baritone.settings().considerPotionEffects.value) {
            double amplifier = potionAmplifier();
            backendCalculation = b -> amplifier * this.getBestDestructionTime(b);
        } else {
            backendCalculation = this::getBestDestructionTime;
        }
    }

    /**
     * Using the best tool on the hotbar, how fast we can mine this block
     *
     * @param state the blockstate to be mined
     * @return the speed of how fast we'll mine it. 1/(time in ticks)
     */
    public double getStrVsBlock(BlockState state) {
        return breakStrengthCache.computeIfAbsent(state, backendCalculation);
    }

    /**
     * Evaluate the material cost of a possible tool.
     * If all else is equal, we want to prefer the tool with the lowest material cost.
     * i.e. we want to prefer a wooden pickaxe over a stone pickaxe, if all else is equal.
     * @param itemStack a possibly empty ItemStack
     * @return values from 0 up
     */
    static int getMaterialCost(ItemStack itemStack) {
        if (itemStack.isEmpty()) return -1;
        Repairable repairable = itemStack.get(DataComponents.REPAIRABLE);
        TagKey<Item> repairMaterial = repairable == null ? null : repairable.items().unwrapKey().orElse(null);
        Identifier id = BuiltInRegistries.ITEM.getKey(itemStack.getItem());
        return materialCost(repairMaterial, id.getPath());
    }

    static int materialCost(TagKey<Item> repairMaterial, String itemPath) {
        if (repairMaterial != null) {
            int index = materialTagsPriorityList.indexOf(repairMaterial);
            if (index >= 0) return index;
        }
        // Shears and some modded tools do not expose one of the vanilla repair tags.
        String path = itemPath;
        if (path.startsWith("wooden_")) return 0;
        if (path.startsWith("stone_")) return 1;
        if (path.startsWith("copper_")) return 2;
        if (path.startsWith("iron_")) return 3;
        if (path.startsWith("golden_")) return 4;
        if (path.startsWith("diamond_")) return 5;
        if (path.startsWith("netherite_")) return 6;
        if (path.equals("shears")) return 3;
        return materialTagsPriorityList.size();
    }

    private static boolean hasEnchantment(ItemStack stack, ResourceKey<Enchantment> enchantment) {
        ItemEnchantments enchantments = stack.getEnchantments();
        for (Holder<Enchantment> held : enchantments.keySet()) {
            if (held.is(enchantment) && enchantments.getLevel(held) > 0) {
                return true;
            }
        }
        return false;
    }

    private static int getEnchantmentLevel(ItemStack stack, ResourceKey<Enchantment> enchantment) {
        ItemEnchantments enchantments = stack.getEnchantments();
        for (Holder<Enchantment> held : enchantments.keySet()) {
            if (held.is(enchantment)) {
                return enchantments.getLevel(held);
            }
        }
        return 0;
    }

    public boolean hasSilkTouch(ItemStack stack) {
        return hasEnchantment(stack, Enchantments.SILK_TOUCH);
    }

    public boolean hasMending(ItemStack stack) {
        return hasEnchantment(stack, Enchantments.MENDING);
    }

    /**
     * Calculate which tool on the hotbar is best for mining, depending on an override setting,
     * related to auto tool movement cost, it will either return current selected slot, or the best slot.
     *
     * @param b the blockstate to be mined
     * @return An int containing the index in the tools array that worked best
     */

    public int getBestSlot(Block b, boolean preferSilkTouch) {
        return getBestSlot(b.defaultBlockState(), preferSilkTouch, false);
    }

    record Candidate(
            int slot,
            double speed,
            boolean harvest,
            int materialCost,
            double durabilityCost,
            boolean silkTouch,
            boolean mending
    ) {}

    public int getBestSlot(Block b, boolean preferSilkTouch, boolean pathingCalculation) {
        return getBestSlot(b.defaultBlockState(), preferSilkTouch, pathingCalculation);
    }

    /**
     * Whether the game will actually switch to the selected tool. Ray mining and the pathfinder both
     * go through {@link baritone.pathing.movement.MovementHelper#switchToBestToolFor}, which does
     * nothing when autoTool is off or an external mod is assumed to own tool selection. Cost
     * estimation must use the same rule, otherwise a tool that is never selected is credited with
     * its mining speed.
     */
    private static boolean autoSwitchEnabled() {
        return Baritone.settings().autoTool.value && !Baritone.settings().assumeExternalAutoTool.value;
    }

    public int getBestSlot(BlockState blockState, boolean preferSilkTouch, boolean pathingCalculation) {
        if (!autoSwitchEnabled()) {
            return player.getInventory().getSelectedSlot();
        }

        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            ItemStack itemStack = player.getInventory().getItem(i);
            if (!Baritone.settings().useSwordToMine.value && itemStack.is(ItemTags.SWORDS)) {
                continue;
            }
            if (!itemStack.isEmpty() && itemStack.is(ItemTags.SPEARS)) {
                // The Wiki: blocks cannot be broken with spears. Do not let a Mending or silk
                // spear win a restriction and then fail to mine the block.
                continue;
            }
            boolean toolLike = itemStack.isEmpty()
                    || itemStack.get(DataComponents.TOOL) != null
                    || itemStack.getItem() instanceof ShearsItem;
            if (!toolLike && itemStack.getMaxDamage() > 0) {
                // A durable item that is not a mining tool is not an acceptable hand substitute:
                // it would only waste durability. Any non-durable item is hand-equivalent.
                continue;
            }
            if (Baritone.settings().itemSaver.value
                    && itemStack.getDamageValue() + Baritone.settings().itemSaverThreshold.value >= itemStack.getMaxDamage()
                    && itemStack.getMaxDamage() > 1) {
                continue;
            }
            double speed = calculateSpeedVsBlock(itemStack, blockState);
            if (speed < 0) continue;
            boolean harvest = itemStack.isEmpty() || !toolLike
                    ? !blockState.requiresCorrectToolForDrops()
                    : itemStack.isCorrectToolForDrops(blockState);
            Tool tool = itemStack.get(DataComponents.TOOL);
            int damagePerBlock = itemStack.isEmpty() || !toolLike ? 0 : tool == null ? 1 : tool.damagePerBlock();
            int unbreaking = getEnchantmentLevel(itemStack, Enchantments.UNBREAKING);
            double durabilityCost = damagePerBlock / (1.0 + unbreaking);
            candidates.add(new Candidate(
                    i,
                    speed,
                    harvest,
                    itemStack.isEmpty() || !toolLike ? -1 : getMaterialCost(itemStack),
                    durabilityCost,
                    hasSilkTouch(itemStack),
                    hasMending(itemStack)
            ));
        }
        if (candidates.isEmpty()) {
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getItem(i).isEmpty()) return i;
            }
            return player.getInventory().getSelectedSlot();
        }

        int currentSlot = player.getInventory().getSelectedSlot();
        return selectCandidate(
                candidates,
                Baritone.settings().toolSelection.value,
                preferSilkTouch,
                blockState.requiresCorrectToolForDrops(),
                currentSlot
        );
    }

    static int selectCandidate(List<Candidate> candidates, List<ToolSelectionMode> modes, boolean preferSilkTouch, boolean requiresCorrectTool, int currentSlot) {
        // Prefer a tool that can actually harvest the block when one exists. A wrong tool can be
        // faster on paper but loses the drops.
        if (requiresCorrectTool) {
            List<Candidate> harvesters = candidates.stream().filter(Candidate::harvest).toList();
            if (!harvesters.isEmpty()) candidates = new ArrayList<>(harvesters);
        }
        if (modes == null || modes.isEmpty()) modes = List.of(ToolSelectionMode.SPEED);
        for (ToolSelectionMode mode : modes) {
            if (!mode.isRestriction()) continue;
            List<Candidate> restricted = candidates.stream()
                    .filter(candidate -> mode == ToolSelectionMode.SILK_TOUCH ? candidate.silkTouch() : candidate.mending())
                    .filter(candidate -> !requiresCorrectTool || candidate.harvest())
                    .toList();
            // A restriction that cannot be satisfied is skipped explicitly (fallback).
            if (!restricted.isEmpty()) candidates = new ArrayList<>(restricted);
        }

        ToolSelectionMode ranking = modes.stream()
                .filter(ToolSelectionMode::isSelector)
                .findFirst()
                .orElse(ToolSelectionMode.SPEED);
        Comparator<Candidate> comparator = ranking == ToolSelectionMode.DURABILITY
                ? durabilityOrder(preferSilkTouch)
                : speedOrder(preferSilkTouch);
        return candidates.stream()
                .min(comparator
                        .thenComparingInt(candidate -> candidate.slot() == currentSlot ? 0 : 1)
                        .thenComparingInt(Candidate::slot))
                .map(Candidate::slot)
                .orElse(currentSlot);
    }

    private static Comparator<Candidate> speedOrder(boolean preferSilkTouch) {
        Comparator<Candidate> comparator = Comparator.comparingDouble(Candidate::speed).reversed();
        if (preferSilkTouch) {
            comparator = comparator.thenComparingInt(candidate -> candidate.silkTouch() ? 0 : 1);
        }
        return comparator
                .thenComparingInt(Candidate::materialCost)
                .thenComparingDouble(Candidate::durabilityCost);
    }

    private static Comparator<Candidate> durabilityOrder(boolean preferSilkTouch) {
        Comparator<Candidate> comparator = Comparator.comparingInt(Candidate::materialCost)
                .thenComparingDouble(Candidate::durabilityCost)
                .thenComparing(Comparator.comparingDouble(Candidate::speed).reversed());
        if (preferSilkTouch) {
            comparator = comparator.thenComparingInt(candidate -> candidate.silkTouch() ? 0 : 1);
        }
        return comparator;
    }

    /**
     * Calculate how effectively a block can be destroyed
     *
     * @param b the blockstate to be mined
     * @return A double containing the destruction ticks with the best tool
     */
    private double getBestDestructionTime(BlockState state) {
        ItemStack stack = player.getInventory().getItem(
                getBestSlot(state, Baritone.settings().preferSilkTouch.value, true)
        );
        return calculateSpeedVsBlock(stack, state) * avoidanceMultiplier(state);
    }

    private double avoidanceMultiplier(BlockState state) {
        return Baritone.settings().blocksToAvoidBreaking.value.contains(state.getBlock()) ? Baritone.settings().avoidBreakingMultiplier.value : 1;
    }

    /**
     * Calculates how long would it take to mine the specified block given the best tool
     * in this toolset is used. A negative value is returned if the specified block is unbreakable.
     *
     * @param item  the item to mine it with
     * @param state the blockstate to be mined
     * @return how long it would take in ticks
     */
    public static double calculateSpeedVsBlock(ItemStack item, BlockState state) {
        float hardness;
        try {
            hardness = state.getDestroySpeed(null, null);
        } catch (NullPointerException npe) {
            // can't easily determine the hardness so treat it as unbreakable
            return -1;
        }
        if (hardness < 0) {
            return -1;
        }

        float speed = item.getDestroySpeed(state);
        if (speed > 1) {
            final ItemEnchantments itemEnchantments = item.getEnchantments();
            OUTER: for (Holder<Enchantment> enchant : itemEnchantments.keySet()) {
                List<EnchantmentAttributeEffect> effects = enchant.value().getEffects(EnchantmentEffectComponents.ATTRIBUTES);
                for (EnchantmentAttributeEffect e : effects) {
                    if (e.attribute().is(Attributes.MINING_EFFICIENCY.unwrapKey().get())) {
                        speed += e.amount().calculate(itemEnchantments.getLevel(enchant));
                        break OUTER;
                    }
                }
            }
        }

        speed /= hardness;
        if (!state.requiresCorrectToolForDrops() || (!item.isEmpty() && item.isCorrectToolForDrops(state))) {
            return speed / 30;
        } else {
            return speed / 100;
        }
    }

    /**
     * Calculates any modifier to breaking time based on status effects.
     *
     * @return a double to scale block breaking speed.
     */
    private double potionAmplifier() {
        double speed = 1;
        if (player.hasEffect(MobEffects.HASTE)) {
            speed *= 1 + (player.getEffect(MobEffects.HASTE).getAmplifier() + 1) * 0.2;
        }
        if (player.hasEffect(MobEffects.MINING_FATIGUE)) {
            switch (player.getEffect(MobEffects.MINING_FATIGUE).getAmplifier()) {
                case 0:
                    speed *= 0.3;
                    break;
                case 1:
                    speed *= 0.09;
                    break;
                case 2:
                    speed *= 0.0027; // you might think that 0.09*0.3 = 0.027 so that should be next, that would make too much sense. it's 0.0027.
                    break;
                default:
                    speed *= 0.00081;
                    break;
            }
        }
        return speed;
    }
}
