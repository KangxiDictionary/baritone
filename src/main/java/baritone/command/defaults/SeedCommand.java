package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.utils.SettingsUtil;
import baritone.utils.seed.SeedCrackerBridge;
import net.minecraft.client.Minecraft;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

public class SeedCommand extends Command {

    static {
        SeedCrackerBridge.install();
    }

    public SeedCommand(IBaritone baritone) {
        super(baritone, "seed");
    }

    /**
     * The seed used for ore prediction: the value from the seed setting, or the integrated
     * server's seed in singleplayer. Null when neither is available.
     */
    public static Long currentSeed() {
        String raw = Baritone.settings().worldSeed.value;
        if (raw != null && !raw.isBlank()) {
            return parseSeed(raw);
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.hasSingleplayerServer() && mc.getSingleplayerServer() != null) {
            return mc.getSingleplayerServer().overworld().getSeed();
        }
        return null;
    }

    public static long parseSeed(String raw) {
        String trimmed = raw.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            // vanilla treats non-numeric seeds as their string hash
            return trimmed.hashCode();
        }
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            Long seed = currentSeed();
            logDirect(seed == null ? "No seed known. Use 'seed set <seed>'." : "Seed: " + seed);
            return;
        }
        String sub = args.getString().toLowerCase(Locale.US);
        if (sub.equals("set")) {
            args.requireMin(1);
            String raw = args.getString();
            long seed = parseSeed(raw);
            Baritone.settings().worldSeed.value = raw.trim();
            SettingsUtil.save(Baritone.settings());
            logDirect("Seed set to " + seed);
            return;
        }
        if (sub.equals("get")) {
            if (!SeedCrackerBridge.available()) {
                logDirect("Usage: seed set <seed>" + (SeedCrackerBridge.available() ? " | seed get" : ""));
                return;
            }
            boolean started = SeedCrackerBridge.enableCollection();
            Long seed = currentSeed();
            logDirect(started
                    ? "SeedcrackerX is now collecting data." + (seed == null ? "" : " Known seed: " + seed)
                    : "SeedcrackerX is installed but could not be started; start it with its own command.");
            return;
        }
        logDirect("Usage: seed set <seed>" + (SeedCrackerBridge.available() ? " | seed get" : ""));
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            return Stream.empty();
        }
        if (args.hasExactlyOne()) {
            String arg = args.getString();
            if (arg.equalsIgnoreCase("set") || (arg.equalsIgnoreCase("get") && SeedCrackerBridge.available())) {
                return Stream.empty();
            }
            return new TabCompleteHelper()
                    .append("set")
                    .append(SeedCrackerBridge.available() ? new String[]{"get"} : new String[0])
                    .filterPrefix(arg)
                    .sortAlphabetically()
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Set or get the world seed used for ore prediction";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Stores the world seed used by seed-based ore prediction, or asks SeedcrackerX",
                "for it when that mod is installed.",
                "",
                "Usage:",
                "> seed set <seed> - Store a seed (numeric or text, text is hashed like vanilla).",
                "> seed get - Ask SeedcrackerX to start collecting data (only when installed)."
        );
    }
}
