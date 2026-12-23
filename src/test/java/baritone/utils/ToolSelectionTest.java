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

import baritone.api.utils.ToolSelectionMode;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class ToolSelectionTest {

    private static ToolSet.Candidate candidate(int slot, double speed, boolean harvest, int materialCost, double durabilityCost, boolean silkTouch, boolean mending) {
        return new ToolSet.Candidate(slot, speed, harvest, materialCost, durabilityCost, silkTouch, mending);
    }

    @Test
    public void speedTiePrefersHand() {
        // The old material tags were repair-material tags, so every tool and the hand compared
        // equal and the first hotbar slot won. A pickaxe must not beat the empty hand on leaves.
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 1.0, true, 0, 1.0, false, false), // wooden pickaxe
                candidate(1, 1.0, true, -1, 0.0, false, false) // empty hand
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void speedPicksFasterTool() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 1.0, true, -1, 0.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void durabilityPrefersHandEvenIfSlower() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 1.0, true, -1, 0.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.DURABILITY), false, false, 0));
    }

    @Test
    public void durabilityPrefersCheaperTool() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.DURABILITY), false, false, 0));
    }

    @Test
    public void silkTouchRestrictsCandidates() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, true, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SILK_TOUCH, ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void silkTouchFallsBackWhenNoSilkToolExists() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(0, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SILK_TOUCH, ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void mendingRestrictsCandidates() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, true)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.MENDING, ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void mendingFallsBackWhenNoMendingToolExists() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(0, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.MENDING, ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void restrictionsCombineInOrder() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 8.0, true, 5, 1.0, true, false),
                candidate(1, 2.0, true, 0, 1.0, true, false),
                candidate(2, 12.0, true, 4, 1.0, false, true)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SILK_TOUCH, ToolSelectionMode.DURABILITY), false, false, 0));
    }

    @Test
    public void correctToolFilterBeatsRawSpeed() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 5.0, false, 2, 1.0, false, false),
                candidate(1, 2.0, true, 3, 1.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), false, true, 0));
    }

    @Test
    public void preferSilkTouchBreaksSpeedTie() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 4.0, true, 0, 1.0, false, false),
                candidate(1, 4.0, true, 3, 1.0, true, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), true, false, 0));
        assertEquals(0, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), false, false, 0));
    }

    @Test
    public void currentSlotBreaksRemainingTie() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 2.0, true, 0, 1.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, List.of(ToolSelectionMode.SPEED), false, false, 1));
    }

    @Test
    public void defaultRankingIsSpeed() {
        List<ToolSet.Candidate> candidates = List.of(
                candidate(0, 1.0, true, -1, 0.0, false, false),
                candidate(1, 2.0, true, 0, 1.0, false, false)
        );
        assertEquals(1, ToolSet.selectCandidate(candidates, null, false, false, 0));
    }
}
