# 1.21.1 / NeoForge 21.1.265 移植说明

本目录是把 **Terrain Diffusion Next 3.0.2-alpha**（原仓库 Minecraft 26.1/26.2/26.3 + Fabric-only）向下移植到
**Minecraft 1.21.1 + NeoForge 21.1.265 + Java 21** 的工程。

## 1. 工程结构

原 26.x 工程是单模块、Fabric Loom、Java 25、未混淆（unobfuscated）构建。移植后改为多加载器骨架的
**单加载器（NeoForge）** 构建：

```
buildSrc/               多加载器 Gradle 约定（common / loader 两套脚本）
common/                 加载器中立的代码（原 src/main + src/client）
neoforge/               NeoForge 入口、mods.toml、mixin 包装
gradle.properties       minecraft_version=1.21.1, neoforge_version=21.1.265, java_version=21
```

- 构建插件：`fabric-loom` → `net.neoforged.moddev` 2.0.123
- 映射：26.x 官服未混淆 → 1.21.1 Mojang 官方映射 + Parchment `1.21 / 2024.11.10`
- Fabric 模块未包含（原仓库本来就是 Fabric-only，本次交付目标是 NeoForge）

## 2. 源码 API 对照

| 26.x（Next 原代码） | 1.21.1 移植后 |
|---|---|
| `net.fabricmc.api.ModInitializer` + `ServerLifecycleEvents` / `ServerLevelEvents` / `CommandRegistrationCallback` | `@Mod` 构造器 + `RegisterEvent`、`ServerStartingEvent`、`LevelEvent.Load`、`ServerStoppingEvent`、`RegisterCommandsEvent` |
| `Registry.register(BuiltInRegistries.BIOME_SOURCE/DENSITY_FUNCTION_TYPE, …)` | `RegisterEvent#register(Registries.BIOME_SOURCE / Registries.DENSITY_FUNCTION_TYPE, helper::register)`（经 `TerrainDiffusionLifecycle` 统一注册） |
| `FabricLoader.getInstance().getGameDir()/getConfigDir()` | `PlatformPaths.gameDir()/configDir()`（由 NeoForge 入口用 `FMLPaths` 注入） |
| `net.minecraft.resources.Identifier` | `net.minecraft.resources.ResourceLocation` |
| `DensityFunction#range()` + `net.minecraft.util.Interval`（26.3）；`minValue()/maxValue()`（26.1/26.2） | 统一使用 1.21.1 的 `minValue()/maxValue()` + `KeyDispatchDataCodec`；原「抽象基类 + mc_legacy/mc_263 两个子类」合并为单一 `TerrainDiffusionDensityFunction`（保留 `caves` 可选字段） |
| `BiomeSource` 无必须覆写方法 | 补回 1.21.1 抽象方法 `findClosestBiome3d`、`findBiomeHorizontal`（返回 `null`，与上游 2.x 一致） |
| `SavedDataType<T>`（26.x）+ `computeIfAbsent(type)` | `SavedData.Factory<T>`（createDefault / fromNbt / DataFixTypes=null）+ `computeIfAbsent(factory, "terrain_diffusion_world_settings")` |
| `MinecraftServer#setInitialSpawn(ServerLevel, ServerLevelData, boolean, boolean, LevelLoadListener)`、`LevelData.RespawnData` | 1.21.1 的 `setInitialSpawn(ServerLevel, ServerLevelData, boolean, boolean)` + `levelData.setSpawn(BlockPos, 0f)` |
| `ChunkLoadCounter#pendingChunks` mixin（跳过启动预生成） | 该 26.x 类在 1.21.1 不存在；改为对 `MinecraftServer#prepareLevels` 里的 `ServerChunkCache#getTickingGenerated` 做 `@Redirect`，跳过等待循环，其余步骤（强制区块、listener.stop、mob spawn flag）照常执行 |
| `Biome#getPrecipitationAt(BlockPos, int seaLevel)`（26.x） | `Biome#getPrecipitationAt(BlockPos)`（1.21.1 单参数） |
| 客户端 `WorldCreationUiState#getPresetEditor`（26.1 起） | 1.21.1 的 `CreateWorldScreen$WorldTab`：注入 `customizeTypeButton` 与 `openPresetEditor` |
| `Minecraft#setScreenAndShow`（26.x） | `Minecraft#setScreen` |
| `Registry#get(ResourceLocation)`（26.x） | `HolderGetter<DimensionType>#get(ResourceKey)` |

## 3. 资源 / 数据包

上游 1.21.1 分支的 `dimension_type`、`scale_*`、部分 `biome` JSON 其实是 26.x 结构（`attributes`、`timelines`、
`effects` 对象、`height 800`、firefly bush 等），在 1.21.1 上会被注册表解析拒绝。本次全部按 1.21.1 结构重建：

- `dimension_type/terrain_diffusion.json` 与 `terrain_diffusion_scale_1..6.json`
  = 1.21.1 原版 `overworld` 维度类型（`effects: "minecraft:overworld"`、无 `attributes/timelines/features/spawners`）
  + 高度 464 / 800 / 1136 / 1472 / 1808 / 2032（对应 World Scale 1..6）
- `noise_settings/terrain_diffusion.json`
  = Next 版（含水层、矿脉 `vein_toggle/ridged/gap`、地表规则、生物群系判定）+ 补回 1.21.1 必需的
  `initial_density_without_jaggedness`
- `worldgen/biome/*.json`：`carvers` 从数组改回 `{"air": [...] }` 对象，`effects` 颜色改回数值，
  新增 `terrain-diffusion-mc:grove`（对应 BiomeSource 的 id 120）
- `placed_feature`：保留 1.21.1 存在的 `minecraft:trees_birch_and_oak`（26.x 的 `trees_birch_and_oak_leaf_litter` 在 1.21.1 不存在）
- 保留 Next 的结构相关数据：`minecraft:strongholds` structure_set 覆盖、`is_taiga/is_overworld/is_forest` 生物群系标签、
  `world_preset/normal` 标签

## 4. 运行时依赖（不再内嵌）

模组 jar 里只保留 **113 KB 的 ONNX Runtime Java 接口**（`libs/onnxruntime-api-1.20.0.jar`，
由官方 `onnxruntime-1.20.0.jar` 去掉 `ai/onnxruntime/native/**` 生成）。原生库在首次启动时下载：

| 变体 | 首次启动下载 | 体积 | 来源 |
|---|---|---|---|
| cpu | `onnxruntime-1.20.0.jar`（只解包当前平台的原生库） | 89 MB | Maven Central |
| cuda | `onnxruntime_gpu-1.20.0.jar`（解包 `libonnxruntime*.so` / `providers_cuda`） | 551 MB | Maven Central |
| windows | `onnxruntime-dml.jar`（本仓库 `libs/` 的自定义 DirectML 构建） | 6.7 MB | 仓库 raw 地址 |

流程在 `RuntimeNativeManager` 里：下载 → SHA-256 校验 → 只解出当前平台的原生库 →
写到 `mods/terrain-diffusion-next/runtime/native-<variant>-<platform>/` → 设置
`onnxruntime.native.path`，必须在任何 `ai.onnxruntime` 类初始化之前完成（因此挂在
`PipelineModels` 的后台装载线程最前面）。

模型（2.3 GB）原本就是首次启动从 Hugging Face（`xandergos/terrain-diffusion-30m-onnx`）下载，
这次保持不变；CUDA 运行库（cuDNN/cuBLAS 等）继续由 `CudaLibraryManager` 从 PyPI 按需下载。

因此三个变体的 jar 都只有 **约 348 KB**（之前分别是 7 MB / 89 MB / 547 MB）。

可配置项：

```properties
runtime.maven_mirrors=      # 在 Maven Central 之前尝试的镜像，逗号分隔
runtime.dml_url=            # 覆盖 DirectML 运行时包地址（Windows 变体）
```

## 5. 网页探索器已移除

原 Next 自带 `/td-explore` 浏览器地图（`ExplorerServer` + `assets/.../explorer/index.html`），
本分支按“仅保留模组本体”的要求整体删除：包、HTML、命令注册、`explorer.port` 配置项都已去掉。
`/td-preload <radius>` 保留，用来在后台预生成一圈区块。

## 6. 构建与验证

```bash
# 默认（windows/DirectML）
./gradlew :neoforge:build
# CPU（Linux/macOS 或没有可用 GPU）
./gradlew :neoforge:build -PuseCpu=true
# CUDA（Linux + NVIDIA）
./gradlew :neoforge:build -PuseCuda=true
```

验证结果（NeoForge 21.1.265 / MC 1.21.1 / Temurin 21）：

- `:common:compileJava`、`:neoforge:build`（windows、cpu 两个变体）通过，产出可加载 jar
- 专用服务端实跑（`runServer`）：mod 加载正常，mixin 全部应用成功（`MinecraftServerMixin` 等），
  注册表（维度类型、噪声设置、生物群系、世界预设、结构集、标签）解析通过，
  区块生成器（`TerrainDiffusionBiomeSource` + 密度函数路由器）成功构建到 `Preparing level`
- 未能在此环境完成的部分：真实模型推理 / 客户端界面。原因：沙箱只有 4 核、7 GB 内存、无 GPU，
  加载 2.3 GB ONNX 模型会触发 OOM（`onnxruntime-dml.jar` 也只含 Windows natives）。
  在有 GPU 的机器上用 windows 或 cuda 变体即可验证地形生成与「Customize → World Scale」界面。

## 7. 已知差异 / 注意

- 仅 NeoForge；如需 Fabric 1.21.1，可把 `common/` 接到 Fabric 模块（原上游分支的 `fabric/` 可作模板）。
- `tile_size`、`worldgen.skip_initial_chunk_preload`、河流/台地/奇观等配置项沿用 Next 的
  `config/terrain-diffusion-next.properties`。
- 模型下载目录为 `<gameDir>/mods/terrain-diffusion-next`，清单已随 jar 内置（离线构建不再访问 Hugging Face）。
