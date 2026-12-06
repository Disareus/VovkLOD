# VovkLOD

High-performance client-side 3D voxel Level-of-Detail (LoD) mod for Minecraft 1.21.1 (NeoForge + Sodium).

## Features
- **3D Voxel LoD Meshing**: 6-face binary greedy meshing with smooth 3D AO, 16-byte `uvec4` quad pulling (4 bytes/vertex, zero IBO), alpha-cutout crossed flora, translucent water pass, and cross-chunk distant merging.
- **GPU-Driven Rendering**: GL 4.3+ Multi-Draw Arrays Indirect (with GL 3.3 TBO fallback), CPU directional backface culling, conservative 128-bin Horizon Occlusion Culling, and hardware Early-Z depth reprojection.
- **Multi-Dimension & Multiplayer Support**: Full Overworld, Nether, End, and custom dimension LoD rendering & caching in both singleplayer and remote multiplayer (visited-chunk client-side cache isolated per server and dimension).
- **Low-Memory Storage**: Bit-packed paletted voxel sections and LZ4-compressed `.vlod` region files with incremental patching and quota pruning.
- **Background Preloader**: Multi-threaded off-server terrain/biome/SurfaceRules synthesis (`OFF` / `LOW` / `MEDIUM` / `HIGH` / `EXTREME`) with MSPT throttling and world-load horizon prewarming.
- **Compatibility**: Built for Sodium 0.6–0.8 with optional Iris shaderpack compatibility (shader sky reflection, ACES tonemapping, extended shader far fog).

## Requirements
- Java 21
- Minecraft 1.21.1 / NeoForge (`21.1.72+`)
- Sodium `0.6.0` – `0.8.x`

## Build
```bash
./gradlew build
```
