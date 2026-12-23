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

package baritone.api.utils;

/**
 * The entries of {@link baritone.api.Settings#toolSelection}.
 * <p>
 * {@link #MENDING} and {@link #SILK_TOUCH} restrict the candidate tools; if no candidate satisfies
 * a restriction, that restriction is skipped and the next entry is used. {@link #SPEED} and
 * {@link #DURABILITY} choose how the remaining candidates are ranked; the first one in the list
 * wins, and {@link #SPEED} is the default when neither is present.
 */
public enum ToolSelectionMode {

    /**
     * Pick the tool that actually breaks the block fastest (the Minecraft Wiki "best tool").
     */
    SPEED,

    /**
     * Pick the cheapest tool that can still harvest the block, preferring the hand and lower tool
     * tiers even if they are slower.
     */
    DURABILITY,

    /**
     * Restrict the candidates to tools with Mending, if any are available.
     */
    MENDING,

    /**
     * Restrict the candidates to tools with Silk Touch, if any are available.
     */
    SILK_TOUCH;

    public boolean isRestriction() {
        return this == MENDING || this == SILK_TOUCH;
    }

    public boolean isSelector() {
        return this == SPEED || this == DURABILITY;
    }
}
