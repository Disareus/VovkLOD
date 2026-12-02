# Stage 5: Initial Zoom Out Review (Pass 3)

**Target:** `docs/designs/vovklod.md` (`full file (1-487)`)

---

## Part 1: `egm-zoom-out` Findings

**Context Sufficiency Check:** Pass. The document defines the objective, target hardware/runtime constraints, scope, CUJs, non-goals, and architectural boundaries clearly enough to audit from first principles.

### 1. [Blocker] OpenGL Depth Read-Write Feedback Loop and Mismatched Depth-Space Writes
* **Affected Scope:** `Technical Plan — 4. Zero-Vanishing-Terrain Sodium Handoff & OpenGL Pipeline` (line 151), `Phase 5 — lod_terrain.frag` (line 400), `Phase 5 — LodWorldRenderer` (line 428)
* **Simplicity / Architectural Rationale:** `LodWorldRenderer` hooks `AFTER_SOLID_BLOCKS`, binds `MainRenderTarget#getDepthTextureId()` as `u_VanillaDepthTex` so `lod_terrain.frag` can `discard` where `vanillaDepth < 1.0`, and simultaneously writes LOD depth (`RenderSystem.depthMask(true)`) back into `MainRenderTarget` using an LOD projection (`near = 8.0, far = max(6144.0, ...)`).
  1. Sampling `MainRenderTarget`'s depth texture while it remains attached as the active writeable depth buffer is an OpenGL texture feedback loop (undefined behavior, especially risky on the Windows AMD Polaris `atigl6xx.dll` driver targeted by this design).
  2. Writing `near = 8.0` depth values into vanilla's `near = 0.05` depth buffer corrupts depth-space consistency for downstream vanilla translucent water, clouds, and particles.
* **Actionable Fix:** Eliminate simultaneous read/write on `MainRenderTarget`'s depth attachment and never mix `near = 8.0` depth values raw into vanilla's `near = 0.05` depth buffer. Either copy vanilla depth before the LOD pass and convert depth (`gl_FragDepth`) / render LODs to a separate target, or render LODs using vanilla-compatible depth reprojection without sampling the active FBO attachment.

### 2. [Major] Premature Optimization & Redundant Data Flow: `16×` Region Summaries in `.vlod`
* **Affected Scope:** `Technical Plan — 3` (line 144), `Alternative L` (line 235), `Phase 3 — VlodRegionFile` & `LodRegionStore` (lines 358, 360, 366), `Phase 5 — LodTileMeshCoordinator` (line 424)
* **Simplicity Rationale:** Embedding an optional `16×` downsampled `32×32`-block region summary inside every `32×32` `.vlod` file introduces a second binary TOC slot, a `LodRegion16xSummary` DTO, a separate `loadRegion16xSummary` async path in `LodRegionStore`, and dual-path loading in `LodTileMeshCoordinator` (`16×` summaries for `16×` outer tiles vs. `1×` chunks for `2×..8×` tiles). Because `32×32` storage regions do not align 1:1 with `16×16` render tiles (one region spans four tiles), dirty region flushes must also keep a region-wide summary coherent across partial updates—all before proving that cold-loading `1×` cached chunks for static `192–256` horizon tiles is an actual bottleneck.
* **Actionable Fix:** Remove `LodRegion16xSummary`, `has16xSummary`, and the extra `16×` TOC entry in v1.0. Use one uniform chunk-loading path in `LodRegionStore` and `LodTileMeshCoordinator`, and revisit pre-downsampled summaries only if profiling shows outer-ring cold loads exceed frame/worker budgets.

### 3. [Major] Over-Engineered Staging Pool and Multi-Slice Tile Splitting
* **Affected Scope:** `Technical Plan — 5` (line 157), `Phase 5 — DirectStagingPool` (line 408), `TileVramCache` (line 412), `RenderMemoryAndCoordinatorTest` (line 432)
* **Simplicity Rationale:** `DirectStagingPool` pre-allocates `4 MB` vertex + `2 MB` index direct slots up to `64 MB` (`~10` slots) and splits any `16×16` tile exceeding one slot into "bounded sequential sub-mesh slices within the slot size." Sub-mesh slicing forces multi-VBO/IBO tracking per tile in `TileVramCache`, multi-draw submission per tile in `LodWorldRenderer`, and partial-tile accounting against the `<= 4` uploads/frame cap. Meanwhile, with only `1–2` worker threads and `<= 4` GPU uploads/frame, a `64 MB` 10-slot pool is excess machinery.
* **Actionable Fix:** Drop sub-mesh slicing and the `64 MB` slot pool. Either shrink tile size (e.g., `8×8` chunks) or give each worker a reusable direct buffer pair (plus a small upload handoff queue) sized so every tile maps 1:1 to a single VBO/IBO pair.

### 4. [Major] YAGNI Violations: Speculative v1.1/v2.0 Fields in v1.0 Code and Binary Schema
* **Affected Scope:** `Phase 2 — LodChunkSnapshot` (line 324), `Phase 3 — VlodRegionFile` (lines 358, 360)
* **Simplicity Rationale:** `Non-Goals` (lines 38, 45) defer background worldgen to v1.1 and multiplayer streaming to v2.0. Yet `LodChunkSnapshot` defines `ChunkProvenance { VISITED_EXACT, BACKGROUND_APPROX }` (unused `BACKGROUND_APPROX`), and every `1,024`-entry `.vlod` TOC reserves `provenance (uint8)` and `reserved (3 bytes)` per chunk (`4 KB` of dead metadata per region), plus `compressionCodec (uint8)` when only LZ4 is supported. `VlodRegionFile` already has `schemaVersion (uint16 = 1)` in its header for future format evolution.
* **Actionable Fix:** Remove `ChunkProvenance` / `BACKGROUND_APPROX` from `LodChunkSnapshot` and drop speculative `provenance` / `reserved` per-TOC-entry bytes from `schemaVersion = 1`.

### 5. [Major] Tangled Edit-Suppression Coupling, Client-Thread Unload Extraction, and Missing Capture-to-Tile Link
* **Affected Scope:** `Technical Plan — 2 & 4` (lines 138, 152), `Phase 4 — LiveChunkSnapshotExtractor` (line 379), `DirtyChunkDebouncer` (line 383), `Phase 5 — LodTileMeshCoordinator` (line 424)
* **Simplicity Rationale:**
  1. `LodTileMeshCoordinator` (line 424) suppresses remeshing of edited tiles *"while all edited chunks inside a tile remain within Sodium readiness masking"*, contradicting `ChunkReadinessTracker` (line 340: *"no `100%-ready` tile tracking"*) and coupling tile scheduling to per-chunk edit tracking inside the toroidal mask just to defer a `1000 ms`-debounced background worker remesh.
  2. `LiveChunkSnapshotExtractor` (line 379) runs a farthest-first scan over a `LongOpenHashSet` every tick and adds a *"synchronous fallback to `<= 8` chunks/tick"* on uncaptured dirty unloads—which performs synchronous extraction on the client thread against the `<= 0.5 ms/tick` capture budget.
  3. Line 383 specifies that `DirtyChunkDebouncer` marks `16×16` tiles `DIRTY`, while `LiveChunkSnapshotExtractor` (lines 138, 379) omits notifying `LodTileMeshCoordinator` when newly visited chunks finish writing to `LodRegionStore`.
* **Actionable Fix:** Remove readiness-based edit-remesh suppression (let `DirtyChunkDebouncer`'s `1000 ms` debounce mark affected tiles `DIRTY` directly). On uncaptured chunk unloads, perform only cheap palette copy-and-enqueue onto the worker pool (no synchronous extraction on the client thread), and wire `LiveChunkSnapshotExtractor` completion to mark resident `LodTileMeshCoordinator` tiles `DIRTY`.

### 6. [Major] Reinventing Blaze3D Rendering Primitives and Manual `GlStateManager` State Management
* **Affected Scope:** `Technical Plan — 4` (line 153), `Phase 5 — LodShaderProgram` (lines 402–404), `TileVramCache` (line 412), `LodWorldRenderer` (line 428)
* **Simplicity Rationale:** The design builds a custom `LodShaderProgram`, raw GL 3.3+ `glBufferData`/`glDrawElements`/`glDeleteBuffers` wrappers, and manual `GlStateManager` save/restore + `BufferUploader.reset()` instead of reusing Minecraft/Blaze3D's `ShaderInstance`, `VertexBuffer`, and `RenderSystem`. Bypassing Blaze3D's tracked GL wrappers while mutating raw OpenGL state directly creates the `GlStateManager` state-desync risk listed in the Risks table (line 249).
* **Actionable Fix:** Use Blaze3D's `ShaderInstance`, `RenderSystem`, and `VertexBuffer` where possible—or explicitly justify in `Alternatives Considered` why `VertexBuffer` cannot be reused (e.g., direct `ByteBuffer` upload without `BufferBuilder` heap copies) while still using `RenderSystem`/`ShaderInstance` instead of ad-hoc `GlStateManager` save/restore.

### 7. [Major] Altitude Drops (Implementation Weeds) and Unverified Mixin/Bit-Level Details
* **Affected Scope:** `Technical Plan` (lines 145, 157), `Detailed Implementation Plan` (lines 333–336, 361–362, 379, 396, 408, 428, 449, 457, 461)
* **Simplicity Rationale:** In a greenfield workspace with no resolved Sodium 0.6.5 or NeoForge 1.21.1 sources yet, the document specifies exact bit-shift formulas (`((localChunkX & 0xF)) | ... | ((normalIdx & 0x7) << 13)`), exact clip-space collapse constants (`vec4(2.0, 2.0, 2.0, 1.0)`), exact retry timing (`3-attempt`, `25 ms` backoff), exact reflection paths (`net.irisshaders.iris.api.v0.IrisApi#isShaderPackInUse()`), and unverified private Mixin hook internals (`AccessorSectionBlocksUpdatePacket#sectionPos`, `RenderSectionManager#uploadChunks` pre-empty-skip injection). These low-level details clutter architectural review and will churn as soon as dependencies resolve.
* **Actionable Fix:** Lift the design sections to contracts, invariants, and data flows (e.g., 16-byte vertex payload fields, atomic `.tmp` replace with bounded retry, Sodium section-commit and chunk-removal readiness hooks) and verify exact Mixin signatures and bit layouts during Phase 1/6 implementation.

### 8. [Nit] `ClientColorLookup` vs. `MapColor` Fallback Spec Mismatch
* **Affected Scope:** `Non-Goals` (line 42), `CUJ 5` (line 78), `Technical Plan — 1` (line 132), `Phase 5 — ClientColorLookup` (line 420)
* **Simplicity Rationale:** `Non-Goals` and `CUJ 5` state unknown modded blocks fall back to `MapColor`, whereas `ClientColorLookup` generically samples `BakedModel#getParticleIcon()` + `BlockColors` for blocks (and `BlockColors#getColor` requires a `BlockAndTintGetter` + `BlockPos` unavailable in a global `ColorSnapshot`).
* **Actionable Fix:** Align both sections on one explicit rule (e.g., `MapColor` for blocks whose color requires world/pos context or fails sprite sampling) so implementation avoids fragile texture-scraping heuristics.

### 9. [Nit] Incomplete Iris Mid-Session Suspension in `RuntimeSafetyGuards`
* **Affected Scope:** `CUJ 4` (line 72), `Technical Plan — 5` (line 159), `Phase 6 — RuntimeSafetyGuards` (line 449)
* **Simplicity Rationale:** `CUJ 4` and `Technical Plan` require suspending both capture and rendering plus freeing VRAM when Iris activates, while `RuntimeSafetyGuards` (line 449) only mentions freeing LOD VRAM via `LodWorldRenderer`.
* **Actionable Fix:** Specify that `RuntimeSafetyGuards` gates both `LiveChunkSnapshotExtractor`/`LodTileMeshCoordinator` scheduling and `LodWorldRenderer` drawing/uploads when Iris is active.

---

## Part 2: `egm-inventive-catalyst` (`Mode: REVIEW`) Findings

### 1. [Major] OpenGL Depth-Buffer Feedback Loop and Mixed-Projection Compositing
* **Affected Scope**: `render` (`LodWorldRenderer`, `lod_terrain.frag` — lines 151, 398–400, 428)
* **False Compromise**: To avoid allocating a separate FBO or depth copy ("without clearing the main depth buffer or allocating an extra FBO", line 151), `LodWorldRenderer` binds `MainRenderTarget#getDepthTextureId()` as `u_VanillaDepthTex` while `MainRenderTarget` remains the active framebuffer with `RenderSystem.depthMask(true)` (line 428). Sampling from a depth texture attached to the currently bound write-enabled FBO creates an OpenGL read/write feedback loop (undefined behavior, particularly hazardous on the target AMD RX 580 `atigl6xx.dll` driver) and corrupts `u_VanillaDepthTex` mid-pass across overlapping LOD geometry. Additionally, writing LOD depth computed under `near = 8.0, far = 6144.0+` into the main depth buffer mixes incompatible depth encodings with downstream vanilla water and cloud passes (`near = 0.05`).
* **Proposed Resolution**: **Extraction / Taking Out** (paired with **Preliminary Action**): Copy `MainRenderTarget` depth via `glBlitFramebuffer` into a dedicated read-only depth texture (`~8.3 MB` at `1080p`) before drawing LOD terrain so `lod_terrain.frag` never samples the active depth-write attachment. If downstream vanilla translucent/cloud passes must sort against LOD geometry, either render LOD into an isolated depth buffer and re-project LOD depth into vanilla's projection space where `vanillaDepth == 1.0`, or isolate the depth pass cleanly.
* **Secondary Liabilities**: ~8.3 MB extra VRAM at `1080p` (within the `768 MB` cap), one `glBlitFramebuffer` / FBO bind transition per frame, and depth-reprojection math in the compositing shader if writing back into vanilla's depth buffer.

### 2. [Major] Unbounded Dirty Write-Back Heap Accumulation vs. Fixed `30 s` Flush and `250 ms` Teardown Cap
* **Affected Scope**: `storage` & `platform` (`LodRegionStore`, `OverworldLodSession` — lines 145, 157, 256, 366, 469)
* **False Compromise**: The design throttles background persistence to a static `<= 4` dirty regions every `30 s` (lines 145, 366) to avoid SSD write bursts, while simultaneously imposing no heap ceiling or backpressure on dirty `LodChunkSnapshot` entries inside `LodRegionStore` and capping dimension-exit flush wait at `<= 250 ms` (lines 157, 469). During sustained fast elytra flight or teleports across multiple `32×32` regions, dirty `LodChunkSnapshot` objects (`SpanColumn[256]`) can accumulate on the JVM heap faster than `4 regions / 30 s` drains them—risking GC pauses beyond the `10 ms/frame` budget and leaving a large dirty backlog that cannot be LZ4-compressed, `fsync`ed, and atomically moved within `250 ms` on dimension exit (causing dropped dirty data or teardown stalls).
* **Proposed Resolution**: **Dynamics** + **Beforehand Cushioning**: Replace the fixed `30 s` / `4`-region cadence with adaptive watermark-driven flushing (triggering continuous background flushes on `vovklod-io-write` when dirty region count or estimated dirty heap bytes cross a low/high watermark, and eagerly flushing regions the player leaves) paired with a bounded dirty write-back queue that applies backpressure to non-edit capture when storage falls behind.
* **Secondary Liabilities**: Slightly higher SSD write frequency during fast cross-region flight, additional watermark/backpressure state in `LodRegionStore`, and temporary throttling of new chunk captures during extreme teleportation bursts.

### 3. [Major] Partial Horizon Pre-Downsampling (`16×` Only) Forcing `1×` Full-Chunk Decoding for `4×` and `8×` Rings
* **Affected Scope**: `storage` & `render` (`VlodRegionFile`, `LodTileMeshCoordinator` — lines 129, 144, 360, 424)
* **False Compromise**: `VlodRegionFile` persists a pre-downsampled `16×` region summary slot specifically so outer-horizon tiles load without decoding 1,024 full chunks (lines 144, 360), yet `LodTileMeshCoordinator` still reads full `1×` chunk payloads for all `2×..8×` rings (line 424). At `128–256` chunks render distance, the `4×` (`64–128` chunks) and `8×` (`128–192` chunks) rings span ~512 tiles (`131,072` `1×` chunks), forcing the `1–2` `Thread.MIN_PRIORITY` workers to read, LZ4-decompress, and downsample `256` `1×` chunks per tile on the fly. The design accepts heavy runtime I/O and meshing latency for `4×`/`8×` tiles to avoid storing additional coarse summaries.
* **Proposed Resolution**: **Preliminary Action**: Extend the optional summary slot mechanism in `VlodRegionFile` (line 360) to also persist `4×` (`128×128` columns/region) and `8×` (`64×64` columns/region) region summaries alongside `16×` during dirty region flushes, allowing `4×` and `8×` tiles to load from single coarse payloads just like `16×` tiles.
* **Secondary Liabilities**: Modest `.vlod` file size overhead (~7–10% for `4×` + `8×` + `16×` summaries combined), additional downsampling work on `vovklod-io-write` during region flushes, and summary invalidation/recomputation when chunks inside a region are edited.

### 4. [Major] Head-of-Line Contention and Blocking I/O on the Shared `1–2` Worker Pool
* **Affected Scope**: `producer` & `render` (`LiveChunkSnapshotExtractor`, `LodTileMeshCoordinator` — lines 98, 138, 152, 379, 424)
* **False Compromise**: To avoid starving Minecraft/Sodium threads, both `LiveChunkSnapshotExtractor` (chunk ingestion) and `LodTileMeshCoordinator` (visible tile meshing) share a single `1–2` thread `Thread.MIN_PRIORITY` `vovklod-worker-*` pool (lines 98, 138, 152, 424) with no queue segmentation or async I/O decoupling. When `LodTileMeshCoordinator` blocks waiting on `LodRegionStore` reads or when world join/teleport floods `LiveChunkSnapshotExtractor` with ~1,000 uncaptured chunks, one workload stalls the other—delaying visible tile meshes behind bulk capture or starving chunk extraction behind disk I/O waits.
* **Proposed Resolution**: **Segmentation** + **Inversion**: Keep total active background CPU concurrency bounded to `1–2` threads, but invert I/O waiting via non-blocking `CompletableFuture` continuations (**Inversion**: `LodRegionStore` triggers the meshing task upon I/O completion instead of workers blocking on disk reads) and segment/prioritize the compute queue so near-ring visible tile meshes and imminent-unload captures preempt bulk background extraction.
* **Secondary Liabilities**: Async state-machine indirection in `LodTileMeshCoordinator` (`LOADING_CHUNKS` -> `MESHING`) and more complex epoch-cancellation handling across I/O and compute boundaries.

### 5. [Nit] Session-Only Capture Tracking Re-Ingesting Cached Chunks and Dropping Burst Unloads
* **Affected Scope**: `producer` & `storage` (`LiveChunkSnapshotExtractor`, `LodRegionStore` — lines 138, 379)
* **False Compromise**: `LiveChunkSnapshotExtractor` tracks captured chunks solely in a per-session `LongOpenHashSet` populated on `ChunkEvent.Load` (line 379) without checking whether a chunk already exists as `VISITED_EXACT` in `LodRegionStore`. On every world load in a previously visited area (e.g., CUJ 1), all ~1,000+ loaded chunks are treated as uncaptured, copied on the client thread within the `<= 0.5 ms/tick` cap, re-extracted, and re-dirtied in `.vlod` storage—wasting client-thread budget and causing excess uncaptured chunks during burst unloads (`> 8` chunks/tick) to be dropped.
* **Proposed Resolution**: **Preliminary Action** + **Beforehand Cushioning**: Retain a compact in-memory TOC presence bitset (`128` bytes per `32×32` region) in `LodRegionStore` checked on `ChunkEvent.Load` so cleanly persisted chunks are skipped immediately without client-thread `PalettedContainer` copies, reserving the `<= 0.5 ms/tick` capture budget for genuinely uncached or edited chunks.
* **Secondary Liabilities**: Minimal heap footprint for loaded region TOC bitsets (~128 bytes per touched region) and lazy TOC header reads on `vovklod-io-read` when entering new regions.
