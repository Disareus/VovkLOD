#version 330 core

// Programmable 16-byte uvec4 Quad Pulling (4 bytes/vertex = 3x less VRAM, 4.5x less GPU bandwidth, ZERO IBO!):
//   w0: x[0..6] | z[7..13] | shiftedY[14..23] | lcx[24..25] | lcz[26..27] | normal[28..30] | aoFlip[31]
//   w1: rgb24[0..23] (0xRRGGBB) | ao0[24..25] | ao1[26..27] | ao2[28..29] | ao3[30..31]
//   w2: texLayer[0..10] | secIdx[11..15] | extra5[16..20] | sky[21..24] | block[25..28] | isWater[29] | isGrassSide[30] | isFoliage[31]
//   w3: (spanU-1)[0..6] | (spanV-1)[7..14] | waterDropSub[15..18]

uniform int u_MinBuildHeight;
#ifdef VOVKLOD_MDI
struct TileDrawMeta {
    vec4 relOrigin;
    ivec4 chunkOrigin; // xy = tileChunkOrigin, z = tileMayBeMasked (0 or 1)
};
layout(std430, binding = 0) readonly buffer TileMetaSsbo {
    TileDrawMeta u_TileMeta[];
};
layout(std430, binding = 1) readonly buffer QuadSsbo {
    uvec4 u_Quads[];
};
#else
uniform usamplerBuffer u_QuadTexBuf;
uniform vec3 u_TileRelOrigin;
uniform ivec3 u_TileChunkOrigin; // xy = tileChunkOrigin, z = tileMayBeMasked (0 or 1)
#endif
uniform ivec2 u_ReadinessOrigin;
uniform vec4 u_MaskParams; // x = maxMaskR2, y = maxMaskBlocks2, z = immediateMaskEnabled (0 or 1), w = maxTexLayer
uniform vec4 u_RenderParams; // x = detailScale, y = gradScale, z = stormDesat, w = weatherMistScale
uniform usampler2D u_ReadinessTex;
#if !VOVKLOD_PASS_WATER
uniform sampler2DArray u_BlockTexArray;
#endif
uniform mat4 u_LodViewProj;
uniform vec3 u_SkyLightTint;
uniform vec3 u_SunDir;
uniform vec4 u_LightingParams; // x = weatherDim, y = dayFactor, z = nightFactor, w = sunContrast
#if VOVKLOD_IRIS
uniform float u_IrisExposure;
#endif

out vec2 v_FaceUv;
out vec3 v_RelPos;
#if !VOVKLOD_PASS_WATER
out float v_ShadeAo;
flat out float v_PlaneCoord;
flat out vec3 v_OpaqueFlags; // x = isGrassSide, y = noiseAmp, z = isFoliage
flat out int v_AxisGroup;    // 0 = Y, 1 = Z, 2 = X
flat out vec4 v_TexAvg;      // Pre-fetched 1x1 mip-4 texel (zero far-terrain fragment texture fetches!)
flat out vec3 v_FarBase;     // Precomputed farAlbedo * quadLight
flat out float v_SunCatch;   // Per-normal sun catchlight factor for zero-fetch micro-relief
#if VOVKLOD_IRIS
flat out float v_DirectSunFactor;
#endif
#else
flat out float v_DepthFactor;
flat out vec3 v_WaterBaseNormal;
#endif
flat out vec3 v_Color;
flat out vec3 v_QuadLight;
flat out float v_NightGlowBase;
flat out float v_DebugMasked;
flat out int v_TexLayer;
flat out float v_VoxelScale;

const vec3 NORMALS[6] = vec3[6](
    vec3(0.0, 1.0, 0.0),
    vec3(0.0, -1.0, 0.0),
    vec3(0.0, 0.0, 1.0),
    vec3(0.0, 0.0, -1.0),
    vec3(1.0, 0.0, 0.0),
    vec3(-1.0, 0.0, 0.0)
);

// Match Sodium/vanilla 3D directional face contrast (+Y=1.0, -Y=0.52, +-Z=0.80, +-X=0.62) for crisp cliffs & silhouettes
const float FACE_SHADES[6] = float[6](1.00, 0.52, 0.80, 0.80, 0.62, 0.62);

// Rich Sodium/Voxy-calibrated 3D smooth AO curve (0..3 occluders)
const float AO_CURVE[4] = float[4](1.0, 212.0 / 255.0, 170.0 / 255.0, 132.0 / 255.0);

// Exact CCW quad triangulation for normal (0..5) and flipped AO diagonal (6..11)
const int TRI_CORNER[12] = int[12](
    0, 1, 2, 0, 2, 3,
    1, 2, 3, 1, 3, 0
);

void main() {
    uint vid = uint(gl_VertexID);
    uint quadIdx = vid / 6u;
    uint triVert = vid - quadIdx * 6u;

#ifdef VOVKLOD_MDI
    uvec4 q = u_Quads[quadIdx];
    TileDrawMeta tileMeta = u_TileMeta[VOVKLOD_DRAW_ID];
    vec3 tileRelOrigin = tileMeta.relOrigin.xyz;
    ivec3 tileChunkMeta = tileMeta.chunkOrigin.xyz;
#else
    uvec4 q = texelFetch(u_QuadTexBuf, int(quadIdx));
    vec3 tileRelOrigin = u_TileRelOrigin;
    ivec3 tileChunkMeta = u_TileChunkOrigin;
#endif

    uint w0 = q.x;
    uint w1 = q.y;
    uint w2 = q.z;
    uint w3 = q.w;

    bool inWindow = false;
    // Uniform per-tile branch: skips all readiness masking math & texelFetch for ~95% of world tiles!
    if (tileChunkMeta.z != 0) {
        int localChunkX = int((w0 >> 24u) & 3u);
        int localChunkZ = int((w0 >> 26u) & 3u);
        int sectionYIndex = int((w2 >> 11u) & 31u);

        ivec2 worldChunk = tileChunkMeta.xy + ivec2(localChunkX, localChunkZ);
        ivec2 relWin = worldChunk - u_ReadinessOrigin;
        ivec2 winCenter = u_ReadinessOrigin + ivec2(64, 64);
        vec2 dCenter = vec2(worldChunk - winCenter);
        bool inCircle = dot(dCenter, dCenter) <= u_MaskParams.x;
        // Evaluate 3D sphere at chunk-section center so all 6 vertices of every quad always agree on masked state
        vec3 secCenterRel = tileRelOrigin + vec3(
                float(localChunkX * 16 + 8),
                float(u_MinBuildHeight + sectionYIndex * 16 + 8),
                float(localChunkZ * 16 + 8));
        bool inSphere3D = dot(secCenterRel, secCenterRel) <= u_MaskParams.y;

        inWindow = relWin.x >= 0 && relWin.x < 128 && relWin.y >= 0 && relWin.y < 128 && inCircle && inSphere3D;
        bool inImmediateChunks = u_MaskParams.z > 0.5
                && inSphere3D
                && abs(secCenterRel.y) <= 48.0
                && abs(worldChunk.x - winCenter.x) <= 1
                && abs(worldChunk.y - winCenter.y) <= 1;
        bool masked = inImmediateChunks;
        if (!masked && inWindow && sectionYIndex < 32) {
            uint mask = texelFetch(u_ReadinessTex, worldChunk & 127, 0).r;
            if ((mask & (1u << uint(sectionYIndex))) != 0u) {
                masked = true;
            }
        }
        if (masked) {
            // Outside [-w, w] guarantees clean hardware clip-space rejection with zero 0/0 NaNs
            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
            return;
        }
    }

    int rawNormalIdx = int((w0 >> 28u) & 7u);
    bool isCrossQuad = (rawNormalIdx >= 6);
    int normalIdx = min(rawNormalIdx, 5);
    bool aoFlip = (w0 & 0x80000000u) != 0u;
    int cornerIdx = TRI_CORNER[(aoFlip ? 6 : 0) + int(triVert)];

    float anchorX = float(w0 & 127u);
    float anchorZ = float((w0 >> 7u) & 127u);
    float anchorY = float(int((w0 >> 14u) & 1023u) + u_MinBuildHeight);
    float spanU = float((w3 & 127u) + 1u);
    float spanV = float(((w3 >> 7u) & 255u) + 1u);
    float waterDrop = float((w3 >> 15u) & 15u) * (1.0 / 16.0);

    float posX = anchorX;
    float posZ = anchorZ;
    float worldY = anchorY;
    vec2 crossUv = vec2(0.0);
    if (rawNormalIdx == 6) {
        // Diagonal cross plane A: (0,0) -> (spanU, spanU)
        bool rightSide = (cornerIdx >= 2);
        bool topSide = (cornerIdx == 0 || cornerIdx == 3);
        posX += rightSide ? spanU : 0.0;
        posZ += rightSide ? spanU : 0.0;
        worldY += topSide ? max(0.125, spanV - waterDrop) : 0.0;
        crossUv = vec2(rightSide ? 1.0 : 0.0, topSide ? 0.0 : 1.0);
    } else if (rawNormalIdx == 7) {
        // Diagonal cross plane B: (spanU, 0) -> (0, spanU)
        bool rightSide = (cornerIdx >= 2);
        bool topSide = (cornerIdx == 0 || cornerIdx == 3);
        posX += rightSide ? 0.0 : spanU;
        posZ += rightSide ? spanU : 0.0;
        worldY += topSide ? max(0.125, spanV - waterDrop) : 0.0;
        crossUv = vec2(rightSide ? 1.0 : 0.0, topSide ? 0.0 : 1.0);
    } else if (normalIdx == 0) {
        posX += (cornerIdx >= 2) ? spanU : 0.0;
        posZ += (cornerIdx == 1 || cornerIdx == 2) ? spanV : 0.0;
        worldY -= waterDrop;
    } else if (normalIdx == 1) {
        posX += (cornerIdx == 1 || cornerIdx == 2) ? spanU : 0.0;
        posZ += (cornerIdx >= 2) ? spanV : 0.0;
    } else if (normalIdx == 2) {
        posX += (cornerIdx >= 2) ? spanU : 0.0;
        worldY += (cornerIdx == 0 || cornerIdx == 3) ? (spanV - waterDrop) : 0.0;
    } else if (normalIdx == 3) {
        posX += (cornerIdx <= 1) ? spanU : 0.0;
        worldY += (cornerIdx == 0 || cornerIdx == 3) ? (spanV - waterDrop) : 0.0;
    } else if (normalIdx == 4) {
        posZ += (cornerIdx <= 1) ? spanU : 0.0;
        worldY += (cornerIdx == 0 || cornerIdx == 3) ? (spanV - waterDrop) : 0.0;
    } else {
        posZ += (cornerIdx >= 2) ? spanU : 0.0;
        worldY += (cornerIdx == 0 || cornerIdx == 3) ? (spanV - waterDrop) : 0.0;
    }

    vec3 relPos = tileRelOrigin + vec3(posX, worldY, posZ);
    gl_Position = u_LodViewProj * vec4(relPos, 1.0);
    v_RelPos = relPos;

    vec3 rgbColor = vec3(
            float((w1 >> 16u) & 255u),
            float((w1 >> 8u) & 255u),
            float(w1 & 255u)) * (1.0 / 255.0);
    uint aoLevel = (w1 >> (24u + uint(cornerIdx) * 2u)) & 3u;
    float rawAo = AO_CURVE[aoLevel];
    // Preserve crisp Voxy-grade 3D AO depth across LOD0..LOD3 so distant mountains & cliffs keep sharp block relief
    uint strideLog2 = (w3 >> 19u) & 7u;
    v_VoxelScale = float(1u << strideLog2);
    float aoStrength = (strideLog2 == 0u) ? 1.0 : ((strideLog2 == 1u) ? 0.88 : ((strideLog2 == 2u) ? 0.72 : 0.56));
    float vertAo = mix(1.0, rawAo, aoStrength);

    v_Color = rgbColor;
    v_DebugMasked = inWindow ? 0.5 : 0.0;
    v_TexLayer = int(w2 & 2047u);

    float skyLight = float((w2 >> 21u) & 15u) * (1.0 / 15.0);
    float blockLight = float((w2 >> 25u) & 15u) * (1.0 / 15.0);
    float weatherDim = u_LightingParams.x;
    float dayFactor = u_LightingParams.y;
    float nightFactor = u_LightingParams.z;

    // Authentic Minecraft non-linear sky lightmap curve (matches Sodium real chunks seamlessly at the border!)
    float skyCurve = skyLight / (2.5 - 1.5 * skyLight);
    vec3 skyContrib = u_SkyLightTint * weatherDim * (0.06 + 0.94 * skyCurve);
    float blCurve = blockLight * blockLight * 0.65 + blockLight * 0.35;
    vec3 blockContrib = vec3(1.16, 0.88, 0.50) * (blCurve * (1.0 + 0.35 * nightFactor));
    vec3 totalLight = clamp(skyContrib + blockContrib * (1.0 - skyContrib * 0.58), 0.0, 1.18);
    v_NightGlowBase = smoothstep(0.18, 0.92, blockLight) * nightFactor;

    if (isCrossQuad) {
        v_FaceUv = crossUv;
    } else if (normalIdx <= 1) {
        v_FaceUv = vec2(posX, posZ);
    } else if (normalIdx <= 3) {
        v_FaceUv = vec2(posX, -worldY);
    } else {
        v_FaceUv = vec2(posZ, -worldY);
    }

#if VOVKLOD_PASS_WATER
    float waterDepth = float((w2 >> 16u) & 31u);
    v_DepthFactor = 1.0 - exp(-max(1.0, waterDepth) * 0.11);
    v_WaterBaseNormal = NORMALS[normalIdx];
    float waterShade = (normalIdx >= 2) ? mix(vertAo, 0.82, 0.50) : vertAo;
#if VOVKLOD_IRIS
    v_QuadLight = totalLight * (waterShade * u_IrisExposure);
#else
    v_QuadLight = totalLight * waterShade;
#endif
#else
    v_ShadeAo = vertAo;
    if (normalIdx <= 1) {
        v_AxisGroup = 0;
        v_PlaneCoord = worldY + ((normalIdx == 0) ? -0.25 : 0.25);
    } else if (normalIdx <= 3) {
        v_AxisGroup = 1;
        v_PlaneCoord = posZ + ((normalIdx == 2) ? -0.25 : 0.25);
    } else {
        v_AxisGroup = 2;
        v_PlaneCoord = posX + ((normalIdx == 4) ? -0.25 : 0.25);
    }
    float isGrassSide = ((w2 & 0x40000000u) != 0u) ? 1.0 : 0.0;
    float isFoliage = ((w2 & 0x80000000u) != 0u) ? 1.0 : 0.0;
    float roughness = float((w2 >> 16u) & 15u) * (1.0 / 15.0);
    v_OpaqueFlags = vec3(isGrassSide, 0.040 + 0.042 * roughness, isFoliage);

    float faceShade = isCrossQuad ? 0.94 : FACE_SHADES[normalIdx];
    // Slightly soften harsh shadow-side contrast on foliage so tree canopies look airy like Fancy Minecraft leaves
    if (isFoliage > 0.5 && !isCrossQuad) {
        faceShade = mix(faceShade, 0.88, 0.22);
    }
    float sunDot = isCrossQuad ? max(0.55, u_SunDir.y) : dot(NORMALS[normalIdx], u_SunDir);
    float sunContrast = u_LightingParams.w;
    v_SunCatch = (0.35 + 0.65 * max(sunDot, 0.0)) * dayFactor * sunContrast;

    // Only fetch mip-4 average on provoking vertices (triVert 2 & 5) when fragment shader actually blends/uses v_TexAvg!
    // Matches fragment blendOut at 1400..1800m (1320^2 = 1742400.0), skipping vertex texture fetches on near/mid terrain.
    bool needFarAvg = (triVert == 2u || triVert == 5u)
            && (u_RenderParams.x < 0.999 || dot(relPos, relPos) > 1742400.0);
    vec4 texAvg = vec4(1.0);
    if (needFarAvg) {
        int maxLayer = max(0, int(u_MaskParams.w));
        texAvg = texelFetch(u_BlockTexArray, ivec3(0, 0, clamp(v_TexLayer, 0, maxLayer)), 4);
    }
    v_TexAvg = texAvg;
    vec3 farAlbedo = (isGrassSide > 0.5 && v_TexLayer > 0)
            ? (texAvg.rgb * mix(vec3(1.0), rgbColor, texAvg.a))
            : (texAvg.rgb * rgbColor);
#if VOVKLOD_IRIS
    float directSun = max(sunDot, 0.0) * sunContrast * dayFactor;
    v_DirectSunFactor = clamp(0.32 + directSun * 0.68, 0.0, 1.0);
    vec3 quadLight = totalLight * (mix(faceShade, 1.0, 0.08) * u_IrisExposure);
    v_QuadLight = quadLight;
    v_FarBase = farAlbedo * quadLight;
#else
    float sunPos = max(sunDot, 0.0);
    float sunShade = mix(0.95 + 0.05 * sunPos, 0.88 + 0.17 * sunPos * sunContrast, dayFactor);
    vec3 hemiTint = mix(vec3(0.96, 0.98, 1.03), vec3(1.02, 1.00, 0.96), sunPos * dayFactor * sunContrast);
    vec3 quadLight = totalLight * hemiTint * (faceShade * sunShade);
    v_QuadLight = quadLight;
    v_FarBase = farAlbedo * quadLight;
#endif
#endif
}
