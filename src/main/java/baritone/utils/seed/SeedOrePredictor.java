package baritone.utils.seed;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.ScatteredOreFeature;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.data.worldgen.placement.OrePlacements;

import java.util.*;

/**
 * Clean-room reimplementation of the vanilla ore feature placement, seeded by the world seed.
 * It mirrors what the server does per chunk: decoration seed, feature seed, count/rarity/height
 * sampling and the vein shape, then reports where the ore blocks would have been generated.
 */
public final class SeedOrePredictor {

    /** A predicted ore position and the block states the feature may have placed there. */
    public record PredictedOre(BlockPos pos, Set<BlockState> states) {
    }

    private record OreSpec(PlacedFeature feature, ResourceKey<Level> dimension, int index, int step,
                           IntProvider count, HeightProvider height, WorldGenerationContext context,
                           int rarity, float discard, int size, boolean scattered,
                           Set<BlockState> states) {
    }

    private static Map<ResourceKey<Level>, List<OreSpec>> configs = new HashMap<>();
    private static final Map<ResourceKey<Level>, Map<ResourceKey<Biome>, Set<PlacedFeature>>> biomeFeatures = new HashMap<>();
    private static final Map<Long, List<PredictedOre>> chunkCache = new HashMap<>();
    private static long cachedSeed = Long.MIN_VALUE;
    private static ResourceKey<Level> cachedDimension;

    private static final int MAX_PER_CHUNK = 128;

    private SeedOrePredictor() {
    }

    public static void reset() {
        configs.clear();
        biomeFeatures.clear();
        chunkCache.clear();
        cachedSeed = Long.MIN_VALUE;
        cachedDimension = null;
    }

    public static List<PredictedOre> predictChunk(ClientLevel level, ChunkPos pos, long seed) {
        if (level.dimension() != cachedDimension || seed != cachedSeed) {
            chunkCache.clear();
            cachedSeed = seed;
            cachedDimension = level.dimension();
        }
        if (level.getChunkSource().getChunk(pos.x(), pos.z(), net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) == null) {
            return Collections.emptyList();
        }
        long key = pos.pack();
        List<PredictedOre> cached = chunkCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<PredictedOre> found = computeChunk(level, pos, seed);
        chunkCache.put(key, found);
        return found;
    }

    private static List<PredictedOre> computeChunk(ClientLevel level, ChunkPos pos, long seed) {
        List<OreSpec> specs = specs(level);
        if (specs.isEmpty()) {
            return Collections.emptyList();
        }
        LevelChunk chunk = level.getChunk(pos.x(), pos.z());
        if (chunk == null) {
            return Collections.emptyList();
        }
        List<PredictedOre> found = new ArrayList<>();
        WorldgenRandom random = new WorldgenRandom(WorldgenRandom.Algorithm.XOROSHIRO.newInstance(0));
        int chunkX = pos.getMinBlockX();
        int chunkZ = pos.getMinBlockZ();
        long populationSeed = random.setDecorationSeed(seed, chunkX, chunkZ);

        for (OreSpec spec : specs) {
            random.setFeatureSeed(populationSeed, spec.index, spec.step);
            int repeat = spec.count.sample(random);
            for (int i = 0; i < repeat && found.size() < MAX_PER_CHUNK; i++) {
                if (spec.rarity > 1 && random.nextFloat() >= 1.0F / spec.rarity) {
                    continue;
                }
                int x = chunkX + random.nextInt(16);
                int z = chunkZ + random.nextInt(16);
                int y = spec.height.sample(random, spec.context);
                if (y < level.getMinY() || y >= level.getMaxY()) {
                    continue;
                }
                Holder<Biome> biome = chunk.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
                if (!biomesWith(spec, biome)) {
                    continue;
                }
                BlockPos origin = new BlockPos(x, y, z);
                if (spec.scattered) {
                    generateScattered(level, random, origin, spec.size, spec.states, found);
                } else {
                    generateVein(level, random, origin, spec.size, spec.discard, spec.states, found);
                }
            }
        }
        if (found.size() > MAX_PER_CHUNK) {
            return new ArrayList<>(found.subList(0, MAX_PER_CHUNK));
        }
        return found;
    }

    private static boolean biomesWith(OreSpec spec, Holder<Biome> biome) {
        Map<ResourceKey<Biome>, Set<PlacedFeature>> map = biomeFeatures.get(spec.dimension);
        if (map == null) {
            return true;
        }
        ResourceKey<Biome> key = biome.unwrapKey().orElse(null);
        if (key == null) {
            return false;
        }
        return map.getOrDefault(key, Collections.emptySet()).contains(spec.feature);
    }

    private static List<OreSpec> specs(ClientLevel level) {
        List<OreSpec> cached = configs.get(level.dimension());
        if (cached != null) {
            return cached;
        }
        List<OreSpec> specs = buildSpecs(level);
        configs.put(level.dimension(), specs);
        return specs;
    }

    private static List<OreSpec> buildSpecs(ClientLevel level) {
        HolderLookup.Provider registry = VanillaRegistries.createWorldLookup();
        HolderLookup.RegistryLookup<PlacedFeature> features = registry.lookupOrThrow(Registries.PLACED_FEATURE);
        var dimensions = registry.lookupOrThrow(Registries.WORLD_PRESET)
                .getOrThrow(WorldPresets.NORMAL).value().createWorldDimensions().dimensions();
        LevelStem stem = level.dimension() == Level.NETHER ? dimensions.get(LevelStem.NETHER)
                : level.dimension() == Level.END ? dimensions.get(LevelStem.END)
                : dimensions.get(LevelStem.OVERWORLD);
        if (stem == null) {
            return Collections.emptyList();
        }
        ChunkGenerator generator = stem.generator();
        List<Holder<Biome>> biomes = generator.getBiomeSource().possibleBiomes().stream().toList();
        List<FeatureSorter.StepFeatureData> steps = FeatureSorter.buildFeaturesPerStep(
                biomes, biome -> biome.value().getGenerationSettings().features(), true);

        Map<ResourceKey<Biome>, Set<PlacedFeature>> dimensionBiomes = new HashMap<>();
        for (Holder<Biome> biome : biomes) {
            ResourceKey<Biome> key = biome.unwrapKey().orElse(null);
            if (key == null) {
                continue;
            }
            Set<PlacedFeature> set = new HashSet<>();
            biome.value().getGenerationSettings().features().stream()
                    .flatMap(net.minecraft.core.HolderSet::stream)
                    .map(Holder::value)
                    .forEach(set::add);
            dimensionBiomes.put(key, set);
        }
        biomeFeatures.put(level.dimension(), dimensionBiomes);

        List<OreSpec> specs = new ArrayList<>();
        int ores = GenerationStep.Decoration.UNDERGROUND_ORES.ordinal();
        int decoration = GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal();
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_COAL_LOWER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_COAL_UPPER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_IRON_MIDDLE, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_IRON_SMALL, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_IRON_UPPER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_GOLD, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_GOLD_LOWER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_GOLD_EXTRA, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_GOLD_NETHER, decoration);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_GOLD_DELTAS, decoration);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_REDSTONE, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_REDSTONE_LOWER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_DIAMOND, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_DIAMOND_BURIED, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_DIAMOND_LARGE, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_DIAMOND_MEDIUM, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_LAPIS, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_LAPIS_BURIED, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_COPPER, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_COPPER_LARGE, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_EMERALD, ores);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_QUARTZ_NETHER, decoration);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_QUARTZ_DELTAS, decoration);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_ANCIENT_DEBRIS_SMALL, decoration);
        addSpec(specs, features, steps, generator, level, OrePlacements.ORE_ANCIENT_DEBRIS_LARGE, decoration);
        return specs;
    }

    private static void addSpec(List<OreSpec> out, HolderLookup.RegistryLookup<PlacedFeature> features,
                                List<FeatureSorter.StepFeatureData> steps, ChunkGenerator generator,
                                ClientLevel level, ResourceKey<PlacedFeature> key, int step) {
        if (step < 0 || step >= steps.size()) {
            return;
        }
        PlacedFeature feature = features.getOrThrow(key).value();
        int index = steps.get(step).indexMapping().applyAsInt(feature);
        if (index < 0) {
            return;
        }
        Feature value = feature.feature().value();
        if (!(value instanceof AbstractOreFeature oreFeature)) {
            return;
        }
        IntProvider count = ConstantInt.of(1);
        HeightProvider height = null;
        int rarity = 1;
        for (PlacementModifier modifier : feature.placement()) {
            if (modifier instanceof CountPlacement placement) {
                count = placement.count();
            } else if (modifier instanceof HeightRangePlacement placement) {
                height = placement.height();
            } else if (modifier instanceof RarityFilter placement) {
                rarity = placement.chance();
            }
        }
        if (height == null) {
            return;
        }
        Set<BlockState> states = new HashSet<>();
        for (BlockReplacement replacement : oreFeature.targetStates()) {
            states.add(replacement.state());
        }
        if (states.isEmpty()) {
            return;
        }
        WorldGenerationContext context = new WorldGenerationContext(generator,
                LevelHeightAccessor.create(level.getMinY(), level.getHeight()));
        out.add(new OreSpec(feature, level.dimension(), index, step, count, height, context, rarity,
                oreFeature.discardChanceOnAirExposure(), oreFeature.size(),
                value instanceof ScatteredOreFeature, states));
    }

    private static void generateScattered(ClientLevel level, WorldgenRandom random, BlockPos origin,
                                          int size, Set<BlockState> states, List<PredictedOre> out) {
        int count = random.nextInt(size + 1);
        for (int i = 0; i < count && out.size() < MAX_PER_CHUNK; i++) {
            int range = Math.min(i, 7);
            int x = randomCoord(random, range) + origin.getX();
            int y = randomCoord(random, range) + origin.getY();
            int z = randomCoord(random, range) + origin.getZ();
            add(out, new BlockPos(x, y, z), states);
        }
    }

    private static int randomCoord(WorldgenRandom random, int size) {
        return Math.round((random.nextFloat() - random.nextFloat()) * (float) size);
    }

    private static void generateVein(ClientLevel level, WorldgenRandom random, BlockPos origin, int size,
                                     float discard, Set<BlockState> states, List<PredictedOre> out) {
        float angle = random.nextFloat() * (float) Math.PI;
        double half = (double) size / 8.0D;
        int extent = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double x1 = origin.getX() + Math.sin(angle) * half;
        double x2 = origin.getX() - Math.sin(angle) * half;
        double z1 = origin.getZ() + Math.cos(angle) * half;
        double z2 = origin.getZ() - Math.cos(angle) * half;
        double y1 = origin.getY() + random.nextInt(3) - 2;
        double y2 = origin.getY() + random.nextInt(3) - 2;
        int minX = origin.getX() - Mth.ceil(half) - extent;
        int minY = origin.getY() - 2 - extent;
        int minZ = origin.getZ() - Mth.ceil(half) - extent;
        int width = 2 * (Mth.ceil(half) + extent);
        int height = 2 * (2 + extent);

        double[] points = new double[size * 4];
        for (int i = 0; i < size; i++) {
            float t = (float) i / (float) size;
            double x = Mth.lerp(t, x1, x2);
            double y = Mth.lerp(t, y1, y2);
            double z = Mth.lerp(t, z1, z2);
            double radius = random.nextDouble() * (double) size / 16.0D;
            double thickness = ((Math.sin(Math.PI * t) + 1.0D) * radius + 1.0D) / 2.0D;
            points[i * 4] = x;
            points[i * 4 + 1] = y;
            points[i * 4 + 2] = z;
            points[i * 4 + 3] = thickness;
        }
        for (int i = 0; i < size - 1; i++) {
            if (points[i * 4 + 3] <= 0.0D) {
                continue;
            }
            for (int j = i + 1; j < size; j++) {
                if (points[j * 4 + 3] <= 0.0D) {
                    continue;
                }
                double dx = points[i * 4] - points[j * 4];
                double dy = points[i * 4 + 1] - points[j * 4 + 1];
                double dz = points[i * 4 + 2] - points[j * 4 + 2];
                double dr = points[i * 4 + 3] - points[j * 4 + 3];
                if (dr * dr > dx * dx + dy * dy + dz * dz) {
                    if (dr > 0.0D) {
                        points[j * 4 + 3] = -1.0D;
                    } else {
                        points[i * 4 + 3] = -1.0D;
                    }
                }
            }
        }
        BitSet seen = new BitSet(width * height * width);
        for (int i = 0; i < size && out.size() < MAX_PER_CHUNK; i++) {
            double radius = points[i * 4 + 3];
            if (radius < 0.0D) {
                continue;
            }
            double x = points[i * 4];
            double y = points[i * 4 + 1];
            double z = points[i * 4 + 2];
            int fromX = Math.max(Mth.floor(x - radius), minX);
            int fromY = Math.max(Mth.floor(y - radius), minY);
            int fromZ = Math.max(Mth.floor(z - radius), minZ);
            int toX = Math.max(Mth.floor(x + radius), fromX);
            int toY = Math.max(Mth.floor(y + radius), fromY);
            int toZ = Math.max(Mth.floor(z + radius), fromZ);
            for (int bx = fromX; bx <= toX; bx++) {
                double dx = ((double) bx + 0.5D - x) / radius;
                if (dx * dx >= 1.0D) {
                    continue;
                }
                for (int by = fromY; by <= toY; by++) {
                    double dy = ((double) by + 0.5D - y) / radius;
                    if (dx * dx + dy * dy >= 1.0D) {
                        continue;
                    }
                    for (int bz = fromZ; bz <= toZ; bz++) {
                        double dz = ((double) bz + 0.5D - z) / radius;
                        if (dx * dx + dy * dy + dz * dz >= 1.0D) {
                            continue;
                        }
                        int index = bx - minX + (by - minY) * width + (bz - minZ) * width * height;
                        if (index < 0 || index >= seen.size() || seen.get(index)) {
                            continue;
                        }
                        seen.set(index);
                        BlockPos pos = new BlockPos(bx, by, bz);
                        if (pos.getY() < level.getMinY() || pos.getY() >= level.getMaxY()) {
                            continue;
                        }
                        if (discard > 0.0F && discard < 1.0F && random.nextFloat() < discard) {
                            continue;
                        }
                        add(out, pos, states);
                    }
                }
            }
        }
    }

    private static void add(List<PredictedOre> out, BlockPos pos, Set<BlockState> states) {
        if (out.size() < MAX_PER_CHUNK) {
            out.add(new PredictedOre(pos, states));
        }
    }
}
