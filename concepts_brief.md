# Performance-Focused Client LOD Mod for Minecraft 1.21.1 NeoForge

* **Author:** Disareus
* **Date:** 2026-11-30

## Overview

This concept defines a client-side Level of Detail (LOD) mod for Minecraft 1.21.1 on NeoForge with Sodium 0.6.x as a hard dependency (Iris and shader packs excluded). On the reference mid-range PC (AMD Ryzen 5 5600, 16 GB system RAM with 8 GB allocated to the Minecraft JVM, AMD RX 580 8 GB on Windows, 512 GB SSD), the target is 100+ FPS at 128-256 chunks of LOD render distance with zero memory leaks during long play sessions and fast flight.

Author testing shows Distant Horizons already reaches ~150 FPS at 256 LOD chunks on this hardware, so raw GPU throughput is not the primary problem. Instead, this mod targets three specific failure modes observed in existing LOD workflows:
1. **Vanishing terrain underfoot during fast flight:** Naive radius-based LOD hiding removes LOD geometry before the real Sodium chunk mesh finishes building and uploading to the GPU, leaving void gaps under a fast-moving player.
2. **Flat, single-color distant terrain and missing verticality:** Naive RGB downsampling and missing relief shading turn distant landscapes into uniform single-color blocks, while single-layer heightmaps fail on Overworld floating islands and overhangs.
3. **Unbounded memory growth and slow worldgen contention:** Keeping LOD caches on the JVM heap or running unthrottled background worldgen causes GC pauses, native/VRAM leaks, and real-chunk starvation.

Version 1 narrows scope to **Overworld-only, singleplayer, visited-chunk ingestion only** (supporting any custom worldgen terrain shapes using vanilla blocks because data is captured directly from chunks Minecraft already generates, with a `MapColor` fallback for unknown modded blocks). Idle-time unvisited background generation (Chunky-like expansion without `.mca` writes), Nether/End support, and server-side multiplayer LOD streaming are explicitly deferred to v1.1/v2, while v1 storage schemas preserve the canonical boundaries needed for those additions.

## Analysis

Seven independent Goldfish reviews (Design, Codebase Details, Zoom-Out/YAGNI, Comprehension/UX, Implementation Readiness, Structural/Maintainability, and Inventive Catalyst) examined the initial concept. Resolving the open decisions narrowed v1 significantly and eliminated the largest CPU-starvation blocker (unvisited custom worldgen sampling), leaving four concrete architectural areas that govern v1 design.

### 1. Build-vs-Reuse Trade-Off (Recorded Risk)
Existing 1.21.1 NeoForge mods—specifically Distant Horizons 2.x (which the author already benchmarked at ~150 FPS at 256 LOD chunks on the reference RX 580) and `voxy-neoforge`—already implement multi-layer LOD rendering with Sodium integration. Building a greenfield LOD renderer remains a substantial graphics and systems effort. The author elected to proceed directly with a greenfield mod rather than running further tuning benchmarks or patching DH/Voxy, accepting the higher upfront engineering cost in exchange for full control over visited-only ingestion, Sodium readiness handoff, memory bounds, and distant color readability.

### 2. Elimination of Worldgen Contention via Visited-Only v1 Ingestion
* **Resolved Conflict:** Supporting arbitrary custom worldgen shapes while running lightweight no-`.mca` background generation in parallel was the largest CPU and thread-safety blocker in Minecraft 1.21.1 (splitting between `NoiseBasedChunkGenerator` thread-local `NoiseRouter`/`SurfaceRules` evaluation and non-reentrant custom Java `ChunkGenerator` subclasses).
* **v1 Resolution:** By scoping v1.0 strictly to **visited-chunk ingestion** (capturing terrain from chunks the client actually loads and visits, plus live updates when the player modifies blocks), v1 incurs zero extra worldgen CPU load, achieves 100% shape fidelity for every custom worldgen datapack or mod, and avoids `.mca` save bloat.
* **Thread-Safety & Edit Coalescing:** Reading live `LevelChunkSection` objects from background threads trips Minecraft 1.21.1's `PalettedContainer` `ThreadingDetector` crash. V1 must take fast, lock-free section snapshots on the client thread, pass immutable snapshots to background workers (capped at 1-2 `MIN_PRIORITY` threads), and debounce rapid block edits (500 ms-2 s window) in RAM before remeshing and flushing to SSD.
* **Trade-Off Accepted:** Unexplored terrain in a new Overworld remains blank beyond vanilla render distance until visited. Idle-time unvisited expansion (`NoiseBasedChunkGenerator` fast-path + optional `/lod pregen`) is staged for v1.1.

### 3. Contradiction: Zero Vanishing Terrain During Fast Flight vs. Sodium 0.6+ Coupling & Mesh Thrashing
* **Core Conflict:** Hiding LOD geometry only after the real chunk mesh is uploaded prevents void holes underfoot, but rebuilding LOD CPU meshes as 60-100 border chunks flip state per second during fast flight causes CPU mesher thrashing and PCIe upload stalls.
* **Sodium 0.6.x Engineering Traps:**
  * Sodium 0.6 (`net.caffeinemc.mods.sodium.client.render.chunk.*`) exposes no stable public API for section readiness; v1 pins a tested Sodium 0.6.x range and isolates all Mixin hooks behind an internal `ChunkRenderReadinessBridge` SPI.
  * **Empty-section trap:** A built section containing only air or hidden underground stone emits zero GPU quads. Checking "has non-empty GPU geometry" leaves permanent ghost LOD blocks in the air or over freshly dug holes. Readiness must track "mesh build committed on render thread (including built-and-empty)".
  * **Culling/dirty trap:** Readiness must never follow "rendered this frame" (Sodium's `OcclusionCuller` hides off-screen sections) and must not clear when a section is marked dirty for an edit (Sodium keeps drawing the prior GPU mesh until the replacement uploads). Clear readiness only on chunk unload.
* **Resolution Pattern (Inversion + Intermediary):**
  * Keep LOD mega-region meshes completely immutable during flight. Invert visibility hiding onto the GPU via a compact **2D Chunk-Column Readiness Bitmask (SSBO or integer texture)** updated in O(1) once all sections of a real chunk column finish their initial Sodium mesh commit (including empty sections). The LOD shader discards masked chunk columns with zero CPU remeshing.
  * Skip entire LOD mega-regions on the CPU when their summary bitmask is 100% ready.
* **Secondary Trade-Offs:** 2D chunk-column masking waits for every vertical section in a chunk column before hiding that column's LOD (minimal Sodium coupling, clean handling of floating islands and air gaps; 3D per-section masking remains an optional future refinement if vertical transition latency proves visible). Seam depth bias requires tuning to prevent 1-pixel cracks or Z-fighting at the LOD/real boundary.

### 4. Contradiction: Multi-Layer Floating Islands & Readable Distant Colors vs. 100+ FPS on RX 580 & 16 GB Host RAM
* **Core Conflict:** At 128-256 chunks (~51,000-205,000 chunk columns), a single-layer 2.5D heightmap breaks Overworld floating islands and overhangs, whereas a dense 3D voxel grid exhausts memory and VRAM.
* **Hardware & Driver Realities:**
  * **Host RAM ceiling:** With `-Xmx8G`, the JVM consumes ~8.5-9.5 GB RSS (heap + metaspace + JIT). Windows and the OpenGL driver consume ~3-4 GB, leaving only **~2.5-3.5 GB total** for LWJGL off-heap buffers, Sodium staging, and OpenGL driver shadow copies before OS paging or silent native OOM crashes.
  * **RX 580 Windows OpenGL (`atigl6xx.dll`) pitfalls:** Per-chunk draw calls collapse FPS below 100; conversely, unguarded OpenGL 4.5 persistent-coherent mapped buffers paired with `glMultiDrawElementsIndirect` (MDI) trigger driver flicker or Windows TDR crashes unless protected by triple-buffered `glFenceSync` rings and 64-byte alignment.
  * **24-bit Depth Precision:** Extending vanilla's `near=0.05` projection out to 2,048-4,096 blocks causes Z-fighting.
  * **Single-Color Washout:** Linear RGB box-averaging during LOD downsampling turns multi-colored terrain into uniform flat blocks.
* **Resolution Pattern (Segmentation + Bounded Pools + Mode Downsampling):**
  * Represent each `(x, z)` cell as a **Bounded Vertical Span Column** (typically 1-4 solid `[yMin, yMax]` spans, capped at K=4-6 at coarse LODs, preserving sky-visible and largest-gap spans for floating islands). Organize into radial LOD rings (1x/2x/4x/8x/16x keeping rendered quads >= 1.5-2 screen pixels) batched into 16x16 or 32x32 chunk mega-regions.
  * Enforce hard-capped, pooled native RAM and VRAM budgets (e.g., <= 512 MB native cache, <= 512-768 MB VRAM geometry arena) with LRU eviction and strict hierarchical `AutoCloseable` teardown (`ModRuntime -> WorldSession -> DimensionStore -> RenderSession`) on disconnect, dimension swap, and F3+T reload.
  * Render LODs in a separate dual-frustum pass (`near >= 16-32`, `far >= 4096+`) synchronized with vanilla time-of-day lightmap and fog, with a configurable GL upload backend (`PERSISTENT_FENCED_RING` default + `ORPHAN_BUFFER_SUBDATA` fallback for Polaris driver triage).
  * Preserve distant color contrast via **dominant/mode surface-block selection** during downsampling (never linear RGB averaging), standard 6-face directional shade multipliers, and neighbor-slope ambient occlusion. Render water as an **opaque biome-tinted surface** in v1 to avoid translucent sorting conflicts with Sodium 0.6.
* **Secondary Trade-Offs:** Off-heap native memory requires manual ownership tracking and instrumentation because leaks do not show up in JVM heap profilers. Opaque water hides submerged ocean floors in distant LODs until v1.1 adds an optional translucent water pass.

### 5. Canonical Storage, Multiplayer Seam & Observability
* **Canonical vs. Derived Separation:** Persist only versioned, CRC32-checksummed pure-Java `FileChannel` 32x32 region files (LZ4/Zstd compressed, atomic temp-file rename—no native SQLite/RocksDB) storing multi-layer spans with per-world string `ResourceLocation` palettes, world/seed fingerprint, provenance (`VISITED_EXACT`, reserving `BACKGROUND_APPROX` for v1.1), and monotonic revision. Never store client-baked RGB or raw runtime block IDs on disk; resolve block/biome colors and shading only in derived ephemeral client render caches so F3+T resource-pack reloads and future v2 server-side multiplayer streaming work without schema migration.
* **Modular Package Boundaries:** Separate `core` (pure Java, JUnit-testable), `storage` (region I/O, disk quota, LRU eviction), `producer` (client-chunk snapshot extractor; v1.1 idle sampler; v2 network receiver), `render` (dual-frustum pass, GPU bitmask, Polaris upload backends), and `platform` (NeoForge 1.21.1 + Sodium 0.6.x Mixins).
* **Out-of-Scope Safety & Telemetry:** Detect Iris/shaders and disable cleanly with a one-time warning; self-disable cleanly on remote multiplayer servers in v1; fall back to vanilla `MapColor` for unknown modded blocks (preventing Swiss-cheese holes); ship crash-report `SystemReport` counters (`native_offheap_bytes`, `vram_allocated_bytes`, `draw_calls_per_frame`, `sodium_masked_chunks`, `glUploadMode`), `/lod debug`, F3 HUD, and runtime kill-switches.

### Ideal Final Result (IFR)
Visited Overworld terrain—including floating islands, overhangs, and player-built modifications—renders across 128-256 chunks at 100+ FPS on an RX 580 using batched GPU draws and bounded off-heap/VRAM pools. During fast flight, LOD meshes remain immutable while a 2D chunk-column GPU readiness bitmask flips on the exact frame Sodium commits real chunk geometry, eliminating vanishing terrain underfoot with zero CPU remesh stutter, zero worldgen contention, and clear relief-shaded distant colors.

## Goals vs. Non-Goals

* **In-Scope Goals (v1.0):**
  * Minecraft 1.21.1 NeoForge client mod with **Sodium 0.6.x as a hard dependency**.
  * **Overworld-only** singleplayer support in v1.0.
  * Target 100+ FPS at 128-256 chunks LOD distance on reference hardware (Ryzen 5 5600, 16 GB RAM / 8 GB JVM, RX 580 8 GB, 512 GB SSD).
  * **Visited-chunk ingestion & live edit updates:** Automatically capture and update LODs whenever the player visits or modifies chunks, supporting any custom worldgen terrain shape (vanilla blocks + `MapColor` fallback for unknown modded blocks).
  * **Zero vanishing terrain underfoot during fast flight:** Immutable LOD region meshes paired with a 2D chunk-column GPU readiness bitmask synced to Sodium's render-thread mesh commit (including built-and-empty sections).
  * **Multi-layer Overworld terrain & readable colors:** Bounded vertical span columns (supporting floating islands and overhangs), dominant-mode downsampling (no linear RGB averaging), 6-face directional shading + slope AO, opaque biome-tinted water, and day/night/fog synchronization.
  * **Leak-free memory & isolated SSD storage:** Hard-capped native RAM and VRAM budgets with hierarchical `AutoCloseable` teardown; pure-Java versioned, checksummed LZ4/Zstd region files stored outside `.mca` saves with configurable disk quota and world-fingerprint invalidation.
  * **Observability & v2 Readiness:** Canonical string-palette data model decoupled from client colors and `ServerLevel`, plus crash-report metrics, `/lod debug`, and F3 overlay.
* **Out-of-Scope Non-Goals (v1.0):**
  * Idle-time unvisited background worldgen / Chunky-like pre-generation (deferred to v1.1).
  * Nether and End dimensions (deferred to v1.1/v2).
  * Vanilla renderer without Sodium (Sodium 0.6.x is mandatory in v1.0).
  * Iris and shader-pack compatibility (must detect and disable cleanly with a one-time warning).
  * Custom modded block rendering or 3D block models (safe `MapColor` solid fallback only).
  * Translucent LOD water / submerged seafloor rendering (deferred to v1.1).
  * Full `.mca` chunk generation or mutation of vanilla world saves.
  * Remote multiplayer server-side LOD streaming (deferred to v2; self-disables on remote servers in v1.0).
  * Distant entities, block entities, particles, animated blocks, blocklight, or dynamic shadows.

## Alternatives Weighed

* **Running a 1-day baseline benchmark / patching Distant Horizons 2.x or `voxy-neoforge` instead of building greenfield:** Rejected by author: author already observed ~150 FPS at 256 LOD chunks with Distant Horizons on the reference hardware and chose to start building a custom mod directly to address distant color flatness, fast-flight terrain disappearance, and memory lifecycle control.
* **Shipping unvisited idle background worldgen (`NoiseBasedChunkGenerator` / Chunky-like expansion) in v1.0:** Rejected by author: deferred to v1.1 in favor of visited-chunk-only ingestion for v1.0 to eliminate worldgen CPU contention, `NoiseRouter`/custom `ChunkGenerator` complexity, and fast-flight chunk starvation.
* **Supporting vanilla renderer alongside Sodium in v1.0:** Rejected by author: Sodium 0.6.x is made a hard dependency in v1.0 to halve Mixin/render-adapter maintenance surface.
* **Supporting Nether and End dimensions in v1.0:** Rejected by author: deferred to v1.1/v2 so v1.0 avoids Nether bedrock-ceiling slicing and focuses strictly on Overworld terrain (including Overworld floating islands and overhangs).
* **Single-layer 2.5D heightmap:** Rejected by author: cannot represent floating islands or overhangs.
* **Chunky-style full `.mca` pre-generation while standing still:** Rejected by author: causes multi-gigabyte SSD save bloat and heavy CPU contention compared to a compact LOD-only cache.
* **Bobby / Farsight (cached full real chunks):** Rejected because rendering un-decimated vanilla chunk meshes at 128-256 chunks exceeds 8 GB JVM RAM and RX 580 GPU limits.
* **Baking client RGB colors or raw runtime block IDs to disk:** Rejected because it breaks across Minecraft updates, F3+T resource-pack reloads, and future server-side multiplayer streaming.
* **Rebuilding LOD CPU meshes on real-chunk border transitions:** Rejected because fast flight flips 60-100 border chunks per second, causing CPU mesher thrashing; replaced by 2D chunk-column GPU readiness bitmasking.
* **Embedded native databases (SQLite/RocksDB) for LOD cache:** Rejected to eliminate native-memory leak and Windows file-locking risks in favor of pure-Java `FileChannel` region files with LZ4/Zstd compression and CRC32 checksums.
* **Translucent multi-pass LOD water in v1.0:** Deferred to v1.1 to avoid double-blending and async translucent sorting conflicts with Sodium 0.6; v1.0 uses opaque biome-tinted water surfaces.

## Key Decisions & Staging for Next Steps

All v1.0 scope decisions are locked for `/egm-draft`:
1. **Greenfield v1.0 Start:** Proceed directly with a custom Minecraft 1.21.1 NeoForge mod targeting 100+ FPS at 128-256 LOD chunks on the reference Ryzen 5 5600 / RX 580 8 GB / 8 GB JVM setup.
2. **Visited-Only Ingestion in v1.0:** Capture and update LODs exclusively from visited/edited Overworld chunks via safe client-thread section snapshots and debounced writes; defer unvisited idle background sampling (`NoiseBasedChunkGenerator` + optional `/lod pregen`) to v1.1.
3. **Hard Sodium 0.6.x Dependency (No Vanilla Adapter, No Iris):** Pin Sodium 0.6.x compatibility range behind `ChunkRenderReadinessBridge`, detect Iris and disable cleanly, and use a **2D chunk-column GPU readiness bitmask** synced to Sodium render-thread commits (including built-and-empty sections).
4. **Overworld-Only, Multi-Span Columns, Opaque Water:** Support Overworld floating islands and overhangs via bounded vertical span columns (K=4-6 at coarse rings), dominant-mode downsampling, 6-face directional shading + slope AO, opaque biome-tinted water, and dual-frustum rendering with `PERSISTENT_FENCED_RING` + `ORPHAN_BUFFER_SUBDATA` Polaris fallback. Defer Nether and End to v1.1/v2.
5. **Canonical Pure-Java Storage & Strict Memory Caps:** Versioned, CRC32-checksummed 32x32 LZ4/Zstd region files with string `ResourceLocation` palettes and provenance tags (`VISITED_EXACT` now, `BACKGROUND_APPROX` reserved for v1.1), hard off-heap/VRAM caps (<= 512 MB native, <= 512-768 MB VRAM), and hierarchical `AutoCloseable` teardown.
