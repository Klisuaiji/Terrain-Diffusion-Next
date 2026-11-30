# Terrain Diffusion Mod [[Modrinth]](https://modrinth.com/mod/terrain-diffusion)

#### UPDATE: The research behind this mod has been accepted to SIGGRAPH 2026, the world's premier graphics conference! That means the research was officially peer reviewed and recognized as a significant contribution to the field. Enjoy the mod!

This is a Minecraft multiplateform mod integrating [Terrain Diffusion](https://github.com/xandergos/terrain-diffusion).

> **本仓库分支：Minecraft 1.21.1 / NeoForge 21.1.265 移植版**
>
> 源码来自 [Klisuaiji/Terrain-Diffusion-Next](https://github.com/Klisuaiji/Terrain-Diffusion-Next)（原为 Minecraft 26.x / Fabric-only），
> 已向下移植到 **Minecraft 1.21.1 + NeoForge 21.1.265 + Java 21**。仅构建 NeoForge 模块（Fabric 模块未包含）。
> 移植细节与 API 对照见 [PORTING.md](PORTING.md)。


## Which version should I use?

There is **one universal jar**. It picks the ONNX Runtime backend on the first launch:

| Your machine | Backend installed automatically |
|---|---|
| Windows with an NVIDIA driver | CUDA (falls back to DirectML / CPU) |
| Windows with any other GPU | DirectML |
| Linux with an NVIDIA driver | CUDA (falls back to CPU) |
| macOS (Intel or Apple Silicon) | CPU package, which uses CoreML |
| Anything else | CPU |

Override it with `runtime.backend=cpu|cuda|dml` in the config file if the automatic choice is wrong.
The runtime is downloaded once (CPU 89 MB / CUDA 551 MB / DirectML 6.7 MB), so the jar itself stays ~350 KB.

## Requirements

- Windows with a GPU OR Linux with an NVIDIA GPU is strongly recommended. CPU inference works but is very slow.
- VRAM (GPU RAM) needed: 1.5GB
- RAM needed: 2.5GB (May need to increase Minecraft's RAM allocation)

One of the following:
- Minecraft **1.21.1** with **NeoForge 21.1.265** (or newer 21.1.x) and **Java 21**

## Usage

1. Download the mod jar and place it in your Minecraft `mods/` folder. Make sure the Minecraft version matches.
2. Launch Minecraft, at least once online: the model files (~2.5GB) come from Hugging Face and the ONNX Runtime natives are fetched from Maven Central (or the repository for the DirectML build) into `mods/terrain-diffusion-next/runtime/`. Both downloads happen only once.
   CUDA users on Linux should also read [CUDA_INSTALL.md](CUDA_INSTALL.md) — the CUDA runtime libraries are downloaded from PyPI automatically, but the NVIDIA driver itself must be installed.
3. Create a world, and select the **Terrain Diffusion** world type. Click **Customize** to set the `World Scale` (see [Per-world settings](#per-world-settings) below).
4. The mod will search for a land spawn point near the world origin automatically. If the area around (0, 0) is entirely ocean, it may take a moment to find land.
5. Use `/td-preload <radius>` if you want to generate a radius of chunks around you before exploring.

> This build no longer ships the browser based terrain explorer (`/td-explore`); only the world generation mod itself is included.

## Configuration

Edit `config/terrain-diffusion-mc.properties` (created automatically on first launch):

```
# Terrain Diffusion MC configuration

# Inference device: "cpu", "gpu", or "auto" (try GPU first then fall back to CPU).
# The universal jar installs CUDA / DirectML / CPU at first launch as appropriate, and
# "gpu" uses whichever provider that runtime actually offers.
inference.device=gpu

# Offload inactive models from VRAM between pipeline stages.
# Keeps peak VRAM to ~1.5-2 GB. Set to false if you have ~2.5+ GB free for slightly
# faster generation.
inference.offload_models=true

# Validate SHA-256 for pre-existing files in .minecraft/terrain-diffusion-models.
# Set to false if you want to provide custom models/config files without hash checks.
validate_model=true

# ONNX Runtime native libraries are downloaded on first launch (not bundled in the jar).
# Backend: "auto" (CUDA if an NVIDIA driver is present, DirectML on Windows, CPU otherwise),
# or "cpu" / "cuda" / "dml" to force one.
runtime.backend=auto
# Extra Maven mirrors tried before Maven Central, comma separated base URLs.
runtime.maven_mirrors=
# Optional override for the DirectML runtime archive URL.
runtime.dml_url=

# Spawn search: coarse-pixel region sizes for finding a land spawn near (0, 0).
# Starts at initial_size x initial_size and expands by 8 each step up to max_size x max_size.
# Each coarse pixel covers a large area (hundreds of blocks), so 16–128 is typically sufficient.
spawn_search.initial_size=16
spawn_search.max_size=128
```

### Per-world settings

For Terrain Diffusion worlds, click **Customize** in world creation and set:

- `World Scale` (integer `1..6`)

This value is saved with the world save and affects:

- how many real-world meters each block represents (`scale=1` => `30m/block`, `scale=2` => `15m/block`, etc.)
- world max height for newly created worlds (assumes tallest point is 10000 real-world meters)
- 2 is recommended for a good balance of scale and playability. Use 1 for smaller, more compressed worlds.
- Lower values put more stress on the GPU (Terrain Diffusion runs more often), while higher values put more stress on the CPU (larger world height). Most modern GPUs will be bottlenecked by the CPU around scale 2 or 3.

## Common Issues

**A dynamic link library (DLL) initialization routine failed**

This can happen for some older Java versions. Please update to the most recent version of Java 21 or higher. The [latest Microsoft OpenJDK 21](https://learn.microsoft.com/en-us/java/openjdk/download) version is known to work.

**LoadLibrary failed with error 126** *(CUDA build only)*

This is typically due to an improper CUDA or cuDNN installation. See [CUDA_INSTALL.md](CUDA_INSTALL.md) for troubleshooting steps.

**java.lang.IllegalStateException: Failed to load terrain-diffusion models**

This typically indicates an "out of memory" error (the logs should show this as well).
Terrain Diffusion's models take up about 2.5GB of RAM, so make sure to allocate enough RAM to account for this.

**If your issue is still not resolved, please [raise it here](https://github.com/xandergos/terrain-diffusion-mc/issues/new).**

## Building from Source

An internet connection is required during the build to fetch the pinned model manifest metadata from Hugging Face.

There is a single build variant; the DirectML runtime used by Windows is downloaded at play time, so `libs/onnxruntime-dml.jar` is only needed if you want to re-host that archive yourself.

### Build task layout

| What you want | Command |
|---------------|---------|
| NeoForge jar | `./gradlew build` or `./gradlew buildNeoForge` |
| Build + copy into `build/release/neoforge/` | `./gradlew collectReleaseJars` |

Final jar:

```
neoforge/build/libs/NeoForge-terrain-diffusion-next-<version>+1.21.1.jar
```

### Building onnxruntime with DirectML

**Requirements**

- [Windows 10 SDK (10.0.17134.0)](https://developer.microsoft.com/en-us/windows/downloads/sdk-archive/index-legacy) — for Windows 10 version 1803 or newer
- Visual Studio 2017 toolchain — install *Desktop development with C++* from the VS Installer
- Visual Studio 2022 toolchain — same as above
- Python 3.10+: [https://python.org/](https://python.org/)
- CMake 3.28 or higher

Keep both VS toolchains up to date. Full details at the [ONNX Runtime build docs](https://onnxruntime.ai/docs/build/inferencing.html) and the [DirectML EP requirements](https://onnxruntime.ai/docs/execution-providers/DirectML-ExecutionProvider.html#build).

**Steps**

Run all commands from the **Developer Command Prompt for VS 2022**.

```
git clone --recursive https://github.com/Microsoft/onnxruntime.git
cd onnxruntime
.\build.bat --config RelWithDebInfo --build_shared_lib --parallel --compile_no_warning_as_error --skip_submodule_sync --use_dml --build_java --build
```

The built jar appears in `java/build/`. Rename it to `onnxruntime-dml.jar` and place it in `libs/` in this repository.

## Note For Mod Developers

While modifying the AI terrain itself is quite complex, the integration with Minecraft biomes is extremely simple. The model outputs elevation + 4 climate variables, and this is converted to Minecraft biomes with hand-written rules. This is the most immediate way to improve the quality of the terrain and is relatively easy, but takes time to get realistic. The entire biome classifier is [only 250 lines](https://github.com/xandergos/terrain-diffusion-mc/blob/master/src/main/java/com/github/xandergos/terraindiffusionmc/pipeline/BiomeClassifier.java).

The terrain diversity far outpaces the biome diversity and there's a real opportunity to close that gap. I'm hoping someone goes crazy with it.
