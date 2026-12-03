package baritone.utils.seed;

import baritone.api.BaritoneAPI;
import baritone.api.utils.SettingsUtil;
import net.minecraft.client.Minecraft;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * Soft bridge to SeedcrackerX. Nothing here is linked at compile time; if the mod is not
 * installed every method is a no-op and the class is never touched by the game.
 */
public final class SeedCrackerBridge {

    private static boolean installed;

    private SeedCrackerBridge() {
    }

    public static boolean available() {
        try {
            Class.forName("kaptainwutax.seedcrackerX.api.SeedCrackerAPI", false,
                    SeedCrackerBridge.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * SeedcrackerX collects API implementations from the "seedcrackerx" entrypoint and calls
     * pushWorldSeed on them once it cracks the seed. Register a proxy at runtime instead of
     * shipping a fabric entrypoint, so Baritone has no hard dependency on it.
     */
    public static void install() {
        if (installed || !available()) {
            return;
        }
        try {
            Class<?> api = Class.forName("kaptainwutax.seedcrackerX.api.SeedCrackerAPI");
            Class<?> seedCracker = Class.forName("kaptainwutax.seedcrackerX.SeedCracker");
            Object proxy = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                    (self, method, args) -> {
                        if (method.getName().equals("pushWorldSeed")
                                && args != null && args.length == 1 && args[0] instanceof Number) {
                            long seed = ((Number) args[0]).longValue();
                            Minecraft.getInstance().execute(() -> {
                                BaritoneAPI.getSettings().worldSeed.value = Long.toString(seed);
                                SettingsUtil.save(BaritoneAPI.getSettings());
                            });
                        }
                        return null;
                    });
            Field entrypoints = seedCracker.getField("entrypoints");
            ((List<Object>) entrypoints.get(null)).add(proxy);
            installed = true;
        } catch (Throwable ignored) {
        }
    }

    /**
     * Ask SeedcrackerX to start collecting world data. It has its own config object; flip its
     * active flag and save it, which is what its "/cracker ON" command does.
     */
    public static boolean enableCollection() {
        try {
            Class<?> config = Class.forName("kaptainwutax.seedcrackerX.config.Config");
            Object instance = config.getMethod("get").invoke(null);
            config.getField("active").setBoolean(instance, true);
            try {
                Method save = config.getMethod("save");
                save.invoke(null);
            } catch (NoSuchMethodException instanceMethod) {
                config.getMethod("save").invoke(instance);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
