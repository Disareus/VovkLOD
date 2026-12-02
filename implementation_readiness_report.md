# Stage 9: Implementation Readiness Test (Pass 3)

**Target:** `docs/designs/vovklod.md` (`DetailedRange: 268–487`, architectural context `1–267`)

---

## Part 1: `egm-implementation-readiness` Findings

**Verdict: FAIL** — 5 Blockers, 9 Majors, 2 Nits.

### Blockers
1. **Missing `u_TileChunkOrigin` uniform makes readiness masking in `lod_terrain.vert` impossible** (`#L396`, `#L404`): `lod_terrain.vert` only receives camera-relative `u_TileRelOrigin` (`vec3`) and `u_ReadinessOrigin` (`ivec2`), with no integer `u_TileChunkOrigin` (`(tileX * 16, tileZ * 16)`) or `u_CameraPos` uniform to recover exact world chunk `(cx, cz)`.
2. **OpenGL depth-texture feedback loop and mismatched depth space in `LodWorldRenderer` / `lod_terrain.frag`** (`#L400`, `#L428`, `#L151`): Sampling `MainRenderTarget#getDepthTextureId()` (`u_VanillaDepthTex`) while `MainRenderTarget` remains bound with `RenderSystem.depthMask(true)` creates a feedback loop; writing `near = 8.0, far = 6144.0+` depth raw into vanilla's `near = 0.05` depth buffer corrupts downstream clouds/water; and `discard if vanillaDepth < 1.0` hides closer un-uploaded LODs whenever farther Sodium chunks are rendered behind them.
3. **Missing `skyExposed` bit in 16-byte vertex layout contradicts `lod_terrain.vert` / `lod_terrain.frag`** (`#L333–L336`, `#L396`, `#L400`): `lod_terrain.vert` claims to pass `"sky exposure"`, while `uint32 flags` only defines `bit 0 = skirtFlag`. `skirtFlag` behavior and VAO `glVertexAttribIPointer` vs `glVertexAttribPointer` layout are also omitted.
4. **Unlisted target files and missing DTO/interface contracts (`ColorResolver`, `LodRegion16xSummary`, sub-mesh slice carrier)** (`#L272–L474`, `#L335`, `#L366`, `#L408`, `#L412`, `#L420`, `#L424`).
5. **Undefined `ChunkReadinessTracker` ↔ `ReadinessTextureMask` ↔ `lod_terrain.vert` window and indexing convention** (`#L340`, `#L396`, `#L416`): Unstated whether `u_ReadinessOrigin` is min-corner `(camChunk - 64)` or center `(camChunk)`, whether texel lookup is world-modular `(cx & 127)` or origin-relative, where `maskedRdChunks <= 63` originates, and missing `drainDirtyTexels`/`reset` APIs.

### Majors
6. **`VlodRegionFile` binary format gaps & "`2×2`-region" contradiction** (`#L358–L362`): `"2×2-region"` contradicts `"32×32 block resolution per region"`; omitted string length integer width (`uint16`), exact CRC byte ranges (excluding `16..19`), `chunkCrc32` input (compressed vs uncompressed), TOC slot order `(localZ * 32) + localX`, absent sentinel (`compressedLen == 0`), palette remapping, `16×` binary layout, and `1×` `spanCount > 32` overflow cap.
7. **`LodMeshBuilder` ring boundaries, `uint16` skirt underflow, `-Y` cap section rule, and AO math** (`#L332–L335`, `#L424`): Overlapping thresholds `0–64`, `64–128`, `128–192`, `192–256`, omitted `-Y` cap `sectionYIndex`, negative underflow on `y - minBuildHeight - stride`, and missing 4-level AO weights/neighbor rules.
8. **`LiveChunkSnapshotExtractor` thread-safe `CollisionShape` lookup, span merging, and pipeline wiring** (`#L379`, `#L383`): Missing `EmptyBlockGetter.INSTANCE, BlockPos.ZERO`, missing cross-category vertical merge rules and `SKY_EXPOSED` definition, ambiguous uncaptured clean unload handling, and omitted `putDirtyChunk` -> `LodTileMeshCoordinator` wiring.
9. **`LodRegionStore.loadChunk` missing-chunk contract & `16×` summary generation** (`#L366`): Return `CompletableFuture<Optional<LodChunkSnapshot>>`, define when `16×` summaries build/update, and handle absent summaries.
10. **`ClientColorLookup` 1.21.1 tint sampling and palette-keying strategy** (`#L420`): `BlockColors#getColor(state, null, null, 0)` ignores biome tints, `SpriteContents`/alpha fallback thresholds are omitted, and `ColorSnapshot` must resolve canonical `ResourceLocation` strings rather than per-region `int` IDs.
11. **`LodTileMeshCoordinator` staging exhaustion, edit-mask polling, and `TileVramCache` eviction** (`#L408`, `#L412`, `#L424`): Unhandled full-pool behavior on `DirectStagingPool`, omitted wake-up trigger for suppressed edited tiles, and undefined off-screen tracking in `TileVramCache`.
12. **`LodWorldRenderer` GL state list, `u_LodViewProj` / `u_SkyLightTint` / `u_DebugOverlay` contracts** (`#L396–L428`): Omitted saved GL state inventory, FOV/aspect extraction from `event.getProjectionMatrix()`, `u_SkyLightTint` source (`ClientLevel#getSkyDarken`), and `u_DebugOverlay` modes.
13. **Sodium 0.6.x Mixin descriptors and Iris / `enableRendering` mid-session toggles** (`#L445`, `#L449`, `#L457`, `#L461`): Missing bytecode descriptors and `@At` targets, polling cadence, and VRAM/tile recovery on re-enable.
14. **`build.gradle` LWJGL test natives & `lz4-java` compile visibility** (`#L291`): Missing explicit OS-classifier coordinates for LWJGL `testRuntimeOnly` and verified `org.lz4:lz4-java` compile visibility.

### Nits
15. **`/lod` command permissions, HUD fields, and `vovklod.mixins.json` metadata** (`#L441`, `#L465`).
16. **`VlodRegionAndQuotaTest` import-boundary check scope** (`#L370`): List exact checked directories and forbidden package prefixes.

---

## Part 2: `egm-codebase-details` Findings

**Summary:** 5 Blockers, 12 Majors, 5 Nits.

### Blockers
1. **`AFTER_SOLID_BLOCKS` Depth Feedback Loop, Projection Depth-Space Mismatch & Render Stage Ordering** (`#L151`, `#L399–L400`, `#L428`): Sampling attached `MainRenderTarget` depth while `depthMask(true)` is an OpenGL Section 4.4.3 feedback loop; writing `near = 8.0` depth into `MainRenderTarget` breaks downstream `near = 0.05` entities/water/clouds; and hooking `AFTER_SOLID_BLOCKS` runs before `AFTER_CUTOUT_BLOCKS` (occluding leaves/flowers/glass). Recommend hooking `AFTER_CUTOUT_BLOCKS`, blitting depth into a copy texture, rendering LODs in a dedicated FBO or isolated pass, and writing projected vanilla `gl_FragDepth`.
2. **Non-Existent `BufferUploader.reset()` & `GlStateManager` State Save/Restore APIs** (`#L249`, `#L428`): `BufferUploader#reset()` is internal/private in MC 1.21.1 and `GlStateManager` has no `saveState()`/`restoreState()`; specify explicit `GL11.glGetInteger` / `RenderSystem` state restoration and remove `BufferUploader.reset()`.
3. **Leaf Classification Precedence Bug & Off-Thread `CollisionShape` Race** (`#L379`): Rule `(2)` (`!state.getCollisionShape(...).isEmpty()`) matches full-block `LeavesBlock` before rule `(3)` (`BlockTags.LEAVES`), making `FOLIAGE_CUTOUT_AS_SOLID` dead code; must check `BlockTags.LEAVES` before collision shape and mandate `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` on workers.
4. **Missing Core-Profile VAO, `glVertexAttribIPointer`, and `usampler2D` (`GL_RED_INTEGER`) Specs** (`#L333–L336`, `#L396`, `#L412`, `#L416`, `#L428`): Core GL 3.3 requires a bound non-zero VAO for `glDrawElements`, integer attributes (`uint16`/`uint32`) require `glVertexAttribIPointer`, and `R32UI` requires `usampler2D` + `GL_RED_INTEGER`/`GL_UNSIGNED_INT`.
5. **Missing `skyExposure` Vertex Attribute & `uint16` Skirt Underflow at `minBuildHeight`** (`#L332–L336`, `#L396`, `#L400`): Define `bit 1 = skyExposedFlag` (or remove `skyExposure` from shader handoff) and clamp skirt bottom `y` to `Math.max(minBuildHeight, yTop - stride)` to prevent unsigned 16-bit wrap spikes near `Y = -64`.

### Majors
6. **Suppressed `DIRTY` Edit Tiles Never Re-Mesh When Unloaded Inside `63`-Chunk Window** (`#L66`, `#L340`, `#L424`).
7. **Iris Mid-Session Toggle Fails to Reset `LodTileMeshCoordinator` Tile States (`invalidateAllGpuTiles`)** (`#L412`, `#L424`, `#L449`).
8. **Vanilla Fog Ends at Real Render Distance (~192 Blocks) & Unspecified `u_SkyLightTint`** (`#L400`, `#L404`, `#L428`).
9. **Multi-Slice `DirectStagingPool` Overflow vs. Single-VBO/IBO `TileVramCache` & `LodWorldRenderer`** (`#L408`, `#L412`, `#L424`, `#L428`).
10. **Missing `LodRegion16xSummary.java` File Entry & "`2×2`-region" Resolution Contradiction** (`#L314–L371`, `#L360`, `#L366`).
11. **Uncapped `1×` `SpanColumn` `spanCount > 32` & Missing Region-Palette Merge in `flushDirty`** (`#L320`, `#L324`, `#L359–L361`, `#L366`).
12. **Border-Crossing Remesh Contradiction, `+X/+Z` `localChunkX/Z` Wrap Bug, `-Y` Cap `sectionYIndex`, Missing Border Halo, and Modulo Wrap on Negative Chunks (`& 127`)** (`#L332`, `#L334`, `#L340`, `#L396`).
13. **MC 1.21.1 `ClientColorLookup` APIs: Deprecated `getParticleIcon()`, Missing `EmptyBlockGetter`/Synthetic Tint Getter, `NativeImage` ABGR-to-ARGB Channel Swap, `WATER` Kelp/Waterlogged Tint Bug (`ColorResolver` needs `flags`), and Split Tables** (`#L335`, `#L379`, `#L420`).
14. **Section-Local Biome Quart Coords `((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2)` vs Out-of-Bounds World Coords `(x >> 2, y >> 2, z >> 2)`** (`#L379`).
15. **`build.gradle` Missing `neoForge.unitTest { enable(); testedMod = ... }`, Explicit `org.lz4:lz4-java:1.8.0`, LWJGL Test Natives & Mockito Agent** (`#L291`, `#L392`, `#L430`, `#L471`).
16. **`OverworldLodSession` World Path Resolution, Dimension-Switch Store Race & Mod Bus vs `NeoForge.EVENT_BUS` + `PreparableReloadListener` Apply Stage** (`#L366`, `#L469`).
17. **Unverified Sodium `0.6.5` `uploadChunks`/`onChunkRemoved` Bytecode Descriptors & `ClientLevel` `ChunkEvent` vs `ClientChunkCache#replaceWithPacketData`/`drop`** (`#L379`, `#L456–L461`).

### Nits
18. **`neoforge.mods.toml` (`ordering`, `neoforge` `versionRange`, `(Modify)` tag) & `vovklod.mixins.json` (`minVersion`, `defaultRequire`)** (`#L295`, `#L439`, `#L441`).
19. **`VlodRegionFile` CRC32 Byte Range (`0..15` + palette + TOC) & `Integer.toUnsignedLong` Bounds Checks** (`#L358–L360`).
20. **`u_DebugOverlay` Constants & `/lod debug overlay` Syntax** (`#L400`, `#L404`, `#L465`).
21. **`DirectStagingPool` Index Slot Size (`1.5 MB` vs `2 MB`)** (`#L408`).
22. **`LodRegionStore#purgeAll()` Dirty Write-Back Map Reset Under Write Lock** (`#L366`).

---

## Part 3: `egm-style` Findings (`DetailedRange` 268–487)

**Summary:** 10 Majors, 15 Nits.

### Majors
1. **Line 316 (`CanonicalPalette.java`):** Replace `"mid-flight"` slang with `"at runtime"` and normalize `65535` vs `65,535`.
2. **Line 320 (`SpanColumn.java`):** Fix `"coalescing adjacent gaps"` -> `"merging adjacent spans separated by a gap smaller than stride"`, `"dominant/mode"` -> `"mode"`, and split 78-word run-on.
3. **Line 328 (`DominantModeDownsampler.java`):** Remove filler `"cleanly"` and fix misplaced clause `"4 columns whose [yMin, yMax] ranges"`.
4. **Line 332 (`LodMeshBuilder.java`):** Remove overlapping boundary endpoints (`[0, 64), [64, 128), [128, 192), [192, 256]`).
5. **Lines 357 & 477 (`VlodRegionFile.java` & Verification Plan):** Replace `"vanilla org.lz4:lz4-java"` with `"Minecraft's bundled org.lz4:lz4-java"` to avoid collision with unmodded Minecraft usage.
6. **Line 360 (`VlodRegionFile.java`):** Fix contradictory `"2×2-region coarse 16× summary payload (32×32 block resolution per region)"`.
7. **Line 379 (`LiveChunkSnapshotExtractor.java`):** Fix `"Copy !section.hasOnlyAir()"` and untangle tick drain vs. unload fallback sentence.
8. **Line 404 (`LodShaderProgram.java`):** Fix `"throw clear error logs"` -> `"log the shader info log and throw an exception"`.
9. **Line 416 (`ReadinessTextureMask.java`):** Calibrate `"via O(1) glTexSubImage2D"` -> `"via 1×1 glTexSubImage2D updates"`.
10. **Lines 481–482 (Verification Plan):** Remove `"smoothly"` and quantify `"idle behavior in Nether/End"` -> `"0 draw calls and 0 chunk captures in Nether/End"`.

### Nits
11. **Line 270:** Remove redundant `"greenfield"` and `"the five-package architecture"`.
12. **Line 291:** Remove redundant `"hard"` before `"failure gate"`, clarify `jarJar` phrasing.
13. **Line 299:** Remove duplicate `"Phase 1"`.
14. **Line 324:** Tighten `"in-memory ... (never persisted to disk)"` -> `"transient"` and fix fragment `"Zero ServerLevel or LevelChunk imports."` -> `"Prohibit..."`.
15. **Line 334:** Remove `floor(...)` around integer subtraction `(yMax - minBuildHeight) >> 4`.
16. **Line 340:** Separate method signatures from queue data structure description and simplify `"newly wrapped stale rows/columns"`.
17. **Line 344:** Simplify `"65,535 overflow fallback sentinel"`.
18. **Line 366:** Drop filler `"explicit"` in `"Expose explicit API:"`.
19. **Line 400:** Drop filler `"strictly"` before `"occluded"`.
20. **Lines 408 & 412:** Drop filler `"strict"` before caps and tighten wordy clauses.
21. **Line 424:** Break 8-item nominalized list into crisp sentences.
22. **Line 428:** Split 14-item comma list in `LodWorldRenderer`.
23. **Line 465:** Drop subjective `"concise"` before `"F3 HUD metrics"`.
24. **Line 469:** Drop `"deterministically"` where parenthetical already states synchronization.
25. **Lines 479–480:** Replace `"the reference PC"` with explicit test target/profile and `"0 vanished chunks"` with `"0 unrendered chunks"`.
