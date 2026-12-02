# VovKLod: Client-Side LOD Renderer for Minecraft 1.21.1 NeoForge

*   **Author:** Disareus
*   **Status:** Draft
*   **Date:** 2026-11-30

--------------------------------------------------------------------------------

## Overview

VovKLod (`mod_id: vovklod`) is a client-side Level of Detail (LOD) rendering mod for Minecraft 1.21.1 on NeoForge that requires Sodium 0.6.x. It renders previously visited Overworld terrain out to 128–256 chunks while targeting 100+ FPS and bounded memory usage on mid-range Windows hardware (reference PC: AMD Ryzen 5 5600, 16 GB system RAM with 8 GB allocated to the Minecraft JVM, AMD RX 580 8 GB, 512 GB SSD).

Author benchmarks on the reference PC show that existing LOD mods such as Distant Horizons already reach roughly 150 FPS at 256 LOD chunks, so raw GPU fill-rate is not the sole obstacle. VovKLod focuses on three specific user-facing failures: vanishing terrain under a fast-flying player, distant terrain collapsing into flat single-color blocks (or losing floating islands and overhangs), and memory leaks or GC pauses during extended sessions.

Version 1.0 narrows scope to singleplayer Overworld worlds using visited-chunk ingestion only. Idle-time generation of unvisited terrain (Chunky-like expansion without `.mca` writes), Nether and End dimensions, translucent water, and multiplayer server-side LOD streaming are deferred to v1.1 and v2 while preserving canonical data boundaries in v1.0.

## The Problem

Players using existing LOD mods on mid-range NeoForge 1.21.1 setups encounter four recurring problems:

1. **Terrain disappears beneath the player during fast flight.** Existing LOD pipelines often hide LOD geometry inside Minecraft's vanilla render-distance radius before Sodium finishes building and uploading the real chunk meshes—or starve real chunk generation with background LOD workers. When flying rapidly (elytra or creative flight), this leaves empty void rings directly under the player.
2. **Distant terrain loses color and shape readability.** Naive RGB averaging during downsampling blends grass, stone, water, and biome transitions into uniform flat blocks. Meanwhile, single-layer 2.5D heightmaps flatten Overworld overhangs and floating islands into solid pillars.
3. **Memory instability on 16 GB systems with 8 GB JVM allocation.** With `-Xmx8G` plus Windows and AMD OpenGL driver overhead, only ~2.5–3.5 GB of host RAM remains for native buffers and driver copies. Keeping LOD data as Java objects causes GC frame spikes above the 10 ms budget, while unpooled native buffers or leaked OpenGL VBOs cause silent crashes across long flights and world reloads.
4. **Risk of corrupting world saves or breaking on out-of-scope modpacks.** Writing LOD data into vanilla `.mca` region files bloats SSD storage and risks world corruption, while silent misbehavior under Iris shaders, remote multiplayer servers, or modded blocks leaves users with broken visuals and no explanation.

**Proposed Solution:** VovKLod v1.0 captures multi-layer terrain directly from chunks the player visits and edits in singleplayer Overworld worlds, stores them in an isolated, canonical pure-Java region cache outside `.mca` saves, renders bounded vertical spans with dominant-material downsampling and 6-face relief shading, and hides LOD columns strictly via a GPU readiness bitmask synced to Sodium's actual render-thread mesh commits.

## Goals

*   **Frame-rate target:** Sustain 100+ FPS (<= 10 ms frame budget) at 128–256 chunks LOD render distance on the reference Ryzen 5 5600 / RX 580 8 GB / 16 GB RAM (8 GB JVM) Windows PC alongside Sodium 0.6.x.
*   **Zero vanishing terrain underfoot during fast flight:** Never hide an LOD chunk column until Sodium commits the real chunk's mesh upload on the render thread (including built-and-empty sections), without rebuilding LOD CPU meshes on border crossings.
*   **Readable multi-layer Overworld silhouettes and colors:** Preserve floating islands and overhangs using bounded vertical span columns, prevent single-color washout via dominant-surface downsampling and directional/slope relief shading, and synchronize LOD lighting and fog with vanilla day/night cycles.
*   **Visited-chunk ingestion and live player edits:** Automatically capture visited chunks from any vanilla or custom-worldgen Overworld (vanilla blocks plus safe `MapColor` fallback for unknown modded blocks) and reflect player building or excavation without frame drops or disk write storms.
*   **Strict memory and SSD bounds with zero leaks:** Cap off-heap native RAM cache at <= 512 MB and VRAM geometry arena at <= 768 MB with LRU eviction, demonstrate flat RSS and VRAM across a 10,000-block flight and 20 world reloads/disconnects, and keep all LOD files isolated from vanilla `.mca` saves under a configurable SSD quota.
*   **Forward-compatible data boundary:** Persist versioned, checksummed canonical block/biome string palettes (never client-baked RGB or raw runtime block IDs) so F3+T resource-pack reloads, v1.1 idle background sampling, and v2 server-side multiplayer streaming require no breaking storage migration.
*   **Actionable observability and safe fallbacks:** Provide crash-report diagnostics (`SystemReport`), `/lod debug`, F3 overlay counters, and deterministic, non-destructive disable/fallback behavior for Iris shaders, remote multiplayer servers, and unsupported dimensions.

## Non-Goals

*   **Unvisited background worldgen in v1.0:** Passive idle expansion of unvisited terrain and Chunky-style `/lod pregen` commands are deferred to v1.1. Unexplored areas remain blank beyond vanilla render distance in v1.0.
*   **Nether and End dimensions in v1.0:** Only the Overworld is rendered in v1.0; Nether ceiling slicing and End support are deferred to v1.1/v2.
*   **Vanilla renderer without Sodium:** Sodium 0.6.x is a hard dependency in v1.0; no vanilla `SectionRenderDispatcher` adapter is built in v1.0.
*   **Iris and shader-pack compatibility:** Shader packs are out of scope; VovKLod detects Iris/active shaders and disables LOD rendering cleanly with a one-time notice.
*   **Custom modded block models or textures:** Unknown modded blocks map to a solid `MapColor` fallback rather than custom models or air.
*   **Translucent LOD water and submerged seafloors:** V1.0 renders water as an opaque biome-tinted surface; translucent water is deferred to v1.1.
*   **Full `.mca` chunk persistence or world-save mutation:** VovKLod never generates or modifies vanilla `.mca` files.
*   **Remote multiplayer streaming in v1.0:** Client-side seed guessing is permanently out of scope; server-pushed LOD streaming is deferred to v2 (v1.0 cleanly self-disables on remote servers).
*   **Distant dynamic details:** Entities, block entities, particles, animated blocks, blocklight (torches/lava), and dynamic shadows are excluded from LODs.

## Open Questions

*   None — all v1.0 architectural decisions from brainstorming and drafting are resolved and incorporated into the Technical Plan below.

## Critical User Journeys (CUJs)

### CUJ 1: Fast Flight Over Previously Visited Overworld Terrain

*   **Given**: A singleplayer Overworld with previously visited terrain cached out to 128–256 chunks, Sodium 0.6.x installed (no Iris), and the reference Ryzen 5 5600 / RX 580 8 GB / 8 GB JVM system.
*   **When**: The player flies rapidly across cached chunks using elytra with fireworks or creative flight.
*   **Then**: Frame rate remains >= 100 FPS; no void holes appear under the player because LOD columns stay visible until Sodium commits each real chunk's mesh upload; no CPU remesh stutters occur on chunk border crossings.

### CUJ 2: Exploring Custom Overworld Terrain with Floating Islands

*   **Given**: A singleplayer Overworld using vanilla or custom datapack/modded terrain generation containing floating islands, overhangs, and multiple biomes.
*   **When**: The player flies over new terrain, moves 128+ chunks away, and looks back across both day and night cycles.
*   **Then**: Visited chunks are captured without stalling the render thread; floating islands remain visually separated from ground/ocean below; distinct biome and surface colors remain readable with directional relief shading and synchronized day/night fog rather than collapsing into a single flat color.

### CUJ 3: Editing Terrain and Updating Distant Views

*   **Given**: A cached Overworld area where the player mines a large quarry, triggers TNT, or builds a large structure.
*   **When**: Rapid block updates occur across multiple chunk sections and the player later travels outside vanilla render distance and looks back.
*   **Then**: Block updates are coalesced in memory without frame spikes or continuous SSD write stalls; the distant LOD view reflects the player's updated structure and terrain shape once the chunk flushes.

### CUJ 4: Encountering Out-of-Scope Configurations and Dimensions Safely

*   **Given**: A user launches Minecraft with Iris shaders active, joins a remote multiplayer server, enters the Nether or End, or visits a chunk containing modded blocks.
*   **When**: The client initializes rendering or loads those chunks.
*   **Then**: VovKLod disables LOD rendering cleanly with a clear one-time notice when Iris or a remote server is detected, remains idle in the Nether and End without errors, renders unknown modded blocks using solid `MapColor` fallback instead of invisible holes, and never crashes the client.

### CUJ 5: Long Session Memory Stability and Safe Uninstall

*   **Given**: A player flies 10,000+ blocks across the Overworld, switches worlds or disconnects/reconnects 20 times, triggers F3+T resource reloads, and later removes the VovKLod JAR.
*   **When**: Memory, VRAM, and world save integrity are inspected during and after these operations.
*   **Then**: Off-heap RAM stays <= 512 MB, VRAM geometry stays <= 768 MB, RSS/VRAM return to baseline after world unload with zero leaks, F3+T updates LOD colors from the active resource pack without regenerating disk caches, and uninstalling the mod leaves vanilla `.mca` saves unmodified.

## Technical Plan (Architecture)

VovKLod is structured as five decoupled layers inside `com.disareus.vovklod`: **`core`** (pure Java, zero Minecraft/OpenGL imports, unit-testable), **`storage`** (32×32 LZ4 region files and quota eviction), **`producer`** (client-thread chunk snapshots and edit coalescing), **`render`** (dual-frustum OpenGL renderer, `R8UI` GPU readiness mask, and Polaris upload backends), and **`platform`** (NeoForge 1.21.1 events, config, Iris/server guards, and Sodium 0.6.x Mixin adapters).

```text
+------------------------------------------------------------------------------+
|                            platform (NeoForge + Sodium 0.6.x)                |
|  - ClientLevel / BlockUpdate Hooks       - ChunkRenderReadinessBridge SPI    |
|  - Iris / Remote-Server / Dim Guards     - Config (TOML), F3 HUD, /lod debug |
+--------------------+---------------------------------------+-----------------+
                     | safe section snapshot                 | section commit /
                     v (client thread -> worker)             | chunk unload
+--------------------+-------------------+                   |
|        producer (1-2 MIN_PRIORITY)     |                   |
|  - LiveChunkSnapshotExtractor          |                   |
|  - DirtyChunkDebouncer (500ms - 2s)    |                   |
+--------------------+-------------------+                   |
                     | immutable LodRegionSnapshot           |
                     v (canonical palette IDs)               |
+--------------------+-------------------+                   |
|            core + storage              |                   |
|  - Bounded Vertical Span Columns (K<=6)|                   |
|  - Dominant-Mode Downsampler (1x..16x) |                   |
|  - 32x32 FileChannel LZ4 Region Store  |                   |
|    (saves/<world>/vovklod_cache, 2 GB) |                   |
+--------------------+-------------------+                   |
                     | derived client colors +               |
                     | off-heap vertex/index spans           |
                     v (<= 512 MB off-heap, <= 768 MB VRAM)  v
+------------------------------------------------------------------------------+
|                       render (OpenGL 3.3+ / RX 580 Tuned)                    |
|  - Mega-Region Meshes (immutable during flight, skirts on cell borders)      |
|  - 2D Readiness Bitmask (R8UI texture -> texelFetch discard in vertex shader)|
|  - Primary: glMultiDrawElementsIndirect + triple-buffered glFenceSync ring   |
|  - Fallback: Batched glDrawElements (ORPHAN_BUFFER_SUBDATA)                  |
|  - Dual-Frustum Pass (near >= 16-32, far >= 4096) + Vanilla Lightmap & Fog   |
+------------------------------------------------------------------------------+
```

### 1. Multi-Layer Terrain Model & Visual Readability (`core`)

*   **Bounded Vertical Span Columns:** Each `(x, z)` column stores a compact ordered list of solid vertical intervals `[yMin, yMax]` with top-face block ID, side-face block ID, biome ID, and surface flags. This preserves Overworld floating islands and overhangs without a dense 3D voxel grid. At coarse MIP rings (`2×`, `4×`, `8×`, `16×`), columns are reduced to at most `K = 6` spans by merging vertical air gaps smaller than the ring's voxel height while preserving the topmost sky-exposed surface and the largest separated floating-island gaps.
*   **Radial LOD Pyramid & Screen-Space Sizing:** Terrain is organized into concentric distance rings (`1×` fallback only, `2×`, `4×`, `8×`, `16×` horizontal block strides) tuned so rendered LOD quads stay `>= 1.5–2.0` screen pixels wide, avoiding RX 580 2×2 pixel-quad rasterization stalls and sub-pixel shimmering.
*   **Color Contrast & Relief Shading:**
    *   During horizontal and vertical downsampling, cells select the **dominant/mode exposed surface material** (weighted toward sky-visible top faces over subsurface stone/dirt) rather than linear RGB box-averaging.
    *   Client color resolution (`BlockColors`, foliage/grass/water colormaps, and `MapColor` solid fallback for unknown modded blocks) happens strictly in a **derived ephemeral client lookup table** rebuilt on resource-pack reload (`F3+T`), never stored on disk.
    *   Each face carries quantized 6-direction Minecraft-style shade multipliers plus neighbor-slope ambient occlusion computed during mesh generation, multiplied in the shader by vanilla's live time-of-day lightmap and synchronized atmospheric fog.
*   **Block Classification & Opaque Water:** Vanilla blocks classify into `OPAQUE_TERRAIN`, `FOLIAGE_CUTOUT_AS_SOLID` (leaves compacted into canopy spans), `OPAQUE_WATER` (biome-tinted surface), `IGNORED_NON_SOLID` (tall grass, snow layers below threshold, air), and `MODDED_MAPCOLOR_FALLBACK`.

### 2. Visited-Chunk Capture, Thread Safety & Edit Coalescing (`producer`)

*   **Zero `ServerLevel` Coupling:** All producers emit immutable `LodRegionSnapshot` payloads referencing only canonical `ResourceLocation` strings. Neither `core`, `storage`, nor `render` imports `ServerLevel`, `ChunkGenerator`, or `LevelChunk`, keeping the producer seam ready for v1.1 idle sampling and v2 server-side network streams.
*   **`PalettedContainer` Race Prevention:** Because Minecraft 1.21.1 `PalettedContainer` throws a `ThreadingDetector` crash on concurrent read/write, `LiveChunkSnapshotExtractor` copies lightweight section state indices synchronously on the client render thread when a chunk finishes loading or unloads, then passes those immutable byte/int arrays to a bounded worker pool (`1–2` daemon threads named `vovklod-extract-*` at `Thread.MIN_PRIORITY`).
*   **Edit Debouncing:** Incoming `ClientboundBlockUpdatePacket` and `ClientboundSectionBlocksUpdatePacket` events set a dirty bit per `(chunkX, chunkZ)` in a `DirtyChunkDebouncer` (500 ms–2 s coalesce window, flushed immediately on chunk unload). Rapid mining or TNT chains trigger a single consolidated snapshot, remesh, and region write.

### 3. Canonical SSD Region Cache & Quota Management (`storage`)

*   **Location & Scoping:** Resolved via `LodStorageRootResolver`, defaulting in v1.0 to `saves/<world>/vovklod_cache/overworld/` so deleting a world in-game removes its cache automatically. Each store records a world fingerprint (`levelSeed` hash + generator settings hash + dimension `ResourceLocation`) to invalidate stale background/cached data if a world is reset under the same folder name.
*   **32×32 Pure-Java `FileChannel` Region Format:** Each `.vlod` file covers `32×32` chunks (`1024` columns/entries) using pure-Java `FileChannel` (avoiding native SQLite/RocksDB leaks and Windows file-locking crashes). Every file starts with a fixed header (`magic`, `schema_version`, `compression = LZ4`, per-world `ResourceLocation` string-to-compact-ID palette table, and table of contents). Individual chunk payloads carry a provenance tag (`VISITED_EXACT` in v1.0; `BACKGROUND_APPROX` reserved for v1.1), monotonic revision, `lastAccessed` timestamp, and `CRC32` checksum. Writes go to a temporary file and commit via atomic rename (`StandardCopyOption.REPLACE_EXISTING`). Corrupt regions or mismatched major `schema_version` files are dropped and logged cleanly.
*   **2 GB Default SSD Quota:** `RegionQuotaManager` enforces a configurable `maxCacheSizeMb` (default `2048 MB` per world). When writes exceed the ceiling, least-recently-used (`lastAccessed`) 32×32 region files outside the active render radius are evicted asynchronously.

### 4. Zero-Vanishing-Terrain Sodium Handoff & RX 580 OpenGL Pipeline (`render`, `platform`)

*   **`ChunkRenderReadinessBridge` SPI (Sodium 0.6.x Hard Dependency):** All Sodium 0.6 (`net.caffeinemc.mods.sodium.client.render.chunk.*`) Mixins sit inside `platform.sodium` with a pinned version range in `neoforge.mods.toml`. Sodium reports normalized events `(chunkX, chunkZ, builtSectionMask, unloadFlag)`:
    *   A section bit is set **only** when `RenderSectionManager` commits its GPU upload on the render thread—**including built-and-empty air/subsurface sections** so empty sky or freshly dug holes never leave ghost LOD geometry.
    *   Occlusion culling never clears readiness, and marking a section dirty for an edit never clears readiness (Sodium keeps drawing the prior mesh until the replacement upload commits).
    *   A chunk column flips to `READY` once all active vertical sections in that column have committed at least once; readiness clears only on chunk unload.
*   **Immutable Mega-Region Meshes + `R8UI` GPU Masking + Skirts:**
    *   LOD geometry is built per `32×32` chunk mega-region (matching storage tiles) using quantized compact vertices (12–16 bytes/vertex) with short downward **vertical skirts** around coarse cell perimeters to seal 1-pixel cracks against sloped real chunks.
    *   A sliding window `R8UI` integer texture (`glTexSubImage2D` in O(1) on the render thread) mirrors the `READY` bit per `(chunkX, chunkZ)` around the camera. The LOD vertex shader reads `texelFetch(u_ReadinessTex, chunkCoord)` and collapses vertices of ready chunks to `vec4(0.0)`—eliminating all CPU LOD remeshing during fast flight. Mega-regions whose CPU summary counter shows 100% ready chunks are skipped before draw submission.
*   **Dual-Frustum Pass & RX 580 Draw Submission:**
    *   LODs render in a dedicated pass after Sodium opaque terrain using an independent near/far projection (`near = 16.0`, `far = 4096.0+`) to preserve 24-bit depth precision and avoid Z-fighting, followed by depth compositing before clouds/sky/vanilla translucency.
    *   **Primary GL Backend (`PERSISTENT_FENCED_RING`):** Static/pooled mega-region VBOs/IBOs rendered via `glMultiDrawElementsIndirect` (MDI), fed by a triple-buffered persistent staging ring with 64-byte alignment and explicit `glFenceSync` / `glClientWaitSync` guards to prevent AMD Polaris `atigl6xx.dll` hazards.
    *   **Fallback GL Backend (`ORPHAN_BUFFER_SUBDATA`):** Configurable in `vovklod-client.toml` (`glUploadMode`), falling back to per-mega-region `glDrawElementsBaseVertex` and buffer orphaning (`glBufferData(NULL)` + `glBufferSubData`) if a specific AMD driver exhibits persistent-mapping artifacts.

### 5. Memory Ownership, Safe Fallbacks & Observability

*   **Strict Budgets & Deterministic Teardown:** Native LWJGL buffers (`MemoryUtil`) go through a tracked `NativeBufferPool` hard-capped at `<= 512 MB`, and GPU allocations go through `VramArenaAllocator` hard-capped at `<= 768 MB` with LRU mega-region eviction. A strict `AutoCloseable` ownership tree (`ModRuntime -> WorldSession -> DimensionStore -> RenderSession`) increments a cancellation epoch, joins worker pools, flushes dirty edits, and deletes all native/GL handles on world unload, disconnect, or `F3+T` reload.
*   **Out-of-Scope Runtime Guards:**
    *   **Iris / Shaders:** Detected via mod list + active Iris shader-pack check; disables LOD pass and posts a single non-spammy chat/log warning.
    *   **Remote Multiplayer:** `ClientLevel` network check self-disables ingestion and rendering on remote servers in v1.0 with a status notice.
    *   **Dimensions:** Active only in `minecraft:overworld` in v1.0; idle in Nether/End.
*   **Diagnostics:** Registers a NeoForge `SystemReport` crash section (`glRenderer`, `glUploadMode`, `nativeOffheapBytes`, `vramAllocatedBytes`, `drawCalls`, `maskedChunks`, `sodiumVersion`), F3 debug lines, `/lod debug` (toggle wireframe/readiness tint overlay, print memory/cache stats, trigger cache purge), and config kill-switches (`enableRendering`, `enableCapture`, `glUploadMode`, `maxWorkerThreads`).

## Alternatives Considered

### Alternative A: Tuning or Patching Distant Horizons 2.x or `voxy-neoforge`
*   **Pros:** Zero greenfield renderer/storage development; existing 1.21.1 NeoForge and Sodium 0.6+ builds already exist.
*   **Cons:** Constrained by upstream scheduling, distant color-averaging/shading pipelines, and memory ownership designs that are complex to retrofit cleanly.
*   **Reason for Rejection:** Rejected by author: author already observed ~150 FPS at 256 LOD chunks with Distant Horizons on the reference RX 580 hardware and chose to start building a custom mod directly to control fast-flight chunk handoff, distant color contrast, and strict memory lifecycle bounds.

### Alternative B: Shipping Idle Background Worldgen (`NoiseBasedChunkGenerator` / `/lod pregen`) in v1.0
*   **Pros:** Populates unexplored horizons while standing still without generating `.mca` world saves.
*   **Cons:** Introduces heavy `NoiseRouter`/`SurfaceRules` thread-isolation complexity, fails on opaque non-noise custom `ChunkGenerator` subclasses, omits trees/structures until visited, and risks starving real chunk generation on 6-core CPUs.
*   **Reason for Rejection:** Rejected by author for v1.0 (deferred to v1.1) in favor of visited-chunk-only ingestion to eliminate worldgen CPU contention and guarantee 100% custom worldgen shape fidelity.

### Alternative C: Supporting Vanilla Renderer Alongside Sodium 0.6.x in v1.0
*   **Pros:** Works for players without Sodium installed.
*   **Cons:** Doubles Mixin and render-readiness adapter maintenance (`SectionRenderDispatcher` vs. Sodium's `RenderSectionManager`) before the core LOD pipeline is proven.
*   **Reason for Rejection:** Rejected by author: Sodium 0.6.x is required in v1.0 to keep the render-integration surface small and focused.

### Alternative D: Supporting Nether and End Dimensions in v1.0
*   **Pros:** Full cross-dimension LOD coverage on initial release.
*   **Cons:** Nether requires camera-relative bedrock-ceiling slicing (`Y = 127`) and dense cave-span handling; End introduces distinct void-island clipping edge cases.
*   **Reason for Rejection:** Rejected by author for v1.0 (deferred to v1.1/v2) to focus v1.0 strictly on Overworld terrain, floating islands, and overhangs.

### Alternative E: Single-Layer 2.5D Heightmap
*   **Pros:** Lowest RAM/VRAM footprint, trivial downsampling, and fast meshing.
*   **Cons:** Flattens overhangs into solid columns and erases floating islands completely.
*   **Reason for Rejection:** Rejected by author: cannot render Overworld floating islands or overhangs.

### Alternative F: Chunky-Style Full `.mca` Pre-Generation
*   **Pros:** Instant vanilla chunk loads when revisiting pre-generated areas, full structure/tree accuracy.
*   **Cons:** Multi-gigabyte SSD world-save bloat, heavy write wear on 512 GB SSDs, and severe CPU contention with live gameplay.
*   **Reason for Rejection:** Rejected by author in favor of compact visited-only LOD region caches isolated from `.mca` world saves.

### Alternative G: Bobby / Farsight (Cached Full Real Chunks)
*   **Pros:** Reuses vanilla/Sodium chunk meshes directly with 100% block and entity fidelity.
*   **Cons:** Un-decimated meshes at 128–256 chunks exceed 8 GB JVM heap and RX 580 triangle/draw budgets.
*   **Reason for Rejection:** Rejected because rendering un-decimated chunk meshes cannot sustain 100+ FPS within 8 GB JVM / RX 580 limits at 128–256 chunks.

### Alternative H: Persisting Client-Baked RGB Colors or Raw Runtime Block IDs
*   **Pros:** Simpler disk schema with no string-palette lookup table or client-side color re-evaluation.
*   **Cons:** Silently corrupts across Minecraft/modpack updates, prevents `F3+T` resource-pack color updates without wiping caches, and blocks v2 server-side LOD streaming (servers have no `BlockColors`).
*   **Reason for Rejection:** Rejected to preserve upgrade safety, `F3+T` resource-pack reloading, and v2 multiplayer compatibility.

### Alternative I: Rebuilding LOD CPU Meshes on Chunk Border Transitions
*   **Pros:** Avoids GPU shader masking logic and reduces near-player vertex submission.
*   **Cons:** Fast flight flips 60–100 border chunks per second, causing continuous CPU mesher thrashing, staging churn, and frame-time spikes.
*   **Reason for Rejection:** Rejected in favor of immutable mega-region meshes masked in O(1) via an `R8UI` GPU readiness texture.

### Alternative J: Embedded Native Databases (SQLite / RocksDB)
*   **Pros:** Built-in B-tree indexing and transactional WAL semantics.
*   **Cons:** Introduces JNI/native heap allocations outside JVM profilers, Windows file-locking hazards on hard exit, and extra native dependency bloat.
*   **Reason for Rejection:** Rejected to eliminate native-memory leak and Windows locking surfaces in favor of pure-Java `FileChannel` 32×32 region files with CRC32 checksums and atomic temp-file renames.

### Alternative K: Translucent Multi-Pass LOD Water in v1.0
*   **Pros:** Shows submerged ocean floors and riverbeds at medium LOD distances.
*   **Cons:** Doubles water/seafloor span count and conflicts with Sodium 0.6's async translucent sorting and depth compositing.
*   **Reason for Rejection:** Deferred to v1.1; v1.0 renders water as an opaque biome-tinted surface.

### Alternative L: Central `.minecraft` Cache or 16×16 Zstd Regions Without Auto-Eviction
*   **Pros:** Central storage keeps world backup archives smaller; Zstd shrinks SSD footprint further; manual-only eviction never deletes old distant regions unexpectedly.
*   **Cons:** Deleting worlds in-game leaves orphaned caches on disk; Zstd increases CPU decode pressure during fast flight; 16×16 tiles create 4× more files; manual-only eviction stalls caching or overflows 512 GB SSDs.
*   **Reason for Rejection:** Rejected by author in favor of `saves/<world>/vovklod_cache/`, 32×32 LZ4 regions, and a configurable 2 GB per-world cap with LRU eviction.

### Alternative M: Batched `glDrawElements` Primary Path & SSBO Readiness Without Skirts
*   **Pros:** Simpler buffer management without `glFenceSync` rings; slightly fewer vertices without cell skirts.
*   **Cons:** Higher per-region OpenGL CPU draw overhead on RX 580 Windows drivers; SSBO vertex fetch stresses GL 4.3+ driver paths; omitting skirts leaves 1-pixel sky cracks on sloped real/LOD boundaries.
*   **Reason for Rejection:** Rejected by author as primary path; `glMultiDrawElementsIndirect` with triple-buffered `glFenceSync` is primary (`ORPHAN_BUFFER_SUBDATA` kept as config fallback), paired with `R8UI` texture `texelFetch` masking and vertical skirts.

--------------------------------------------------------------------------------

## Non-Functional Requirements

*   **Performance & Frame Pacing:** Sustain `>= 100 FPS` (`<= 10 ms` frame time) at 128–256 chunks LOD distance on the reference Ryzen 5 5600 / RX 580 8 GB / Windows OpenGL setup with Sodium 0.6.x; LOD pass GPU time tracked via `GL_TIME_ELAPSED` must stay `<= 2.5 ms` at 256 chunks; client-thread snapshot extraction must stay `< 0.5 ms` per frame.
*   **Memory & VRAM Ceilings (Zero-Leak Guarantee):** Off-heap LWJGL buffers hard-capped at `<= 512 MB`; VRAM geometry arena hard-capped at `<= 768 MB`; zero JVM heap retention of `LevelChunk`, `BlockState`, or `Biome` instances; RSS and VRAM must return to baseline after 10,000-block flight and 20 world unloads/reconnects.
*   **Storage Safety & Quota:** Isolated from vanilla `.mca` saves (`saves/<world>/vovklod_cache/`); atomic temp-file commits with `CRC32` validation so abrupt process termination never corrupts existing regions; configurable `2048 MB` per-world SSD quota enforced via async LRU eviction.
*   **Compatibility & Rollback:** Pinned Sodium 0.6.x compatibility range; automatic safe self-disable on Iris shader detection or remote multiplayer servers; runtime kill-switches in `vovklod-client.toml` (`enableRendering`, `enableCapture`, `glUploadMode`, `maxWorkerThreads`) and `/lod purge` to reset cache without touching world saves.

--------------------------------------------------------------------------------

### Future Improvements

*   **v1.1 Idle Background Expansion:** Optional `NoiseBasedChunkGenerator` thread-local sampler (with cooperative velocity + MSPT + Sodium queue backpressure) and explicit `/lod pregen` command for unvisited terrain without `.mca` writes.
*   **v1.1 Translucent Water & Nether/End Support:** Add translucent LOD water pass over submerged seafloors, End island support, and camera-relative Nether ceiling slicing.
*   **v2.0 Multiplayer Server-Side LOD Streaming:** Add a server-side `NetworkLodProducer` streaming canonical compressed `LodRegionSnapshot` macro-tiles first, reusing v1.0's palette/storage format.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

The implementation builds the `vovklod` greenfield Gradle project (`net.neoforged.moddev`, Java 21, Minecraft `1.21.1`, NeoForge `21.1.x`, Sodium `[0.6.0,0.7.0)`). No implementation files exist yet in the repository; every file below is created from scratch following the five-layer boundary (`core`, `storage`, `producer`, `render`, `platform`).

### Target Files to Create/Modify

#### 1. `settings.gradle` (Create)
*   **Type / Scope**: Gradle build setup.
*   **Proposed Changes**: Configure plugin repositories (`https://maven.neoforged.net/releases`, Gradle Plugin Portal) and root project name `vovklod`.

#### 2. `gradle.properties` (Create)
*   **Type / Scope**: Build version properties.
*   **Proposed Changes**: Pin `minecraft_version=1.21.1`, `neo_version`, `sodium_version_range=[0.6.0,0.7.0)`, `lz4_version=1.8.0`, `mod_id=vovklod`, `mod_group_id=com.disareus.vovklod`, and Java 21 compiler flags.

#### 3. `build.gradle` (Create)
*   **Type / Scope**: Gradle build script.
*   **Proposed Changes**: Apply `net.neoforged.moddev`, configure `runs { client; test }`, declare compile/runtime dependency on Sodium 0.6.x (via Modrinth Maven), bundle `org.lz4:lz4-java` via NeoForge `jarJar` (using pure-Java `LZ4Factory.fastestJavaInstance()` to avoid native JNI leaks), enable JUnit 5 + Mockito, and configure `-Xlint:all` + JaCoCo coverage reporting.

#### 4. `src/main/resources/META-INF/neoforge.mods.toml` (Create)
*   **Type / Scope**: NeoForge mod manifest.
*   **Proposed Changes**: Declare `modId="vovklod"`, `displayTest="IGNORE_ALL_VERSION"` (client-only), mandatory dependencies on `neoforge` and `sodium` (`versionRange="[0.6.0,0.7.0)"`), and register `vovklod.mixins.json`.

#### 5. `src/main/resources/vovklod.mixins.json` (Create)
*   **Type / Scope**: Mixin configuration.
*   **Proposed Changes**: Set package `com.disareus.vovklod.platform.mixin`, `compatibilityLevel="JAVA_21"`, register `VovklodMixinPlugin`, and list `MixinRenderSectionManager`, `MixinLevelRenderer`, and `MixinClientPacketListener`.

#### 6. `src/main/resources/assets/vovklod/lang/en_us.json` and `uk_ua.json` (Create)
*   **Type / Scope**: Client localization files.
*   **Proposed Changes**: Define text keys for `vovklod-client.toml` config tooltips, one-time notices (Iris active, remote multiplayer disabled), F3 HUD labels, and `/lod debug` / `/lod purge` output.

#### 7. `src/main/resources/assets/vovklod/shaders/lod_terrain.vert` (Create)
*   **Type / Scope**: GLSL 3.30+ vertex shader.
*   **Proposed Changes**: Unpack quantized 16-byte vertex attributes (`pos`, `normalAndAo`, `paletteIndex`, `skirtFlag`), compute world-space chunk coordinate `(cx, cz)`, sample `texelFetch(u_ReadinessTex, texCoord, 0)` and collapse vertices to `gl_Position = vec4(0.0)` if ready, apply dual-frustum `u_LodViewProj` matrix, and pass face shade, AO, and camera distance to fragment stage.

#### 8. `src/main/resources/assets/vovklod/shaders/lod_terrain.frag` (Create)
*   **Type / Scope**: GLSL 3.30+ fragment shader.
*   **Proposed Changes**: Fetch resolved client color from `u_ColorPaletteTex`, multiply by face directional shade, neighbor-slope AO, and vanilla day/night lightmap (`u_SkyLightTint`), then blend atmospheric fog (`u_FogColor`, `u_FogStart`, `u_FogEnd`) matching vanilla horizon transitions.

#### 9. `src/main/java/com/disareus/vovklod/core/model/CanonicalPalette.java` (Create)
*   **Type / Scope**: Pure-Java core data model.
*   **Proposed Changes**: Maintain a thread-safe bi-directional mapping between string `ResourceLocation` identifiers (blocks and biomes) and compact sequential IDs (`int`), serializable to/from region headers without any Minecraft runtime numeric IDs.

#### 10. `src/main/java/com/disareus/vovklod/core/model/SpanColumn.java` (Create)
*   **Type / Scope**: Pure-Java vertical terrain column representation.
*   **Proposed Changes**: Store sorted solid vertical spans `[short yMin, short yMax, int topBlockId, int sideBlockId, int biomeId, byte flags]` up to `K <= 6` at coarse LODs, plus deterministic span insertion/gap-merging methods that preserve floating-island gaps.

#### 11. `src/main/java/com/disareus/vovklod/core/model/LodRegionSnapshot.java` (Create)
*   **Type / Scope**: Pure-Java producer/consumer DTO.
*   **Proposed Changes**: Immutable `32×32` chunk region payload carrying `(dimensionKey, regionX, regionZ, provenance, revision, CanonicalPalette, SpanColumn[])` with zero references to `ServerLevel` or `LevelChunk`.

#### 12. `src/main/java/com/disareus/vovklod/core/model/LodRingSchedule.java` (Create)
*   **Type / Scope**: Pure-Java LOD ring configuration.
*   **Proposed Changes**: Compute concentric horizontal MIP strides (`1×`, `2×`, `4×`, `8×`, `16×`) from camera-to-region distance so projected voxel quads stay `>= 1.5–2.0` screen pixels at 128–256 chunks.

#### 13. `src/main/java/com/disareus/vovklod/core/downsample/DominantModeDownsampler.java` (Create)
*   **Type / Scope**: Pure-Java LOD MIP builder.
*   **Proposed Changes**: Aggregate `2×2` child `SpanColumn` blocks into parent columns using weighted mode/dominant exposed surface-material selection (never linear RGB averaging) and gap-threshold span merging capped at `K = 6` to preserve floating islands.

#### 14. `src/main/java/com/disareus/vovklod/core/mesh/LodMeshBuilder.java` (Create)
*   **Type / Scope**: Pure-Java mesher.
*   **Proposed Changes**: Emit culled voxel quads and short downward vertical skirts along cell borders into caller-supplied off-heap `ByteBuffer`s using a compact 16-byte vertex layout (`x, y, z, normalAo, blockPaletteId, biomePaletteId, chunkLocalOffset`), computing 6-face Minecraft shade and slope AO.

#### 15. `src/main/java/com/disareus/vovklod/core/readiness/ChunkReadinessTracker.java` (Create)
*   **Type / Scope**: Pure-Java readiness state machine.
*   **Proposed Changes**: Maintain sliding-window chunk-column readiness bits (`onSectionCommitted(cx, cy, cz)`, `onChunkUnloaded(cx, cz)`) requiring all active column sections to commit at least once (including empty sections) before marking a chunk `READY`, plus per-32×32-region 100%-ready summary counts.

#### 16. `src/main/java/com/disareus/vovklod/storage/LodStorageRootResolver.java` (Create)
*   **Type / Scope**: Storage path & fingerprint manager.
*   **Proposed Changes**: Resolve `saves/<world>/vovklod_cache/overworld/` in v1.0, read/write `world.meta` (`seedHash`, `generatorHash`, `schemaVersion`), and purge stale cache files automatically when a world reset/datapack mismatch is detected.

#### 17. `src/main/java/com/disareus/vovklod/storage/VlodRegionFile.java` (Create)
*   **Type / Scope**: Pure-Java `FileChannel` region codec.
*   **Proposed Changes**: Read/write `32×32` chunk `.vlod` files with header (`magic`, `schemaVersion`, `LZ4`, palette table, TOC), per-chunk `VISITED_EXACT` provenance, `revision`, `lastAccessed`, and `CRC32` checksums via `LZ4Factory.fastestJavaInstance()`, committing through `.tmp` atomic rename and dropping corrupt chunks cleanly.

#### 18. `src/main/java/com/disareus/vovklod/storage/RegionQuotaManager.java` (Create)
*   **Type / Scope**: SSD quota enforcer.
*   **Proposed Changes**: Track total `.vlod` disk usage against `maxCacheSizeMb` (default `2048 MB`) and asynchronously delete least-recently-used region files outside the active render radius when the cap is exceeded.

#### 19. `src/main/java/com/disareus/vovklod/storage/LodRegionStore.java` (Create)
*   **Type / Scope**: `AutoCloseable` storage coordinator.
*   **Proposed Changes**: Manage bounded in-memory LRU cache of decoded `LodRegionSnapshot` tiles, async `vovklod-io` read/write executor, quota enforcement, and clean flush/close on world unload.

#### 20. `src/main/java/com/disareus/vovklod/producer/BlockClassificationTable.java` (Create)
*   **Type / Scope**: Client block-material classifier.
*   **Proposed Changes**: Classify `BlockState`s into `OPAQUE_TERRAIN`, `FOLIAGE_CUTOUT_AS_SOLID`, `OPAQUE_WATER`, `IGNORED_NON_SOLID`, or `MODDED_MAPCOLOR_FALLBACK` (assigning solid `MapColor` fallback IDs to unknown modded blocks).

#### 21. `src/main/java/com/disareus/vovklod/producer/LiveChunkSnapshotExtractor.java` (Create)
*   **Type / Scope**: Client-thread chunk snapshot producer.
*   **Proposed Changes**: Copy raw section palette arrays and biome keys from `LevelChunk` synchronously on the client thread (`< 0.5 ms` budget) to avoid `PalettedContainer.ThreadingDetector` crashes, then convert snapshots into `SpanColumn`s on `1–2` `MIN_PRIORITY` threads (`vovklod-extract-*`).

#### 22. `src/main/java/com/disareus/vovklod/producer/DirtyChunkDebouncer.java` (Create)
*   **Type / Scope**: Edit coalescing scheduler.
*   **Proposed Changes**: Track dirty `(chunkX, chunkZ)` timestamps from block-update packets, coalesce edits over `debounceMs` (`500–2000 ms`), and flush immediately on chunk unload.

#### 23. `src/main/java/com/disareus/vovklod/render/memory/NativeBufferPool.java` (Create)
*   **Type / Scope**: Off-heap native memory manager.
*   **Proposed Changes**: Allocate/recycle LWJGL `MemoryUtil` off-heap buffers under a strict `<= 512 MB` cap, expose live `nativeOffheapBytes` counters, and enforce `AutoCloseable` zero-leak teardown.

#### 24. `src/main/java/com/disareus/vovklod/render/memory/VramArenaAllocator.java` (Create)
*   **Type / Scope**: GPU buffer pool & LRU evictor.
*   **Proposed Changes**: Sub-allocate mega-region vertex/index slices inside a `<= 768 MB` VRAM budget, evict LRU off-screen regions when full, and queue `glDeleteBuffers` calls strictly on the render thread.

#### 25. `src/main/java/com/disareus/vovklod/render/gl/GlUploadBackend.java` (Create)
*   **Type / Scope**: RX 580 OpenGL draw/upload abstraction.
*   **Proposed Changes**: Define `PersistentFencedRingBackend` (primary: `glMultiDrawElementsIndirect` + 64-byte aligned triple-buffered `glFenceSync` ring) and `OrphanSubDataBackend` (fallback: batched `glDrawElementsBaseVertex` + `glBufferData(NULL)`/`glBufferSubData`).

#### 26. `src/main/java/com/disareus/vovklod/render/gl/ReadinessTextureMask.java` (Create)
*   **Type / Scope**: GPU readiness bitmask texture.
*   **Proposed Changes**: Manage a sliding-window `R8UI` OpenGL integer texture synced via `glTexSubImage2D` from `ChunkReadinessTracker` for O(1) vertex-shader discard.

#### 27. `src/main/java/com/disareus/vovklod/render/color/ClientColorLookup.java` (Create)
*   **Type / Scope**: Derived client color & tint resolver.
*   **Proposed Changes**: Build a GPU color texture (`u_ColorPaletteTex`) from active resource packs (`BlockColors`, grass/foliage/water colormaps, `MapColor` fallback) and rebuild it cleanly on `F3+T` resource reload without touching SSD caches.

#### 28. `src/main/java/com/disareus/vovklod/render/LodWorldRenderer.java` (Create)
*   **Type / Scope**: `AutoCloseable` LOD render orchestrator.
*   **Proposed Changes**: Execute frustum culling, skip 100%-ready mega-regions, set up dual-frustum projection (`near >= 16.0`, `far >= 4096.0`), bind `lod_terrain` shader + vanilla lightmap/fog uniforms, invoke `GlUploadBackend`, and sample `GL_TIME_ELAPSED`.

#### 29. `src/main/java/com/disareus/vovklod/platform/VovklodConfig.java` (Create)
*   **Type / Scope**: NeoForge client configuration (`vovklod-client.toml`).
*   **Proposed Changes**: Define `lodRenderDistanceChunks` (`128` default, `256` max), `maxCacheSizeMb` (`2048`), `maxOffheapMb` (`512`), `maxVramMb` (`768`), `glUploadMode` (`PERSISTENT_FENCED_RING` | `ORPHAN_BUFFER_SUBDATA`), `maxWorkerThreads` (`2`), `debounceMs` (`1000`), `enableRendering`, and `enableCapture`.

#### 30. `src/main/java/com/disareus/vovklod/platform/RuntimeSafetyGuards.java` (Create)
*   **Type / Scope**: Compatibility & scope guardrails.
*   **Proposed Changes**: Detect Iris/shader packs, remote multiplayer `ClientLevel`, and non-Overworld dimensions; disable LOD capture/render safely and emit one-time user-facing chat/toast/log warnings.

#### 31. `src/main/java/com/disareus/vovklod/platform/sodium/ChunkRenderReadinessBridge.java` (Create)
*   **Type / Scope**: Sodium 0.6.x SPI adapter.
*   **Proposed Changes**: Translate Sodium render-thread section commits (including built-and-empty sections) and chunk unloads into normalized calls on `ChunkReadinessTracker`.

#### 32. `src/main/java/com/disareus/vovklod/platform/mixin/VovklodMixinPlugin.java` (Create)
*   **Type / Scope**: Mixin safety plugin.
*   **Proposed Changes**: Verify expected Sodium 0.6.x target classes/signatures before applying Sodium Mixins and degrade cleanly with diagnostics if an unsupported Sodium build is loaded.

#### 33. `src/main/java/com/disareus/vovklod/platform/mixin/MixinRenderSectionManager.java` (Create)
*   **Type / Scope**: Sodium 0.6.x readiness Mixin.
*   **Proposed Changes**: Inject into `RenderSectionManager` upload commit and `onChunkRemoved` paths to notify `ChunkRenderReadinessBridge` on the render thread.

#### 34. `src/main/java/com/disareus/vovklod/platform/mixin/MixinLevelRenderer.java` (Create)
*   **Type / Scope**: Render pass Mixin.
*   **Proposed Changes**: Invoke `LodWorldRenderer.render(...)` right after Sodium's opaque terrain pass and update `ReadinessTextureMask` on the render thread before drawing LODs.

#### 35. `src/main/java/com/disareus/vovklod/platform/mixin/MixinClientPacketListener.java` (Create)
*   **Type / Scope**: Client chunk & block-update hook.
*   **Proposed Changes**: Trigger `LiveChunkSnapshotExtractor` on chunk load/unload and notify `DirtyChunkDebouncer` on `ClientboundBlockUpdatePacket` / `ClientboundSectionBlocksUpdatePacket`.

#### 36. `src/main/java/com/disareus/vovklod/platform/command/LodDebugCommand.java` (Create)
*   **Type / Scope**: Client commands & F3 HUD.
*   **Proposed Changes**: Register `/lod debug` (readiness overlay toggle, live RSS/off-heap/VRAM/GPU-ms/draw-call readout) and `/lod purge` (async cache clear), plus F3 debug text provider.

#### 37. `src/main/java/com/disareus/vovklod/platform/VovklodMod.java` (Create)
*   **Type / Scope**: NeoForge `@Mod("vovklod")` entrypoint.
*   **Proposed Changes**: Wire hierarchical `AutoCloseable` lifecycle (`ModRuntime -> WorldSession -> DimensionStore -> RenderSession`) to NeoForge world load/unload, disconnect, and resource-reload events, and register `SystemReport` crash diagnostics.

#### 38. `src/test/java/com/disareus/vovklod/core/SpanColumnAndDownsamplerTest.java` (Create)
*   **Type / Scope**: Unit tests (`core`).
*   **Proposed Changes**: Verify bounded `K <= 6` vertical span merging preserves floating islands/overhangs, verify dominant-mode surface selection does not average RGB colors, and verify skirt/AO generation in `LodMeshBuilder`.

#### 39. `src/test/java/com/disareus/vovklod/core/ChunkReadinessTrackerTest.java` (Create)
*   **Type / Scope**: Unit tests (`core`).
*   **Proposed Changes**: Verify empty-section commits mark sections built, dirty edits retain `READY` until unload, unloads clear readiness immediately, and 100%-ready mega-region flags toggle accurately.

#### 40. `src/test/java/com/disareus/vovklod/storage/VlodRegionAndQuotaTest.java` (Create)
*   **Type / Scope**: Unit tests (`storage`).
*   **Proposed Changes**: Verify `32×32` LZ4 round-trips, `CRC32` corruption drop-and-recovery, string `CanonicalPalette` persistence, `world.meta` fingerprint mismatch invalidation, atomic `.tmp` commit, and 2 GB LRU eviction.

#### 41. `src/test/java/com/disareus/vovklod/producer/DirtyChunkDebouncerTest.java` (Create)
*   **Type / Scope**: Unit tests (`producer` & memory caps).
*   **Proposed Changes**: Verify multi-edit coalescing within `debounceMs`, immediate flush on unload, and `NativeBufferPool` strict `<= 512 MB` cap + zero-leak `close()` behavior.

### Verification Plan

*   **Compilation/Build**: `./gradlew build` (Java 21 toolchain, `-Xlint:all` clean compile + `jarJar` packaging of `lz4-java` + Mixin refmap generation).
*   **Unit Tests**: `./gradlew test` executing all JUnit 5 suites (`core`, `storage`, `producer`, `NativeBufferPool`) headlessly with zero Minecraft/OpenGL runtime dependencies.
*   **Static Analysis & Linting**: Gradle `-Xlint:all -Werror` compiler checks and Spotless formatting validation (`./gradlew spotlessCheck`).
*   **Test Coverage Requirement**: `>= 85%` branch coverage on pure-Java `core` and `storage` packages verified via JaCoCo (`./gradlew jacocoTestReport`).
*   **E2E/Integration & Hardware Soak Verification** (via `./gradlew runClient` with Sodium 0.6.x on reference Ryzen 5 5600 / RX 580 8 GB / `-Xmx8G`):
    1. **Fast-Flight & Zero-Hole Check (CUJ 1):** Pre-visit a 128–256 chunk Overworld corridor, fly at max elytra speed, and verify `>= 100 FPS`, `GL_TIME_ELAPSED <= 2.5 ms`, 0 vanished chunks underfoot, and 0 ghost LOD blocks above air/dug holes.
    2. **Visual & Edit Fidelity Check (CUJ 2–3):** Inspect Overworld floating islands, biome contrast across day/night/fog, and TNT/mining edits coalescing cleanly without frame spikes (`glUploadMode` verified in both `PERSISTENT_FENCED_RING` and `ORPHAN_BUFFER_SUBDATA`).
    3. **Out-of-Scope Safety Check (CUJ 4):** Verify clean auto-disable + one-time warning with Iris active and on remote servers, idle state in Nether/End, and `MapColor` solid rendering for unknown modded blocks.
    4. **Leak & Uninstall Soak Check (CUJ 5):** Run a 10,000-block flight + 20 world unloads/reconnects + `F3+T` reloads; assert `nativeOffheapBytes <= 512 MB`, `vramAllocatedBytes <= 768 MB`, return to baseline RSS/VRAM on unload, and intact `.mca` world saves after removing the mod JAR.

--------------------------------------------------------------------------------

*Drafted with EGM*
