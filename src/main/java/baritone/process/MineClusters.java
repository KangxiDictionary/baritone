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

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The single definition of a "target cluster": blocks connected through any of the 26
 * neighbours. Both the initial cluster choice and the flood fill after breaking a block use
 * this class, so they cannot disagree on what belongs to a vein.
 */
final class MineClusters {

    private MineClusters() {
    }

    /**
     * Pick the connected component whose nearest block is closest to the eye.
     */
    static Set<BlockPos> nearestCluster(Collection<BlockPos> targets, Vec3 eye, int limit) {
        Set<BlockPos> unvisited = new HashSet<>(targets);
        Set<BlockPos> best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        while (!unvisited.isEmpty()) {
            Set<BlockPos> cluster = new HashSet<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            BlockPos seed = unvisited.iterator().next();
            unvisited.remove(seed);
            queue.add(seed);
            while (!queue.isEmpty()) {
                BlockPos pos = queue.poll();
                cluster.add(pos);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) {
                                continue;
                            }
                            BlockPos neighbour = pos.offset(dx, dy, dz);
                            if (unvisited.remove(neighbour)) {
                                queue.add(neighbour);
                            }
                        }
                    }
                }
            }
            double distance = cluster.stream()
                    .mapToDouble(pos -> eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5))
                    .min()
                    .orElse(Double.POSITIVE_INFINITY);
            if (distance < bestDistance - 1.0e-9) {
                bestDistance = distance;
                best = cluster;
            }
        }
        if (best == null) {
            return Set.of();
        }
        if (best.size() > limit) {
            best = best.stream()
                    .sorted(Comparator.comparingDouble(pos -> eye.distanceToSqr(
                            pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)))
                    .limit(limit)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        return best;
    }

    /**
     * Flood fill from the neighbours of origin, bounded by a cube and a block count.
     * origin itself is not part of the result (it is usually the block that just turned to air).
     */
    static Set<BlockPos> flood(BlockPos origin, int limit, int radius, Predicate<BlockPos> member) {
        Set<BlockPos> found = new HashSet<>();
        Set<BlockPos> seen = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dy != 0 || dz != 0) {
                        queue.add(origin.offset(dx, dy, dz));
                    }
                }
            }
        }
        while (!queue.isEmpty() && found.size() < limit) {
            BlockPos pos = queue.poll();
            if (!seen.add(pos)) {
                continue;
            }
            if (Math.abs(pos.getX() - origin.getX()) > radius
                    || Math.abs(pos.getY() - origin.getY()) > radius
                    || Math.abs(pos.getZ() - origin.getZ()) > radius) {
                continue;
            }
            if (!member.test(pos)) {
                continue;
            }
            found.add(pos);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx != 0 || dy != 0 || dz != 0) {
                            queue.add(pos.offset(dx, dy, dz));
                        }
                    }
                }
            }
        }
        return found;
    }
}
