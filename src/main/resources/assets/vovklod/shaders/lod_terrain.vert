#version 330 core

// Ultra-compact 12-byte vertex layout (3 attributes, 25% less VRAM & vertex fetch bandwidth):
//   a_PosAttr : x[0..6] | z[7..13] | shiftedY[14..23] | lcx[24..25] | lcz[26..27] | normal[28..30] | grassSide[31]
//   a_ColorAo : normalized ubyte4 (R, G, B, AO)
//   a_Flags   : texLayer[0..10] | secIdx[11..15] | extra5[16..20] | sky[21..24] | block[25..28] | isWater[29] | grassSide[30]
layout(location = 0) in uint a_PosAttr;
layout(location = 1) in vec4 a_ColorAo;
layout(location = 2) in uint a_Flags;

uniform int u_MinBuildHeight;
#ifdef VOVKLOD_MDI
struct TileDrawMeta {
    vec4 relOrigin;
    ivec4 chunkOrigin; // xy = tileChunkOrigin, z = tileMayBeMasked (0 or 1)
};
layout(std430, binding = 0) readonly buffer TileMetaSsbo {
    TileDrawMeta u_TileMeta[];
};
#else
uniform vec3 u_TileRelOrigin;
uniform ivec3 u_TileChunkOrigin; // xy = tileChunkOrigin, z = tileMayBeMasked (0 or 1)
#endif
uniform ivec2 u_ReadinessOrigin;
uniform vec4 u_MaskParams; // x = maxMaskR2, y = maxMaskBlocks2, z = immediateMaskEnabled (0 or 1)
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
flat out vec2 v_OpaqueFlags; // x = isGrassSide, y = noiseAmp (0.03 + 0.03 * roughness)
flat out int v_AxisGroup;    // 0 = Y, 1 = Z, 2 = X
flat out vec4 v_TexAvg;      // Pre-fetched 1x1 mip-4 texel (zero far-terrain fragment texture fetches!)
flat out vec3 v_FarBase;     // Precomputed farAlbedo * quadLight (vanilla) or farAlbedo (Iris)
#if VOVKLOD_IRIS
flat out float v_DirectSunFactor;
#endif
#else
flat out float v_DepthFactor;
#endif
flat out vec3 v_Color;
flat out vec3 v_QuadLight;
flat out float v_NightGlowBase;
flat out float v_DebugMasked;
flat out int v_TexLayer;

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

void main() {
    int normalIdx = int((a_PosAttr >> 28u) & 7u);

#ifdef VOVKLOD_MDI
    TileDrawMeta tileMeta = u_TileMeta[VOVKLOD_DRAW_ID];
    vec3 tileRelOrigin = tileMeta.relOrigin.xyz;
    ivec3 tileChunkMeta = tileMeta.chunkOrigin.xyz;
#else
    vec3 tileRelOrigin = u_TileRelOrigin;
    ivec3 tileChunkMeta = u_TileChunkOrigin;
#endif

    float posX = float(a_PosAttr & 127u);
    float posZ = float((a_PosAttr >> 7u) & 127u);
    float worldY = float(int((a_PosAttr >> 14u) & 1023u) + u_MinBuildHeight);
    vec3 relPos = tileRelOrigin + vec3(posX, worldY, posZ);

    bool inWindow = false;
    // Uniform per-tile branch: skips all readiness masking math & texelFetch for ~95% of world tiles!
    if (tileChunkMeta.z != 0) {
        int localChunkX = int((a_PosAttr >> 24u) & 3u);
        int localChunkZ = int((a_PosAttr >> 26u) & 3u);
        int sectionYIndex = int((a_Flags >> 11u) & 31u);

        ivec2 worldChunk = tileChunkMeta.xy + ivec2(localChunkX, localChunkZ);
        ivec2 relWin = worldChunk - u_ReadinessOrigin;
        ivec2 winCenter = u_ReadinessOrigin + ivec2(64, 64);
        vec2 dCenter = vec2(worldChunk - winCenter);
        bool inCircle = dot(dCenter, dCenter) <= u_MaskParams.x;
        // Evaluate 3D sphere at chunk-section center so all 4 vertices of every quad always agree on masked state
        vec3 secCenterRel = tileRelOrigin + vec3(
                float(localChunkX * 16 + 8),
                float(u_MinBuildHeight + sectionYIndex * 16 + 8),
                float(localChunkZ * 16 + 8));
        bool inSphere3D = dot(secCenterRel, secCenterRel) <= u_MaskParams.y;

        inWindow = relWin.x >= 0 && relWin.x < 128 && relWin.y >= 0 && relWin.y < 128 && inCircle && inSphere3D;
        // Only force-mask immediate 3x3 chunks when the section is actually near the player in 3D (prevents sky holes when flying high!)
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
            // Zero-W degenerate clip coordinate discards primitive cleanly without ever stretching triangles
            gl_Position = vec4(0.0, 0.0, 0.0, 0.0);
            return;
        }
    }

    gl_Position = u_LodViewProj * vec4(relPos, 1.0);
    v_RelPos = relPos;
    v_Color = a_ColorAo.rgb;
    v_DebugMasked = inWindow ? 0.5 : 0.0;
    v_TexLayer = int(a_Flags & 2047u);

    float skyLight = float((a_Flags >> 21u) & 15u) * (1.0 / 15.0);
    float blockLight = float((a_Flags >> 25u) & 15u) * (1.0 / 15.0);
    float weatherDim = u_LightingParams.x;
    float dayFactor = u_LightingParams.y;
    float nightFactor = u_LightingParams.z;

    vec3 skyContrib = u_SkyLightTint * weatherDim * (0.12 + 0.88 * skyLight);
    float blCurve = blockLight * blockLight * 0.65 + blockLight * 0.35;
    vec3 blockContrib = vec3(1.16, 0.88, 0.50) * (blCurve * (1.0 + 0.35 * nightFactor));
    vec3 totalLight = clamp(skyContrib + blockContrib * (1.0 - skyContrib * 0.58), 0.0, 1.18);
    v_NightGlowBase = smoothstep(0.18, 0.92, blockLight) * nightFactor;

    int clampedNormal = min(normalIdx, 5);
    if (clampedNormal <= 1) {
        v_FaceUv = vec2(posX, posZ);
    } else if (clampedNormal <= 3) {
        v_FaceUv = vec2(posX, -worldY);
    } else {
        v_FaceUv = vec2(posZ, -worldY);
    }

#if VOVKLOD_PASS_WATER
    float waterDepth = float((a_Flags >> 16u) & 31u);
    v_DepthFactor = 1.0 - exp(-max(1.0, waterDepth) * 0.11);
    float waterShade = (clampedNormal >= 2) ? mix(a_ColorAo.a, 0.82, 0.50) : a_ColorAo.a;
#if VOVKLOD_IRIS
    v_QuadLight = totalLight * (waterShade * u_IrisExposure);
#else
    v_QuadLight = totalLight * waterShade;
#endif
#else
    v_ShadeAo = a_ColorAo.a;
    if (clampedNormal <= 1) {
        v_AxisGroup = 0;
        v_PlaneCoord = worldY + ((clampedNormal == 0) ? -0.25 : 0.25);
    } else if (clampedNormal <= 3) {
        v_AxisGroup = 1;
        v_PlaneCoord = posZ + ((clampedNormal == 2) ? -0.25 : 0.25);
    } else {
        v_AxisGroup = 2;
        v_PlaneCoord = posX + ((clampedNormal == 4) ? -0.25 : 0.25);
    }
    float isGrassSide = ((a_PosAttr & 0x80000000u) != 0u) ? 1.0 : 0.0;
    float roughness = float((a_Flags >> 16u) & 15u) * (1.0 / 15.0);
    v_OpaqueFlags = vec2(isGrassSide, 0.03 + 0.03 * roughness);

    float faceShade = FACE_SHADES[clampedNormal];
    float sunDot = dot(NORMALS[clampedNormal], u_SunDir);
    float sunContrast = u_LightingParams.w;
    int maxLayer = max(0, textureSize(u_BlockTexArray, 4).z - 1);
    vec4 texAvg = texelFetch(u_BlockTexArray, ivec3(0, 0, clamp(v_TexLayer, 0, maxLayer)), 4);
    v_TexAvg = texAvg;
    vec3 farAlbedo = (isGrassSide > 0.5 && v_TexLayer > 0)
            ? (texAvg.rgb * mix(vec3(1.0), a_ColorAo.rgb, texAvg.a))
            : (texAvg.rgb * a_ColorAo.rgb);
#if VOVKLOD_IRIS
    float directSun = max(sunDot, 0.0) * sunContrast * dayFactor;
    v_DirectSunFactor = clamp(0.32 + directSun * 0.68, 0.0, 1.0);
    vec3 quadLight = totalLight * (mix(faceShade, 1.0, 0.18) * u_IrisExposure);
    v_QuadLight = quadLight;
    v_FarBase = farAlbedo * quadLight;
#else
    float sunPos = max(sunDot, 0.0);
    float sunShade = mix(0.95 + 0.05 * sunPos, 0.88 + 0.17 * sunPos * sunContrast, dayFactor);
    // Subtle warm sunlit faces vs cool sky-blue shadowed walls computed ONCE per vertex (zero fragment cost!)
    vec3 hemiTint = mix(vec3(0.96, 0.98, 1.03), vec3(1.02, 1.00, 0.96), sunPos * dayFactor * sunContrast);
    vec3 quadLight = totalLight * hemiTint * (faceShade * sunShade);
    v_QuadLight = quadLight;
    v_FarBase = farAlbedo * quadLight;
#endif
#endif
}
