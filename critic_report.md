# Stage 7: Critic Review (Pass 3)

**Target:** `docs/designs/vovklod.md` (`FeatureRange: 1..267`)

---

## Part 1: `egm-design` Findings

### 1. [Blocker] `AFTER_SOLID_BLOCKS` Depth Compositing Feedback Loop, Depth-Space Mismatch & 8-Block Near Clipping
* **Affected Scope:** Lines 29, 54, 121, 151, 249 (`render` — `AFTER_SOLID_BLOCKS` Depth Compositing)
* **Finding & Recommendation:**
  1. **OpenGL Rendering Feedback Loop:** `lod_terrain.frag` samples vanilla's `MainRenderTarget` depth texture while `MainRenderTarget` remains bound as the active writable depth attachment (`writing valid LOD depth... without clearing the main depth buffer or allocating an extra FBO`, L151). Reading from and writing to the same attached depth image in one draw pass is an illegal OpenGL Rendering Feedback Loop (hazardous on AMD Polaris `atigl6xx.dll`).
  2. **Incompatible Projection Depth Spaces Corrupt Downstream Passes:** Drawing LODs with `near = 8.0, far = max(6144.0, ...)` into `MainRenderTarget` writes much smaller depth values for distant LODs than vanilla objects rendered after `AFTER_SOLID_BLOCKS` under `near = 0.05`, causing distant LODs to occlude closer vanilla water, entities, and particles.
  3. **8-Block Near-Plane Clipping Breaks Goal 2 / CUJ 1:** `near = 8.0` clips all LOD geometry within 8 blocks of the camera when the immediate chunk is not yet committed by Sodium.
* **Recommendation:** Allocate a dedicated LOD FBO (or copy `MainRenderTarget` depth into a separate read-only texture before drawing LODs), use a closer near plane inside the LOD FBO, and composite LOD color onto `MainRenderTarget` only for sky/unoccluded pixels without overwriting `MainRenderTarget`'s vanilla depth scale.

### 2. [Blocker] `R32UI` Readiness Mask: Non-Sharing Vertex Invariant, Wrap-Around Aliasing & Missing Reload Reset
* **Affected Scope:** Lines 129–130, 149–150 (`render`, `platform`)
* **Finding & Recommendation:**
  1. **Unstated Non-Sharing Vertex Invariant:** Inner-ring geometry splits along `16`-block section Y boundaries alongside downward skirts. Any quad, side face, or skirt sharing vertices across `(cx, cz)` or `sectionY` stretches triangles on collapse.
  2. **Toroidal Wrap-Around Aliasing & Missing Reload Reset:** Without explicit bounds checks in both `uploadChunks` and `lod_terrain.vert`, chunks past `±63` alias modulo `128`. Hooking only `uploadChunks` and `onChunkRemoved` misses `F3+A` (`SodiumWorldRenderer.reload()`) and render-distance changes, leaving stale `1` bits.
* **Recommendation:** Require strict per-`(cx, cz, sectionY)` vertex ownership, enforce window bounds checks in both `uploadChunks` and `lod_terrain.vert`, full-clear the mask on teleports exceeding window size, and hook Sodium reload/reset lifecycle paths.

### 3. [Blocker] Staging Slot Overflow (`4 MB + 2 MB`) & `<= 768 MB` VRAM Deadlock
* **Affected Scope:** Lines 128–129, 153, 157, 250, 256 (`render`)
* **Finding & Recommendation:**
  1. **Staging Overflow (`4 MB` vertex + `2 MB` index):** A `2×` `16×16`-chunk tile has `16,384` columns (`98,304` spans at `K = 6`), overflowing `uint16` indices and `4 MB` / `2 MB` buffers with no overflow policy defined in `FeatureRange`.
  2. **`<= 768 MB` VRAM Eviction Deadlock:** At `256` chunks (`~150–250` visible tiles), dense `2×`/`4×` tiles can exceed `768 MB` for the frustum-visible set alone; LRU off-screen eviction cannot free memory once off-screen tiles are gone, causing continuous re-upload stalls at `<= 4` uploads/frame.
* **Recommendation:** Define concrete staging-overflow fallbacks and an on-budget VRAM pressure fallback (auto-shrinking the `2×` ring or coarsening distant tiles) rather than relying solely on off-screen LRU.

### 4. [Major] `<= 250 ms` Session Teardown Race & Debouncer Data Loss
* **Affected Scope:** Lines 64–66, 139, 145, 157 (`platform`, `storage`, `producer`)
* **Finding & Recommendation:** Waiting `<= 250 ms` on dimension exit while flushing up to 4 dirty `.vlod` regions (`fsync` + `ATOMIC_MOVE` + retries) lets `close()` return while `vovklod-io-write` is still writing, racing any new Overworld session on re-entry. Also, `DirtyChunkDebouncer`'s `1000 ms` delay can lose uncaptured edits on unload/disconnect unless synchronously snapshotted first.
* **Recommendation:** Synchronously snapshot pending debounced chunks before `ClientLevel` teardown, and either cancel queued unstarted writes while joining active commits or share a world-scoped `LodRegionStore` across dimension transitions until full disconnect.

### 5. [Major] `R32UI` 32-Section Clamp on Custom Overworlds
* **Affected Scope:** Lines 31, 58, 150 (`render`)
* **Finding & Recommendation:** Custom Overworlds with height `> 512` blocks (`> 32` vertical sections) hit line 150's 32-section clamp without `minSectionY` normalization or above-32 fallback rules, aliasing bits `>= 32` onto bit `31`.
* **Recommendation:** Normalize against `level.getMinSection()` and either widen to `RG32UI` / `RGBA32UI` or explicitly bound supported Overworld height to `<= 32` sections in Non-Goals/Risks and skip masking out-of-range sections.

### 6. [Major] Shared Worker Starvation & Silent Unload Drops
* **Affected Scope:** Lines 98, 138, 152 (`producer`, `render`)
* **Finding & Recommendation:** Sharing `1–2` `MIN_PRIORITY` workers between extraction and tile meshing allows heavy remeshes or I/O waits to starve captures. Capping synchronous uncaptured dirty-unload fallback per tick silently drops excess chunks on `/tp` or fast flight.
* **Recommendation:** Separate or prioritize capture vs. disk/staging-blocked meshing cleanly and define non-loss behavior or explicit telemetry for mass unload bursts.

### 7. [Major] Region-Palette Write Amplification, Summary Rebuild Cost & Ambiguous Pruning Radius
* **Affected Scope:** Lines 133, 144–145, 235, 247, 257 (`storage`)
* **Finding & Recommendation:** Region-wide palettes require rewriting the full `.vlod` file when any chunk introduces a new block, lack block-state property encoding details (e.g., `snow` `1..8`) and `> 65,535` fallback rules in `FeatureRange`, omit incremental vs. full-decode rebuild rules for `16×` summaries, and leave "active render distance" (vanilla vs. LOD) ambiguous for `2048 MB` pruning.
* **Recommendation:** Document exact palette encoding/overflow rules, incremental `16×` summary maintenance, and clarify LOD render distance as the pruning exclusion radius.

### 8. [Major] Sodium Empty-Section Hook Assumption, Fog/Lighting Seam, Tint Gating & Iris Capture Suspension
* **Affected Scope:** Lines 30, 60, 132, 149, 159 (`platform`, `core`, `render`)
* **Finding & Recommendation:**
  1. Assuming Sodium `uploadChunks` runs for empty sections risks unmasked voids if Sodium skips empty uploads.
  2. Vanilla `RenderSystem` fog ends at vanilla render distance (`12–32` chunks), which would fog out LODs at `128–256` chunks unless custom fog coordination is specified.
  3. Multiplying all particle-icon textures by biome colormaps without tint-index gating tints stone/planks green.
  4. Suspending capture (not just rendering) when Iris activates discards visited terrain.
* **Recommendation:** Verify Sodium's empty-section hook, specify fog/sky-tint coordination, gate biome tinting by `BlockColors`/tint index, and keep capture independent of Iris rendering suspension with clean shader-off resume.

### 9. [Major] Missing Alternatives & Risk Rows (`feature-spec-standard.md` Compliance)
* **Affected Scope:** Lines 163–251
* **Finding & Recommendation:** `Alternatives Considered` omits dedicated LOD FBO vs. depth-feedback compositing and isolated extraction/mesh pools vs. shared `1–2` workers. `Risks & Mitigations` omits depth feedback/near-clipping, teardown race, staging overflow, `> 32` section clamping, and mass unload drops.
* **Recommendation:** Add both missing alternatives and all omitted failure modes/mitigations.

### 10. [Nit] `GlStateManager` Sync & Iris Classloading Guard
* **Affected Scope:** Lines 153, 159, 249 (`render`, `platform`)
* **Finding & Recommendation:** Specify restoring VAO, program, active texture, depth mask, and cull state through `GlStateManager`, and isolating `IrisApi` behind an optional compat wrapper so non-Iris setups do not hit `NoClassDefFoundError`.

---

## Part 2: `egm-structural` Findings

**Summary:** 0 Blockers, 2 Major, 4 Nit.

### 1. [Major] `Non-Functional Requirements` Placement & Duplication with `Goals`
* **Affected Scope:** `## Non-Functional Requirements` (lines 253–258) vs. `## Goals` (lines 26–34)
* **Finding:** `## Non-Functional Requirements` appears after `Technical Plan`, `Alternatives Considered`, and `Risks & Mitigations`, inverting requirements-before-design flow and repeating numeric ceilings already stated in `Goals`.
* **Concrete Fix:** Move `## Non-Functional Requirements` immediately after `## Non-Goals`, keeping `## Goals` qualitative (or merge unique NFR details into `Goals` and remove the trailing section).

### 2. [Major] Bundled Multi-Axis Alternatives in `Alternative L` and `Alternative M`
* **Affected Scope:** Lines 231–241 vs. lines 165–229
* **Finding:** `Alternative L` bundles cache path, `16×16` Zstd, and auto-pruning; `Alternative M` bundles MDI rings, SSBO readiness, and vertical skirts—breaking 1-decision-per-alternative symmetry.
* **Concrete Fix:** Split multi-axis alternatives into distinct single-decision entries.

### 3. [Nit] Package Enumeration Order Mismatch
* **Affected Scope:** Lines 88, 90–124, 126, 135, 141, 147, 155
* **Concrete Fix:** Align package list order on line 88 (`core`, `producer`, `storage`, `render`, `platform`) with the subsections.

### 4. [Nit] Literal Backticks and Border Alignment in ASCII Diagram
* **Affected Scope:** Lines 93, 104, 119
* **Concrete Fix:** Remove Markdown backticks around `16x16` inside the fenced text diagram and align right `|` padding on line 93.

### 5. [Nit] `## Overview` Proposed Solution / Scope Preview Before `## The Problem`
* **Affected Scope:** Lines 13–15 vs. lines 17–24
* **Concrete Fix:** Move architectural solution mechanics from `Overview` into `Technical Plan (Architecture)`.

### 6. [Nit] Inconsistent `SpanColumn` Pluralization
* **Affected Scope:** Lines 108, 128
* **Concrete Fix:** Standardize pluralization across lines 108 and 128.

---

## Part 3: `egm-style` Findings

### 1. [Major] Three-Way Duplication of Numeric Budgets & Scope Lists
* **Affected Scope:** `Overview` (line 15), `Goals` (lines 28–34), `Non-Goals` (lines 38–46), `CUJs` (lines 50–84), `NFRs` (lines 255–258)
* **Concrete Rewrite:** Consolidate exact numeric pass/fail budgets into `NFRs` (and quantitative `CUJ` assertions), keep `Goals` directional, and tighten line 15 to reference `Non-Goals` and `Future Improvements`.

### 2. [Major] Redundant Restatement of `Non-Goals` Inside `Alternatives Considered` & Repeated Polaris Rationale
* **Affected Scope:** Alternatives B, C, D, K (lines 171–187, 225–229) and Polaris rationale (lines 153, 168, 239–241, 249)
* **Concrete Rewrite:** Condense Alternatives B/C/D/K or fold specific technical reasons into `Non-Goals`, and centralize the Polaris/MDI trade-off in `Alternative M`.

### 3. [Major] Uncalibrated Claims & Absolute Guarantees (`CALIBRATE`)
* **Affected Scope:** Lines 19, 23, 29, 147, 175, 181, 223, 241
* **Concrete Rewrite:** Replace universal assertions ("Players running existing LOD mods hit...", "Zero vanishing terrain", "guarantees exact geometry", "eliminate native leaks", "simple and driver-safe") with calibrated engineering claims bounded by `<= 63`-chunk masking, visited block-state capture, and JNI avoidance.

### 4. [Major] Subjective and Vague Qualifiers
* **Affected Scope:** Lines 11, 15, 22, 30, 60, 143, 151, 153, 168, 187
* **Concrete Rewrite:** Replace `"mid-range"`, `"flat blocks"`, `"readable"`, `"fragile"`, `"tweaks"`, `"clean 24-bit depth accuracy"`, `"low"`, `"deeply embeds"`, and `"cleanly"` with exact technical predicates.

### 5. [Nit] Synonym Redundancy & Filler Phrasing
* **Affected Scope:** Lines 78, 145, 257 (`real canonical ResourceLocation`, `warning soft-cap notice`, `soft-cap warning log`).

### 6. [Nit] Imprecise Terminology (`deadlocks`, `SPI`, `LZ4 bombs`)
* **Affected Scope:** Lines 149, 150, 247 (`Interface` instead of `SPI`, `visible gaps/overlap` instead of `deadlocks`, `inflated LZ4 payloads`).

### 7. [Nit] Awkward Syntax & Abbreviation in `Technical Plan`
* **Affected Scope:** Lines 97–98, 111 (`16x sum.`), 132, 138, 161.

### 8. [Nit] Implementation Internals Inside `CUJ 4` and `CUJ 5`
* **Affected Scope:** Lines 72 (`emits 0 draw calls` -> `renders no LOD geometry`) and 78 (`in .vlod storage` -> `in cache storage`).
