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
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MineTargetPoolTest {

    @Test
    public void replacingKnownScanDoesNotDiscardLocalOrSeedTargets() {
        BlockPos known = new BlockPos(0, 0, 0);
        BlockPos local = new BlockPos(1, 0, 0);
        BlockPos seed = new BlockPos(2, 0, 0);
        MineTargetPool pool = new MineTargetPool();
        pool.replaceKnown(List.of(known));
        pool.addLocal(local);
        pool.replaceSeed(List.of(seed));

        pool.replaceKnown(List.of(new BlockPos(0, 1, 0)));

        assertFalse(pool.contains(known));
        assertTrue(pool.contains(local));
        assertTrue(pool.contains(seed));
        assertEquals(Set.copyOf(List.of(local, seed)).size() + 1, pool.all().size());
    }

    @Test
    public void removalAppliesToEverySource() {
        BlockPos a = new BlockPos(0, 0, 0);
        BlockPos b = new BlockPos(1, 0, 0);
        MineTargetPool pool = new MineTargetPool();
        pool.replaceKnown(List.of(a));
        pool.addLocal(Set.of(a, b));
        pool.replaceSeed(List.of(b));

        pool.removeIf(pos -> pos.getX() == 0);
        assertFalse(pool.contains(a));
        assertTrue(pool.contains(b));

        pool.removeIf(pos -> true);
        assertTrue(pool.all().isEmpty());
    }

    @Test
    public void allDeduplicatesAcrossSources() {
        BlockPos pos = new BlockPos(4, 5, 6);
        MineTargetPool pool = new MineTargetPool();
        pool.replaceKnown(List.of(pos));
        pool.addLocal(pos);
        pool.replaceSeed(List.of(pos));
        assertEquals(List.of(pos), pool.all());
    }
}
