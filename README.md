# VovkLOD

High-performance client-side 3D voxel Level-of-Detail (LoD) mod for Minecraft 1.21.1 (NeoForge + Sodium).

## Features
- **3D Voxel LoD Meshing**: 6-face binary greedy meshing with smooth 3D AO, 12-byte packed vertices, and cross-chunk distant merging.
- **GPU-Driven Rendering**: GL 4.3+ Multi-Draw Indirect (with GL 3.3 BaseVertex fallback), shared static quad IBO, CPU directional backface culling, and hardware Early-Z depth reprojection.
- **Low-Memory Storage**: Bit-packed paletted voxel sections and LZ4-compressed `.vlod` region files.
- **Background Preloader**: Multi-threaded off-server terrain/biome synthesis (`TURBO`, `HYBRID`, `FEATURES` modes) with MSPT throttling.
- **Compatibility**: Built for Sodium 0.6–0.8 with optional Iris shaderpack support.

## Requirements
- Java 21
- Minecraft 1.21.1 / NeoForge (`21.1.72+`)
- Sodium `0.6.0` – `0.8.x`

## Build
```bash
./gradlew build
```
