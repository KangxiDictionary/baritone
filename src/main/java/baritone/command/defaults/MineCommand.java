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

package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.ForBlockOptionalMeta;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidTypeException;
import baritone.api.utils.BlockOptionalMeta;
import baritone.api.utils.BlockOptionalMetaLookup;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

public class MineCommand extends Command {

    public MineCommand(IBaritone baritone) {
        super(baritone, "mine");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        int quantity = args.getAsOrDefault(Integer.class, 0);
        args.requireMin(1);
        List<BlockOptionalMeta> boms = new ArrayList<>();
        while (args.hasAny()) {
            String selector = args.getString();
            try {
                boms.addAll(BlockOptionalMetaLookup.parse(selector));
            } catch (IllegalArgumentException e) {
                throw new CommandInvalidTypeException(args.consumed(), "a block or block tag", e.getMessage(), e);
            }
        }
        BaritoneAPI.getProvider().getWorldScanner().repack(ctx);
        logDirect(String.format("Mining %s", boms.toString()));
        baritone.getMineProcess().mine(quantity, new BlockOptionalMetaLookup(boms, Baritone.settings().mineDropsConsiderSilkTouch.value));
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        args.getAsOrDefault(Integer.class, 0);
        while (args.has(2)) {
            args.getString();
        }
        if (args.hasAny() && args.peekString().startsWith("#")) {
            String prefix = args.peekString();
            return completeTagSelectors(prefix, BuiltInRegistries.BLOCK.getTags()
                    .map(named -> "#" + named.key().location()));
        }
        return args.tabCompleteDatatype(ForBlockOptionalMeta.INSTANCE);
    }

    /**
     * Complete tag selectors while also offering the namespace itself. Typing {@code #mine}
     * therefore shows {@code #minecraft:} even before the full tag name is known, and typing
     * {@code #minecraft:} shows the matching tags.
     */
    static Stream<String> completeTagSelectors(String prefix, Stream<String> boundTags) {
        String lower = prefix.toLowerCase(Locale.US);
        Set<String> candidates = new LinkedHashSet<>();
        boundTags.forEach(tag -> {
            String normalized = tag.startsWith("#") ? tag : "#" + tag;
            candidates.add(normalized);
            int colon = normalized.indexOf(':');
            if (colon > 0) {
                candidates.add(normalized.substring(0, colon + 1));
            }
        });
        // Some registries only bind tags after a resource reload. The namespace is still known
        // from the block ids themselves, so keep the useful first half of the completion.
        for (Identifier id : BuiltInRegistries.BLOCK.keySet()) {
            candidates.add("#" + id.getNamespace() + ":");
        }
        return candidates.stream()
                .filter(candidate -> matchesPrefix(lower, candidate) && candidate.length() > prefix.length())
                .sorted();
    }

    /**
     * Typing {@code #ores} should offer {@code #minecraft:ores}, while typing the fully qualified
     * form should keep the normal prefix behavior.
     */
    private static boolean matchesPrefix(String lowerPrefix, String candidate) {
        if (candidate.startsWith(lowerPrefix)) {
            return true;
        }
        if (!lowerPrefix.startsWith("#") || lowerPrefix.indexOf(':', 1) >= 0) {
            return false;
        }
        String bare = lowerPrefix.substring(1);
        String body = candidate.startsWith("#") ? candidate.substring(1) : candidate;
        int colon = body.indexOf(':');
        if (colon < 0) {
            return body.startsWith(bare);
        }
        return body.substring(colon + 1).startsWith(bare);
    }

    @Override
    public String getShortDesc() {
        return "Mine some blocks";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "The mine command allows you to tell Baritone to search for and mine individual blocks.",
                "",
                "The specified blocks can be ores, or any other block.",
                "",
                "Blocks can also be selected by vanilla block tag, for example #minecraft:logs.",
                "",
                "Also see the legitMine settings (see #set l legitMine).",
                "",
                "Usage:",
                "> mine <blocks...> - Mine blocks.",
                "> mine <n> <blocks...> - Mine blocks until you have n of their drops.",
                "",
                "Examples:",
                "> mine diamond_ore deepslate_diamond_ore - Mines all diamonds it can find.",
                "> mine #minecraft:logs - Mines every block in the logs tag.",
                "> mine 64 diamond_ore - Mines diamond ore until you have 5 diamonds."
        );
    }
}
