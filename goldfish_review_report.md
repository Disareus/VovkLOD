# Goldfish Annotated Review Report (Pass 3)

**Target:** `docs/designs/vovklod.md` (`full file (1-487)`)
**Status:** resolved

## Prioritized Findings & AI Suggestions

### Issue 1 [`egm-zoom-out` / `egm-inventive-catalyst` / `egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 151, 398-400, 426-428, 469](docs/designs/vovklod.md#L151) (`Technical Plan §4`, `lod_terrain.frag`, `LodWorldRenderer`, `OverworldLodSession`)
*   **Discrepancy Description:** Binding `MainRenderTarget#getDepthTextureId()` (`u_VanillaDepthTex`) while `MainRenderTarget` remains bound with `RenderSystem.depthMask(true)` creates an OpenGL Section 4.4.3 rendering feedback loop; writing `near = 8.0` LOD depth into vanilla's `near = 0.05` depth buffer corrupts entity/water/weather/cloud depth sorting; `near = 8.0` clips local LODs within 8 blocks underfoot; `AFTER_SOLID_BLOCKS` runs before `AFTER_CUTOUT_BLOCKS` (occluding leaves/flowers/glass); and `discard if vanillaDepth < 1.0` hides closer un-uploaded LODs behind farther Sodium chunks.
*   **Rationale:** `B1` across Stages 5–9 (`Stage 8` triage rejects separate full-color FBO bloat and mandates a depth-only blit copy + lower near plane + linear depth comparison).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Copying `MainRenderTarget` depth via depth-only `glBlitFramebuffer` after `AFTER_CUTOUT_BLOCKS` eliminates the feedback loop without extra full-color FBO overhead, while lowering the LOD near plane to `0.5` and projecting `gl_FragDepth` (paired with linear depth testing against the copied depth texture) resolves near-clipping and downstream water/cloud sorting.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §4` (`#L151`), `Phase 5 #24/#31` (`#L400`, `#L428`), `Phase 6 #40` (`#L469`)
    *   Change: Hook `RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS`; copy `MainRenderTarget` depth into a viewport-sized read-only `DEPTH_COMPONENT` texture via `glBlitFramebuffer(..., GL_DEPTH_BUFFER_BIT, GL_NEAREST)`; render LODs with `near = 0.5, far = max(6144.0, lodRenderDistanceChunks * 16.0 * 1.5)`, `GL_DEPTH_TEST` (`GL_LEQUAL`), and `GL_CULL_FACE`; replace `vanillaDepth < 1.0` discard with linear-depth comparison (`vanillaLinearDepth <= lodLinearDepth`); and write projected vanilla depth (`gl_FragDepth = clamp(projectVanillaDepth(lodEyeZ), 0.0, 0.999999)`).

### Issue 2 [`egm-comprehension` / `egm-design` / `egm-zoom-out` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 129-130, 149-150, 332-340, 396, 404, 416, 428](docs/designs/vovklod.md#L149-L150) (`Technical Plan §1, §4`, `LodMeshBuilder`, `ChunkReadinessTracker`, `lod_terrain.vert`, `LodShaderProgram`, `ReadinessTextureMask`)
*   **Discrepancy Description:** `lod_terrain.vert` cannot recover exact integer world chunk `(cx, cz)` from float camera-relative `u_TileRelOrigin` because `u_TileChunkOrigin` is missing; core OpenGL 3.3 requires a bound VAO, integer attributes require `glVertexAttribIPointer`, and `R32UI` requires `usampler2D` + `GL_RED_INTEGER`/`GL_UNSIGNED_INT`; `% 128` fails on negative chunks; `u_ReadinessOrigin` (`min-corner` vs `center`) and `u_MaskedRdChunks` source are unstated; vertices shared across `(cx, cz, sectionY)` stretch on collapse; `uploadChunks` omits window bounds checks; and `F3+A` / render-distance resets leave stale `1` bits.
*   **Rationale:** `B2` across Stages 6–9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Explicitly specifying the integer chunk uniform, VAO attribute layout, `usampler2D` integer texture format, min-corner `& 127` convention, strict per-`(cx, cz, sectionY)` vertex ownership, and `F3+A`/teleport reset hooks makes GPU section masking unambiguous and OpenGL 3.3 Core compliant.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §4`, `Phase 2 #13/#14`, `Phase 5 #23/#25/#28/#31`
    *   Change: Add `uniform ivec2 u_TileChunkOrigin` (`(tileX * 16, tileZ * 16)`) and `uniform int u_MaskedRdChunks` (`min(vanillaRenderDistance, 63)`); define `u_ReadinessOrigin = (camChunkX - 64, camChunkZ - 64)` min-corner with `& 127` bitwise toroidal indexing, `uploadChunks` bounds check, teleport full-clear, `F3+A` (`SodiumWorldRenderer.reload()`) reset hook, `drainDirtyTexels`/`reset`, strict per-`(cx, cz, sectionY)` non-sharing vertex invariant, bound VAO (`glGenVertexArrays`) with `glVertexAttribIPointer` (attrs 0, 1, 3) and normalized `glVertexAttribPointer` (attr 2), and `usampler2D` (`GL_R32UI` / `GL_RED_INTEGER` / `GL_UNSIGNED_INT`).

### Issue 3 [`egm-zoom-out` / `egm-comprehension` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 153, 249, 332-336, 396-400, 428](docs/designs/vovklod.md#L332-L336) (`Technical Plan §4`, `LodMeshBuilder`, `lod_terrain.vert`, `LodWorldRenderer`)
*   **Discrepancy Description:** `lod_terrain.vert` passes `"sky exposure"` missing from the 16-byte vertex layout (`uint32 flags` only defines `bit 0 = skirtFlag`), downward skirts of height `stride` underflow `uint16 (y - minBuildHeight)` near `Y = -64`, `BufferUploader#reset()` is private/internal in Minecraft 1.21.1, and `GlStateManager` has no `saveState()` / `restoreState()` API.
*   **Rationale:** `B3` across Stages 5–9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Dropping the unbacked `"sky exposure"` varying (overhang darkening is already baked into `A`), defining `skirtFlag` vertex behavior, clamping skirt bottom `y`, and specifying real `RenderSystem` / `GL11.glGetInteger` state restoration removes compile failures and vertex spikes.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §4`, `Risks`, `Phase 2 #13`, `Phase 5 #23/#24/#25/#31`
    *   Change: Remove unbacked `"sky exposure"` handoff from `lod_terrain.vert` (relying on baked `A` shade/overhang darkening and `u_SkyLightTint`); define `skirtFlag` usage in `.vert`/`.frag`; clamp skirt bottom `y` to `Math.max(minBuildHeight, yTop - stride)`; remove `BufferUploader.reset()` and invent-free `GlStateManager` save/restore; reuse Blaze3D `ShaderInstance` / `RenderSystem` where applicable and specify explicit `GL11.glGetInteger` + `RenderSystem` save/restore (VAO, VBO, IBO, program, texture units `0`/`1`, depth test/func/mask, cull, blend).

### Issue 4 [`egm-comprehension` / `egm-zoom-out` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 320, 379](docs/designs/vovklod.md#L379) (`SpanColumn`, `LiveChunkSnapshotExtractor`)
*   **Discrepancy Description:** Rule `(2)` (`!state.getCollisionShape(...).isEmpty()`) matches full-block `LeavesBlock` before rule `(3)` (`state.is(BlockTags.LEAVES)`), making `FOLIAGE_CUTOUT_AS_SOLID` and `bit 2 = FOLIAGE` unreachable dead code; calling `getCollisionShape` on workers lacks `EmptyBlockGetter.INSTANCE, BlockPos.ZERO`; and `LevelChunkSection#getBiomes()` with world `(x >> 2, y >> 2, z >> 2)` throws `IndexOutOfBoundsException` at negative Overworld `y`.
*   **Rationale:** `B4` across Stages 6, 8, 9 (`Stage 8` flags unused `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` as YAGNI).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Removing the unused `FOLIAGE_CUTOUT_AS_SOLID` category / `bit 2` flag while letting leaves enter `OPAQUE_TERRAIN` (already biome-tinted via `BlockColors`), specifying `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` on workers, and fixing biome sampling to section-local quart coordinates eliminates dead code and runtime crashes.
*   ***Proposed Edit:***
    *   Location: `Phase 2 #10`, `Phase 4 #20`
    *   Change: Remove unused `FOLIAGE_CUTOUT_AS_SOLID` and `bit 2 = FOLIAGE` (solid blocks including leaves classify as `OPAQUE_TERRAIN`); mandate `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` in `getCollisionShape`; and sample `LevelChunkSection#getBiomes()` at section-local quart coords `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)`.

### Issue 5 [`egm-zoom-out` / `egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 128-129, 153, 157, 250, 408, 412, 424, 428, 432](docs/designs/vovklod.md#L408-L412) (`Technical Plan §5`, `DirectStagingPool`, `TileVramCache`, `LodTileMeshCoordinator`, `LodWorldRenderer`)
*   **Discrepancy Description:** `DirectStagingPool` splits dense tiles into sub-mesh slices within `4 MB` + `2 MB` slots (`1:N` tile-to-VBO), contradicting `TileVramCache` (`1:1` single VBO/IBO per tile) and `LodWorldRenderer`, while dense `2×`/`4×` tiles can saturate `<= 768 MB` for the frustum-visible set alone where off-screen LRU eviction cannot free VRAM.
*   **Rationale:** `B5` across Stages 5–9 (`Stage 8` triage mandates dropping sub-mesh slicing and the `64 MB` slot pool in favor of 1 reusable direct buffer pair per worker + `1:1` tile mapping + simple visible-VRAM ceiling guard).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Replacing the `64 MB` multi-slot slicing machinery with one reusable direct buffer pair per worker (`1:1` tile-to-VBO/IBO, adaptive `K` reduction if a single pathological tile nears buffer capacity), protecting current-frame visible tiles in `TileVramCache`'s access-order `LinkedHashMap`, and capping effective distant draw uploads when visible VRAM reaches `768 MB` keeps memory bounded without slicing bugs.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §5`, `Phase 5 #26/#27/#30/#31/#32`
    *   Change: Drop sub-mesh slicing and the `64 MB` 10-slot pool; give each worker in `DirectStagingPool` one reusable `4 MB` vertex + `1.5 MB` index direct buffer pair (`1:1` tile-to-VBO/IBO, non-blocking try-acquire or adaptive `K` clamp on overflow), track visibility in `TileVramCache`'s access-order `LinkedHashMap` (never evicting current-frame visible keys), and add an on-budget VRAM guard (skip/evict farthest tiles or clamp effective distance if frustum-visible geometry nears `768 MB`).

### Issue 6 [`egm-zoom-out` / `egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Blocker
*   **Affected Scope:** [Lines 144, 235, 324, 335, 358-366, 420, 424](docs/designs/vovklod.md#L358-L366) (`Technical Plan §3`, `LodChunkSnapshot`, `VlodRegionFile`, `LodRegionStore`, `ClientColorLookup`, `LodTileMeshCoordinator`)
*   **Discrepancy Description:** `16×` region summaries add premature complexity, `32×32`/`16×16` misalignment, missing invalidation rules, and contradictory `"2×2-region ... 32×32 block resolution per region"` wording; `ChunkProvenance.BACKGROUND_APPROX`, TOC `provenance`/`3B reserved`, and `compressionCodec` violate YAGNI; and `ColorResolver` / `ColorSnapshot` are absent from `Target Files to Create`.
*   **Rationale:** `B6` across Stages 5–9 (`Stage 8` triage explicitly rejects `16×` and `4×`/`8×` pre-downsampled summaries and speculative schema fields).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Removing `16×` region summaries and speculative v1.1/v2.0 fields simplifies `VlodRegionFile` (16-byte header + 16-byte TOC entry), `LodRegionStore`, and `LodTileMeshCoordinator` to a single uniform `1×` chunk pipeline, while declaring `ColorResolver` and `ColorSnapshot` cleanly completes the type list.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §3`, `Alternative L`, `Phase 2 #11`, `Phase 3 #17/#18`, `Phase 5 #29/#30`
    *   Change: Remove `LodRegion16xSummary`, `has16xSummary`, `loadRegion16xSummary`, the `16×` summary TOC entry, `ChunkProvenance`, TOC `provenance`/`reserved`, and `compressionCodec` (`schemaVersion = 1` covers future formats). Add `ColorResolver.java` (`core/mesh/`, accepting `SpanColumn.flags`) and explicitly note `ClientColorLookup.ColorSnapshot` in Target Files.

### Issue 7 [`egm-comprehension` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 129, 330-336](docs/designs/vovklod.md#L330-L336) (`Technical Plan §1`, `LodMeshBuilder`)
*   **Discrepancy Description:** Overlapping ring thresholds `0–64`, `64–128`, `128–192`, `192–256` without anchor or exact hysteresis inequalities; `+X/+Z` vertex coords wrapping `localChunkX/Z` via `& 0xF`; omitted `-Y` cap `sectionYIndex`; border-crossing remesh contradiction when inner vertical splits are limited to masked distance; missing border skirt halo rule; and unstated 4-level AO math.
*   **Rationale:** `M1` across Stages 6, 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Specifying half-open ranges, owning-column coordinates, `-Y` cap rules, uniform section splitting on `2×`/`4×`, border skirts, and AO weights removes meshing ambiguities.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §1`, `Phase 2 #13`
    *   Change: Specify half-open ring bounds `[0, 64), [64, 128), [128, 192), [192, 256]` anchored at nearest chunk in tile with explicit `±4` hysteresis (`step up at boundary + 4, step down at boundary - 4`); compute `localChunkX/Z` from owning cell `(cellX >> 4, cellZ >> 4)`; add `-Y` cap `sectionYIndex = clamp((yMin - minBuildHeight) >> 4, 0, 31)`; split vertical faces at 16-block boundaries across all `2×`/`4×` tiles; emit downward skirts along cell height steps and tile outer borders (without cross-tile halo reads); and define 4 AO multipliers (`1.0, 0.85, 0.70, 0.55`) from the 3 adjacent upper neighbors.

### Issue 8 [`egm-inventive-catalyst` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 144-145, 320, 357-367](docs/designs/vovklod.md#L357-L367) (`Technical Plan §3`, `SpanColumn`, `VlodRegionFile`, `LodRegionStore`)
*   **Discrepancy Description:** Missing `uint16` UTF-8 string length widths, `headerPaletteTocCrc32` input range, `chunkCrc32` input bytes, TOC slot order, absent sentinel (`compressedLen == 0`), `1×` `spanCount > 32` cap, chunk-to-region palette remapping & read-modify-write disk merging in `flushDirty`, `loadChunk` `Optional` return, dirty-map clearing in `purgeAll()`, threshold flushing, and ambiguous "active render distance" pruning radius.
*   **Rationale:** `M2` across Stages 5, 7, 8, 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Pinning every binary integer width, checksum input, palette merge, `Optional` return, `purgeAll()` lock reset, threshold flush, and LOD-radius exclusion closes all storage ambiguities.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §3`, `Phase 2 #10`, `Phase 3 #17/#18`
    *   Change: Specify `uint16` UTF-8 string lengths; compute `headerPaletteTocCrc32` over header bytes `0..15` + palette + TOC and `chunkCrc32` over uncompressed payload bytes; index TOC as `(localZ * 32) + localX` with `compressedLen == 0` for absent chunks; cap `1×` `SpanColumn`s to `<= 32` spans before serialization; remap chunk palettes into region palettes and read-modify-write merge existing chunks in `flushDirty`; return `CompletableFuture<Optional<LodChunkSnapshot>>`; clear dirty write-back entries under write lock in `purgeAll()`; flush when dirty regions cross a threshold (or every `30 s`); and exclude **LOD render distance** from oldest-modified pruning.

### Issue 9 [`egm-zoom-out` / `egm-inventive-catalyst` / `egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 138-139, 152, 157, 379, 383, 424, 469](docs/designs/vovklod.md#L379-L383) (`Technical Plan §2, §4, §5`, `LiveChunkSnapshotExtractor`, `DirtyChunkDebouncer`, `LodTileMeshCoordinator`, `OverworldLodSession`)
*   **Discrepancy Description:** Readiness-gated edit suppression contradicts `ChunkReadinessTracker` and has no wake-up trigger; `LiveChunkSnapshotExtractor` omits calling `putDirtyChunk` -> tile `DIRTY` and violates `<= 0.5 ms/tick` with synchronous client-thread unload extraction (`<= 8`/tick); workers block on disk reads; `<= 250 ms` teardown creates a dimension-switch writer race and loses `1000 ms`-debounced edits; and cross-category span merging / `SKY_EXPOSED` rules are missing.
*   **Rationale:** `M3` across Stages 5–9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Removing readiness-gated edit suppression and sync unload fallback, wiring capture -> `putDirtyChunk` -> `DIRTY`, using `CompletableFuture` async continuations, snapshotting pending edits before `ClientLevel` closes, and serializing reopens behind active `closeFuture` fixes all lifecycle races cleanly.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §2, §4, §5`, `Phase 4 #20/#21`, `Phase 5 #30`, `Phase 6 #40`
    *   Change: Remove readiness-based edit suppression (let `DirtyChunkDebouncer` mark tiles `DIRTY` directly) and synchronous client-thread dirty-unload extraction (`<= 8`/tick), recording burst unload drops in telemetry; wire `LiveChunkSnapshotExtractor` completion to `LodRegionStore.putDirtyChunk` and `LodTileMeshCoordinator` (`DIRTY`); use non-blocking `CompletableFuture` read-to-mesh continuations; synchronously snapshot pending debounced edits before `ClientLevel` closes and cancel unstarted writes + join active `.vlod` commits (serializing any reopen behind `closeFuture` instead of a `250 ms` cap); and merge contiguous non-air/water spans while setting `SKY_EXPOSED` strictly on the topmost span per column.

### Issue 10 [`egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 132, 335, 420, 424](docs/designs/vovklod.md#L420) (`Technical Plan §1`, `ColorResolver`, `ClientColorLookup`, `LodTileMeshCoordinator`)
*   **Discrepancy Description:** `BakedModel#getParticleIcon()` (no-arg) is `@Deprecated` in NeoForge 1.21.1; `getMapColor` needs `EmptyBlockGetter.INSTANCE, BlockPos.ZERO`; `BlockColors#getColor` needs a synthetic `BlockAndTintGetter` + tint-index gating to avoid turning stone/planks green; `NativeImage#getPixelRGBA` returns ABGR (`0xAABBGGRR`) needing channel swap; `ColorResolver` needs `SpanColumn.flags` so `OPAQUE_WATER` (kelp/waterlogged) resolves `Biome#getWaterColor()`; Cartesian `(block, biome)` hash tables scale poorly; and `F3+T` forgets to reset `LodTileMeshCoordinator` tiles to `DIRTY`.
*   **Rationale:** `M4` across Stages 6–9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Pinning exact Minecraft/NeoForge 1.21.1 client color APIs, ABGR conversion, split tables, water flag routing, and `F3+T` tile invalidation avoids deprecation warnings and swapped/tinted block colors.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §1`, `Phase 2 #13`, `Phase 5 #29/#30`
    *   Change: Use `BakedModel#getParticleIcon(ModelData.EMPTY)`, `getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)`, a synthetic single-biome `BlockAndTintGetter` gated by tint index in `BlockColors#getColor`, ABGR-to-RGB unpacking on `NativeImage#getPixelRGBA`, split per-block and per-biome tables inside `ColorSnapshot`, `flags`-aware `ColorResolver` routing `WATER` spans to `Biome#getWaterColor()`, and transition `LodTileMeshCoordinator` tiles to `DIRTY` on `F3+T`.

### Issue 11 [`egm-zoom-out` / `egm-comprehension` / `egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 30, 60, 72, 151, 159, 400, 404, 428, 445, 449](docs/designs/vovklod.md#L449) (`Goals`, `CUJ 2/4`, `Technical Plan §4–§5`, `lod_terrain.frag`, `LodWorldRenderer`, `VovklodConfig`, `RuntimeSafetyGuards`)
*   **Discrepancy Description:** Raw vanilla `RenderSystem.getShaderFogEnd()` (~192 blocks at RD 12) hides distant LODs in solid fog; `u_SkyLightTint` calculation from `ClientLevel` is unstated; freeing VRAM on Iris / `enableRendering=false` does not reset `LodTileMeshCoordinator` tile states (`invalidateAllGpuTiles()`); `IrisApi` lacks an optional compat classloading boundary; and `CUJ 4` / `§5` conflict with `RuntimeSafetyGuards` on whether Iris suspends capture.
*   **Rationale:** `M5` across Stages 5–9 (`Stage 8` triage keeps capture independent of Iris).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Scaling LOD fog out to `lodRenderDistanceChunks * 16.0`, deriving `u_SkyLightTint` from `ClientLevel#getSkyDarken`, resetting coordinator states when VRAM purges, isolating `IrisApi`, and keeping capture active under Iris resolves fog cutoffs and mid-session shader toggling.
*   ***Proposed Edit:***
    *   Location: `Goals`, `CUJ 2/4`, `Technical Plan §4–§5`, `Phase 5 #24/#31`, `Phase 6 #34/#35`
    *   Change: Scale LOD fog range to `lodRenderDistanceChunks * 16.0` (unless submerged/blinded); compute `u_SkyLightTint` from `ClientLevel#getSkyDarken(partialTick)`; poll Iris and `enableRendering` toggles, calling `LodTileMeshCoordinator#invalidateAllGpuTiles()` whenever VRAM frees so re-enabling recovers tiles; isolate `IrisApi` inside an optional compat wrapper class; and keep visited-chunk capture independent of Iris rendering suspension (`CUJ 4` & `§5` aligned).

### Issue 12 [`egm-design` / `egm-zoom-out`] - Severity: Major
*   **Affected Scope:** [Lines 38-46, 150, 247-251, 340](docs/designs/vovklod.md#L150) (`Non-Goals`, `Technical Plan §4`, `Risks`, `ChunkReadinessTracker`)
*   **Discrepancy Description:** Clamping `sectionsCount <= 32` without `level.getMinSection()` normalization and explicit bounding aliases sections `>= 32` onto bit `31` in custom tall Overworlds.
*   **Rationale:** `M6` (`Stage 8` triage chooses normalizing by `minSectionY` + bounding v1.0 to `<= 32` masked sections rather than expanding to `RG32UI`/`RGBA32UI`).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Explicitly normalizing section indices relative to `level.getMinSection()` and skipping mask updates/lookups for sections `>= 32` prevents bit-31 aliasing while documenting the 32-section bound in `Non-Goals` and `Risks`.
*   ***Proposed Edit:***
    *   Location: `Non-Goals`, `Technical Plan §4`, `Risks`, `Phase 2 #14`
    *   Change: Normalize section Y relative to `level.getMinSection()`, bound v1.0 readiness masking to `<= 32` vertical sections in `Non-Goals`/`Risks`, and skip readiness bits cleanly when `sectionYIndex >= 32`.

### Issue 13 [`egm-design` / `egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 291, 457, 461, 469](docs/designs/vovklod.md#L291) (`build.gradle`, `MixinRenderSectionManager`, `MixinClientPacketListener`, `OverworldLodSession` & `VovklodMod`)
*   **Discrepancy Description:** `build.gradle` omits `neoForge.unitTest { enable(); testedMod = ... }`, explicit `org.lz4:lz4-java:1.8.0` compile visibility, OS-detected LWJGL natives (`testRuntimeOnly`), and Mockito agent config; Sodium `0.6.5` Mixin bytecode descriptors/`@At` targets (`uploadChunks`, `onChunkRemoved`) and `ClientChunkCache#replaceWithPacketData`/`drop` symmetry are unpinned; and `VovklodMod` mixes Mod Event Bus vs `NeoForge.EVENT_BUS` and omits `PreparableReloadListener` apply-stage sequencing.
*   **Rationale:** `M7` across Stages 7, 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Configuring ModDev unit tests properly, separating Mod Bus vs Game Bus registration, and flagging exact Sodium/ClientChunkCache descriptors for Phase 6 dependency verification ensures clean builds and deterministic event hooks.
*   ***Proposed Edit:***
    *   Location: `Phase 1 #4`, `Phase 6 #37/#38/#40`
    *   Change: Add `unitTest { enable(); testedMod = mods."${mod_id}" }` inside `neoForge { ... }`, explicit `implementation "org.lz4:lz4-java:1.8.0"` (without `jarJar`), OS-detected LWJGL native `testRuntimeOnly`, and Java 21 Mockito agent config; pin Sodium `0.6.5` descriptors (`uploadChunks`, `onChunkRemoved`/`F3+A` reload) and check `ClientChunkCache#replaceWithPacketData`/`drop` during Phase 6; and explicitly separate Mod Event Bus vs `NeoForge.EVENT_BUS` + `PreparableReloadListener` apply stage in `VovklodMod`.

### Issue 14 [`egm-zoom-out`] - Severity: Major
*   **Affected Scope:** [Lines 145, 157, 333-336, 361-362, 379, 396, 408, 428, 449, 457, 461](docs/designs/vovklod.md#L145) (`Technical Plan`, `Detailed Implementation Plan`)
*   **Discrepancy Description:** Low-level sleep durations, private reflection paths, and unverified Mixin injection points appear in architecture prose before Gradle dependency resolution.
*   **Rationale:** `M8` (`Stage 5` & `Stage 8` Zoom Out).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Lifting `Technical Plan` prose to contracts/invariants and framing dependency-bound Phase 6 Mixin injection specifics as target behaviors pinned against resolved JARs balances readability with Phase 6 precision.
*   ***Proposed Edit:***
    *   Location: `Technical Plan §3–§5`, `Phase 3 #17`, `Phase 6 #35–#38`
    *   Change: Replace brittle hardcoded timings/internals in `Technical Plan` with behavioral invariants (e.g., bounded Windows rename retry, optional compat wrapper), keeping concrete contracts in `Detailed Implementation Plan`.

### Issue 15 [`egm-structural` / `egm-style` / `egm-design` / `egm-zoom-out`] - Severity: Major
*   **Affected Scope:** [Lines 15, 28-34, 38-46, 163-258](docs/designs/vovklod.md#L253-L258) (`Overview`, `Goals`, `Non-Goals`, `Alternatives`, `Risks`, `NFRs`)
*   **Discrepancy Description:** `## Non-Functional Requirements` sits after the architecture and repeats numeric targets already in `Goals` and `CUJs`; `Alternatives B, C, D, K` repeat `Non-Goals` and Polaris prose repeats 4 times; Alternatives `L`/`M` bundle multiple axes; and `Alternatives`/`Risks` omit depth-blit compositing, shared-worker tradeoffs, teardown race, `> 32` sections, staging ceiling, and unload bursts.
*   **Rationale:** `M9` across Stages 7, 8.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Consolidating numeric ceilings into `Non-Functional Requirements` placed immediately after `Non-Goals`, keeping `Goals` qualitative, tightening `Alternatives`, and adding missing risk/alternative rows removes duplication and satisfies `feature-spec-standard.md`.
*   ***Proposed Edit:***
    *   Location: `Overview`, `Goals`, `Non-Goals`, `Non-Functional Requirements`, `Alternatives Considered`, `Risks & Mitigations`
    *   Change: Move `## Non-Functional Requirements` immediately after `## Non-Goals` as the single numeric source of truth and make `## Goals` qualitative; tighten `Overview` L15 and Alternatives B/C/D/K/L/M; centralize Polaris rationale; and add concise alternatives/risk rows for depth-blit compositing, teardown race, `> 32` sections, staging cap, and unload bursts.

### Issue 16 [`egm-style`] - Severity: Major
*   **Affected Scope:** [Lines 11, 15, 19, 22-23, 29-30, 60, 143, 147, 151, 153, 168, 175, 181, 187, 223, 241](docs/designs/vovklod.md#L19) (`FeatureRange`)
*   **Discrepancy Description:** Uncalibrated generalizations and absolutes (`"Players running existing LOD mods hit..."`, `"Zero vanishing terrain"`, `"guarantees exact geometry"`, `"eliminate native leaks"`, `"simple and driver-safe"`) plus vague modifiers (`"mid-range"`, `"flat blocks"`, `"readable"`, `"fragile"`, `"tweaks"`, `"clean 24-bit depth"`, `"low"`).
*   **Rationale:** `M10` (`Stage 7` Style Review).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Replacing subjective qualifiers and overstated guarantees with calibrated, measurable descriptions aligns the specification with adversarial style rigor.
*   ***Proposed Edit:***
    *   Location: Across `FeatureRange` (`Overview`, `The Problem`, `Goals`, `CUJ 2`, `Technical Plan`, `Alternatives`)
    *   Change: Apply calibrated `egm-style` rewrites (e.g., `Synchronized LOD-to-Sodium Section Handoff` within `<= 63`-chunk masking, `"captures exact block states"`, `"low-contrast patches"`, `"24-bit depth resolution"`, `"~150–250 glDrawElements calls/frame"`).

### Issue 17 [`egm-style`] - Severity: Major
*   **Affected Scope:** [Lines 316, 320, 328, 332, 357, 379, 404, 416, 477, 481-482](docs/designs/vovklod.md#L316) (`DetailedRange`)
*   **Discrepancy Description:** `"mid-flight"` slang, inconsistent `65535`/`65,535`, `"coalescing adjacent gaps"`, `"dominant/mode"`, `"cleanly"`, `"vanilla lz4-java"` terminology collision, tangled `LiveChunkSnapshotExtractor` tick-drain/unload phrasing, `"throw clear error logs"`, uncalibrated `"O(1) glTexSubImage2D"`, `"smoothly"`, and unquantified `"idle behavior in Nether/End"`.
*   **Rationale:** `M11` (`Stage 9` Style Review).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Applying exact terminology and measurable assertions across `DetailedRange` removes semantic ambiguity.
*   ***Proposed Edit:***
    *   Location: `Phase 2–5`, `Verification Plan`
    *   Change: Rewrite with `"at runtime"`, `65,535`, `"merging adjacent spans separated by a gap smaller than stride"`, `"mode"`, `"Minecraft's bundled org.lz4:lz4-java"`, `"log the shader info log and throw an exception"`, `"1×1 glTexSubImage2D updates"`, drop `"smoothly"`, and specify `"0 draw calls and 0 chunk captures in Nether/End"`.

### Issue 18 [`egm-implementation-readiness` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 400, 404, 428](docs/designs/vovklod.md#L400-L428) (`lod_terrain.frag`, `LodShaderProgram`, `LodWorldRenderer`)
*   **Discrepancy Description:** Missing FOV/aspect extraction (`m00`, `m11` from `event.getProjectionMatrix()`) for `u_LodViewProj` and missing `u_DebugOverlay` integer constants/rendering behavior.
*   **Rationale:** `M12` across Stage 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Specifying `u_LodViewProj` matrix construction and `u_DebugOverlay` modes removes shader/renderer guesswork.
*   ***Proposed Edit:***
    *   Location: `Phase 5 #24/#25/#31`
    *   Change: Specify rebuilding `lodProj` using `event.getProjectionMatrix().m00()` and `m11()` with `near = 0.5f`, and define `u_DebugOverlay` (`0 = OFF`, `1 = READINESS_MASK` tinting masked vs unmasked/ring boundaries).

### Issue 19 [`egm-zoom-out` / `egm-codebase-details`] - Severity: Major
*   **Affected Scope:** [Lines 42, 78, 132, 420, 469](docs/designs/vovklod.md#L469) (`Non-Goals`, `CUJ 5`, `ClientColorLookup`, `OverworldLodSession`)
*   **Discrepancy Description:** `ClientColorLookup` vs `Non-Goals`/`CUJ 5` fallback wording diverges slightly, and `OverworldLodSession` omits exact `Minecraft.getInstance().getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize()` resolution.
*   **Rationale:** `M13` across Stages 5, 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Aligning one `MapColor` fallback definition and pinning the exact `IntegratedServer` path lookup resolves both minor contracts cleanly.
*   ***Proposed Edit:***
    *   Location: `Non-Goals`, `CUJ 5`, `Phase 5 #29`, `Phase 6 #40`
    *   Change: Align `MapColor` fallback rule (for blocks missing readable sprite texels or requiring world/position context) and state `Minecraft.getInstance().getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize()`.

### Issue 20 [`egm-structural` / `egm-style` / `egm-comprehension`] - Severity: Nit
*   **Affected Scope:** [Lines 72, 78, 88, 93-124, 108, 128, 145, 149-150, 247, 257](docs/designs/vovklod.md#L88-L124) (`CUJ 4–5`, `Technical Plan`, `Risks`, `NFRs`)
*   **Discrepancy Description:** Package order mismatch (`core, producer, storage, render, platform`), literal backticks & border spacing in ASCII diagram, confusing worker arrow label, inconsistent `SpanColumn` pluralization, internal details in `CUJ 4/5`, `SPI`/`deadlocks`/`LZ4 bombs`, and duplicate warning nouns (`warning soft-cap notice`).
*   **Rationale:** `N1` across Stages 6, 7.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Quick editorial pass keeps structure, diagrams, and user-facing CUJs clean and consistent.
*   ***Proposed Edit:***
    *   Location: `CUJ 4–5`, `Technical Plan`, `Risks`, `NFRs`
    *   Change: Apply diagram/order/phrasing cleanups (`client-thread poll (<= 0.5 ms/tick) -> 1-2 MIN_PRIORITY workers`, `Interface` instead of `SPI`, `renders no LOD geometry` in `CUJ 4`, `inflated LZ4 payloads`).

### Issue 21 [`egm-comprehension`] - Severity: Nit
*   **Affected Scope:** [Lines 13, 24, 34, 42, 78, 153, 165, 195, 201, 262, 479](docs/designs/vovklod.md#L165) (`Overview`, `Technical Plan`, `Alternatives`, `Verification Plan`)
*   **Discrepancy Description:** `MSPT`, `TDR`, and `AMD RGP` are unexpanded, and external mods/MC domain terms lack brief inline glosses.
*   **Rationale:** `N2` (`Stage 6`).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Adding brief parenthetical expansions on first mention helps readers outside the immediate modding context.
*   ***Proposed Edit:***
    *   Location: First occurrence of each term
    *   Change: Expand `MSPT (milliseconds-per-tick)`, `TDR (Timeout Detection and Recovery)`, `AMD RGP (Radeon GPU Profiler)`, and add concise parenthetical glosses for `.mca`, `MapColor`, `ResourceLocation`, and external mod names.

### Issue 22 [`egm-implementation-readiness` / `egm-codebase-details`] - Severity: Nit
*   **Affected Scope:** [Lines 295, 439, 441](docs/designs/vovklod.md#L295) (`neoforge.mods.toml`, `vovklod.mixins.json`)
*   **Discrepancy Description:** Missing `ordering`, `neoforge` `versionRange="[21.1.72,)"`, `(Modify)` tag on Phase 6 #33 `neoforge.mods.toml`, and `"required": true`, `"minVersion": "0.8"`, `"injectors": { "defaultRequire": 1 }` in `vovklod.mixins.json`.
*   **Rationale:** `N3` across Stage 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Listing required NeoForge manifest and Mixin JSON keys removes trivial Phase 1/6 setup omissions.
*   ***Proposed Edit:***
    *   Location: `Phase 1 #5`, `Phase 6 #33`
    *   Change: Add all missing manifest/Mixin JSON fields and mark Phase 6 `neoforge.mods.toml` entry as `(Modify)`.

### Issue 23 [`egm-implementation-readiness` / `egm-codebase-details`] - Severity: Nit
*   **Affected Scope:** [Lines 358-360, 366, 370, 465](docs/designs/vovklod.md#L370) (`VlodRegionFile`, `VlodRegionAndQuotaTest`, `LodDebugCommand`)
*   **Discrepancy Description:** Unspecified `Integer.toUnsignedLong` checks and bytes `16..19` exclusion in CRC32, `/lod` permission level `0` and exact F3 HUD fields, and forbidden package prefixes (`net.minecraft.`, `com.mojang.`, `org.lwjgl.`, `net.neoforged.`) in `VlodRegionAndQuotaTest`.
*   **Rationale:** `N4` across Stage 9.
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Recording exact unsigned helpers, command permission, stat names, and import prefixes closes final minor ambiguities.
*   ***Proposed Edit:***
    *   Location: `Phase 3 #17/#19`, `Phase 6 #39`
    *   Change: Add `Integer.toUnsignedLong` note, permission `0` + exact F3 HUD stats, and forbidden package prefixes for `core` and `storage`.

### Issue 24 [`egm-style`] - Severity: Nit
*   **Affected Scope:** [Lines 270, 291, 299, 324, 334, 340, 344, 366, 400, 408-412, 424, 428, 465, 469, 479-480](docs/designs/vovklod.md#L270) (`DetailedRange`)
*   **Discrepancy Description:** Filler words (`greenfield`, `hard`, `explicit`, `strictly`, `strict`, `concise`, `deterministically`), `floor((yMax)...)`, long comma lists in `#30`/`#31`, and `"reference PC"`/`"vanished chunks"` wording.
*   **Rationale:** `N5` (`Stage 9` Style Review).
*   ***AI Suggestion:*** `PROPOSE FIX`
*   ***Justification:*** Polishing `DetailedRange` phrasing improves clarity without changing technical scope.
*   ***Proposed Edit:***
    *   Location: Across `DetailedRange`
    *   Change: Apply `Stage 9` style Nits `1–15`.
