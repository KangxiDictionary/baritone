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

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * All candidate target positions, regardless of where they came from.
 * <p>
 * The known list is replaced by the asynchronous world rescan, while local and seed targets are
 * maintained incrementally by the client thread. Consumers must always go through {@link #all()}
 * so a rescan can never make a locally discovered target disappear. Sets are concurrent because
 * the rescan thread reads the local set while the main thread mutates it.
 */
final class MineTargetPool {

    private volatile List<BlockPos> known = List.of();
    private final Set<BlockPos> local = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> seed = ConcurrentHashMap.newKeySet();

    List<BlockPos> all() {
        LinkedHashSet<BlockPos> result = new LinkedHashSet<>();
        result.addAll(known);
        result.addAll(local);
        result.addAll(seed);
        return new ArrayList<>(result);
    }

    List<BlockPos> known() {
        return known;
    }

    Set<BlockPos> localSnapshot() {
        return Set.copyOf(local);
    }

    Set<BlockPos> seedSnapshot() {
        return Set.copyOf(seed);
    }

    void replaceKnown(Collection<BlockPos> positions) {
        known = List.copyOf(positions);
    }

    void addKnown(Collection<BlockPos> positions) {
        LinkedHashSet<BlockPos> merged = new LinkedHashSet<>(known);
        merged.addAll(positions);
        known = List.copyOf(merged);
    }

    void addLocal(Collection<BlockPos> positions) {
        local.addAll(positions);
    }

    void addLocal(BlockPos pos) {
        local.add(pos);
    }

    void replaceSeed(Collection<BlockPos> positions) {
        seed.clear();
        seed.addAll(positions);
    }

    void clearLocal() {
        local.clear();
    }

    void clearSeed() {
        seed.clear();
    }

    void removeLocal(BlockPos pos) {
        local.remove(pos);
    }

    boolean contains(BlockPos pos) {
        return known.contains(pos) || local.contains(pos) || seed.contains(pos);
    }

    boolean isSeed(BlockPos pos) {
        return seed.contains(pos);
    }

    void removeIf(Predicate<BlockPos> predicate) {
        if (!known.isEmpty()) {
            List<BlockPos> kept = new ArrayList<>(known.size());
            for (BlockPos pos : known) {
                if (!predicate.test(pos)) {
                    kept.add(pos);
                }
            }
            known = List.copyOf(kept);
        }
        local.removeIf(predicate);
        seed.removeIf(predicate);
    }

    void clear() {
        known = List.of();
        local.clear();
        seed.clear();
    }
}
