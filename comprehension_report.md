# Stage 6: Comprehension Test (Pass 3)

**Target:** `docs/designs/vovklod.md` (`FeatureRange: 1..267`, `DetailedRange: 268..487`)

---

## FeatureRange

**What this proposes:** VovKLod v1.0 is a client-side Minecraft 1.21.1 NeoForge mod (requiring Sodium 0.6.x) that captures visited and player-edited Overworld terrain in singleplayer worlds and renders it as Level of Detail (LOD) geometry out to 128–256 chunks at 100+ FPS (`1080p`, `70°–90°` FOV) on mid-range Windows/AMD RX 580 hardware. It stores canonical block and biome `ResourceLocation` palettes in isolated `32×32`-chunk LZ4-compressed `.vlod` region files (`<= 2048 MB` quota) using bounded multi-layer vertical `SpanColumn`s (`K <= 6`), downsampled via dominant-mode selection into `16×16`-chunk render tiles (`2×` to `16×` concentric rings) with ephemeral client-baked vertex colors and 6-face relief/AO shading. To prevent terrain from vanishing underfoot during fast flight, it maintains a `128×128` toroidal `R32UI` per-section GPU readiness bitmask updated when Sodium commits section meshes (including empty ones) to collapse committed sections in the vertex shader, composites at `AFTER_SOLID_BLOCKS` against vanilla depth, and draws static GL 3.3+ per-tile VBO/IBO buffers within `<= 64 MB` off-heap staging and `<= 768 MB` VRAM caps. Unvisited background generation, Nether/End dimensions, translucent water, remote server streaming, and Iris shader compatibility are excluded or automatically disabled in v1.0.

**How the existing system works, per this document:** In the current Minecraft 1.21.1 NeoForge environment described by the document, existing LOD mods fail on mid-range `16 GB` (`-Xmx8G`) Windows/AMD Polaris (`atigl6xx.dll`) systems by culling LODs by radius before Sodium finishes building and uploading meshes, starving chunk generation, flattening overhangs into 2.5D heightmaps or washing out colors via RGB averaging, leaking native buffers or OpenGL VBOs, or writing into vanilla `.mca` region files. Meanwhile, the host runtime provides Sodium 0.6.x (`RenderSectionManager`), vanilla's `MainRenderTarget` depth buffer, the `AFTER_SOLID_BLOCKS` render stage, client resource packs (`F3+T`), and optional Iris shader packs. Existing alternatives using GL 4.4+/4.6 patterns (persistent mapping, `glMultiDrawElementsIndirect`) introduce driver flicker/TDR risks on AMD Polaris, while embedded native databases (SQLite/RocksDB) introduce hidden native allocations and Windows file-lock hazards.

## DetailedRange

**What this proposes:** The implementation plan specifies 41 files for a greenfield Gradle 8.10.2 project (`Java 21`, `net.neoforged.moddev`, NeoForge `21.1.72`, Sodium `[0.6.0,0.7.0)`) organized into six build-gated phases: build skeleton and `en_us`/`uk_ua` localization (Phase 1); pure-Java `core` data models, `DominantModeDownsampler`, 16-byte vertex `LodMeshBuilder`, and `ChunkReadinessTracker` (Phase 2); pure-Java `storage` `.vlod` `FileChannel` codec reusing Minecraft's bundled `org.lz4:lz4-java` and `LodRegionStore` with `mtime` pruning (Phase 3); client-thread `LiveChunkSnapshotExtractor` (`<= 0.5 ms/tick`, farthest-first) and `1000 ms` `DirtyChunkDebouncer` (Phase 4); GLSL 3.30+ shaders, `DirectStagingPool`, `TileVramCache`, `ReadinessTextureMask`, `ClientColorLookup`, `LodTileMeshCoordinator`, and `LodWorldRenderer` (Phase 5); and NeoForge/Sodium Mixins, 4-option `VovklodConfig`, `RuntimeSafetyGuards`, `/lod` commands, F3 HUD, and `OverworldLodSession` lifecycle management (Phase 6), followed by unit and hardware soak verification.

**How the existing system works, per this document:** This is a greenfield project with no pre-existing VovKLod codebase. The host environment provides Minecraft 1.21.1 and NeoForge events (`ChunkEvent.Load`/`Unload`, `ClientTickEvent.Post`, `RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS`, `LevelEvent.Load`/`Unload`), bundled `org.lz4:lz4-java`, LWJGL `MemoryUtil`, `MainRenderTarget#getDepthTextureId()`, Sodium 0.6.x's `RenderSectionManager` (`uploadChunks` and `onChunkRemoved`), and optional Iris detection via `IrisApi#isShaderPackInUse()`.

---

### Findings

1. **Severity:** Blocker
   **Affected Scope:** `lod_terrain.vert` world chunk coordinate & readiness lookup (lines 150, 333–334, 396, 404)
   **Discrepancy Description & Rationale:** Line 396 states that `lod_terrain.vert` computes camera-relative world position via `u_TileRelOrigin`, then computes world chunk `(cx, cz)` and checks bounds against `u_ReadinessOrigin` inside the `128×128` `u_ReadinessTex` sliding window. However, `u_TileRelOrigin` is camera-relative (`tileOrigin - cameraPos`, line 153/428), and `LodShaderProgram` (line 404) lists no `u_TileChunkOrigin` or `u_CameraPos` uniform (`u_MinBuildHeight`, `u_TileRelOrigin`, `u_ReadinessOrigin`, `u_ReadinessTex`, `u_VanillaDepthTex`, `u_ViewportSize`, `u_LodViewProj`, `u_SkyLightTint`, `u_FogColor`, `u_FogStart`, `u_FogEnd`, `u_DebugOverlay`). Without an absolute tile chunk origin or camera position uniform, `lod_terrain.vert` cannot derive absolute world chunk `(cx, cz)` from `u_TileRelOrigin`. Additionally, line 334 packs `localChunkX` and `localChunkZ` in bytes `6..7` without explaining how they are used if `(cx, cz)` were computed from vertex position (which would also be ambiguous on `+X`/`+Z` chunk boundaries).

2. **Severity:** Blocker
   **Affected Scope:** `AFTER_SOLID_BLOCKS` depth read/write feedback loop & projection mismatch (lines 151, 400, 428)
   **Discrepancy Description & Rationale:** Line 151 states VovKLod draws during `AFTER_SOLID_BLOCKS` with `near = 8.0, far = max(6144.0, lodRenderDistanceChunks * 16.0 * 1.5)` while sampling vanilla's `MainRenderTarget` depth texture to discard occluded LOD fragments and "writing valid LOD depth for downstream clouds and water without clearing the main depth buffer or allocating an extra FBO." Line 428 binds `MainRenderTarget#getDepthTextureId()` as `u_VanillaDepthTex` with `RenderSystem.depthMask(true)`. First, sampling a depth texture in the fragment shader while it is attached to the active framebuffer with depth writes enabled is an OpenGL feedback loop (especially hazardous on the target AMD `atigl6xx.dll` driver) with no copy or barrier mechanism explained. Second, writing depth projected with `near = 8.0, far = 6144.0+` directly into `MainRenderTarget` without `gl_FragDepth` remapping puts LOD depth in a different non-linear NDC space than downstream vanilla clouds and translucent water.

3. **Severity:** Major
   **Affected Scope:** `LodMeshBuilder` 16-byte vertex layout vs. `lod_terrain.vert` sky exposure (lines 333–336, 396)
   **Discrepancy Description & Rationale:** Line 396 states `lod_terrain.vert` passes "packed color, relief/AO, **sky exposure**, and camera distance" to the fragment shader. However, the 16-byte vertex struct in `LodMeshBuilder` (lines 333–336) has no sky-exposure field: bytes `0..5` hold quantized `(x, y, z)`, bytes `6..7` hold `(localChunkX, localChunkZ, sectionYIndex, normalIdx)`, bytes `8..11` hold `RGBA8` (`RGB` + quantized shade × AO), and bytes `12..15` hold `uint32` flags defining only `bit 0 = skirtFlag`. Where `lod_terrain.vert` reads sky exposure is unspecified.

4. **Severity:** Major
   **Affected Scope:** `VlodRegionFile` `16×` summary payload resolution wording (lines 144, 360)
   **Discrepancy Description & Rationale:** Line 360 describes the optional `16×` summary slot inside a `32×32`-chunk `.vlod` file as an "LZ4-compressed `2×2`-region coarse `16×` summary payload (`32×32` block resolution per region)." A `32×32`-chunk region is `512×512` blocks (`2×2` render tiles of `16×16` chunks), so at `16×` stride (`16×16` blocks per cell) one region produces a `32×32`-cell summary (1 cell per chunk). Calling it a "`2×2`-region" payload with "`32×32` block resolution per region" is contradictory, and the document never states when or how the `16×` summary slot is generated or updated when only part of a region has been visited.

5. **Severity:** Major
   **Affected Scope:** Unlisted types `LodRegion16xSummary`, `ColorResolver`, `ColorSnapshot` (lines 132, 335, 366, 420)
   **Discrepancy Description & Rationale:** `LodRegionStore` (line 366) returns `LodRegion16xSummary`, `LodMeshBuilder` (line 335) takes a `ColorResolver` interface, and `ClientColorLookup` (line 420) builds a `ColorSnapshot` map. None of `LodRegion16xSummary`, `ColorResolver`, or `ColorSnapshot` appear in the `Target Files to Create` list (lines 272–473), nor does the document state whether they are nested types inside other classes or how `ClientColorLookup`/`ColorSnapshot` implements `ColorResolver`.

6. **Severity:** Major
   **Affected Scope:** `u_SkyLightTint` source and computation (lines 30, 60, 400, 404, 428)
   **Discrepancy Description & Rationale:** Synchronizing LOD lighting with vanilla day/night cycles is a stated goal (line 30, CUJ 2) implemented via `u_SkyLightTint` in `lod_terrain.frag` (line 400). While `LodWorldRenderer` (line 428) specifies the exact `RenderSystem` getters for fog uniforms, it never states how `u_SkyLightTint` is computed or read from `ClientLevel`.

7. **Severity:** Major
   **Affected Scope:** `DirectStagingPool` sub-mesh slicing vs. `TileVramCache` / `LodWorldRenderer` (lines 153, 408, 412, 428)
   **Discrepancy Description & Rationale:** Line 408 states that if a dense `16×16` tile exceeds one `4 MB` vertex + `2 MB` index staging slot, `DirectStagingPool` splits geometry into bounded sequential sub-mesh slices. However, `TileVramCache` (line 412) and `LodWorldRenderer` (line 428) describe each tile as owning a single VBO/IBO pair (`glBufferData` / `glDrawElements`), leaving unspecified whether a tile holds multiple VBO/IBO pairs, whether slice uploads count separately against the `<= 4` tile uploads/frame limit, and how multi-slice tiles are tracked in LRU eviction.

8. **Severity:** Major
   **Affected Scope:** Tile ring distance metric, stride definition, and hysteresis rules (lines 128–129, 328, 332, 424)
   **Discrepancy Description & Rationale:** Lines 129 and 332 map "tile Chebyshev chunk distance" to `2×: 0–64`, `4×: 64–128`, `8×: 128–192`, `16×: 192–256` with `±4`-chunk hysteresis. The document never specifies whether tile distance is measured to the tile center, nearest chunk, or tile origin, how overlapping boundary values (`64`, `128`, `192`) are assigned initially, or the exact up/down thresholds for `±4` hysteresis. Additionally, "stride" (`2×`, `4×`, `8×`, `16×`) is used as both a MIP label and block width per cell without an explicit definition until inferred from line 360.

9. **Severity:** Major
   **Affected Scope:** Suppressed `DIRTY` tile remesh wake-up & `LiveChunkSnapshotExtractor` storage handoff (lines 138–139, 152, 379, 383, 424)
   **Discrepancy Description & Rationale:** Two handoffs in the capture/remesh flow are unstated: (1) `LodTileMeshCoordinator` (line 424) suppresses local-edit remeshes while all edited chunks in a `DIRTY` tile remain within Sodium readiness masking, but nothing explains what later detects that an edited chunk has left readiness masking and triggers the deferred remesh; (2) `LiveChunkSnapshotExtractor` (line 379) describes copying chunk data onto the `vovklod-worker-*` pool and discarding `BlockState`/`Biome` copies before worker exit, without stating that the worker constructs `LodChunkSnapshot` and calls `LodRegionStore#putDirtyChunk` (and without clarifying what distinguishes an "uncaptured dirty unload" from a "clean unload" or how its `<= 8` chunks/tick synchronous fallback interacts with the `<= 0.5 ms/tick` client budget).

10. **Severity:** Major
    **Affected Scope:** `ChunkReadinessTracker` window origin convention & `maskedRdChunks` source (lines 150, 340, 396)
    **Discrepancy Description & Rationale:** Lines 150 and 340 describe a `128×128` toroidal `int[]` mask with `(originChunkX, originChunkZ)` and `maskedRdChunks <= 63`, and line 396 references `u_ReadinessOrigin`. It is unstated whether `(originChunkX, originChunkZ)` / `u_ReadinessOrigin` represents the window's minimum corner (`camChunk - 64`) or its center (`camChunk`), and where `maskedRdChunks` is sourced from (presumably Sodium/Minecraft client render distance).

11. **Severity:** Major
    **Affected Scope:** Unused `FOLIAGE_CUTOUT_AS_SOLID` / `bit 2 = FOLIAGE` classification (lines 320, 379)
    **Discrepancy Description & Rationale:** `SpanColumn` (line 320) reserves `flags` `bit 2 = FOLIAGE`, and `LiveChunkSnapshotExtractor` (line 379) explicitly classifies `BlockTags.LEAVES` as `FOLIAGE_CUTOUT_AS_SOLID` distinct from `OPAQUE_TERRAIN`. Neither `DominantModeDownsampler`, `LodMeshBuilder`, `ClientColorLookup`, nor `lod_terrain.frag` references `FOLIAGE` or `FOLIAGE_CUTOUT_AS_SOLID`, leaving its downstream purpose unexplained.

12. **Severity:** Nit
    **Affected Scope:** Command & debug overlay consistency and `F3+T` tile state invalidation (lines 34, 161, 400, 420, 465)
    **Discrepancy Description & Rationale:** Line 34 lists `/lod debug`, while lines 161 and 465 specify `/lod debug overlay` and `/lod debug stats`; what `u_DebugOverlay` ("readiness mode", line 400) visually renders is unstated. On `F3+T` resource-pack reload (line 420), clearing `TileVramCache` entries is mentioned without explicitly noting that `LodTileMeshCoordinator` tile states must also transition back to `DIRTY` to trigger re-meshing.

13. **Severity:** Nit
    **Affected Scope:** Architecture diagram labels (lines 98, 111)
    **Discrepancy Description & Rationale:** Line 98 places `(shared 1-2 MIN_PRIORITY pool)` only on the `platform -> producer` arrow even though `LodTileMeshCoordinator` (`render`, line 152) also shares that pool. Line 111 uses the abbreviation `16x sum.` before `16×` region summaries are defined at line 144.

14. **Severity:** Nit
    **Affected Scope:** Unexpanded acronyms and unlinked external mods / Minecraft domain terms (lines 13, 24, 34, 42, 78, 153, 165, 195, 201, 262, 479)
    **Discrepancy Description & Rationale:** `MSPT` (line 262), `TDR` (lines 153, 240), and `AMD RGP` (line 479) are not expanded. External mods (`Sodium`, `Iris`, `Distant Horizons 2.x`, `voxy-neoforge`, `Chunky`, `Bobby`, `Farsight`) and Minecraft-specific terms (`.mca`, `F3 HUD`, `MapColor`, `ResourceLocation`) lack brief inline definitions or documentation links for a naive reader unfamiliar with the Minecraft modding ecosystem.
