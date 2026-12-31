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

import baritone.api.utils.Rotation;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BlockAimTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void turnCostWrapsYaw() {
        double cost = BlockAim.turnCost(new Rotation(179, 0), new Rotation(-179, 0));
        assertEquals(4.0, cost, 1e-6);
    }

    @Test
    public void turnCostIncludesPitch() {
        assertTrue(BlockAim.turnCost(new Rotation(0, 0), new Rotation(0, 30)) > 0);
        assertEquals(BlockAim.turnCost(new Rotation(0, 0), new Rotation(0, 30)),
                BlockAim.turnCost(new Rotation(0, 0), new Rotation(0, -30)), 1e-6);
    }

    @Test
    public void viewPlanCoversEveryTargetOnOneRay() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos first = new BlockPos(0, 1, 1);
        BlockPos second = new BlockPos(0, 1, 2);
        states.put(first, Blocks.STONE.defaultBlockState());
        states.put(second, Blocks.STONE.defaultBlockState());
        BlockGetter world = new BlockGetter() {
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return getBlockState(pos).getFluidState();
            }

            @Override
            public int getMinY() {
                return -64;
            }

            @Override
            public int getHeight() {
                return 384;
            }
        };
        List<BlockAim.Ray> rays = BlockAim.raysThrough(
                new BlockAim.View(new Vec3(0.5, 1.5, 0.5), new Rotation(0, 0), world),
                List.of(first, second), 6, pos -> true);
        assertTrue(rays.stream().anyMatch(ray -> ray.targets().size() == 2 && ray.targets().get(0).equals(first)));
    }

    private static BlockGetter world(Map<BlockPos, BlockState> states) {
        return new BlockGetter() {
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return getBlockState(pos).getFluidState();
            }

            @Override
            public int getMinY() {
                return -64;
            }

            @Override
            public int getHeight() {
                return 384;
            }
        };
    }

    @Test
    public void rayThroughCollectsBlockerButNotBlocksBehindTarget() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos blocker = new BlockPos(0, 1, 2);
        BlockPos target = new BlockPos(0, 1, 3);
        BlockPos behind = new BlockPos(0, 1, 4);
        states.put(blocker, Blocks.STONE.defaultBlockState());
        states.put(target, Blocks.STONE.defaultBlockState());
        states.put(behind, Blocks.STONE.defaultBlockState());
        List<BlockAim.Ray> rays = BlockAim.raysThrough(
                new BlockAim.View(new Vec3(0.5, 1.5, 0.5), new Rotation(0, 0), world(states)),
                List.of(target), 6, pos -> true);
        assertEquals(1, rays.size());
        assertEquals(List.of(blocker, target), rays.get(0).chain());
        assertEquals(List.of(target), rays.get(0).targets());
    }

    @Test
    public void rayThroughStopsAtUnbreakableBlocker() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos blocker = new BlockPos(0, 1, 2);
        BlockPos target = new BlockPos(0, 1, 3);
        states.put(blocker, Blocks.BEDROCK.defaultBlockState());
        states.put(target, Blocks.STONE.defaultBlockState());
        List<BlockAim.Ray> rays = BlockAim.raysThrough(
                new BlockAim.View(new Vec3(0.5, 1.5, 0.5), new Rotation(0, 0), world(states)),
                List.of(target), 6, pos -> !pos.equals(blocker));
        assertTrue(rays.isEmpty());
    }

    @Test
    public void rayThroughCoversSeveralTargetsOnOneLine() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos first = new BlockPos(0, 1, 2);
        BlockPos second = new BlockPos(0, 1, 3);
        states.put(first, Blocks.STONE.defaultBlockState());
        states.put(second, Blocks.STONE.defaultBlockState());
        List<BlockAim.Ray> rays = BlockAim.raysThrough(
                new BlockAim.View(new Vec3(0.5, 1.5, 0.5), new Rotation(0, 0), world(states)),
                List.of(first, second), 6, pos -> true);
        assertEquals(2, rays.size());
        assertTrue(rays.stream().anyMatch(ray -> ray.targets().size() == 2));
    }

    @Test
    public void sampledRayFindsLowerClearanceAngleThanCentreRay() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos slab = new BlockPos(0, 1, 2);
        BlockPos target = new BlockPos(0, 1, 3);
        states.put(slab, Blocks.OAK_SLAB.defaultBlockState());
        states.put(target, Blocks.STONE.defaultBlockState());
        BlockAim.View view = new BlockAim.View(new Vec3(0.5, 1.2, 0.5), new Rotation(0, 0), world(states));

        List<BlockAim.Ray> centreOnly = BlockAim.raysThrough(view, List.of(target), 6, pos -> true);
        assertTrue(centreOnly.stream().allMatch(ray -> ray.chain().contains(slab)));

        List<BlockAim.Ray> sampled = BlockAim.raysThroughSampled(view, List.of(target), 6, pos -> true);
        assertTrue(sampled.stream().anyMatch(ray -> ray.targets().contains(target) && !ray.chain().contains(slab)));
    }

    @Test
    public void sampledRayFindsAngleWhenCentreRayHitsProtectedSupport() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        BlockPos support = new BlockPos(0, 1, 2);
        BlockPos target = new BlockPos(0, 1, 3);
        states.put(support, Blocks.OAK_SLAB.defaultBlockState());
        states.put(target, Blocks.STONE.defaultBlockState());
        BlockAim.View view = new BlockAim.View(new Vec3(0.5, 1.2, 0.5), new Rotation(0, 0), world(states));
        java.util.function.Predicate<BlockPos> canBreak = pos -> !pos.equals(support);

        // The centre ray runs into the protected support; the old single-ray API loses the target.
        assertTrue(BlockAim.raysThrough(view, List.of(target), 6, canBreak).isEmpty());
        // Sampling the visible face corners finds an angle that clears the support and hits the target.
        List<BlockAim.Ray> sampled = BlockAim.raysThroughSampled(view, List.of(target), 6, canBreak);
        assertTrue(sampled.stream().anyMatch(ray -> ray.targets().contains(target) && !ray.chain().contains(support)));
    }
}
