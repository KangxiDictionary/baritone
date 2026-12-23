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

import net.minecraft.tags.ItemTags;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ToolMaterialCostTest {

    @Test
    public void toolMaterialsAreRankedByTheirRepairTag() {
        // The old implementation checked the tool item against the material tags, which contain
        // planks/ingots instead of tools, so every tool compared equal to the empty hand.
        assertEquals(0, ToolSet.materialCost(ItemTags.WOODEN_TOOL_MATERIALS, ""));
        assertEquals(1, ToolSet.materialCost(ItemTags.STONE_TOOL_MATERIALS, ""));
        assertEquals(2, ToolSet.materialCost(ItemTags.COPPER_TOOL_MATERIALS, ""));
        assertEquals(3, ToolSet.materialCost(ItemTags.IRON_TOOL_MATERIALS, ""));
        assertEquals(4, ToolSet.materialCost(ItemTags.GOLD_TOOL_MATERIALS, ""));
        assertEquals(5, ToolSet.materialCost(ItemTags.DIAMOND_TOOL_MATERIALS, ""));
        assertEquals(6, ToolSet.materialCost(ItemTags.NETHERITE_TOOL_MATERIALS, ""));
        // Fallback for tools without a repairable component.
        assertEquals(0, ToolSet.materialCost(null, "wooden_pickaxe"));
        assertEquals(3, ToolSet.materialCost(null, "shears"));
    }
}
