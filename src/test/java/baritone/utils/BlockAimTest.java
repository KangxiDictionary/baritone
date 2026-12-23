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
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BlockAimTest {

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
}
