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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MineWalkHeuristicTest {

    private static final double DEFAULT_JUMP_PENALTY = 2.0;

    @Test
    public void ascendCanCoverHorizontalProgressInOneMove() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double upward = MineWalk.minimumUpStepCost(DEFAULT_JUMP_PENALTY);
        double h = MineWalk.heuristic(
                new BlockPos(0, 0, 0),
                List.of(new BlockPos(1, 1, 0)),
                horizontal,
                upward
        );
        double ascend = MineWalk.ascendStepCost(DEFAULT_JUMP_PENALTY);
        assertTrue("heuristic " + h + " must not exceed one ascend move " + ascend, h <= ascend + 1.0e-9);
        assertEquals(upward, h, 1.0e-9);
    }

    @Test
    public void horizontalUnitsBeyondUpwardMovesAreChargedSeparately() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double upward = MineWalk.minimumUpStepCost(DEFAULT_JUMP_PENALTY);
        double h = MineWalk.heuristic(
                new BlockPos(0, 0, 0),
                List.of(new BlockPos(2, 1, 0)),
                horizontal,
                upward
        );
        double actual = MineWalk.ascendStepCost(DEFAULT_JUMP_PENALTY) + horizontal;
        assertTrue("heuristic " + h + " must not exceed ascend plus one walk " + actual, h <= actual + 1.0e-9);
        assertEquals(upward + horizontal, h, 1.0e-9);
    }

    @Test
    public void fallingTargetsAreNotChargedForVerticalDistance() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double upward = MineWalk.minimumUpStepCost(DEFAULT_JUMP_PENALTY);
        double h = MineWalk.heuristic(
                new BlockPos(0, 10, 0),
                List.of(new BlockPos(2, 0, 0)),
                horizontal,
                upward
        );
        assertEquals(2 * horizontal, h, 1.0e-9);
    }

    @Test
    public void negativeJumpPenaltyCannotMakeHeuristicOverestimate() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double penalty = -5.0;
        double upward = MineWalk.minimumUpStepCost(penalty);
        assertEquals(0.0, upward, 1.0e-9);
        double ascend = MineWalk.ascendStepCost(penalty);
        assertEquals(0.0, ascend, 1.0e-9);
        double h = MineWalk.heuristic(
                new BlockPos(0, 0, 0),
                List.of(new BlockPos(1, 1, 0)),
                horizontal,
                upward
        );
        assertTrue("heuristic " + h + " must not exceed clamped ascend cost " + ascend, h <= ascend + 1.0e-9);
    }

    @Test
    public void flatDiagonalTargetsUseTheDiagonalLowerBound() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double upward = MineWalk.minimumUpStepCost(DEFAULT_JUMP_PENALTY);
        double h = MineWalk.heuristic(
                new BlockPos(0, 0, 0),
                List.of(new BlockPos(2, 0, 2)),
                horizontal,
                upward
        );
        assertEquals(2 * Math.sqrt(2) * horizontal, h, 1.0e-9);
    }

    @Test
    public void upwardMovesAlsoCoverOneUnitOnEachHorizontalAxis() {
        double horizontal = MineWalk.horizontalStepCost(true);
        double upward = MineWalk.minimumUpStepCost(DEFAULT_JUMP_PENALTY);
        double h = MineWalk.heuristic(
                new BlockPos(0, 0, 0),
                List.of(new BlockPos(2, 1, 1)),
                horizontal,
                upward
        );
        assertEquals(upward + horizontal, h, 1.0e-9);
    }
}
