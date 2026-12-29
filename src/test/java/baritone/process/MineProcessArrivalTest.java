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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MineProcessArrivalTest {

    private static final BlockPos STAND = new BlockPos(350, 102, -870);

    @Test
    public void jumpApexMatchingStandIsNotArrival() {
        assertFalse(MineProcess.arrivedAtStand(STAND, STAND, false, true, true));
    }

    @Test
    public void airborneAfterPathEndedIsNotArrival() {
        // MovementAscend reports success at the jump apex; the player still has to land.
        assertFalse(MineProcess.arrivedAtStand(STAND, STAND, false, true, false));
    }

    @Test
    public void walkMustFinishBeforeMining() {
        assertFalse(MineProcess.arrivedAtStand(STAND, STAND, true, true, true));
    }

    @Test
    public void groundedAtStandAfterWalkIsArrival() {
        assertTrue(MineProcess.arrivedAtStand(STAND, STAND, true, true, false));
    }

    @Test
    public void currentStandChosenInPlaceDoesNotWaitForOldPath() {
        assertTrue(MineProcess.arrivedAtStand(STAND, STAND, true, false, true));
    }

    @Test
    public void groundedAtMatchingStandWithoutTravelIsArrival() {
        assertTrue(MineProcess.arrivedAtStand(STAND, STAND, true, false, false));
    }

    @Test
    public void standingAtAnotherBlockIsNotArrival() {
        assertFalse(MineProcess.arrivedAtStand(STAND.below(), STAND, true, true, false));
    }
}
