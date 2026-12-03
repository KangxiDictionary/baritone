# 种子矿物预测（seed ore prediction）— 计划

状态：未开始，2026-12-03 晚记录，次日开工。

## 目标

在 Baritone（我们的 26.3 fork，分支 `fix/path-start-settle`）里加入“种子矿物预测”：
有世界种子时，用原版 worldgen 规则推算每个 chunk 的矿物位置，作为 `MineProcess`
的额外目标来源。三档模式放在 setting 里，默认关闭。

## 命令：`#seed`

- `#seed set <seed>`：设置种子（支持纯数字；非数字按 Minecraft 的字符串种子规则处理）。
- `#seed get`：
  - 装了 **SeedcrackerX** 时：开始为 SeedcrackerX 收集数据/查询它已破解的种子。
  - 没装 SeedcrackerX 时：**这个子命令不注册**（不是报错）。tab 补全里也不出现。
- 无参数：显示当前种子（可选，方便调试）。
- 单人可以自动读 integrated server 的种子（`mc.getSingleplayerServer().overworld().getSeed()`），
  不强依赖 SeedcrackerX。

实现位置建议：`src/main/java/baritone/command/defaults/SeedCommand.java`，在
`CommandSystem` 注册；SeedcrackerX 通过 `FabricLoader.isModLoaded("seedcrackerx")`
（或对应 mod id）软检测，命令注册时条件加入 `get`。

## 设置

- `seedOrePrediction`：enum `OFF` / `AUTO` / `ALWAYS`，默认 `OFF`。
  - `OFF`：完全不用预测。
  - `AUTO`：只在有种子、并且预测结果与已加载区块的实测吻合时使用（防自定义 worldgen/矿石混淆）；
    只对已加载/缓存可用的 chunk 生效。
  - `ALWAYS`：完全信任预测（包括未加载 chunk 的预计算位置），风险自负。
- `seedOrePredictionMaxLocations`：最多把多少个预测位置喂给 mine 目标（默认参考
  `mineMaxOreLocationsCount`，比如 512/1024），防止一次塞爆。
- 不需要预测框渲染（不做 Render）。

## 算法（参考 meteor-rejects OreSim）

注意：meteor-rejects 是 GPL-3.0；如果直接移植它的代码，本 fork 需要整体按 GPL-3.0 分发，
且不能进上游 LGPL PR。先按“个人 fork 可用”处理；以后若要上游 PR，必须 clean-room 重写。

参考实现：`meteor-rejects/src/main/java/anticope/rejects/modules/OreSim.java`
（MC 26.3，已验证可用）。

1. 种子来源：`#seed set` / 单人 server seed / SeedcrackerX。
2. 矿石 feature 表（每个维度）：
   - `VanillaRegistries.createWorldLookup()`；
   - `WorldPresets.NORMAL` → `ChunkGenerator` / biome source；
   - `FeatureSorter.buildFeaturesPerStep`；
   - 用 `OrePlacements.ORE_DIAMOND` / `ORE_IRON_MIDDLE` / `ORE_COPPER_LARGE` 等
     `PlacedFeature` 建立 “placed feature → 矿物种类、count、rarity、heightProvider、size、
     discardOnAirChance” 的映射（参考 OreSim 的 `Ore.java`）。
3. 每个 chunk：
   - `WorldgenRandom`（XOROSHIRO）；
   - `populationSeed = random.setDecorationSeed(seed, chunkX << 4, chunkZ << 4)`；
   - 对每个 ore feature：`random.setFeatureSeed(populationSeed, index, step)`；
     `count.sample(random)`、rarity 判定、随机 x/z、`heightProvider.sample`；
   - 用 `chunk.getNoiseBiome(...)` 校验该点生物群系确实有这种矿；
   - 模拟 `OreFeature` / `ScatteredOreFeature` 的矿脉形状
     （OreSim 的 `generateNormal` / `generateVeinPart` / `generateHidden`），
     包括 `discardOnAirChance` 和原版椭圆体算法。
4. 和实际方块对比（AUTO 模式）：
   - `world.getBlockState(pos).canOcclude()` / `isAir()`；
   - 已加载 chunk 中预测是空气 → 丢弃（说明被挖过或预测错）；
   - 预测和实测大面积不符 → 该维度/该世界禁用预测（AUTO 下）。
5. 限制数量：按距离排序，最多取 `seedOrePredictionMaxLocations` 个。

## 接入 Baritone

- 不要在 `MineProcess` 里写死；加一个中立的“外部目标源”接口（common 层，Fabric/Forge 通用），
  由 Fabric 侧的 seed 实现注册。
- `MineProcess` 每 tick / 启动 mine 时拉取预测位置，走现有 `prune`（过滤岩浆、基岩、Y 范围）、
  `blacklist`、不可达逻辑，不绕过这些安全过滤。
- 预测位置只是 `knownOreLocations` 的补充来源，不替换 Baritone 自己的扫描器。
- `#mine` 的 tag 选择器（`#minecraft:logs` 等）已经支持；预测要按当前 `BlockOptionalMetaLookup`
  过滤矿石种类。

## 待确认（明天）

1. `AUTO` 的“吻合”判定要多严格：抽样多少个预测点、允许多少误差？
2. `ALWAYS` 是否真的要把未加载 chunk 的预测位置也加进目标（Baritone 实际只能走已加载/缓存区域）？
3. SeedcrackerX 在 26.3 的 mod id / API 版本（Meteor 用的是
   `com.github.19MisterX98.SeedcrackerX:seedcrackerx-api:2.10.1`）。
4. 许可证：先按 GPL-3.0 fork 自用；上游 PR 另做 clean-room。

## 任务清单

- [ ] `SeedCommand`（`set` / 条件 `get`）
- [ ] `seedOrePrediction` 三档 setting + 数量上限 setting
- [ ] 维度矿石 feature 表（Overworld 优先：煤/铁/铜/金/红石/青金石/钻石/绿宝石；下界/末地其次）
- [ ] `OrePredictor`：per-chunk 模拟 + 空气/实测对比
- [ ] `MineProcess` 外部目标源接入（prune/blacklist 照旧）
- [ ] 单人自动种子；SeedcrackerX 软集成（可选）
- [ ] 构建、安装、游戏内验证
