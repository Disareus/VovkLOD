# VovKLod: Client-Side LOD Renderer for Minecraft 1.21.1 NeoForge

*   **Author:** Disareus
*   **Status:** Proposed
*   **Date:** 2026-11-30

--------------------------------------------------------------------------------

## Overview

VovKLod (`mod_id: vovklod`) is a client-side Level of Detail (LOD) rendering mod for Minecraft 1.21.1 on NeoForge that requires Sodium 0.6.x (a client-side rendering engine replacement mod). It renders previously visited Overworld terrain out to 128–256 chunks (`1080p`, `70°–90°` FOV) on the Windows reference PC (AMD Ryzen 5 5600, 16 GB system RAM with `-Xmx8G`, AMD RX 580 8 GB GPU, 512 GB SSD).

Version 1.0 covers singleplayer Overworld terrain from visited chunks only. Background generation of unvisited terrain, Nether and End dimensions, translucent water, active Iris shader-pack rendering, and remote multiplayer server streaming are out of scope (see Non-Goals and Future Improvements).

## The Problem

Existing LOD pipelines commonly exhibit four failure modes on 16 GB RAM / 8 GB VRAM Windows configurations (such as the reference PC):

1. **Terrain vanishes underfoot during fast flight.** Radius-based LOD culling hides LOD geometry inside vanilla render distance before Sodium finishes building and uploading real chunk meshes, or background LOD workers contend with real chunk generation. Under elytra or creative flight, unrendered void rings appear directly below the player.
2. **Distant terrain loses color and shape readability.** Linear RGB averaging blends grass, stone, water, and biome transitions into low-contrast muddy patches. Single-layer 2.5D heightmaps flatten Overworld overhangs and floating islands into solid pillars.
3. **Memory instability on 16 GB hosts with `-Xmx8G`.** On a 16 GB Windows host with `-Xmx8G`, OS and OpenGL driver allocations leave roughly 2.5–3.5 GB of physical RAM available for native buffers and driver copies. Retaining LOD geometry as Java heap objects drives GC pauses above the frame budget, while unpooled native allocations or leaked OpenGL VBOs trigger native OOM crashes across long flights and world reloads.
4. **World-save exposure and unhandled incompatibilities.** Writing LOD data into vanilla Anvil `.mca` region files inflates SSD writes and risks save corruption, while unhandled conflicts with Iris (a Minecraft shader mod), remote multiplayer servers, or unknown modded blocks cause missing geometry or shader errors without user diagnostics.

## Goals

*   **Frame-rate target:** Sustain target frame pacing at `128–256` chunks LOD distance alongside Sodium 0.6.x on the reference PC (see Non-Functional Requirements).
*   **Synchronized LOD-to-Sodium section handoff:** Keep each cached LOD chunk section visible inside the readiness mask window until Sodium commits the real section's mesh upload on the render thread (including built-and-empty sections), without rebuilding LOD CPU meshes on real/LOD border crossings.
*   **Multi-layer silhouettes and surface contrast:** Preserve floating islands and overhangs using bounded vertical span columns, prevent color washout via dominant-surface downsampling and directional relief shading, and synchronize LOD lighting and fog with vanilla day/night cycles.
*   **Visited-chunk ingestion and live player edits:** Capture visited chunks from vanilla or custom Overworld generators within the client tick budget, coalesce player edits, and avoid per-edit SSD flushes.
*   **Bounded memory and isolated storage:** Cap off-heap staging, GPU geometry VRAM, process RSS delta across world reloads, and per-world disk cache size outside `.mca` region files (see Non-Functional Requirements).
*   **Forward-compatible storage boundary:** Persist versioned, checksummed canonical block and biome `ResourceLocation` string palettes (`minecraft:grass_block`-style identifiers) rather than client-baked RGB or runtime integer IDs so `F3+T` resource-pack reloads and future releases require no cache format break.
*   **Diagnostics and fallbacks:** Expose crash-report counters, `/lod debug`, `/lod purge`, F3 debug HUD metrics, and automatic rendering disable when Iris shaders are active, on remote servers, or in unsupported dimensions.

## Non-Goals

*   **Unvisited background worldgen in v1.0:** Passive idle generation of unvisited terrain (such as Chunky-style pre-generation or `NoiseRouter` background sampling) is deferred to v1.1; unvisited areas stay blank beyond vanilla render distance.
*   **Nether and End dimensions in v1.0:** Only `minecraft:overworld` renders in v1.0; Nether bedrock-ceiling (`Y = 127`) slicing and End void-island clipping are deferred to v1.1/v2.0.
*   **Custom Overworlds exceeding 32 vertical sections (`> 512` blocks):** VovKLod v1.0 bounds per-section GPU readiness masking to `<= 32` vertical sections per chunk; sections outside `0..31` relative to `level.getMinSection()` skip GPU masking rather than expanding the bitmask texture.
*   **Vanilla renderer without Sodium:** Sodium 0.6.x is mandatory in v1.0; no vanilla `SectionRenderDispatcher` adapter is built.
*   **Iris shader-pack compatibility:** Active Iris shader packs are out of scope; VovKLod disables LOD rendering, releases LOD VRAM, and emits a one-time notice while keeping visited-chunk capture independent of shader state.
*   **Custom modded block models or textures:** Blocks lacking readable sprite texels or requiring world/position context fall back to solid `MapColor` (Minecraft's per-block coarse map color) rather than custom model geometry.
*   **Translucent LOD water and submerged seafloors:** VovKLod v1.0 renders water as an opaque biome-tinted surface (avoiding doubled seafloor spans and translucent sorting conflicts); translucent water is deferred to v1.1.
*   **Vanilla `.mca` mutation:** VovKLod never generates or modifies `.mca` region files.
*   **Remote multiplayer streaming in v1.0:** Client-side seed guessing is out of scope; server-pushed LOD streaming is deferred to v2.0.
*   **Dynamic distant details:** Entities, block entities, particles, blocklight emitters, and dynamic shadows are excluded from LODs.

## Non-Functional Requirements

*   **Performance & Frame Pacing:** Sustain `>= 100 FPS` (`<= 10 ms/frame`) at `128–256` chunks (`1080p`, `70°–90°` FOV) alongside Sodium 0.6.x on the reference PC; client-thread snapshot polling `<= 0.5 ms/tick`; `<= 4` tile GPU uploads/frame.
*   **Memory & VRAM Ceilings:** Off-heap worker staging buffers capped at `<= 64 MB`; GPU geometry VRAM capped at `<= 768 MB`; zero long-term JVM heap retention of `LevelChunk`, `BlockState`, or `Biome` instances; tracked native and VRAM counters return to `0` and process RSS returns within `+50 MB` of baseline after a 10,000-block flight and 20 world unloads.
*   **Storage Safety & Quota:** Isolated under `saves/<world>/vovklod_cache/overworld/`; atomic `.tmp` write-back commits + `CRC32` checks; `2048 MB` configurable SSD quota enforced via oldest-modified (`mtime`) pruning outside LOD render distance (logging a warning if active-radius files alone exceed the cap).
*   **Compatibility & Rollback:** Hard Sodium `[0.6.0,0.7.0)` dependency pin; automatic rendering disable on active Iris shaders (freeing VRAM) or remote servers; runtime toggles (`enableRendering`, `enableCapture`) and `/lod purge` cache reset without modifying vanilla saves.

## Critical User Journeys (CUJs)

### CUJ 1: Fast Flight Over Previously Visited Overworld Terrain

*   **Given:** A singleplayer Overworld with cached terrain out to 128–256 chunks, Sodium 0.6.x active, no Iris shader pack active, and the reference PC.
*   **When:** The player flies rapidly across cached chunks under firework-boosted elytra flight (`~30–35 blocks/s`) or creative flight.
*   **Then:** Frame rate stays `>= 100 FPS`; no void holes open underfoot because cached LOD sections stay visible until Sodium commits each section's mesh upload; crossing real/LOD borders causes zero CPU tile remeshing.

### CUJ 2: Exploring Custom Overworld Terrain with Floating Islands

*   **Given:** A singleplayer Overworld using vanilla or custom terrain generation with floating islands, overhangs, and varied biomes.
*   **When:** The player visits new terrain, moves 128+ chunks away, and views it across day and night cycles.
*   **Then:** Visited chunks capture within the client tick budget; floating islands keep open air gaps underneath; surface colors remain distinct with directional relief shading, synchronized day/night sky tint, and properly scaled fog.

### CUJ 3: Editing Terrain and Updating Distant Views

*   **Given:** A cached Overworld area where the player mines, detonates TNT, or builds a structure.
*   **When:** Block updates burst across sections, and the player later travels past vanilla render distance and looks back.
*   **Then:** Edits coalesce in memory without breaking the `10 ms/frame` pacing budget or flushing per edit to SSD; after reloading or returning past vanilla render distance, the distant LOD view reflects the modified terrain shape.

### CUJ 4: Encountering Out-of-Scope Configurations and Dimensions Safely

*   **Given:** A player launches with an active Iris shader pack, toggles shaders mid-session, joins a remote multiplayer server, or travels to the Nether or End.
*   **When:** Rendering initializes, shader state flips, or the player changes server/dimension.
*   **Then:** VovKLod disables LOD rendering, frees allocated LOD VRAM on Iris activation (resuming cleanly when shaders turn off), renders no LOD geometry, posts a one-time notice for Iris or remote servers, stays idle in the Nether and End, and throws no unhandled exceptions.

### CUJ 5: Visiting Chunks Containing Unknown Modded Blocks

*   **Given:** A singleplayer Overworld containing custom mod blocks beyond vanilla `BlockColors` rules.
*   **When:** The player visits those chunks and views them later from LOD distance.
*   **Then:** VovKLod records each block's canonical `ResourceLocation` in cache storage and renders unknown modded blocks using solid `MapColor` shading instead of invisible holes.

### CUJ 6: Long Session Memory Stability and Safe Uninstall

*   **Given:** A player flies 10,000+ blocks, reloads or disconnects across 20 world sessions, presses `F3+T` to reload resource packs, and later uninstalls the mod JAR.
*   **When:** Off-heap memory, VRAM, and `.mca` files are measured across those steps.
*   **Then:** Memory remains within NFR bounds, unload drops tracked native and VRAM counters to `0` with process RSS within `+50 MB` of baseline, `F3+T` re-bakes client VRAM colors and refreshes tiles without altering disk caches, and vanilla `.mca` region files remain untouched.

## Technical Plan (Architecture)

VovKLod splits into five packages under `com.disareus.vovklod`: **`core`** (pure Java, zero Minecraft/LWJGL imports), **`producer`** (bounded client-thread extraction and edit coalescing), **`storage`** (pure-Java `32×32` chunk LZ4 region files and quota pruning), **`render`** (`AFTER_CUTOUT_BLOCKS` OpenGL renderer, `R32UI` readiness mask, tile coordinator, and static GL 3.3+ per-tile VBO/IBO cache), and **`platform`** (NeoForge 1.21.1 events, config, runtime guards, and Sodium 0.6.x Mixins).

```text
+------------------------------------------------------------------------------+
|                            platform (NeoForge + Sodium 0.6.x)                |
|  - ClientLevel/Overworld Events & Packet Mixins  - ChunkRenderReadinessBridge|
|  - RenderLevelStageEvent (AFTER_CUTOUT_BLOCKS)   - Config, F3 HUD, /lod cmds |
|  - Iris / Remote-Server / Dimension Guards       - OverworldLodSession       |
+--------------------+---------------------------------------+-----------------+
                     | client-thread poll (<= 0.5 ms/tick)   | section commit /
                     v -> 1-2 MIN_PRIORITY workers           | chunk unload / F3+A
+--------------------+-------------------+                   |
|               producer                 |                   |
|  - LiveChunkSnapshotExtractor          |                   |
|  - DirtyChunkDebouncer (1000 ms)       |                   |
+--------------------+-------------------+                   |
                     | immutable LodChunkSnapshot (16x16)    |
                     v (canonical ResourceLocation keys)     |
+--------------------+-------------------+                   |
|            core + storage              |                   |
|  - Bounded SpanColumns (K <= 6)        |                   |
|  - Dominant-Mode Downsampler (2x..16x) |                   |
|  - 32x32 FileChannel LZ4 Region Store  |                   |
|    (1-2 IO read, 1 IO write, atomic)   |                   |
+--------------------+-------------------+                   |
                     | LodTileMeshCoordinator                |
                     | (CompletableFuture IO -> mesh,        |
                     |  <= 4 uploads/frame, <= 768 MB VRAM)  |
                     v                                       v
+------------------------------------------------------------------------------+
|                       render (OpenGL 3.3+ / RX 580 Tuned)                    |
|  - Uniform 16x16-Chunk Render Tiles (2x..16x rings, +/-4 hysteresis)         |
|  - 128x128 Toroidal R32UI Readiness Mask (vertex collapse in .vert)          |
|  - AFTER_CUTOUT_BLOCKS Depth-Blit Copy + Reprojected gl_FragDepth (near=0.5) |
|  - Static GL 3.3+ Per-Tile VBO/IBO (glBufferData / glDrawElements)           |
+------------------------------------------------------------------------------+
```

### 1. Multi-Layer Terrain Model & Visual Readability (`core`)

*   **Bounded Vertical `SpanColumn` Instances:** Each `(x, z)` `1×1`-block column cell (distinct from a `16×16`-block Minecraft **chunk**) stores an ordered list of inclusive solid intervals `[yMin, yMax]` with top-face block ID, side-face block ID, biome ID, and surface flags. This preserves Overworld floating islands and overhangs without a full 3D voxel grid. At coarse MIP rings (`2×`, `4×`, `8×`, `16×` blocks per LOD cell), columns reduce to at most `K = 6` spans by merging narrow vertical air gaps while preserving the topmost sky-exposed surface and the largest overhang gaps.
*   **Uniform `16×16`-Chunk Render Tiles & Radial Rings:** Disk storage groups chunks into `32×32` regions, whereas GPU geometry groups `16×16` chunks (`256×256` blocks) into uniform render tiles to keep edit remeshes small. Concentric half-open rings assign one MIP stride per tile (`2×`: `[0, 64)`, `4×`: `[64, 128)`, `8×`: `[128, 192)`, `16×`: `[192, 256]` chunks; Sodium renders `1×`), keeping projected quads `>= 1.5` screen pixels wide. Tile ring selection applies `±4`-chunk hysteresis so camera oscillation along ring borders does not thrash meshes, and downward vertical skirts seal borders.
*   **Color Contrast & Ephemeral Vertex-Color Baking:**
    *   During `2×2` downsampling, parent cells pick the dominant-mode exposed surface material weighted by child surface area and height rather than averaging RGB channels.
    *   Disk caches persist only canonical block/biome `ResourceLocation` palettes. Client color evaluation happens once per resource reload into an immutable thread-safe `ColorSnapshot` built from block particle-icon sprites (falling back to `MapColor` when unreadable or world-dependent) gated by biome tint indices, then bakes RGB color and quantized relief/AO attributes into ephemeral vertices (darkening non-sky-exposed downward overhang faces). Reloading resource packs (`F3+T`) rebuilds `ColorSnapshot`, clears VRAM caches, and marks tiles dirty without modifying `.vlod` files.
*   **Water Precedence & Block Classification:** Water checks run before non-solid filtering so waterlogged blocks, kelp, and seagrass render as `OPAQUE_WATER` rather than ocean holes. Snow layers (`1..8`), solid blocks (including leaves, colored via `BlockColors`), and unknown modded blocks map deterministically while recording canonical `ResourceLocation` keys in storage.

### 2. Visited-Chunk Capture, Bounded Snapshots & Edit Coalescing (`producer`)

*   **Zero `ServerLevel` Coupling:** Producers emit immutable `LodChunkSnapshot` payloads carrying canonical `ResourceLocation` palettes. Neither `core`, `storage`, nor `render` imports `ServerLevel`, `ChunkGenerator`, or `LevelChunk`.
*   **Demand-Driven Perimeter Pull & Worker Sharing:** `LiveChunkSnapshotExtractor` maintains a deduplicated set of uncaptured loaded client Overworld coordinates. Each client tick, within `<= 0.5 ms/tick`, it drains the **farthest** uncaptured chunks first, copies non-empty chunk state and biome containers on the client thread, and dispatches extraction to the shared `1–2` `Thread.MIN_PRIORITY` `vovklod-worker-*` pool. Worker completion persists snapshots via `LodRegionStore#putDirtyChunk` and marks owning `LodTileMeshCoordinator` tiles `DIRTY`. Already-captured unmodified chunks skip extraction on unload; burst-unload overflow beyond budget increments diagnostic drop counters rather than breaking the client tick ceiling.
*   **Edit Debouncing:** Narrow block-update hooks mark modified `(chunkX, chunkZ)` coordinates in `DirtyChunkDebouncer`, which coalesces edits across a `1000 ms` window (capped at `16` flushes/tick) and flags affected `16×16` tiles `DIRTY`.

### 3. Canonical SSD Region Cache & Quota Management (`storage`)

*   **Location & Pure-Java Isolation:** `platform` resolves `IntegratedServer#getWorldPath(LevelResource.ROOT).resolve("vovklod_cache/overworld")` on singleplayer Overworld entry and passes that `Path` to pure-Java `storage` (`LodRegionStore`). Deleting a world deletes its LOD cache cleanly. Cache compatibility checks header `schemaVersion` without invalidating caches on world-seed or datapack changes.
*   **Pure-Java `32×32` `.vlod` Regions:** Each `.vlod` file stores `32×32` chunks (`1,024` TOC slots) in big-endian byte order compressed with Minecraft's bundled `org.lz4:lz4-java`, protected by header+palette+TOC `CRC32` and per-chunk `CRC32` checksums and bounded decompression ceilings.
*   **Concurrent Reads, Atomic Write-Back & Oldest-Modified Pruning:** `LodRegionStore` serves non-blocking reads through `1–2` `vovklod-io-read` threads and writes via `1` `vovklod-io-write` thread synchronized by striped per-region read/write locks and dirty write-back read-through. Dirty regions merge with existing region files and flush asynchronously when dirty region count exceeds a threshold, every `30 s`, on world save, or on close using `.tmp` + fsync + `ATOMIC_MOVE` replacement with bounded Windows lock retries. When cache disk size exceeds `maxCacheSizeMb` (default `2048 MB`), `LodRegionStore` prunes oldest-modified `.vlod` files outside **LOD render distance** (logging a warning if active-radius files alone exceed the cap).

### 4. Synchronized LOD-to-Sodium Section Handoff & OpenGL Pipeline (`render`, `platform`)

*   **`ChunkRenderReadinessBridge` Interface (Sodium 0.6.x Hard Dependency):** Sodium 0.6 Mixins live in `platform.mixin` with a `[0.6.0,0.7.0)` dependency. On the render thread, `MixinRenderSectionManager` marks every uploaded section ready via `uploadChunks` **including built-and-empty sections** (bounded to the active mask window), never clears readiness on occlusion culling or rebuild scheduling, clears chunk bits on removal, and clears the mask on Sodium reload (`F3+A`) or render-distance changes.
*   **`128×128` Toroidal `R32UI` Per-Section Mask (`<= 63` Chunks, `<= 32` Sections):** `ChunkReadinessTracker` normalizes sections against `level.getMinSection()`, bounds masking to `<= 32` vertical sections (`sectionYIndex >= 32` bypasses masking), centers a `128×128` `& 127`-wrapped window around min-corner `u_ReadinessOrigin = (camChunkX - 64, camChunkZ - 64)`, and clears stale rows/columns on recenter or teleport. Inner `2×`/`4×` tiles split vertical geometry along `16`-block section boundaries with strict per-`(cx, cz, sectionY)` vertex non-sharing so `lod_terrain.vert` collapses individual committed sections (`usampler2D`, `u_TileChunkOrigin`, `u_MaskedRdChunks`) cleanly without CPU remeshing or visible gaps/overlap.
*   **`AFTER_CUTOUT_BLOCKS` Depth-Blit Compositing & Scaled Fog:** `LodWorldRenderer` hooks `RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS` (after Sodium solid and cutout blocks finish writing depth). Before drawing LODs, it copies `MainRenderTarget` depth once via depth-only `glBlitFramebuffer` into a viewport-sized read-only `DEPTH_COMPONENT` texture—eliminating OpenGL read/write depth feedback loops without allocating a full-color FBO. The LOD shader draws with `near = 0.5, far = max(6144.0, lodRenderDistanceChunks * 16.0 * 1.5)` to avoid underfoot clipping and preserve 24-bit depth resolution out to 256+ chunks, compares linear depth against `u_VanillaDepthTex` (`discard` if `vanillaLinearDepth <= lodLinearDepth`), writes reprojected vanilla-space `gl_FragDepth` where closer than sky (`vanillaDepth == 1.0`), applies `u_SkyLightTint` from `ClientLevel#getSkyDarken`, and scales atmospheric fog to `lodRenderDistanceChunks * 16.0`.
*   **Tile Mesh Orchestration:** `LodTileMeshCoordinator` owns `16×16` tile states (`UNLOADED`, `DIRTY`, `MESHING`, `READY`), ring stride selection with `±4`-chunk hysteresis, non-blocking `CompletableFuture` read-to-mesh continuations on the shared `1–2` `vovklod-worker-*` pool, epoch cancellation tokens, and `<= 4` GPU uploads/frame.
*   **Static GL 3.3+ Per-Tile VBO/IBO Submission:** Each resident `16×16` tile maps `1:1` to static OpenGL 3.3+ VAO/VBO/IBO handles uploaded via `glBufferData(GL_STATIC_DRAW)` and drawn via `glDrawElements` (`~150–250` visible draws/frame) with camera-relative `u_TileRelOrigin` and explicit GL state save/restore (`RenderSystem` + `GL11.glGetInteger`). See `Alternative K` for why persistent-mapped multi-draw paths were rejected.

### 5. Memory Ownership, Safe Fallbacks & Observability (`render`, `platform`, `storage`)

*   **Two-Tier Cache & `OverworldLodSession` Serialization:** Durable data lives only in `.vlod` disk files (plus dirty write-back entries) and capped VRAM tile buffers (`TileVramCache`, access-order `LinkedHashMap <= 768 MB`, protecting current-frame draws and skipping/clamping farthest tiles if frustum-visible geometry reaches the ceiling). Workers borrow fixed reusable direct buffer pairs (`4 MB` vertex + `1.5 MB` index per worker, `<= 64 MB` ceiling, adaptive `K` fallback if exceeded). `OverworldLodSession` owns storage, coordinator, producer, and renderer; before `ClientLevel` closes, it synchronously snapshots pending `DirtyChunkDebouncer` edits, cancels unstarted writes, drains active `.vlod` commits, frees native/GL allocations, and serializes any Overworld reopen behind its pending `closeFuture`.
*   **Runtime Scope Guards:**
    *   **Iris Shaders:** Uses `ModList.get().isLoaded("iris")` and an isolated optional compat wrapper calling `IrisApi#isShaderPackInUse()`. When shaders activate, VovKLod suspends LOD drawing, frees VRAM, calls `LodTileMeshCoordinator#invalidateAllGpuTiles()`, and emits a one-time notice while keeping visited-chunk capture running; when shaders turn off, tiles re-upload cleanly.
    *   **Remote Servers & Other Dimensions:** Self-disables outside local singleplayer `minecraft:overworld` sessions without errors.
*   **Diagnostics & Minimal User Controls:** Registers `CrashReportCallables`, F3 HUD counters, `/lod debug overlay`, `/lod debug stats`, and `/lod purge`, while keeping `vovklod-client.toml` to four controls (`lodRenderDistanceChunks`, `maxCacheSizeMb`, `enableRendering`, `enableCapture`). GPU pass timings are measured with external profilers (RenderDoc / AMD Radeon GPU Profiler) rather than adding in-frame GL timer query overhead.

## Alternatives Considered

### Alternative A: Forking Distant Horizons 2.x or `voxy-neoforge`

*   **Pros:** Reuses existing 1.21.1 NeoForge and Sodium adapters without building a renderer from scratch.
*   **Cons:** Distant Horizons couples its renderer to background worldgen, RGB-averaged shading, and SQLite storage; `voxy-neoforge` (a GL 4.6 voxel LOD mod) targets driver features carrying stability risks on Windows AMD Polaris (`atigl6xx.dll`).
*   **Decision:** Rejected — building a focused visited-only Overworld pipeline gives direct control over per-section Sodium masking, dominant-mode color contrast, pure-Java `.vlod` regions, and teardown invariants.

### Alternative B: Non-Goal Deferrals (`v1.1`/`v2.0`: Background Worldgen, Vanilla Renderer, Nether/End, Translucent Water)

*   **Pros:** Broader initial feature coverage without Sodium or single-dimension constraints.
*   **Cons:** Prematurely adds `NoiseRouter` thread-safety and custom-generator gaps, doubles `SectionRenderDispatcher` vs `RenderSectionManager` Mixin maintenance, requires Nether `Y = 127` bedrock slicing / End clipping, and doubles ocean span counts before core Overworld LOD stability is verified.
*   **Decision:** Deferred to v1.1/v2.0 as documented in `Non-Goals` — visited-only ingestion captures exact block states from any custom Overworld generator without worldgen CPU contention and limits Mixin hooks to `RenderSectionManager`.

### Alternative C: Single-Layer 2.5D Heightmap

*   **Pros:** Minimal memory footprint and trivial downsampling.
*   **Cons:** Flattens overhangs into pillars and deletes floating islands.
*   **Decision:** Rejected — fails CUJ 2 multi-layer terrain readability.

### Alternative D: Chunky-Style `.mca` Pre-Generation or Un-Decimated Chunk Caching (Bobby / Farsight Pattern)

*   **Pros:** Full vanilla chunk fidelity on revisit or zero decimation loss.
*   **Cons:** Full `.mca` generation creates multi-gigabyte SSD bloat and CPU contention; un-decimated chunk meshes (as in Bobby or Farsight) exceed 8 GB JVM heap and RX 580 triangle/VRAM ceilings well below 256 chunks.
*   **Decision:** Rejected — compact visited-only `.vlod` regions with `2×..16×` decimated span tiles meet SSD, RAM, and `100+ FPS` budgets.

### Alternative E: Persisting Baked RGB Colors or Raw Runtime Block IDs

*   **Pros:** Avoids disk string palettes and client color baking.
*   **Cons:** Breaks across mod updates, breaks `F3+T` resource-pack reloads, and prevents v2.0 server streaming.
*   **Decision:** Rejected — canonical `ResourceLocation` palettes keep storage pack-independent and forward-compatible.

### Alternative F: CPU Tile Remeshing on Real/LOD Chunk Border Crossings

*   **Pros:** Eliminates GPU section-mask shaders and reduces submitted inner-ring vertices.
*   **Cons:** Fast flight flips 60–100 border chunks per second, causing continuous CPU remesh churn and frame-time spikes.
*   **Decision:** Rejected — `128×128` toroidal `R32UI` vertex masking handles transitions in O(1) without CPU remeshing.

### Alternative G: Embedded Native Databases (SQLite / RocksDB)

*   **Pros:** Built-in indexing and transactional WAL semantics.
*   **Cons:** Adds native heap allocations outside JVM tools, native packaging risk, and Windows file-lock hazards.
*   **Decision:** Rejected — pure-Java `FileChannel` regions with `CRC32` validation and `.tmp` atomic moves avoid third-party JNI native allocations.

### Alternative H: Central `.minecraft` Cache, `16×16` Zstd Regions, or Multi-Ring Pre-Downsampled Summaries

*   **Pros:** Keeps world save folders smaller, Zstd compresses slightly tighter, and pre-downsampled summaries skip decoding `1×` chunks on outer-ring loads.
*   **Cons:** Central paths leave orphaned files when worlds are deleted, Zstd adds flight decode CPU, manual-only pruning overflows 512 GB SSDs, and adding `4×`/`8×`/`16×` summaries introduces `32×32`-region vs `16×16`-tile misalignment and partial-edit invalidation complexity before `1×` chunk loads are shown to bottleneck.
*   **Decision:** Rejected for v1.0 — per-world `saves/<world>/vovklod_cache/overworld/` with uniform `32×32` LZ4 regions and `mtime` pruning under `2048 MB` keeps one clean loading path.

### Alternative I: Dedicated Full-Color LOD FBO vs. Depth-Only Blit Copy + Reprojected `gl_FragDepth`

*   **Pros:** A dedicated color+depth FBO cleanly isolates LOD passes without touching vanilla depth until a fullscreen composite shader blends sky pixels.
*   **Cons:** Allocates an extra full-resolution `RGBA8`+`DEPTH24` framebuffer and requires a fullscreen blend pass every frame.
*   **Decision:** Rejected — copying `MainRenderTarget` depth via one depth-only `glBlitFramebuffer` and writing projected vanilla `gl_FragDepth` eliminates OpenGL read/write feedback loops and protects downstream water/clouds with lower VRAM overhead.

### Alternative J: Separate Extraction/Meshing Thread Pools vs. Non-Blocking `CompletableFuture` Continuations

*   **Pros:** Dedicated compute pools physically isolate background extraction from tile meshing.
*   **Cons:** Adds extra thread scheduling overhead on 6-core Ryzen 5600 CPUs alongside Minecraft/Sodium workers.
*   **Decision:** Rejected — sharing `1–2` `MIN_PRIORITY` workers with non-blocking `CompletableFuture` read-to-mesh continuations keeps CPU threads bounded while preventing disk waits from stalling captures.

### Alternative K: Persistent-Mapped MDI Rings, SSBO Readiness, or Skirtless Tiles

*   **Pros:** `glMultiDrawElementsIndirect` lowers draw call counts; omitting skirts cuts vertex counts.
*   **Cons:** GL 4.4+ persistent mapping and `glFenceSync` rings carry AMD Polaris (`atigl6xx.dll`) flicker, Timeout Detection and Recovery (TDR) crash risks, per-draw SSBO indirection, and custom slab sub-allocation for ~150–250 visible tiles/frame; omitting skirts leaves 1-pixel cracks along sloped borders.
*   **Decision:** Rejected — restricts the OpenGL surface to GL 3.3+ static per-tile VBO/IBO calls (`glBufferData`/`glDrawElements`) managed by `TileVramCache` (`<= 768 MB`), `R32UI` masking, and vertical skirts.

## Risks & Mitigations

| Risk | Category | Impact | Mitigation |
| :--- | :--- | :--- | :--- |
| OpenGL depth feedback loop, `near` clipping, or downstream water/cloud depth conflict | Graphics / Correctness | Corruption on `atigl6xx.dll`, underfoot holes, or broken water/cloud sorting | Copy `MainRenderTarget` depth once via `glBlitFramebuffer` after `AFTER_CUTOUT_BLOCKS`, lower `near = 0.5`, compare linear depth, and project `gl_FragDepth` into vanilla depth space. |
| Untrusted or malformed `.vlod` files (inflated LZ4 payloads, oversized palettes/TOCs) | Security / Reliability | Client OOM crash or corrupted terrain | Validate `magic`, `schemaVersion`, and header+palette+TOC `CRC32` before allocating; enforce unsigned bounds (`maxPaletteEntries = 65535`, `maxUncompressedChunkBytes = 262144`, `tocLength = 1024`); discard invalid chunks/files with warnings. |
| Sodium 0.6.x internal signature drift (`RenderSectionManager`) or `F3+A` stale bits | Compatibility | Mixin crash or invisible terrain | Pin `[0.6.0,0.7.0)` in `neoforge.mods.toml`, isolate hooks in `platform.mixin` with verified Phase 6 descriptors, check window bounds in `uploadChunks`, and clear mask on reload (`F3+A`). |
| Dense `K = 6` staging overflow or frustum-visible VRAM exceeding `768 MB` | Scalability | Buffer overflow or eviction thrashing | Enforce `1:1` tile-to-VBO/IBO mapping with adaptive `K` span reduction above staging pair size, protect active draws in `TileVramCache`, and skip/clamp farthest tiles near `768 MB`. |
| Dimension-switch teardown writer race or `/tp` burst uncaptured-unload drops | Reliability / Data Loss | Windows file lock errors or missing regions after teleport | Snapshot pending debounced edits before `ClientLevel` closes, serialize any Overworld reopen behind `closeFuture`, bound extraction to `<= 0.5 ms/tick`, and expose burst-drop diagnostics. |
| Custom Overworld terrain taller than 32 vertical sections (`> 512` blocks) | Scope / Compatibility | Out-of-range section masking artifacts | Normalize against `level.getMinSection()`, bound v1.0 readiness masking to `<= 32` sections, and bypass mask bits when `sectionYIndex >= 32`. |

## Future Improvements

*   **v1.1 Idle Background Expansion:** Thread-local `NoiseBasedChunkGenerator` sampler (throttled by player speed, milliseconds-per-tick [MSPT], and Sodium queue depth) and `/lod pregen` without writing `.mca` files.
*   **v1.1 Translucent Water & Nether/End Support:** Translucent LOD water pass over seafloors, End island support, and camera-relative Nether bedrock ceiling slicing.
*   **v2.0 Multiplayer Server-Side LOD Streaming:** Server-side `NetworkLodProducer` streaming canonical compressed chunk/macro-tile payloads reusing `.vlod` schemas.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

All files belong to a new Gradle project (`net.neoforged.moddev`, Java 21, Minecraft `1.21.1`, NeoForge `21.1.72`, Sodium `[0.6.0,0.7.0)`) organized into five packages (`core`, `producer`, `storage`, `render`, `platform`). Each phase concludes with an executable Gradle gate.

### Target Files to Create

#### Phase 1: Build Skeleton, Entrypoint, Manifest & Localization
*Phase Gate:* `./gradlew build` compiles the `@Mod` entrypoint skeleton and packages `neoforge.mods.toml` and localization files under `-Xlint:all,-processing,-serial`.

##### 1. `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.properties`, `gradle/wrapper/gradle-wrapper.jar` (Create)
*   **Type / Scope**: Gradle `8.10.2` wrapper bootstrap files.
*   **Proposed Changes**: Pin `distributionUrl` to Gradle `8.10.2` for reproducible `./gradlew` builds.

##### 2. `settings.gradle` (Create)
*   **Type / Scope**: Gradle plugin settings.
*   **Proposed Changes**: Configure `pluginManagement` repositories (`https://maven.neoforged.net/releases`, Gradle Plugin Portal) and `rootProject.name = 'vovklod'`.

##### 3. `gradle.properties` (Create)
*   **Type / Scope**: Build version properties.
*   **Proposed Changes**: Define `mod_version=0.1.0`, `minecraft_version=1.21.1`, `neo_version=21.1.72`, `moddev_version=2.0.78`, `sodium_version_range=[0.6.0,0.7.0)`, `sodium_dev_version=mc1.21.1-0.6.5-neoforge`, `lz4_version=1.8.0`, `junit_version=5.11.3`, `mockito_version=5.14.2`, `mod_id=vovklod`, and `mod_group_id=com.disareus.vovklod`.

##### 4. `build.gradle` (Create)
*   **Type / Scope**: Gradle build script.
*   **Proposed Changes**: Apply `net.neoforged.moddev` and `jacoco` (informational coverage report only; no failure gate). Configure `neoForge { version = neo_version; mods { "${mod_id}" { sourceSet(sourceSets.main) } }; unitTest { enable(); testedMod = mods."${mod_id}" }; runs { client { client() } } }`. Add Modrinth Maven (`https://api.modrinth.com/maven`) with `implementation "maven.modrinth:sodium:${sodium_dev_version}"`, declare `implementation "org.lz4:lz4-java:${lz4_version}"` explicitly (without bundling a duplicate via `jarJar`), configure JUnit 5 (`useJUnitPlatform()`), `-Xlint:all,-processing,-serial`, Mockito (with `-javaagent` JVM test arg for Java 21), and OS-detected LWJGL natives (`org.lwjgl:lwjgl` and `org.lwjgl:lwjgl-jemalloc` `testRuntimeOnly` classifiers matching Minecraft 1.21.1's LWJGL version).

##### 5. `src/main/resources/META-INF/neoforge.mods.toml` (Create)
*   **Type / Scope**: NeoForge 1.21.1 mod manifest.
*   **Proposed Changes**: Declare `modLoader="javafml"`, `loaderVersion="[4,)"`, `license="MIT"`, `[[mods]]` (`modId="vovklod"`, `version="${mod_version}"`), and `[[dependencies.vovklod]]` (`type="required"`, `side="CLIENT"`, `ordering="NONE"` / `"AFTER"` for `sodium`) for `neoforge` (`[21.1.72,)`), `minecraft` (`[1.21.1]`), and `sodium` (`[0.6.0,0.7.0)`). (`[[mixins]] config="vovklod.mixins.json"` is added in Phase 6.)

##### 6. `src/main/java/com/disareus/vovklod/platform/VovklodMod.java` (Create)
*   **Type / Scope**: NeoForge `@Mod(value = "vovklod", dist = Dist.CLIENT)` skeleton entrypoint.
*   **Proposed Changes**: Add the constructor accepting `IEventBus` and `ModContainer` so `./gradlew build` produces a loadable mod JAR; Phase 6 wires config, listeners, reload callbacks, commands, and crash callables.

##### 7. `src/main/resources/assets/vovklod/lang/en_us.json` (Create)
*   **Type / Scope**: English client localization.
*   **Proposed Changes**: Define keys `vovklod.notice.iris_disabled`, `vovklod.notice.multiplayer_disabled`, `vovklod.notice.quota_softcap`, `vovklod.config.lodRenderDistanceChunks`, `vovklod.config.maxCacheSizeMb`, `vovklod.config.enableRendering`, `vovklod.config.enableCapture`, `vovklod.hud.stats`, `vovklod.command.debug.overlay`, `vovklod.command.debug.stats`, `vovklod.command.purge.started`, `vovklod.command.purge.completed`, and `vovklod.command.purge.unavailable`.

##### 8. `src/main/resources/assets/vovklod/lang/uk_ua.json` (Create)
*   **Type / Scope**: Ukrainian client localization.
*   **Proposed Changes**: Mirror the exact translation key set of `en_us.json` in Ukrainian.

---

#### Phase 2: Pure-Java `core` Data Model, Downsampler, Mesher & Readiness State Machine
*Phase Gate:* `./gradlew test --tests "com.disareus.vovklod.core.*"` passes with zero Minecraft/LWJGL imports inside `com.disareus.vovklod.core`.

##### 9. `src/main/java/com/disareus/vovklod/core/model/CanonicalPalette.java` (Create)
*   **Type / Scope**: Pure-Java bi-directional string-key registry.
*   **Proposed Changes**: Maintain thread-safe `String <-> int` mappings for canonical resource keys (blocks and biomes as separate registries). Enforce `maxPaletteEntries = 65,535`: when an insertion would exceed `65,535` distinct keys in one region, return canonical fallback IDs (`0 = "minecraft:air"` / `"vovklod:mapcolor_fallback"` or `"minecraft:plains"` for biomes) and log a bounded warning instead of throwing an exception at runtime.

##### 10. `src/main/java/com/disareus/vovklod/core/model/SpanColumn.java` (Create)
*   **Type / Scope**: Pure-Java vertical terrain column representation.
*   **Proposed Changes**: Store spans sorted ascending by inclusive integer heights `[yMin, yMax]` (`yMin <= yMax`), `topBlockId` (exposed block at `yMax`), `sideBlockId` (mode solid block ID along `[yMin, yMax]`, breaking ties toward highest Y), `biomeId`, and `flags` (`bit 0 = SKY_EXPOSED`, `bit 1 = WATER`). Cap `1×` columns at `<= 32` spans before serialization and enforce `K <= 6` spans at coarse MIPs by first merging adjacent spans separated by a gap smaller than `stride` (`lower.yMax + 1 + stride > upper.yMin`). If `count > K` remains, iteratively merge the adjacent pair with the smallest vertical gap (tie-break: largest merged thickness `yMax - yMin + 1`, then highest `yMax`), retaining the topmost span's `topBlockId` and ORing `flags`.

##### 11. `src/main/java/com/disareus/vovklod/core/model/LodChunkSnapshot.java` (Create)
*   **Type / Scope**: Immutable per-chunk producer/storage DTO.
*   **Proposed Changes**: Contain `chunkX`, `chunkZ`, transient monotonic `long revision` (not persisted), separate block/biome `CanonicalPalette` references, and `SpanColumn[256]` indexed `(localZ * 16) + localX`. Prohibit `ServerLevel` and `LevelChunk` imports.

##### 12. `src/main/java/com/disareus/vovklod/core/downsample/DominantModeDownsampler.java` (Create)
*   **Type / Scope**: Pure-Java LOD MIP builder (`2×`, `4×`, `8×`, `16×`).
*   **Proposed Changes**: Align `2×2` horizontal child cells to `(x & ~1, z & ~1)` per MIP step. Across the 4 child columns, cluster spans whose `[yMin, yMax]` ranges overlap or satisfy `gap < stride` (preserving floating-island separation when `gap >= stride`). Weight each candidate `topBlockId`, `sideBlockId`, and `biomeId` by child solid height or exposed top-surface count to select the mode without RGB averaging, OR span `flags`, and apply `SpanColumn` `K <= 6` reduction.

##### 13. `src/main/java/com/disareus/vovklod/core/mesh/ColorResolver.java` (Create)
*   **Type / Scope**: Pure-Java color lookup callback interface.
*   **Proposed Changes**: Define `int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace)` returning packed `0xRRGGBB` so `LodMeshBuilder` resolves colors without importing Minecraft client classes.

##### 14. `src/main/java/com/disareus/vovklod/core/mesh/LodMeshBuilder.java` (Create)
*   **Type / Scope**: Pure-Java `16×16`-chunk tile mesher & ring selector.
*   **Proposed Changes**: Map nearest-chunk tile Chebyshev distance to half-open rings (`[0, 64) -> 2×`, `[64, 128) -> 4×`, `[128, 192) -> 8×`, `[192, 256] -> 16×`). Emit `uint32` indices (CCW winding), downward skirts of height `= stride` along height-stepped cell edges and unconditional tile borders (clamping skirt bottom Y to `Math.max(minBuildHeight, yTop - stride)`), and vertical faces/skirts split at `16`-block section Y boundaries for all `2×` and `4×` tiles with strict per-`(cx, cz, sectionY)` non-sharing vertex ownership. Pack a unified 16-byte vertex struct into caller-supplied direct `ByteBuffer`s:
    *   Bytes `0..5`: `uint16` tile-local quantized coords `(x, y - minBuildHeight, z)` (`x, z in 0..256`).
    *   Bytes `6..7`: `uint16` packed attribute `localChunkX:4 | localChunkZ:4 | sectionYIndex:5 | normalIdx:3`, identical across all 4 quad vertices, where `(localChunkX, localChunkZ)` derives from the owning cell `(cellX >> 4, cellZ >> 4)`, `sectionYIndex = clamp((y - minBuildHeight) >> 4, 0, 31)` (`+Y` cap uses `(yMax - minBuildHeight) >> 4`, `-Y` cap uses `(yMin - minBuildHeight) >> 4`, vertical faces inside `[sMin, sMax]` belong strictly to section `s`), and `normalIdx` encodes `0=+Y, 1=-Y, 2=+Z, 3=-Z, 4=+X, 5=-X`.
    *   Bytes `8..11`: `RGBA8` (`RGB` supplied by `ColorResolver` + `A` storing quantized 6-face shade `[+Y=1.0, -Y=0.5 (or 0.35 when !SKY_EXPOSED overhang), ±Z=0.8, ±X=0.6]` × 4-level neighbor-slope AO `[1.0, 0.85, 0.70, 0.55]` computed from 3 adjacent upper neighbors).
    *   Bytes `12..15`: `uint32` flags (`bit 0 = skirtFlag`, `bit 1 = skyExposedFlag`).

##### 15. `src/main/java/com/disareus/vovklod/core/readiness/ChunkReadinessTracker.java` (Create)
*   **Type / Scope**: Pure-Java `128×128` toroidal per-section readiness bitmask state machine.
*   **Proposed Changes**: Initialize `minSectionY`, clamp `sectionsCount = Math.min(levelSectionsCount, 32)` (logging a warning if `> 32`), and bound `maskedRdChunks <= 63`. Maintain a `128×128` `& 127`-indexed `int[]` mask window anchored at min-corner `(originChunkX, originChunkZ) = (camChunkX - 64, camChunkZ - 64)`. Implement `onSectionCommitted(cx, cy, cz)` (checking `(cx, cz)` bounds, setting bit `cy - minSectionY` when `0 <= idx < sectionsCount`, including empty sections), `onChunkUnloaded(cx, cz)` (clearing entry), `recenter(camChunkX, camChunkZ)` (clearing wrapped rows/columns, or calling `reset()` when teleport delta `>= 128`), `reset()`, and `drainDirtyTexels(...)` for GPU upload without tracking per-tile `100%-ready` state.

##### 16. `src/test/java/com/disareus/vovklod/core/SpanColumnAndDownsamplerTest.java` (Create)
*   **Type / Scope**: Unit tests (`core`).
*   **Proposed Changes**: Verify `CanonicalPalette` thread safety and fallback IDs on `65,535`-entry overflow; verify `SpanColumn` inclusive `[yMin, yMax]`, `1×` `<= 32` cap, gap-merge thresholds, deterministic `K > 6` reduction, and `sideBlockId` selection; verify `DominantModeDownsampler` `2×2` clustering and mode selection; verify `LodMeshBuilder` 16-byte packing (negative Overworld `y = -64` offset, `minBuildHeight` skirt clamp, `+X/+Z` owning-cell `localChunkX/Z`, `-Y` cap `sectionYIndex`, AO levels), unconditional border skirts, `2×`/`4×` section splits, and ring distances `64, 128, 192, 256`.

##### 17. `src/test/java/com/disareus/vovklod/core/ChunkReadinessTrackerTest.java` (Create)
*   **Type / Scope**: Unit tests (`core`).
*   **Proposed Changes**: Verify negative Overworld section indices (`-4..19`), `minSectionY` normalization, empty-section bit commits, ignoring `sectionYIndex >= 32`, out-of-window bounds rejection, `& 127` negative coordinate wrap, `onChunkUnloaded` clearing, `recenter()` wrapped row/column clearing + `reset()` on teleports, and `maskedRdChunks <= 63` clamp.

---

#### Phase 3: Pure-Java `storage` Region Codec & Quota Store
*Phase Gate:* `./gradlew test --tests "com.disareus.vovklod.storage.*"` passes with zero Minecraft/LWJGL imports inside `com.disareus.vovklod.storage`.

##### 18. `src/main/java/com/disareus/vovklod/storage/VlodRegionFile.java` (Create)
*   **Type / Scope**: Pure-Java `FileChannel` `32×32` chunk region codec.
*   **Proposed Changes**: Read and write big-endian `r.<rx>.<rz>.vlod` files using Minecraft's bundled `org.lz4:lz4-java` (`LZ4Factory.fastestJavaInstance()` with `Throwable` fallback to `LZ4Factory.safeInstance()`):
    *   **Header (20 bytes):** `magic` (`uint32 = 0x564C4F44`), `schemaVersion` (`uint16 = 1`), `flags` (`uint16 = 0`), `paletteByteLength` (`uint32`), `tocOffset` (`uint32`), `headerPaletteTocCrc32` (`uint32` over header bytes `0..15` + palette + TOC).
    *   **Split Palettes:** `uint16 blockCount` + (`uint16 len` + UTF-8 block string), then `uint16 biomeCount` + (`uint16 len` + UTF-8 biome string), each capped at `<= 65,535`.
    *   **1,024-Entry TOC (`16` bytes/entry, indexed `(localZ * 32) + localX`):** `dataOffset` (`uint32`), `compressedLen` (`uint32`, `0` = absent chunk), `uncompressedLen` (`uint32 <= 262,144`), `chunkCrc32` (`uint32` over uncompressed chunk bytes). Validate all `uint32` offsets/lengths via `Integer.toUnsignedLong(...)`.
    *   **Uncompressed Chunk Payload:** `256` `SpanColumn`s sequentially; per column: `uint8 spanCount` (`<= 32`), then per span: `int16 yMin`, `int16 yMax`, `uint16 topBlockId`, `uint16 sideBlockId`, `uint16 biomeId`, `uint8 flags`.
    *   **Atomic Commit & Validation:** Verify header `CRC32` and bounds before allocating buffers; write `.tmp` + `FileChannel.force(true)` + `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` with bounded Windows lock retries; discard corrupt chunks with warnings while preserving valid siblings.

##### 19. `src/main/java/com/disareus/vovklod/storage/LodRegionStore.java` (Create)
*   **Type / Scope**: `AutoCloseable` pure-Java storage coordinator.
*   **Proposed Changes**: Accept `Path cacheRoot` (`saves/<world>/vovklod_cache/overworld/`). Expose: `CompletableFuture<Optional<LodChunkSnapshot>> loadChunk(int cx, int cz)`, `void putDirtyChunk(LodChunkSnapshot snapshot)`, `void updateActiveRadius(int camChunkX, int camChunkZ, int lodRadiusChunks)`, `int flushDirty(int maxRegions)`, `CompletableFuture<Void> purgeAll()`, `CompletableFuture<Void> closeAsync()`, and `void close()`. Use `1–2` `vovklod-io-read` threads and `1` `vovklod-io-write` thread guarded by striped per-region `ReadWriteLock`s. Serve dirty write-back entries on read-through. In `flushDirty`, remap per-snapshot palette IDs into a unified region palette and read-modify-write merge existing on-disk chunks in the region; flush when dirty region count exceeds threshold, every `30 s`, on world save, and drain all queued writes on `close()`. In `purgeAll()`, clear in-memory dirty write-back entries under the write lock before deleting `.vlod` files. Prune oldest-modified (`lastModifiedTime`) `.vlod` files outside **LOD render distance** when disk usage exceeds `maxCacheSizeMb` (`2048 MB`), logging `vovklod.notice.quota_softcap` if active-radius files alone exceed the cap.

##### 20. `src/test/java/com/disareus/vovklod/storage/VlodRegionAndQuotaTest.java` (Create)
*   **Type / Scope**: Unit tests (`storage` + import-boundary check).
*   **Proposed Changes**: Test `32×32` LZ4 round-trips, `CRC32` (header `0..15`+palette+TOC and uncompressed chunk) corruption discard + sibling preservation, forged `uncompressedLen > 262,144` / `palette > 65,535` rejection, `schemaVersion` mismatch drop, read-modify-write chunk merging + palette remapping, `purgeAll()` dirty reset, `.tmp` atomic move, striped read/write concurrency, LOD-radius oldest-modified pruning + soft-cap warning, and verify `src/main/java/com/disareus/vovklod/core` and `storage` contain zero imports matching `net.minecraft.`, `com.mojang.`, `org.lwjgl.`, or `net.neoforged.`.

---

#### Phase 4: Client-Thread `producer` Extraction & Debouncing
*Phase Gate:* `./gradlew test --tests "com.disareus.vovklod.producer.*"` passes.

##### 21. `src/main/java/com/disareus/vovklod/producer/LiveChunkSnapshotExtractor.java` (Create)
*   **Type / Scope**: Client-thread chunk snapshot extractor & classifier.
*   **Proposed Changes**: Maintain a `LongOpenHashSet` of uncaptured Overworld client chunk coordinates populated on load and dropped cleanly when captured or unloaded cleanly. Drain coordinates **farthest-from-camera first** on `ClientTickEvent.Post` within `<= 0.5 ms/tick`, increment a telemetry counter for any uncaptured chunks dropped during burst unloads (no synchronous client-thread extraction fallback), copy non-empty sections (`!section.hasOnlyAir()`) via `LevelChunkSection#getStates().copy()` and `getBiomes().copy()`, and dispatch onto the shared `1–2` `Thread.MIN_PRIORITY` `vovklod-worker-*` pool. On workers: classify each block strictly in precedence `(1) state.getFluidState().is(FluidTags.WATER) -> OPAQUE_WATER; (2) !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty() || state.is(Blocks.SNOW) -> OPAQUE_TERRAIN; (3) else -> IGNORED_NON_SOLID`; sample `LevelChunkSection#getBiomes()` at section-local quart coords `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)`; merge contiguous non-`IGNORED_NON_SOLID` blocks into vertical spans with `bit 0 = SKY_EXPOSED` set only on the topmost span per column; discard `BlockState`/`Biome` copies; call `LodRegionStore.putDirtyChunk(snapshot)`; and mark the owning `LodTileMeshCoordinator` tile `DIRTY`.

##### 22. `src/main/java/com/disareus/vovklod/producer/DirtyChunkDebouncer.java` (Create)
*   **Type / Scope**: Edit coalescing scheduler.
*   **Proposed Changes**: Accept an injectable `LongSupplier clockMs` (default `System::currentTimeMillis`). Track edited `(chunkX, chunkZ)` timestamps, coalesce repeated edits for `1000 ms`, flush at most `16` chunks per `ClientTickEvent.Post` into `LiveChunkSnapshotExtractor`, provide `flushAllSync()` for pre-teardown capture before `ClientLevel` closes, flush immediately on unload, and mark owning `LodTileMeshCoordinator` `16×16` tiles `DIRTY`.

##### 23. `src/test/java/com/disareus/vovklod/producer/ProducerAndDebouncerTest.java` (Create)
*   **Type / Scope**: Unit tests (`producer`).
*   **Proposed Changes**: Test `LiveChunkSnapshotExtractor` uncaptured set prioritization (farthest first), `<= 0.5 ms/tick` cap, burst-unload drop counter, water precedence, snow `1..8` & leaves `OPAQUE_TERRAIN` handling, section-local `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)` biome sampling, contiguous span merging, and `putDirtyChunk` -> tile `DIRTY` handoff; test `DirtyChunkDebouncer` using injected `LongSupplier` time steps (`1000 ms` coalesce, `16`/tick throttle, `flushAllSync()`).

---

#### Phase 5: OpenGL `render` Pipeline, Shaders & Memory Pools
*Phase Gate:* `./gradlew test --tests "com.disareus.vovklod.render.*"` passes (headless LWJGL `MemoryUtil` natives on `testRuntimeOnly`).

##### 24. `src/main/resources/assets/vovklod/shaders/lod_terrain.vert` (Create)
*   **Type / Scope**: GLSL 3.30+ vertex shader.
*   **Proposed Changes**: Unpack the 16-byte vertex layout, bias `y` by `u_MinBuildHeight`, compute camera-relative world position via `u_TileRelOrigin`, compute integer world chunk `ivec2 worldChunk = u_TileChunkOrigin + ivec2(localChunkX, localChunkZ)`, check bounds against min-corner `u_ReadinessOrigin` (`[0, 128)`) and Chebyshev `<= u_MaskedRdChunks`, sample `texelFetch(u_ReadinessTex, worldChunk & 127, 0)` on `uniform usampler2D u_ReadinessTex`, collapse committed sections (`sectionYIndex < 32 && (mask & (1u << sectionYIndex)) != 0u`) to invalid clip coords (`vec4(2.0, 2.0, 2.0, 1.0)`), project via `u_LodViewProj`, and pass packed color, relief/AO, skirt flag, and camera distance (`lodEyeZ`) to fragment stage.

##### 25. `src/main/resources/assets/vovklod/shaders/lod_terrain.frag` (Create)
*   **Type / Scope**: GLSL 3.30+ fragment shader.
*   **Proposed Changes**: Sample copied `u_VanillaDepthTex` at `gl_FragCoord.xy / u_ViewportSize`; convert both `vanillaDepth` (`u_VanillaNear`, `u_VanillaFar`) and `lodEyeZ` to linear view depth and `discard` if `vanillaDepth < 1.0 && vanillaLinearDepth <= lodLinearDepth`; write `gl_FragDepth = clamp(projectVanillaDepth(lodEyeZ, u_VanillaNear, u_VanillaFar), 0.0, 0.999999)` when `vanillaDepth == 1.0`; shade `RGB8` by quantized shade/AO + `u_SkyLightTint`; blend scaled fog (`u_FogColor`, `u_FogStart`, `u_FogEnd`); and apply `u_DebugOverlay` readiness/ring tint when enabled.

##### 26. `src/main/java/com/disareus/vovklod/render/gl/LodShaderProgram.java` (Create)
*   **Type / Scope**: `AutoCloseable` shader program wrapper (reusing Blaze3D `ShaderInstance` where viable or wrapping GL 3.3+ compile/link cleanly).
*   **Proposed Changes**: Compile and link `lod_terrain.vert` and `lod_terrain.frag`, cache uniform locations (`u_MinBuildHeight`, `u_TileRelOrigin`, `u_TileChunkOrigin`, `u_ReadinessOrigin`, `u_MaskedRdChunks`, `u_ReadinessTex`, `u_VanillaDepthTex`, `u_ViewportSize`, `u_LodViewProj`, `u_VanillaNear`, `u_VanillaFar`, `u_SkyLightTint`, `u_FogColor`, `u_FogStart`, `u_FogEnd`, `u_DebugOverlay`), log the shader info log and throw an exception on compile or link failure, and delete program handles on `close()`.

##### 27. `src/main/java/com/disareus/vovklod/render/memory/DirectStagingPool.java` (Create)
*   **Type / Scope**: Per-worker reusable direct staging buffer pool.
*   **Proposed Changes**: Allocate one reusable `4 MB` vertex + `1.5 MB` index direct `ByteBuffer` pair per worker (`1–2` pairs, well under the `<= 64 MB` ceiling) via LWJGL `MemoryUtil` so every tile maps `1:1` to one upload without sub-mesh slicing. Expose non-blocking `tryAcquire()` (if busy, coordinator re-queues tile as `DIRTY`), fall back to adaptive `K` span reduction if a single tile exceeds `4 MB` / `1.5 MB`, track live `stagingOffheapBytes`, and free all buffers on `close()`.

##### 28. `src/main/java/com/disareus/vovklod/render/memory/TileVramCache.java` (Create)
*   **Type / Scope**: Static GL 3.3+ per-tile VAO/VBO/IBO cache & LRU evictor.
*   **Proposed Changes**: Maintain an access-order `LinkedHashMap` of `1:1` per-tile GL 3.3+ VAO (`glGenVertexArrays`: attr `0` `glVertexAttribIPointer` `3×GL_UNSIGNED_SHORT`, attr `1` `glVertexAttribIPointer` `1×GL_UNSIGNED_SHORT`, attr `2` normalized `glVertexAttribPointer` `4×GL_UNSIGNED_BYTE`, attr `3` `glVertexAttribIPointer` `1×GL_UNSIGNED_INT`, stride `16`), VBO, and IBO handles uploaded via `glBufferData(GL_STATIC_DRAW)` under a `<= 768 MB` geometry VRAM cap. Touch visible keys each frame (protecting current-frame draws from eviction), evict LRU off-screen tiles when full, skip/evict farthest tiles if frustum-visible geometry reaches the `768 MB` ceiling, track `vramAllocatedBytes`, and enqueue freed handles for `glDeleteBuffers` / `glDeleteVertexArrays` on the render thread.

##### 29. `src/main/java/com/disareus/vovklod/render/gl/ReadinessTextureMask.java` (Create)
*   **Type / Scope**: `128×128` toroidal `R32UI` OpenGL texture wrapper.
*   **Proposed Changes**: Allocate `GL_R32UI` with `GL_NEAREST` min/mag filtering, set `GL_UNPACK_ALIGNMENT = 1`, upload via `GL_RED_INTEGER` / `GL_UNSIGNED_INT`, and sync dirty texels drained from `ChunkReadinessTracker` via `1×1` `glTexSubImage2D` updates (or full upload after `reset()`) before drawing.

##### 30. `src/main/java/com/disareus/vovklod/render/color/ClientColorLookup.java` (Create)
*   **Type / Scope**: Thread-safe client color snapshot builder & `ColorResolver` adapter (defines nested `ColorSnapshot`).
*   **Proposed Changes**: On client session load and `PreparableReloadListener` (`F3+T`) apply stage, build immutable split tables inside `ColorSnapshot` (`blockBaseRgb` + tint mode `{NONE, GRASS, FOLIAGE, WATER}`, and per-biome `(grassRgb, foliageRgb, waterRgb)`): sample `BakedModel#getParticleIcon(ModelData.EMPTY)` unpacking `NativeImage#getPixelRGBA` ABGR->RGB (falling back to `BlockState#getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)` when opaque texels `== 0` or unreadable), gate biome tint multiplication via a synthetic single-biome `BlockAndTintGetter` + `BlockColors` tint index, route `SpanColumn` `WATER` spans to `Biome#getWaterColor()`, clear `TileVramCache`, and transition `LodTileMeshCoordinator` tiles to `DIRTY` without touching `.vlod` files.

##### 31. `src/main/java/com/disareus/vovklod/render/LodTileMeshCoordinator.java` (Create)
*   **Type / Scope**: Tile mesh scheduler & state machine (`16×16` chunk tiles).
*   **Proposed Changes**: Manage tile states (`UNLOADED`, `DIRTY`, `MESHING`, `READY`), ring stride selection with `±4`-chunk hysteresis, and epoch cancellation tokens on the shared `1–2` `Thread.MIN_PRIORITY` `vovklod-worker-*` pool. Chain non-blocking `CompletableFuture` `LodRegionStore.loadChunk` continuations directly into worker meshing without blocking on disk I/O, implement `invalidateAllGpuTiles()` for `F3+T` and Iris/rendering suspension recovery, and cap GPU uploads at `<= 4` tiles/frame.

##### 32. `src/main/java/com/disareus/vovklod/render/LodWorldRenderer.java` (Create)
*   **Type / Scope**: `AutoCloseable` LOD render orchestrator.
*   **Proposed Changes**: Hook `AFTER_CUTOUT_BLOCKS`. Save GL state via `GL11.glGetInteger` and `RenderSystem` (VAO, VBO, IBO, shader program, texture units `0`/`1`, active framebuffer, depth test/func/mask, cull face, blend). Update `ReadinessTextureMask`, copy `MainRenderTarget` depth via depth-only `glBlitFramebuffer` into a viewport-sized read-only `DEPTH_COMPONENT` texture, and upload up to `4` meshed tiles into `TileVramCache`. Frustum-cull visible `16×16` tiles, bind `u_ReadinessTex` (`usampler2D`) and the copied `u_VanillaDepthTex`, build `u_LodViewProj` from `event.getProjectionMatrix().m00()/m11()` (`near = 0.5f, far = max(6144.0f, lodRenderDistanceChunks * 16.0f * 1.5f)`) × `event.getModelViewMatrix()`, compute `u_SkyLightTint` from `ClientLevel#getSkyDarken(partialTick)`, scale LOD fog (`lodRenderDistanceChunks * 16.0f`, unless submerged/blinded), draw each visible tile VAO/VBO/IBO via `glDrawElements` (`GL_LEQUAL`, `GL_DEPTH_TEST`, `GL_CULL_FACE`) with `u_TileRelOrigin` and `u_TileChunkOrigin`, and restore all saved GL state cleanly.

##### 33. `src/test/java/com/disareus/vovklod/render/RenderMemoryAndCoordinatorTest.java` (Create)
*   **Type / Scope**: Headless `render` memory & coordinator unit tests.
*   **Proposed Changes**: Verify `DirectStagingPool` (`4 MB` + `1.5 MB` per-worker pairs, non-blocking `tryAcquire()`, `<= 64 MB` cap, `0` bytes after `close()`), `TileVramCache` (`1:1` mapping, `<= 768 MB` cap, active-draw protection + LRU off-screen eviction, farthest-tile ceiling guard, render-thread delete queue), and `LodTileMeshCoordinator` (`±4` ring hysteresis, `invalidateAllGpuTiles()`, `<= 4` uploads/frame, epoch cancellation).

---

#### Phase 6: NeoForge `platform` Wiring, Sodium Mixins, Guards & Diagnostics
*Phase Gate:* `./gradlew build`, `./gradlew test`, and `./gradlew runClient` smoke test with Sodium 0.6.x pass.

##### 34. `src/main/resources/vovklod.mixins.json` (Create) & `src/main/resources/META-INF/neoforge.mods.toml` (Modify)
*   **Type / Scope**: Mixin manifest registration.
*   **Proposed Changes**: Create `vovklod.mixins.json` (`required: true`, `minVersion: "0.8"`, `package: com.disareus.vovklod.platform.mixin`, `compatibilityLevel: JAVA_21`, `injectors: { defaultRequire: 1 }`, `"client": ["MixinRenderSectionManager", "MixinClientPacketListener", "AccessorSectionBlocksUpdatePacket"]`) and add `[[mixins]] config="vovklod.mixins.json"` to `neoforge.mods.toml`.

##### 35. `src/main/java/com/disareus/vovklod/platform/VovklodConfig.java` (Create)
*   **Type / Scope**: NeoForge client TOML config (`vovklod-client.toml`).
*   **Proposed Changes**: Expose 4 controls (`lodRenderDistanceChunks` default `128` range `32..256`, `maxCacheSizeMb` default `2048` range `256..16384`, `enableRendering` default `true`, `enableCapture` default `true`). Handle both `ModConfigEvent.Loading` and `ModConfigEvent.Reloading`, freeing VRAM + calling `invalidateAllGpuTiles()` when `enableRendering` flips false and re-seeding tiles when re-enabled.

##### 36. `src/main/java/com/disareus/vovklod/platform/RuntimeSafetyGuards.java` (Create)
*   **Type / Scope**: Scope & compatibility guardrails.
*   **Proposed Changes**: Detect `ModList.get().isLoaded("iris")` using an isolated `private static final class IrisCompat` (only loaded when `"iris"` is present, preventing `NoClassDefFoundError` without Iris) calling `net.irisshaders.iris.api.v0.IrisApi#isShaderPackInUse()`, `!Minecraft.getInstance().isLocalServer()`, and non-`Level.OVERWORLD` levels. Poll shader state in `ClientTickEvent.Post` and before draw; when Iris activates, free LOD VRAM via `LodWorldRenderer` and call `LodTileMeshCoordinator#invalidateAllGpuTiles()` while keeping visited-chunk capture running, emit one-time log/chat warnings, and recover tiles automatically when shaders deactivate.

##### 37. `src/main/java/com/disareus/vovklod/platform/mixin/ChunkRenderReadinessBridge.java` (Create)
*   **Type / Scope**: Sodium 0.6.x bridge interface in `platform.mixin`.
*   **Proposed Changes**: Forward render-thread section commits (bounded to active mask window, including empty meshes), chunk unloads, and reload resets (`F3+A`) to `OverworldLodSession`'s `ChunkReadinessTracker`.

##### 38. `src/main/java/com/disareus/vovklod/platform/mixin/MixinRenderSectionManager.java` (Create)
*   **Type / Scope**: Sodium 0.6.x readiness Mixin (`@Mixin(value = RenderSectionManager.class, remap = false)`).
*   **Proposed Changes**: Pin exact bytecode descriptors and `@At` targets against resolved `mc1.21.1-0.6.5-neoforge` during Phase 6: inject into `uploadChunks` before Sodium's empty-mesh skip to mark committed sections ready, hook chunk removal on unload, and hook Sodium reload/reset (`F3+A` / render-distance reset) to trigger `ChunkReadinessTracker.reset()`.

##### 39. `src/main/java/com/disareus/vovklod/platform/mixin/MixinClientPacketListener.java` & `AccessorSectionBlocksUpdatePacket.java` (Create)
*   **Type / Scope**: Client packet update Mixins.
*   **Proposed Changes**: Pin exact Mojmap descriptors during Phase 6 and inject at `TAIL` of `handleBlockUpdate` and `handleChunkBlocksUpdate` (reading private `sectionPos` via `@Accessor` in `AccessorSectionBlocksUpdatePacket`) to notify `DirtyChunkDebouncer` in singleplayer `ClientLevel` + `Level.OVERWORLD`. Subscribe to `ChunkEvent.Load` / `Unload` filtered to `ClientLevel` + `Level.OVERWORLD`, verifying symmetric firing vs `ClientChunkCache#replaceWithPacketData`/`drop` during Phase 6 smoke tests.

##### 40. `src/main/java/com/disareus/vovklod/platform/command/LodDebugCommand.java` (Create)
*   **Type / Scope**: Client Brigadier commands & F3 HUD.
*   **Proposed Changes**: Register client commands at permission `0`: `/lod debug overlay` (toggle `u_DebugOverlay` between `0 = OFF` and `1 = READINESS_MASK`), `/lod debug stats` (report staging MB, VRAM MB, visible tiles, draw calls, masked chunks, burst unload drops), and `/lod purge` (coordinated with `OverworldLodSession` to clear VRAM, cancel pending tile tasks, clear disk cache, and re-seed active chunks), plus F3 HUD metrics.

##### 41. `src/main/java/com/disareus/vovklod/platform/OverworldLodSession.java` & `VovklodMod.java` Wiring (Create / Update)
*   **Type / Scope**: Session owner & full NeoForge event wiring.
*   **Proposed Changes**: Instantiate `OverworldLodSession` (`AutoCloseable`, owning `LodRegionStore`, `LiveChunkSnapshotExtractor`, `DirtyChunkDebouncer`, `ChunkReadinessTracker`, `ClientColorLookup`, `LodTileMeshCoordinator`, and `LodWorldRenderer`) on `LevelEvent.Load` when `event.getLevel() instanceof ClientLevel` && `dimension() == Level.OVERWORLD` && `isLocalServer()`, resolving `Minecraft.getInstance().getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize().resolve("vovklod_cache/overworld")`. Serialize any session reopen behind a previous session's `closeFuture`. Before `ClientLevel` closes (`LevelEvent.Unload` / `ClientPlayerNetworkEvent.LoggingOut`), call `DirtyChunkDebouncer.flushAllSync()`, cancel unstarted queued writes, drain active `.vlod` commits cleanly, and close native/GL handles. In `VovklodMod.java`, separate Mod Event Bus listeners (`ModConfigEvent.Loading`/`Reloading`, `RegisterClientReloadListenersEvent` running `ClientColorLookup` rebuild on `PreparableReloadListener` apply stage) from `NeoForge.EVENT_BUS` listeners (`RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS`, `ClientTickEvent.Post`, `LevelEvent.Load`/`Unload`, `ClientPlayerNetworkEvent.LoggingOut`, `RegisterClientCommandsEvent`, `CustomizeGuiOverlayEvent.DebugText`) and register `CrashReportCallables`.

##### 42. `src/test/java/com/disareus/vovklod/platform/RuntimeSafetyGuardsTest.java` (Create)
*   **Type / Scope**: Platform guardrail unit tests.
*   **Proposed Changes**: Verify remote-server disable, Iris active VRAM release + `invalidateAllGpuTiles()` + tile recovery on shader-off + capture independence + one-time warning suppression, non-Overworld `ClientLevel` filtering, and `OverworldLodSession` serialized teardown/reopen cleanup.

### Verification Plan

*   **Compilation/Build:** `./gradlew build` (Java 21, `-Xlint:all,-processing,-serial`, reusing Minecraft's bundled `lz4-java`).
*   **Unit Tests:** `./gradlew test` executes JUnit 5 suites (`core`, `storage`, `producer`, `platform`, and headless `render` with LWJGL `MemoryUtil` natives). Run `./gradlew jacocoTestReport` for informational coverage inspection (`core` + `storage` target `>= 85%` branch coverage).
*   **Hardware E2E & Soak Verification** (`./gradlew runClient` with Sodium 0.6.x on a Windows RX 580 test machine at `1080p`, `70°–90°` FOV, profiled externally with RenderDoc / AMD RGP):
    1. **Fast-Flight & Handshake Check (CUJ 1):** Visit a `128–256` chunk corridor, fly under boosted elytra (`~30–35 blocks/s`), and verify `>= 100 FPS`, external GPU profiler LOD pass `<= 2.5 ms`, `0` unrendered chunks underfoot, and no cloud, cutout, or water depth-sorting artifacts.
    2. **Visual & Edit Fidelity Check (CUJ 2–3):** Verify Overworld floating islands keep underside air gaps with darkened `-Y` shading, biomes keep distinct palette colors across day/night/fog cycles, and TNT/mining bursts throttle with `p99 frame time <= 10 ms`.
    3. **Out-of-Scope & Modded Block Check (CUJ 4–5):** Verify `0` draw calls, `0` uncaught exceptions, freed VRAM, and clean shader-off recovery when Iris toggles, plus one-time notices for Iris/remote servers; `0` draw calls and `0` chunk captures in Nether/End; solid `MapColor` rendering on unknown modded blocks.
    4. **Leak & Uninstall Soak Check (CUJ 6):** Run a 10,000-block flight + 20 world unloads/reconnects + `F3+T` / `F3+A` reloads; verify `stagingOffheapBytes <= 64 MB`, `vramAllocatedBytes <= 768 MB`, `0` tracked native/VRAM bytes after unload, process RSS within `+50 MB` of baseline, and unmodified vanilla `.mca` region files after removing the JAR.

--------------------------------------------------------------------------------

*Drafted with EGM*
