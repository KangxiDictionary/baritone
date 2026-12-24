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

import baritone.api.utils.accessor.IItemStack;
import com.google.common.collect.ImmutableSet;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;
import java.util.stream.Stream;

public class BlockOptionalMetaLookup {
    private final ImmutableSet<Block> blockSet;
    private final ImmutableSet<BlockState> blockStateSet;
    private final ImmutableSet<Integer> stackHashes;
    private final BlockOptionalMeta[] boms;

    public BlockOptionalMetaLookup(BlockOptionalMeta... boms) {
        this.boms = boms;
        Set<Block> blocks = new HashSet<>();
        Set<BlockState> blockStates = new HashSet<>();
        Set<Integer> stacks = new HashSet<>();
        for (BlockOptionalMeta bom : boms) {
            blocks.add(bom.getBlock());
            blockStates.addAll(bom.getAllBlockStates());
            stacks.addAll(bom.stackHashes());
        }
        this.blockSet = ImmutableSet.copyOf(blocks);
        this.blockStateSet = ImmutableSet.copyOf(blockStates);
        this.stackHashes = ImmutableSet.copyOf(stacks);
    }

    public BlockOptionalMetaLookup(List<BlockOptionalMeta> boms, Boolean considerSilkTouch) {
        this(boms.stream()
                .map(bom -> new BlockOptionalMeta(bom, Boolean.TRUE.equals(considerSilkTouch)))
                .toArray(BlockOptionalMeta[]::new));
    }

    public BlockOptionalMetaLookup(Block... blocks) {
        this(Stream.of(blocks)
                .map(BlockOptionalMeta::new)
                .toArray(BlockOptionalMeta[]::new));

    }

    public BlockOptionalMetaLookup(List<Block> blocks) {
        this(blocks.stream()
                .map(BlockOptionalMeta::new)
                .toArray(BlockOptionalMeta[]::new));
    }

    public BlockOptionalMetaLookup(String... blocks) {
        this(Stream.of(blocks)
                .flatMap(selector -> parse(selector).stream())
                .toArray(BlockOptionalMeta[]::new));
    }

    /**
     * Parse one selector: a block id with optional properties, or a block tag such as
     * {@code #minecraft:logs} which expands to every block in that tag.
     */
    public static List<BlockOptionalMeta> parse(String selector) {
        if (!selector.startsWith("#")) {
            return Collections.singletonList(new BlockOptionalMeta(selector));
        }
        Identifier id = resolveBlockTagId(selector);
        TagKey<Block> tag = TagKey.create(Registries.BLOCK, id);
        List<BlockOptionalMeta> blocks = new ArrayList<>();
        for (Holder<Block> holder : BuiltInRegistries.BLOCK.getTagOrEmpty(tag)) {
            blocks.add(new BlockOptionalMeta(holder.value()));
        }
        if (blocks.isEmpty()) {
            throw new IllegalArgumentException("Unknown or empty block tag: " + selector);
        }
        return blocks;
    }

    /**
     * Resolve a block tag selector. A fully qualified {@code #namespace:path} is used as-is;
     * an unqualified {@code #path} is accepted only when exactly one namespace defines that
     * block tag, which keeps shorthand convenient without making ambiguous selectors guess.
     */
    public static Identifier resolveBlockTagId(String selector) {
        return resolveBlockTagId(selector, BuiltInRegistries.BLOCK.getTags()
                .map(named -> named.key().location()));
    }

    public static Identifier resolveBlockTagId(String selector, Stream<Identifier> availableTags) {
        if (!selector.startsWith("#")) {
            throw new IllegalArgumentException("Not a block tag selector: " + selector);
        }
        String raw = selector.substring(1);
        if (!raw.contains(":")) {
            List<Identifier> matches = availableTags
                    .filter(id -> id.getPath().equals(raw))
                    .distinct()
                    .sorted(Comparator.comparing(Identifier::toString))
                    .toList();
            if (matches.isEmpty()) {
                throw new IllegalArgumentException("Unknown block tag: " + selector);
            }
            if (matches.size() > 1) {
                throw new IllegalArgumentException("Ambiguous block tag: " + selector + " (matches " + matches + ")");
            }
            return matches.get(0);
        }
        return Identifier.parse(raw);
    }

    public boolean has(Block block) {
        return blockSet.contains(block);
    }

    public boolean has(BlockState state) {
        return blockStateSet.contains(state);
    }

    public boolean has(ItemStack stack) {
        int hash = ((IItemStack) (Object) stack).getBaritoneHash();
        hash -= stack.getDamageValue();
        return stackHashes.contains(hash);
    }

    public List<BlockOptionalMeta> blocks() {
        return Arrays.asList(boms);
    }

    @Override
    public String toString() {
        return String.format(
                "BlockOptionalMetaLookup{%s}",
                Arrays.toString(boms)
        );
    }
}
