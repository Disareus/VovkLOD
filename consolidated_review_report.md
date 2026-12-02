# Consolidated Goldfish Review Report (Pass 3)

* **Target Document:** [vovklod.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/docs/designs/vovklod.md) (`487` lines)
* **Semantic Split:** `FeatureRange: 1..267` | `DetailedRange: 268..487`
* **GoldfishContext:** None (`[]`, declined by user; zero workspace links in document)
* **Execution Mode:** `Uninterrupted Full Flow` (Stages 5 -> 6 -> 7 -> 8 -> 9 -> Consolidation)
* **Consolidated Totals (Post Stage 8 Triage):** `6` Blockers | `13` Majors | `5` Nits (**24 action items total**)

---

## Stage Reports
* **Stage 5:** [zoom_out_report.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/zoom_out_report.md) (`egm-zoom-out`: 1B/6M/2N; `egm-inventive-catalyst`: 0B/4M/1N)
* **Stage 6:** [comprehension_report.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/comprehension_report.md) (`egm-comprehension`: 2B/9M/3N)
* **Stage 7:** [critic_report.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/critic_report.md) (`egm-design`: 3B/6M/1N; `egm-structural`: 0B/2M/4N; `egm-style`: 0B/4M/4N)
* **Stage 8:** [intermediate_zoom_out_report.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/intermediate_zoom_out_report.md) (`egm-zoom-out` triage: 2B/6M/1N)
* **Stage 9:** [implementation_readiness_report.md](file:///e:/AIslope/minecraft_stuff/LoD_performancde/implementation_readiness_report.md) (`egm-implementation-readiness`: 5B/9M/2N; `egm-codebase-details`: 5B/12M/5N; `egm-style`: 0B/10M/15N)

---

## Prioritized Consolidated Action Items

### 🔴 Blockers (6)

1. **`B1` — Fix OpenGL Depth Read-Write Feedback Loop, Depth-Space Mismatch, Near Clipping & Cutout Ordering**
   * **Affected Scope:** `Technical Plan §4` (`#L151`), `Phase 5 #24 lod_terrain.frag` (`#L400`), `Phase 5 #31 LodWorldRenderer` (`#L428`), `Phase 6 #40` (`#L469`)
   * **Problem:** Binding `MainRenderTarget#getDepthTextureId()` (`u_VanillaDepthTex`) while `MainRenderTarget` remains bound with `RenderSystem.depthMask(true)` creates an OpenGL Section 4.4.3 rendering feedback loop (undefined behavior on Windows AMD `atigl6xx.dll`). Writing `near = 8.0` LOD depth into vanilla's `near = 0.05` depth buffer corrupts sorting for downstream entities, water, weather, and clouds; `near = 8.0` clips local LOD terrain within 8 blocks underfoot; hooking `AFTER_SOLID_BLOCKS` runs before `AFTER_CUTOUT_BLOCKS` (occluding Sodium leaves/flowers/glass); and `discard if vanillaDepth < 1.0` hides closer un-uploaded LODs behind farther Sodium chunks.
   * **Fix (Respecting Stage 8 Triage):** Hook `RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS` (after cutout blocks write depth). Copy `MainRenderTarget` depth once via depth-only `glBlitFramebuffer(..., GL_DEPTH_BUFFER_BIT, GL_NEAREST)` into a read-only viewport-sized depth texture (do not allocate a separate full-color FBO unless depth-reprojection compositing proves insufficient). Lower LOD near plane (`<= 1.0`), replace `vanillaDepth < 1.0` discard with linear-depth comparison (`vanillaLinearDepth <= lodLinearDepth`), and either run with `depthMask(false)` + linear depth test against the copied depth texture or write projected vanilla `gl_FragDepth = clamp(projectVanillaDepth(lodEyeZ), 0.0, 0.999999)`. Explicitly enable `GL_DEPTH_TEST` (`GL_LEQUAL`) and `GL_CULL_FACE`.

2. **`B2` — Fix `R32UI` Shader Uniforms (`u_TileChunkOrigin`), Non-Sharing Vertex Invariant, VAO / `glVertexAttribIPointer` & `F3+A` Reset**
   * **Affected Scope:** `Technical Plan §1, §4` (`#L129–L130`, `#L149–L150`), `Phase 2 #13/#14` (`#L332–L340`), `Phase 5 #23/#25/#28/#31` (`#L396`, `#L404`, `#L416`, `#L428`)
   * **Problem:** `lod_terrain.vert` cannot compute exact integer world chunk `(cx, cz)` from float camera-relative `u_TileRelOrigin` because `LodShaderProgram` omits `u_TileChunkOrigin` (or `u_CameraPos`). Core GL 3.3 requires a bound non-zero VAO, integer attributes require `glVertexAttribIPointer`, and `R32UI` requires `usampler2D` + `GL_R32UI` / `GL_RED_INTEGER` / `GL_UNSIGNED_INT`. Additionally, `% 128` fails on negative chunks, `u_ReadinessOrigin` convention (`min-corner` vs `center`) and `maskedRdChunks` source are unstated, vertices shared across `(cx, cz, sectionY)` stretch on collapse, `uploadChunks` lacks window bounds checks, and `F3+A` (`SodiumWorldRenderer.reload()`) / render-distance resets leave stale `1` bits.
   * **Fix:** Add `uniform ivec2 u_TileChunkOrigin` (`(tileX * 16, tileZ * 16)`) to `lod_terrain.vert` & `LodShaderProgram`; specify `u_ReadinessOrigin = (camChunkX - 64, camChunkZ - 64)` min-corner with `& 127` toroidal indexing (`u_MaskedRdChunks = min(vanillaRenderDistance, 63)`), `uploadChunks` bounds checks, teleport full-clear, `F3+A` / reset hook, and strict per-`(cx, cz, sectionY)` non-sharing vertex ownership; define the exact VAO attribute bindings (`glVertexAttribIPointer` / `glVertexAttribPointer`), `usampler2D`, `GL_RED_INTEGER`/`GL_UNSIGNED_INT`, and `drainDirtyTexels`/`reset` APIs.

3. **`B3` — Resolve Vertex Layout Contradictions (`skyExposed`, Skirt Underflow) & Remove Non-Existent `BufferUploader.reset()` / `GlStateManager` APIs**
   * **Affected Scope:** `Technical Plan §4` (`#L153`), `Risks` (`#L249`), `Phase 2 #13` (`#L332–L336`), `Phase 5 #23/#24/#25/#31` (`#L396–L428`)
   * **Problem:** `lod_terrain.vert` passes `"sky exposure"` not present in the 16-byte vertex struct (`uint32 flags` only defines `bit 0 = skirtFlag`), `yTop - stride` downward skirts underflow `uint16 (y - minBuildHeight)` near `Y = -64`, `BufferUploader#reset()` is internal/private in MC 1.21.1, and `GlStateManager` has no `saveState()` / `restoreState()` API.
   * **Fix:** Define `bit 1 = skyExposedFlag` in `uint32 flags` (or remove `"sky exposure"` from `lod_terrain.vert` since overhang shading is baked into `A`), document `skirtFlag` shader behavior, and clamp skirt bottom `y` to `Math.max(minBuildHeight, yTop - stride)`. Remove `BufferUploader.reset()` and invent-free `GlStateManager` save/restore; reuse Blaze3D `ShaderInstance` / `RenderSystem` where viable and explicitly save/restore bound VAO, VBO, IBO, program, active texture units `0`/`1`, depth/cull/blend flags via `GL11.glGetInteger` + `RenderSystem`.

4. **`B4` — Fix Leaf Classification Shadowing, Biome Section-Local Quart Coordinates & Off-Thread `CollisionShape`**
   * **Affected Scope:** `Phase 2 #10` (`#L320`), `Phase 4 #20` (`#L379`)
   * **Problem:** In `LiveChunkSnapshotExtractor`, rule `(2)` (`!state.getCollisionShape(...).isEmpty()`) matches full-block `LeavesBlock` before rule `(3)` (`state.is(BlockTags.LEAVES)`), making `FOLIAGE_CUTOUT_AS_SOLID` and `bit 2 = FOLIAGE` unreachable dead code. Calling `getCollisionShape` on worker threads needs explicit `EmptyBlockGetter.INSTANCE, BlockPos.ZERO`. Calling `LevelChunkSection#getBiomes()` with world `(x >> 2, y >> 2, z >> 2)` throws `IndexOutOfBoundsException` at negative Overworld `y`.
   * **Fix:** Either drop unused `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` per Stage 8 YAGNI cleanup, OR move `state.is(BlockTags.LEAVES)` ahead of `getCollisionShape` and specify downstream behavior; mandate `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` on workers; and fix biome sampling to section-local quart coordinates `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)`.

5. **`B5` — Eliminate Staging Sub-Mesh Slicing Contradiction & Add Frustum-Visible VRAM Exhaustion Guard**
   * **Affected Scope:** `Technical Plan §5` (`#L157`), `Phase 5 #26/#27/#30/#31/#32` (`#L406–L432`)
   * **Problem:** `DirectStagingPool` splits dense tiles into multiple sub-mesh slices within `4 MB` + `2 MB` slots (`1:N` tile-to-VBO), contradicting `TileVramCache` (`1:1` single VBO/IBO per tile) and `LodWorldRenderer`, while dense `2×`/`4×` tiles can exceed `<= 768 MB` for the frustum-visible set alone where off-screen LRU eviction cannot free memory.
   * **Fix (Per Stage 8 Triage):** Drop sub-mesh slicing and the `64 MB` slot pool; use one reusable direct buffer pair per worker sized cleanly for a single tile (`1:1` tile-to-VBO/IBO), use non-blocking `tryAcquire()` (re-marking `DIRTY` if busy), track per-tile visibility in `TileVramCache` (`LinkedHashMap` access-order protecting current-frame draws), and add an on-budget VRAM guard (skipping/evicting farthest tiles or clamping effective LOD distance when resident visible geometry hits `768 MB`).

6. **`B6` — Remove `16×` Region Summaries & YAGNI Schema Fields; Document Unlisted Core/Color Types**
   * **Affected Scope:** `Technical Plan §3` (`#L144`), `Alternative L` (`#L235`), `Phase 2 #11` (`#L324`), `Phase 3 #17/#18` (`#L358–L366`), `Phase 5 #29/#30` (`#L420`, `#L424`)
   * **Problem:** `16×` region summaries add premature optimization, region-vs-tile `32×32`/`16×16` misalignment, missing rebuild rules, and a contradictory `"2×2-region ... 32×32 block resolution per region"` description; `ChunkProvenance.BACKGROUND_APPROX`, TOC `provenance`/`3B reserved` (`4 KB`/region), and `compressionCodec` violate YAGNI; and `ColorResolver` / `ColorSnapshot` are missing explicit file-plan declarations.
   * **Fix (Per Stage 8 Triage):** Remove `LodRegion16xSummary`, `has16xSummary`, and the extra `16×` TOC entry in v1.0 so `LodRegionStore` and `LodTileMeshCoordinator` use one uniform `1×` chunk-loading path (also reject multi-ring `4×`/`8×` pre-downsampling). Remove `ChunkProvenance`, TOC `provenance`/`reserved`, and `compressionCodec` (`schemaVersion = 1` covers future versions). Explicitly declare `ColorResolver.java` (in `core/mesh/`, accepting `SpanColumn.flags`) and nested `ClientColorLookup.ColorSnapshot` in Target Files.

---

### 🟡 Majors (13)

7. **`M1` — Fix `LodMeshBuilder` Ring Bounds, `-Y` Cap `sectionYIndex`, `+X/+Z` `localChunkX/Z`, Border Skirts & AO Math**
   * **Affected Scope:** `Technical Plan §1` (`#L129`), `Phase 2 #13` (`#L330–L336`)
   * **Fix:** Specify half-open ring bounds `[0, 64), [64, 128), [128, 192), [192, 256]` anchored to nearest chunk in tile with exact `±4` hysteresis thresholds; derive `localChunkX/Z` from owning cell `(cellX >> 4, cellZ >> 4)` (not `+X/+Z` vertex coords); add `-Y` cap `sectionYIndex = clamp((yMin - minBuildHeight) >> 4, 0, 31)`; split vertical faces at 16-block Y boundaries for all `2×`/`4×` tiles to prevent border-crossing remeshes; clarify unconditional border skirts or 1-cell neighbor halo; define the 4 AO multipliers and 3-neighbor check.

8. **`M2` — Complete `.vlod` Binary Format & `LodRegionStore` Contracts**
   * **Affected Scope:** `Technical Plan §3` (`#L144–L145`), `Phase 2 #10` (`#L320`), `Phase 3 #17/#18` (`#L357–L367`)
   * **Fix:** Specify `uint16` UTF-8 string length prefixes, exact CRC32 coverage (`0..15` + palette + TOC; `chunkCrc32` on uncompressed payload), `(localZ * 32) + localX` TOC indexing, `compressedLen == 0` absent sentinel, `1×` column reduction fallback (`spanCount <= 32`), chunk-to-region palette remapping and read-modify-write disk merging in `flushDirty`, `CompletableFuture<Optional<LodChunkSnapshot>>` on `loadChunk`, dirty-count threshold + `30 s` periodic flushing, clearing dirty write-back entries under write lock in `purgeAll()`, and explicitly locking pruning exclusion to **LOD render distance**.

9. **`M3` — Simplify Capture -> Storage -> Coordinator Handoffs & Resolve Teardown Race**
   * **Affected Scope:** `Technical Plan §2, §4, §5` (`#L138–L139`, `#L152`, `#L157`), `Phase 4 #20/#21` (`#L379`, `#L383`), `Phase 5 #30` (`#L424`), `Phase 6 #40` (`#L469`)
   * **Fix (Per Stage 8 Triage):** Remove readiness-based edit remesh suppression (let `DirtyChunkDebouncer` mark tiles `DIRTY` directly) and remove the synchronous client-thread dirty-unload extraction fallback (`<= 8`/tick), enqueuing uncaptured chunks onto `vovklod-worker-*` within the `<= 0.5 ms/tick` cap and tracking mass unload drops diagnostically. Wire `LiveChunkSnapshotExtractor` completion via `LodRegionStore.putDirtyChunk` directly to `LodTileMeshCoordinator` (`DIRTY`). Chain `LodRegionStore` `CompletableFuture` reads to meshing continuations instead of blocking worker threads. Synchronously snapshot pending `DirtyChunkDebouncer` edits before `ClientLevel` closes, cancel queued unstarted writes, and join active `.vlod` commits cleanly (serializing any reopen behind `closeFuture` instead of a `250 ms` race). Specify cross-category contiguous span merging and `SKY_EXPOSED` (topmost span per column).

10. **`M4` — Fix `ClientColorLookup` 1.21.1 APIs, ABGR-to-ARGB Swap, Water Tint & `F3+T` Tile Reset**
    * **Affected Scope:** `Technical Plan §1` (`#L132`), `Phase 2 #13` (`#L335`), `Phase 5 #29/#30` (`#L420`, `#L424`)
    * **Fix:** Replace `@Deprecated` `BakedModel#getParticleIcon()` with `getParticleIcon(ModelData.EMPTY)`; pass `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` to `getMapColor`; use a synthetic single-biome `BlockAndTintGetter` + tint-index check in `BlockColors#getColor` so untinted stone/planks are never biome-tinted; unpack `NativeImage#getPixelRGBA` ABGR channels into RGB cleanly; pass `SpanColumn.flags` into `ColorResolver` so `WATER` blocks (kelp, seagrass, waterlogged slabs) sample `Biome#getWaterColor()`; split block-base and biome-tint lookup tables in `ColorSnapshot`; and reset `LodTileMeshCoordinator` tile states to `DIRTY` alongside `TileVramCache` clearing on `F3+T`.

11. **`M5` — Scale LOD Fog Beyond Vanilla Distance, Specify `u_SkyLightTint` & Fix Iris Suspend/Resume Lifecycle**
    * **Affected Scope:** `Goals` (`#L30`), `CUJ 2/4` (`#L60`, `#L72`), `Technical Plan §4–§5` (`#L151`, `#L159`), `Phase 5 #24/#31` (`#L400`, `#L428`), `Phase 6 #34/#35` (`#L445`, `#L449`)
    * **Fix:** Scale LOD fog bounds to `lodRenderDistanceChunks * 16.0` (e.g., `max(vanillaFog, lodDist * ...)` when not submerged/blinded) instead of passing raw vanilla `getShaderFogEnd()`. Derive `u_SkyLightTint` from `ClientLevel#getSkyDarken(partialTick)`. Poll Iris and `enableRendering` cleanly, call `LodTileMeshCoordinator#invalidateAllGpuTiles()` when freeing VRAM so tiles recover on shader-off or re-enable, isolate `IrisApi` behind a separate optional compat class (`NoClassDefFoundError` guard), and keep Iris suspension isolated to rendering/VRAM (updating `CUJ 4` & `§5` to match `RuntimeSafetyGuards`).

12. **`M6` — Normalize `R32UI` `<= 32`-Section Bound Against `level.getMinSection()`**
    * **Affected Scope:** `Non-Goals` (`#L38–L46`), `Technical Plan §4` (`#L150`), `Risks` (`#L247–L251`), `Phase 2 #14` (`#L340`)
    * **Fix (Per Stage 8 Triage):** Explicitly normalize section indices against `level.getMinSection()`, bound v1.0 readiness masking to `<= 32` vertical sections in `Non-Goals` and `Risks`, and bypass readiness bits for out-of-range sections `>= 32` rather than aliasing onto bit `31` or widening the texture to `RG32UI`/`RGBA32UI`.

13. **`M7` — Fix `build.gradle` ModDev `unitTest`, `lz4-java`, Sodium 0.6.5 Mixin Descriptors & NeoForge Bus Split**
    * **Affected Scope:** `Phase 1 #4` (`#L291`), `Phase 6 #37/#38/#40` (`#L457`, `#L461`, `#L469`)
    * **Fix:** Add `unitTest { enable(); testedMod = mods."${mod_id}" }` inside `neoForge { ... }`, declare `implementation "org.lz4:lz4-java:1.8.0"` explicitly (without `jarJar`), add OS-detected LWJGL native `testRuntimeOnly` coordinates and Java 21 Mockito agent. Pin exact verified Sodium `0.6.5` JVM descriptors and `@At` targets (verifying empty-section upload & `onChunkRemoved` / `F3+A` hooks), evaluate `ClientChunkCache#replaceWithPacketData`/`drop` if `ClientLevel` `ChunkEvent` skips ring-buffer evictions, and separate Mod Event Bus vs `NeoForge.EVENT_BUS` + `PreparableReloadListener` apply stage in `VovklodMod`.

14. **`M8` — Lift Low-Level Bit-Shifts, Retry Timings & Unverified Mixin Internals Out of Architecture Prose**
    * **Affected Scope:** `Technical Plan` (`#L145`, `#L157`), `Detailed Implementation Plan` (`#L333–L336`, `#L361–L362`, `#L379`, `#L396`, `#L408`, `#L428`, `#L449`, `#L457`, `#L461`)
    * **Fix:** Keep high-level contracts, invariants, and data flows in `Technical Plan`, and defer exact bytecode targets, reflection paths, and sleep durations until dependencies resolve in Phase 1/6.

15. **`M9` — Deduplicate Budgets, Reorder `NFRs`, Tighten `Alternatives` & Complete `Risks`**
    * **Affected Scope:** `Overview` (`#L15`), `Goals` (`#L28–L34`), `Non-Goals` (`#L38–L46`), `Alternatives` (`#L171–L241`), `Risks` (`#L245–L251`), `NFRs` (`#L253–L258`)
    * **Fix:** Move `## Non-Functional Requirements` immediately after `## Non-Goals` as the single numeric source of truth and make `## Goals` directional; fold or condense redundant scope restatements in Alternatives B/C/D/K and repeated Polaris prose; clarify multi-axis wording in Alternatives L/M; add concise alternatives/risk rows for depth-blit compositing, teardown race, `> 32` sections, staging bounds, and unload bursts.

16. **`M10` — Calibrate Absolute Guarantees & Replace Subjective Qualifiers (`CALIBRATE`)**
    * **Affected Scope:** `The Problem` (`#L19`, `#L23`), `Goals` (`#L29`), `Technical Plan` (`#L143`, `#L147`, `#L151`, `#L153`), `Alternatives` (`#L168`, `#L175`, `#L181`, `#L187`, `#L223`, `#L241`), `Overview` (`#L11`, `#L15`), `CUJ 2` (`#L60`)
    * **Fix:** Replace unverified assertions ("Players running existing LOD mods hit...", "Zero vanishing terrain", "guarantees exact geometry", "eliminate native leaks", "simple and driver-safe") and vague modifiers ("mid-range", "flat blocks", "readable", "fragile", "tweaks", "clean 24-bit depth", "low") with calibrated technical specifications.

17. **`M11` — Fix Terminology Collisions & Imprecise Phrasing in `DetailedRange`**
    * **Affected Scope:** `Phase 2 #9/#10/#12/#13` (`#L316`, `#L320`, `#L328`, `#L332`), `Phase 3 #17` (`#L357`), `Phase 4 #20` (`#L379`), `Phase 5 #25/#28` (`#L404`, `#L416`), `Verification Plan` (`#L477`, `#L481–L482`)
    * **Fix:** Replace `"mid-flight"` -> `"at runtime"`, normalize `65,535`, fix `"coalescing adjacent gaps"` -> `"merging adjacent spans separated by a gap smaller than stride"`, `"dominant/mode"` -> `"mode"`, `"vanilla lz4-java"` -> `"Minecraft's bundled lz4-java"`, clarify `LiveChunkSnapshotExtractor` tick-drain vs unload-fallback wording, change `"throw clear error logs"` -> `"log the shader info log and throw an exception"`, calibrate `"O(1) glTexSubImage2D"` -> `"1×1 glTexSubImage2D updates"`, drop `"smoothly"`, and quantify `"idle behavior in Nether/End"` -> `"0 draw calls and 0 chunk captures in Nether/End"`.

18. **`M12` — Define `u_LodViewProj` FOV Extraction & `u_DebugOverlay` Mode Constants**
    * **Affected Scope:** `Phase 5 #24/#25/#31` (`#L400`, `#L404`, `#L428`)
    * **Fix:** Specify rebuilding `lodProj` using `event.getProjectionMatrix().m00()` and `m11()`, define `u_DebugOverlay` constants (`0 = OFF`, `1 = READINESS_MASK`), and explain what the debug overlay renders visually.

19. **`M13` — Align `ClientColorLookup` / `MapColor` Fallback & Specify `IntegratedServer` Path Resolution**
    * **Affected Scope:** `Non-Goals` (`#L42`), `CUJ 5` (`#L78`), `Technical Plan §1` (`#L132`), `Phase 5 #29` (`#L420`), `Phase 6 #40` (`#L469`)
    * **Fix:** Align `Non-Goals`, `CUJ 5`, and `ClientColorLookup` on one explicit `MapColor` fallback rule (e.g., blocks without readable sprite texels or requiring world/position context); specify `Minecraft.getInstance().getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize()` in `OverworldLodSession`.

---

### 🟢 Nits (5)

20. **`N1` — Fix `FeatureRange` Structural/Diagram Polish & CUJ Phrasing** (`#L72`, `#L78`, `#L88`, `#L93–L124`, `#L108`, `#L128`, `#L145`, `#L149–L150`, `#L247`, `#L257`)
    * Align package order (`core, producer, storage, render, platform`), strip backticks inside the fenced ASCII diagram (`16x16`), align right border margin on L93, fix client-poll arrow label (`client-thread poll (<= 0.5 ms/tick) -> 1-2 MIN_PRIORITY workers`), harmonize `SpanColumn` pluralization, remove implementation terms inside `CUJ 4/5` assertions (`0 draw calls` -> `renders no LOD geometry`, `.vlod storage` -> `cache storage`), replace `SPI`/`deadlocks`/`LZ4 bombs`, and remove duplicate warning nouns (`warning soft-cap notice`).

21. **`N2` — Expand Unexpanded Acronyms & Gloss Domain Terms** (`#L13`, `#L24`, `#L34`, `#L42`, `#L78`, `#L153`, `#L165`, `#L195`, `#L201`, `#L262`, `#L479`)
    * Expand `MSPT` (`milliseconds-per-tick`), `TDR` (`Timeout Detection and Recovery`), and `AMD RGP` (`AMD Radeon GPU Profiler`), and concisely gloss external mods (`Sodium`, `Iris`, `Distant Horizons`, `voxy-neoforge`, `Chunky`, `Bobby`, `Farsight`) and MC terms (`.mca`, `MapColor`, `ResourceLocation`).

22. **`N3` — Complete Manifest & Mixin Boilerplate (`neoforge.mods.toml`, `vovklod.mixins.json`)** (`#L295`, `#L439`, `#L441`)
    * Add `ordering`, `neoforge` `versionRange="[21.1.72,)"`, mark `#33 neoforge.mods.toml (Modify)`, and specify `"required": true`, `"minVersion": "0.8"`, `"injectors": { "defaultRequire": 1 }`.

23. **`N4` — Clarify Minor `storage`, `command`, `test` & `staging` Boundaries** (`#L358–L360`, `#L366`, `#L370`, `#L408`, `#L465`)
    * Specify excluding bytes `16..19` from `headerPaletteTocCrc32`, `Integer.toUnsignedLong` checks, `/lod` Brigadier permission level `0` + exact F3 HUD stat names, and checking `net.minecraft.`, `com.mojang.`, `org.lwjgl.`, `net.neoforged.` inside `core` and `storage` in `VlodRegionAndQuotaTest`.

24. **`N5` — Tighten `DetailedRange` Style & Remove Redundant Modifiers** (`#L270`, `#L291`, `#L299`, `#L324`, `#L334`, `#L340`, `#L344`, `#L366`, `#L400`, `#L408–L412`, `#L424`, `#L428`, `#L465`, `#L469`, `#L479–L480`)
    * Drop filler words (`greenfield`, `hard`, `explicit`, `strictly`, `strict`, `concise`, `deterministically`), simplify `floor((yMax)...)`, split long comma lists in `#30`/`#31`, and replace `"reference PC"`/`"vanished chunks"` in Verification Plan.

---

## Traceability Matrix

| Source Stage & Finding | Severity | Mapped Task / Disposition |
| :--- | :--- | :--- |
| **Stage 5.1 (`egm-zoom-out`) #1** Depth read-write feedback loop & depth mismatch | Blocker | `B1` |
| **Stage 5.1 #2** Remove premature `16×` region summaries | Major | `B6` |
| **Stage 5.1 #3** Drop `DirectStagingPool` `64 MB` slot pool & sub-mesh slicing | Major | `B5` |
| **Stage 5.1 #4** Remove speculative v1.1/v2.0 YAGNI fields | Major | `B6` |
| **Stage 5.1 #5** Remove readiness edit suppression, drop sync unload fallback, wire capture -> `DIRTY` | Major | `M3` |
| **Stage 5.1 #6** Reuse Blaze3D `ShaderInstance` / `RenderSystem` | Major | `B3` |
| **Stage 5.1 #7** Lift bit-shifts, Mixin internals, reflection & retry weeds | Major | `M8` |
| **Stage 5.1 #8** Align `ClientColorLookup` vs `MapColor` fallback | Nit | `M13` |
| **Stage 5.1 #9** Add Iris capture suspension to `RuntimeSafetyGuards` | Nit | **Rejected (Stage 8 Triage)** — keep capture decoupled from Iris (`M5` aligns `CUJ 4`/`§5` instead) |
| **Stage 5.2 (`egm-inventive-catalyst`) #1** Depth copy + isolated depth compositing | Major | `B1` (depth-only `glBlitFramebuffer`; extra full-color FBO avoided per Stage 8) |
| **Stage 5.2 #2** Adaptive watermark flushing + backpressure queue | Major | `M2`, `M3` (simplified per Stage 8 to dirty threshold + unload snapshot + clean join) |
| **Stage 5.2 #3** Persist `4×` and `8×` multi-ring summaries alongside `16×` | Major | **Rejected (Stage 8 Triage)** — over-engineering / scope creep |
| **Stage 5.2 #4** Non-blocking `CompletableFuture` continuations + segmented priority queue | Major | `M3` (`CompletableFuture` kept; segmented priority queues rejected per Stage 8) |
| **Stage 5.2 #5** In-memory `128`-byte/region TOC presence bitsets | Nit | **Rejected (Stage 8 Triage)** — unnecessary cross-module coupling |
| **Stage 6 (`egm-comprehension`) #1** Missing `u_TileChunkOrigin` / `u_CameraPos` uniform | Blocker | `B2` |
| **Stage 6 #2** `AFTER_SOLID_BLOCKS` depth feedback loop & projection mismatch | Blocker | `B1` |
| **Stage 6 #3** Missing `sky exposure` field in 16-byte vertex layout | Major | `B3` |
| **Stage 6 #4** Contradictory `16×` summary resolution wording | Major | `B6` (subsumed by removing `16×` summaries) |
| **Stage 6 #5** Unlisted types `LodRegion16xSummary`, `ColorResolver`, `ColorSnapshot` | Major | `B6` |
| **Stage 6 #6** Unspecified `u_SkyLightTint` source & computation | Major | `M5` |
| **Stage 6 #7** Sub-mesh slicing vs `1:1` `TileVramCache` contradiction | Major | `B5` |
| **Stage 6 #8** Ambiguous tile ring distance metric, stride & `±4` hysteresis | Major | `M1` |
| **Stage 6 #9** Suppressed `DIRTY` remesh wake-up & capture -> store handoff | Major | `M3` |
| **Stage 6 #10** Unstated `u_ReadinessOrigin` convention & `maskedRdChunks` source | Major | `B2` |
| **Stage 6 #11** Unused `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` | Major | `B4` |
| **Stage 6 #12** `/lod debug` naming, `u_DebugOverlay` visual & `F3+T` `DIRTY` reset | Nit | `M4`, `M12`, `N4` |
| **Stage 6 #13** Architecture diagram arrow & `16x sum.` label | Nit | `N1` |
| **Stage 6 #14** Unexpanded acronyms (`MSPT`, `TDR`, `AMD RGP`) & domain terms | Nit | `N2` |
| **Stage 7.1 (`egm-design`) #1** Depth feedback, depth-space mismatch, 8-block clip -> dedicated FBO | Blocker | `B1` (full-color FBO rejected per Stage 8; depth-only blit + near `<= 1.0` kept) |
| **Stage 7.1 #2** `R32UI` non-sharing vertex invariant, wrap bounds, teleport/reload reset | Blocker | `B2` |
| **Stage 7.1 #3** Staging slot overflow & `<= 768 MB` VRAM deadlock | Blocker | `B5` (simplified per Stage 8 to simple distance/LRU cap) |
| **Stage 7.1 #4** `<= 250 ms` teardown race & `DirtyChunkDebouncer` data loss | Major | `M3` (world-scoped separate store owner rejected per Stage 8; serialize behind `closeFuture` kept) |
| **Stage 7.1 #5** `R32UI` 32-section clamp on custom Overworlds (`> 512` blocks) | Major | `M6` (`RG32UI`/`RGBA32UI` widening rejected per Stage 8; `minSectionY` normalization + 32-section bound kept) |
| **Stage 7.1 #6** Shared worker starvation & silent unload drops | Major | `M3` (kept single `1–2` pool + async futures per Stage 8) |
| **Stage 7.1 #7** Region-palette write amp, `16×` rebuild cost & pruning radius | Major | `B6`, `M2` (per-chunk palettes rejected per Stage 8) |
| **Stage 7.1 #8** Sodium empty-section hook, fog seam, tint gating & Iris capture independence | Major | `M4`, `M5`, `M7` |
| **Stage 7.1 #9** Missing alternatives & risk rows (`feature-spec-standard.md`) | Major | `M9` |
| **Stage 7.1 #10** `GlStateManager` sync & optional Iris classloading guard | Nit | `B3`, `M5` |
| **Stage 7.2 (`egm-structural`) #1** `NFRs` placement & duplication with `Goals` | Major | `M9` |
| **Stage 7.2 #2** Multi-axis bundling in Alternatives `L` and `M` | Major | `M9` (simplified wording per Stage 8) |
| **Stage 7.2 #3–6** Package order, diagram backticks/border, Overview preview, pluralization | Nit | `N1`, `M9` |
| **Stage 7.3 (`egm-style`) #1** Three-way duplication of numeric budgets & scope lists | Major | `M9` |
| **Stage 7.3 #2** Redundant `Non-Goals` in Alternatives & repeated Polaris rationale | Major | `M9` |
| **Stage 7.3 #3** Uncalibrated claims & absolute guarantees (`CALIBRATE`) | Major | `M10` |
| **Stage 7.3 #4** Subjective and vague qualifiers | Major | `M10` |
| **Stage 7.3 #5–8** Synonym redundancy, `SPI`/`deadlocks`, diagram syntax, CUJ internals | Nit | `N1` |
| **Stage 8 (`egm-zoom-out`) #1–9** Whole-doc Zoom Out & Stage 5–7 triage rulings | Blocker–Nit | `B1`–`B6`, `M1`–`M13`, `N1`–`N5` (enforced across entire consolidated set) |
| **Stage 9.1 (`egm-implementation-readiness`) #1** Missing `u_TileChunkOrigin` uniform | Blocker | `B2` |
| **Stage 9.1 #2** OpenGL depth feedback loop & depth-space mismatch | Blocker | `B1` |
| **Stage 9.1 #3** Missing `skyExposed` bit in 16-byte vertex layout & VAO spec | Blocker | `B2`, `B3` |
| **Stage 9.1 #4** Unlisted `ColorResolver`, `LodRegion16xSummary`, sub-mesh slice DTO | Blocker | `B5`, `B6` |
| **Stage 9.1 #5** Undefined `ChunkReadinessTracker` ↔ `ReadinessTextureMask` window/indexing | Blocker | `B2` |
| **Stage 9.1 #6** `VlodRegionFile` binary gaps & `"2×2-region"` contradiction | Major | `B6`, `M2` |
| **Stage 9.1 #7** `LodMeshBuilder` ring bounds, skirt underflow, `-Y` cap & AO math | Major | `B3`, `M1` |
| **Stage 9.1 #8** `LiveChunkSnapshotExtractor` `CollisionShape`, span merging & store wiring | Major | `B4`, `M3` |
| **Stage 9.1 #9** `LodRegionStore.loadChunk` `Optional` return & `16×` summary rebuild | Major | `B6`, `M2` |
| **Stage 9.1 #10** `ClientColorLookup` tint sampling & string keying | Major | `M4` |
| **Stage 9.1 #11** `LodTileMeshCoordinator` staging exhaustion, edit poll & LRU eviction | Major | `B5`, `M3` |
| **Stage 9.1 #12** `LodWorldRenderer` GL state list, `u_LodViewProj`, `u_SkyLightTint`, `u_DebugOverlay` | Major | `B3`, `M5`, `M12` |
| **Stage 9.1 #13** Sodium 0.6.x Mixin descriptors & Iris / `enableRendering` mid-session toggles | Major | `M5`, `M7` |
| **Stage 9.1 #14** `build.gradle` LWJGL test natives & `lz4-java` visibility | Major | `M7` |
| **Stage 9.1 #15** `/lod` permissions, F3 HUD fields & `vovklod.mixins.json` metadata | Nit | `N3`, `N4` |
| **Stage 9.1 #16** `VlodRegionAndQuotaTest` forbidden package prefixes | Nit | `N4` |
| **Stage 9.2 (`egm-codebase-details`) #1** `AFTER_CUTOUT_BLOCKS`, depth loop & depth projection | Blocker | `B1` |
| **Stage 9.2 #2** Non-existent `BufferUploader.reset()` & `GlStateManager` APIs | Blocker | `B3` |
| **Stage 9.2 #3** Leaf classification shadowed by `LeavesBlock` collision & off-thread `BlockGetter` | Blocker | `B4` |
| **Stage 9.2 #4** Core GL 3.3 VAO, `glVertexAttribIPointer`, `usampler2D` (`GL_RED_INTEGER`) | Blocker | `B2` |
| **Stage 9.2 #5** Missing `skyExposure` attribute & `uint16` skirt underflow near `-64` | Blocker | `B3` |
| **Stage 9.2 #6** Suppressed `DIRTY` edit tiles stuck when unloaded inside 63-chunk radius | Major | `M3` |
| **Stage 9.2 #7** Iris toggle leaves `LodTileMeshCoordinator` states `READY` | Major | `M5` |
| **Stage 9.2 #8** Vanilla fog cuts off LODs at ~192 blocks & unspecified `u_SkyLightTint` | Major | `M5` |
| **Stage 9.2 #9** Multi-slice `DirectStagingPool` vs `1:1` `TileVramCache` | Major | `B5` |
| **Stage 9.2 #10** Missing `LodRegion16xSummary.java` & `"2×2-region"` contradiction | Major | `B6` |
| **Stage 9.2 #11** Uncapped `1×` `spanCount > 32` & missing palette merge in `flushDirty` | Major | `M2` |
| **Stage 9.2 #12** Border-crossing remesh contradiction, `+X/+Z` wrap, `-Y` cap, halo, `& 127` | Major | `B2`, `M1` |
| **Stage 9.2 #13** MC 1.21.1 `ClientColorLookup` deprecated API, ABGR swap, water tint, split tables | Major | `M4` |
| **Stage 9.2 #14** Section-local biome quart `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)` | Major | `B4` |
| **Stage 9.2 #15** `build.gradle` `neoForge.unitTest`, `lz4-java:1.8.0`, LWJGL natives, Mockito agent | Major | `M7` |
| **Stage 9.2 #16** `IntegratedServer#getWorldPath`, dimension-switch race, Mod/Game Bus & `F3+T` apply | Major | `M3`, `M7`, `M13` |
| **Stage 9.2 #17** Unverified Sodium `0.6.5` descriptors & `ClientChunkCache#replaceWithPacketData`/`drop` | Major | `M7` |
| **Stage 9.2 #18** `neoforge.mods.toml` (`ordering`, `versionRange`, `(Modify)`) & `mixins.json` | Nit | `N3` |
| **Stage 9.2 #19** `VlodRegionFile` CRC32 byte range `0..15` & `Integer.toUnsignedLong` | Nit | `N4` |
| **Stage 9.2 #20** `u_DebugOverlay` integer constants & `/lod debug overlay` syntax | Nit | `M12` |
| **Stage 9.2 #21** `DirectStagingPool` `1.5 MB` vs `2 MB` index slot headroom | Nit | `B5`, `N4` |
| **Stage 9.2 #22** `purgeAll()` dirty write-back reset under write lock | Nit | `M2` |
| **Stage 9.3 (`egm-style`) #1–10** Clarity, terminology & calibration fixes (`DetailedRange`) | Major | `M11` (`#6` subsumed by `B6`) |
| **Stage 9.3 #11–25** Prose polish & filler removal (`DetailedRange`) | Nit | `N5` |
