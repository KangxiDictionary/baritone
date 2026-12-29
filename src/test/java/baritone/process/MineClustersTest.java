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

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MineClustersTest {

    @Test
    public void nearestClusterUsesDiagonalConnectivity() {
        BlockPos near = new BlockPos(0, 0, 0);
        BlockPos nearDiagonal = new BlockPos(1, 1, 1);
        BlockPos far = new BlockPos(20, 0, 0);
        Set<BlockPos> result = MineClusters.nearestCluster(List.of(near, nearDiagonal, far), new Vec3(0, 0, 0), 256);
        assertEquals(Set.of(near, nearDiagonal), result);
    }

    @Test
    public void nearestClusterCapsByDistance() {
        BlockPos a = new BlockPos(0, 0, 0);
        BlockPos b = new BlockPos(1, 0, 0);
        BlockPos c = new BlockPos(2, 0, 0);
        Set<BlockPos> result = MineClusters.nearestCluster(List.of(a, b, c), new Vec3(0, 0, 0), 2);
        assertEquals(2, result.size());
        assertTrue(result.contains(a));
        assertTrue(result.contains(b));
    }

    @Test
    public void floodRespectsRadiusAndLimit() {
        BlockPos origin = new BlockPos(0, 0, 0);
        Set<BlockPos> result = MineClusters.flood(origin, 2, 4, pos -> pos.getX() >= 1);
        assertTrue(result.size() <= 2);
        assertTrue(result.stream().allMatch(pos -> pos.getX() < 5 && pos.getX() > 0));
    }
}
