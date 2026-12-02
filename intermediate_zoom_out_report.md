# Stage 8: Intermediate Zoom Out Review (Pass 3)

**Target:** `docs/designs/vovklod.md` (`full file: 1–487`)  
**Context Sufficiency:** Pass. The document defines the objective, target hardware/runtime constraints, scope, CUJs, non-goals, architecture, and 6-phase file plan clearly.

---

## Part 1: Whole-Document Zoom Out Audit (`1–487`)

1. **Severity:** Blocker  
   **Affected Scope:** `Technical Plan — 4` (line 151), `Phase 5 — lod_terrain.frag` (line 400), `LodWorldRenderer` (line 428)  
   **Simplicity Rationale:** Sampling `MainRenderTarget#getDepthTextureId()` (`u_VanillaDepthTex`) while `MainRenderTarget` remains bound with `RenderSystem.depthMask(true)` creates an OpenGL read/write feedback loop, while writing `near = 8.0, far = 6144.0+` depth values into vanilla's `near = 0.05` depth buffer corrupts downstream water/cloud sorting and `near = 8.0` clips local LODs underfoot. Avoid dedicated color+depth FBO bloat: copy `MainRenderTarget` depth via a single depth-only `glBlitFramebuffer` to a read-only texture, lower the LOD near plane (`<= 1.0`), and either use `depthMask(false)` or remap `gl_FragDepth` into vanilla projection space where `vanillaDepth == 1.0`.

2. **Severity:** Blocker  
   **Affected Scope:** `lod_terrain.vert` & `LodShaderProgram` (lines 150, 153, 334, 396, 404, 428)  
   **Simplicity Rationale:** `lod_terrain.vert` cannot compute world chunk `(cx, cz)` from camera-relative `u_TileRelOrigin` because `LodShaderProgram` lacks `u_TileChunkOrigin` (or `u_CameraPos`). In addition, `R32UI` masking relies on unstated invariants: vertices must not be shared across `(cx, cz, sectionY)`, window bounds must be checked before modulo-`128` lookup/writes, teleports must clear the mask, and Sodium reload/render-distance resets (`F3+A`) must clear stale bits.

3. **Severity:** Major  
   **Affected Scope:** `Technical Plan — 3` (line 144), `Alternative L` (line 235), `Phase 3 — VlodRegionFile` & `LodRegionStore` (lines 358, 360, 366), `Phase 5 — LodTileMeshCoordinator` (line 424)  
   **Simplicity Rationale:** The `16×` region summary (`LodRegion16xSummary`, `has16xSummary`, extra TOC slot, dual loading path) is a premature optimization that also misaligns `32×32` regions with `16×16` tiles, lacks invalidation rules, and contains contradictory resolution wording (line 360). Use one uniform chunk-loading path in v1.0.

4. **Severity:** Major  
   **Affected Scope:** `Technical Plan — 5` (line 157), `Phase 5 — DirectStagingPool` (line 408), `TileVramCache` (line 412), `RenderMemoryAndCoordinatorTest` (line 432)  
   **Simplicity Rationale:** `DirectStagingPool`'s `64 MB` multi-slot pool and sub-mesh slicing (`1:N` tile-to-VBO/IBO splitting) add complex partial-upload and LRU accounting for only `1–2` workers and `<= 4` uploads/frame. Drop sub-mesh slicing and the slot pool; give each worker a reusable direct buffer pair sized for one tile (`1:1` tile-to-VBO/IBO) and enforce a simple cap/fallback when resident visible tiles approach `768 MB`.

5. **Severity:** Major  
   **Affected Scope:** `Phase 2 — LodChunkSnapshot` (line 324), `Phase 3 — VlodRegionFile` (lines 358, 360), `Phase 4 — LiveChunkSnapshotExtractor` (line 379), `SpanColumn` (line 320)  
   **Simplicity Rationale:** YAGNI violations across data models and schemas: `ChunkProvenance.BACKGROUND_APPROX`, `provenance (uint8)` + `reserved (3 bytes)` per TOC slot (`4 KB`/region of dead bytes), `compressionCodec (uint8)`, and `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` (never read downstream). `schemaVersion = 1` already covers future binary changes.

6. **Severity:** Major  
   **Affected Scope:** `Technical Plan — 2, 4, 5` (lines 138, 152, 157), `LiveChunkSnapshotExtractor` (line 379), `LodTileMeshCoordinator` (line 424), `OverworldLodSession` (line 469)  
   **Simplicity Rationale:** Cross-module state is tangled and contradictory: (a) suppressing edited tile remeshes while chunks are inside Sodium readiness masking contradicts `ChunkReadinessTracker` ("no `100%-ready` tile tracking", line 340) and lacks a wake-up trigger when `DirtyChunkDebouncer`'s `1000 ms` debounce already batches edits; (b) `LiveChunkSnapshotExtractor` lacks an explicit `putDirtyChunk` -> tile `DIRTY` trigger and adds a synchronous client-thread unload fallback (`<= 8` chunks/tick) that violates the `<= 0.5 ms/tick` cap; (c) `OverworldLodSession#close()` waiting `<= 250 ms` while `vovklod-io-write` may still be flushing creates a teardown race on re-entry.

7. **Severity:** Major  
   **Affected Scope:** `Technical Plan — 4` (line 153), `Phase 5 — LodShaderProgram` (lines 402–404), `LodWorldRenderer` (line 428)  
   **Simplicity Rationale:** Re-implementing `LodShaderProgram` and manual `GlStateManager` save/restore + `BufferUploader.reset()` reinvents Blaze3D's `ShaderInstance` and `RenderSystem` and increases the GL state-desync risk documented on line 249.

8. **Severity:** Major  
   **Affected Scope:** `Technical Plan` & `Detailed Implementation Plan` (lines 145, 333–336, 361–362, 379, 396, 408, 428, 449, 457, 461)  
   **Simplicity Rationale:** Altitude drops (implementation weeds) embed unverified private Mixin injection points, reflection method signatures, bit-shift layouts, clip-space constants, and retry sleep timings in the design doc before Gradle dependencies are resolved. Also contains spec gaps/contradictions: `lod_terrain.vert` references `sky exposure` absent from the 16-byte vertex layout, `u_SkyLightTint` and fog extension beyond vanilla render distance are unspecified, `ClientColorLookup` lacks tint-index gating and contradicts `MapColor` fallback wording, and `F3+T` forgets to reset `LodTileMeshCoordinator` tiles to `DIRTY`.

9. **Severity:** Nit  
   **Affected Scope:** `Overview` (lines 13–15), `Goals` (lines 28–34), `Alternatives` (lines 163–241), `NFRs` (lines 253–258), `CUJs` (lines 72, 78)  
   **Simplicity Rationale:** Numeric budgets and `Non-Goals` are duplicated three ways across `Overview`, `Goals`, `Alternatives`, and `NFRs` (which appear after the design instead of before it); `RuntimeSafetyGuards` (line 449) only disables rendering/VRAM on Iris while `CUJ 4` / line 159 also claim capture suspension. Keep Iris isolated to rendering/VRAM only.

---

## Part 2: Triage of Stage 5, Stage 6, and Stage 7 Recommendations

### Stage 5 — Part 1: `egm-zoom-out` (`zoom_out_report.md`)
* **#1 [Blocker] Fix OpenGL Depth Read-Write Feedback Loop & Depth-Space Mismatch:** **Keep (Simplify)**. Use a single depth-only `glBlitFramebuffer` copy into a read-only texture + lower near plane (`<= 1.0`) + `depthMask(false)` or `gl_FragDepth` reprojection; do not add a separate full-color FBO.
* **#2 [Major] Remove `16×` Region Summaries (`LodRegion16xSummary`, extra TOC slot):** **Keep**. Eliminates premature optimization, misalignment, and dual loading paths.
* **#3 [Major] Drop `DirectStagingPool` (`64 MB` slot pool) & Multi-Slice Tile Splitting:** **Keep**. Replace with 1 reusable direct buffer pair per worker and `1:1` tile-to-VBO/IBO mapping.
* **#4 [Major] Remove Speculative v1.1/v2.0 Fields (`ChunkProvenance.BACKGROUND_APPROX`, `provenance`, `reserved`, `compressionCodec`):** **Keep**. Pure YAGNI cleanup.
* **#5 [Major] Remove Readiness-Based Edit Suppression, Drop Sync Unload Fallback, Wire Capture Completion to Tile `DIRTY`:** **Keep**. Simplifies scheduling and fixes capture->render handoff.
* **#6 [Major] Reuse Blaze3D (`ShaderInstance`, `RenderSystem`, `VertexBuffer` where viable):** **Keep (Simplify)**. Reuse `ShaderInstance` and `RenderSystem`; only bypass `BufferBuilder`/`VertexBuffer` if direct `ByteBuffer` zero-copy requires raw VBO/IBO upload, and document that single boundary.
* **#7 [Major] Lift Bit-Shifts, Mixin Internals, Timings, and Reflection Weeds to Contracts:** **Keep**.
* **#8 [Nit] Align `ClientColorLookup` vs `MapColor` Fallback:** **Keep**.
* **#9 [Nit] Add Iris Capture Suspension to `RuntimeSafetyGuards`:** **Reject (Scope Creep / Coupling)**. Keep Iris limited to disabling rendering and freeing VRAM (matching line 449) and update CUJ 4 / line 159; gating `producer` on Iris discards visited terrain and couples `producer` to shader state.

### Stage 5 — Part 2: `egm-inventive-catalyst` (`zoom_out_report.md`)
* **#1 [Major] Depth-Buffer Copy (`glBlitFramebuffer`) + Isolated Depth/Reprojection:** **Keep (Simplify)**. Keep the depth-only blit copy; avoid extra full-color FBO and fullscreen compositing passes.
* **#2 [Major] Adaptive Watermark-Driven Flushing + Backpressure Queue Replacing Fixed `30 s` / `250 ms` Caps:** **Simplify**. Do not build a multi-tier watermark state machine or backpressure throttle into `producer`. Simply flush dirty regions when dirty count exceeds a small fixed threshold (plus periodic `30 s` flush), snapshot debounced edits on unload, and cleanly join `vovklod-io-write` on `close()` without an arbitrary `250 ms` racey exit.
* **#3 [Major] Persist `4×` and `8×` Multi-Ring Region Summaries Alongside `16×`:** **Reject (Over-Engineering / Scope Creep)**. Triples summary metadata, adds write-thread downsampling and partial-region invalidation complexity before proving `1×` chunk reads are a bottleneck.
* **#4 [Major] Non-Blocking `CompletableFuture` Continuations + Segmented Priority Compute Queues:** **Simplify**. Keep non-blocking `CompletableFuture` continuations (already exposed by `LodRegionStore`) so workers never block on disk reads, **but reject** custom segmented multi-lane priority queues and complex `LOADING_CHUNKS -> MESHING` state machines unless profiling proves worker starvation.
* **#5 [Nit] In-Memory `128`-Byte/Region TOC Presence Bitsets to Skip Re-Ingesting Cached Chunks on Join:** **Reject (Over-Engineering)**. The `<= 0.5 ms/tick` client budget already bounds re-ingestion on join; adding cross-module `producer -> storage` TOC presence tracking and lazy header pre-reads adds unnecessary coupling in v1.0.

### Stage 6: `comprehension_report.md`
* **#1 [Blocker] Missing `u_TileChunkOrigin` / `u_CameraPos` Uniform & Ambiguous `localChunkX/Z`:** **Keep**.
* **#2 [Blocker] `AFTER_SOLID_BLOCKS` Depth Feedback Loop & Projection Mismatch:** **Keep (Simplify)**. Same depth-only copy fix as Stage 5.1 #1.
* **#3 [Major] Missing `sky exposure` Field in 16-Byte Vertex Struct:** **Keep**. Drop the unbacked `sky exposure` reference in `lod_terrain.vert` (downward overhang darkening is already baked into `A`).
* **#4 [Major] Contradictory `16×` Summary Resolution Wording:** **Reject / Subsumed** by removing `16×` summaries in v1.0 (Stage 5.1 #2).
* **#5 [Major] Unlisted Types (`LodRegion16xSummary`, `ColorResolver`, `ColorSnapshot`):** **Keep (Simplify)**. Drop `LodRegion16xSummary`; clarify `ColorResolver` / `ColorSnapshot` inline without adding extra file-plan clutter.
* **#6 [Major] Unspecified `u_SkyLightTint` Source/Computation:** **Keep**.
* **#7 [Major] `DirectStagingPool` Sub-Mesh Slicing vs Single-VBO/IBO Contradiction:** **Keep** (resolved by Stage 5.1 #3).
* **#8 [Major] Ambiguous Tile Ring Distance Metric, Stride Definition, and `±4` Hysteresis:** **Keep**.
* **#9 [Major] Suppressed `DIRTY` Remesh Wake-Up & Missing `LiveChunkSnapshotExtractor` -> `LodRegionStore` Handoff:** **Keep** (resolved by Stage 5.1 #5).
* **#10 [Major] Unstated `u_ReadinessOrigin` Convention & `maskedRdChunks` Source:** **Keep**.
* **#11 [Major] Unused `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` Flag:** **Keep**. Remove unused classification/flag.
* **#12–14 [Nits] Command/Overlay Consistency, `F3+T` Tile `DIRTY` Reset, Diagram Labels, Acronym Expansion:** **Keep** (especially `F3+T` resetting tile states to `DIRTY`).

### Stage 7: `critic_report.md`
#### Part 1: `egm-design`
* **#1 [Blocker] Depth Feedback Loop, Depth Mismatch, 8-Block Near Clipping -> Dedicated LOD FBO:** **Simplify**. Keep fixing all three bugs, **but reject dedicated color+depth LOD FBO + fullscreen composite pass bloat**; use a depth-only `glBlitFramebuffer` copy + `near <= 1.0` + `depthMask(false)` or `gl_FragDepth` remap.
* **#2 [Blocker] `R32UI` Non-Sharing Vertex Invariant, Wrap-Around Bounds, Teleport Clear, Reload Reset:** **Keep**. Essential correctness invariants.
* **#3 [Blocker] Staging Slot Overflow & `<= 768 MB` VRAM Eviction Deadlock:** **Simplify**. Fix staging overflow by dropping sub-mesh slicing (Stage 5.1 #3), and fix VRAM exhaustion with a simple hard guard (skip/evict farthest tiles or clamp effective render distance when visible tiles hit `768 MB`) rather than a dynamic multi-ring auto-coarsening scheduler.
* **#4 [Major] `<= 250 ms` Teardown Race & Debouncer Data Loss:** **Keep (Simplify)**. Synchronously snapshot pending debounced chunks before `ClientLevel` closes and cleanly cancel unstarted writes + join active writes on `OverworldLodSession#close()`. Reject splitting `LodRegionStore` into a separate longer-lived world-scoped owner.
* **#5 [Major] `R32UI` 32-Section Clamp on Custom Overworlds (`> 512` blocks):** **Simplify**. Normalize by `level.getMinSection()` and explicitly bound v1.0 readiness masking to `<= 32` sections (skipping out-of-range section bits) rather than widening the texture to `RG32UI` / `RGBA32UI` (`2×–4×` texture memory).
* **#6 [Major] Shared Worker Starvation & Silent Unload Drops:** **Simplify**. Keep the single `1–2` worker pool with non-blocking `CompletableFuture` continuations (Stage 5.2 #4) and remove the synchronous client-thread unload fallback (Stage 5.1 #5) rather than splitting into multiple thread pools.
* **#7 [Major] Region-Palette Write Amplification, Summary Rebuild Cost & Pruning Radius:** **Simplify**. Drop `16×` summaries completely, clarify LOD render distance as pruning exclusion radius, and keep region-wide palettes as-is (per-chunk palettes bloat disk/decode complexity).
* **#8 [Major] Sodium Empty-Section Hook Verification, Fog Coordination, Tint-Index Gating, Iris Capture Independence:** **Keep**. Verify empty-section hook, specify fog distance coordination, gate biome tinting by tint index / `BlockColors`, and keep capture decoupled from Iris rendering suspension.
* **#9 [Major] Missing Alternatives & Risk Rows:** **Simplify**. Add concise rows only for actual v1.0 choices (depth-copy compositing, `R32UI` bounds/teardown, VRAM cap), not speculative rejected multi-pool / FBO designs.
* **#10 [Nit] `GlStateManager` Sync & Optional Iris Classloading Guard:** **Keep**.

#### Part 2: `egm-structural`
* **#1 [Major] `Non-Functional Requirements` Placement & Duplication with `Goals`:** **Keep**. Move NFRs right after `Non-Goals` and keep `Goals` directional.
* **#2 [Major] Split Bundled Multi-Axis Alternatives `L` and `M`:** **Simplify**. Clarify or tighten wording rather than expanding `Alternatives Considered` into 6+ granular sub-alternatives.
* **#3–6 [Nits] Package Order, ASCII Diagram Formatting, Overview Preview, Pluralization:** **Keep**.

#### Part 3: `egm-style`
* **#1 [Major] Deduplicate Three-Way Budgets & Scope Lists:** **Keep**.
* **#2 [Major] Trim Repeated `Non-Goals` in `Alternatives` & Repeated Polaris Rationale:** **Keep**.
* **#3 [Major] Calibrate Absolute Guarantees (`CALIBRATE`):** **Keep**.
* **#4 [Major] Replace Subjective/Vague Qualifiers:** **Keep**.
* **#5–8 [Nits] Redundant Phrasing, Imprecise Terms, Syntax, CUJ Internals:** **Keep**.
