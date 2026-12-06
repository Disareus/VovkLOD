#version 330 core

#if defined(VOVKLOD_EARLY_Z) && !VOVKLOD_PASS_CUTOUT
layout(early_fragment_tests) in;
#endif

in vec2 v_FaceUv;
in vec3 v_RelPos;
#if !VOVKLOD_PASS_WATER
in float v_ShadeAo;
flat in float v_PlaneCoord;
flat in vec3 v_OpaqueFlags; // x = isGrassSide, y = noiseAmp, z = isFoliage
flat in int v_AxisGroup;    // 0 = Y, 1 = Z, 2 = X
flat in vec4 v_TexAvg;
flat in vec3 v_FarBase;
flat in float v_SunCatch;
#if VOVKLOD_IRIS
flat in float v_DirectSunFactor;
#endif
#else
flat in float v_DepthFactor;
flat in vec3 v_WaterBaseNormal;
#endif
flat in vec3 v_Color;
flat in vec3 v_QuadLight;
flat in float v_NightGlowBase;
flat in float v_DebugMasked;
flat in int v_TexLayer;
flat in float v_VoxelScale;

uniform sampler2DArray u_BlockTexArray;
#if VOVKLOD_IRIS
uniform sampler2D u_IrisSkyTex;
uniform vec2 u_InvViewportSize;
uniform vec3 u_IrisSunColor; // sunColor * 1.12
#endif
uniform vec3 u_SkyLightTint;
uniform vec3 u_SunDir;
uniform vec4 u_FogColor;
uniform vec4 u_FogParams;    // x = fogStart, y = invFogRange, z = aerialStart, w = aerialEnd
uniform vec4 u_RenderParams; // x = detailScale, y = gradScale, z = stormDesat, w = weatherMistScale
uniform int u_DebugOverlay;
#if VOVKLOD_PASS_WATER
uniform float u_TimeSec;
uniform vec4 u_WaterParams;  // x = weatherDim, y = specScale, z = sunGlowScale, w = sunsetFactor
#endif

out vec4 fragColor;

#if !VOVKLOD_PASS_WATER
float hash31(vec3 p) {
    p = fract(p * 0.1031);
    p += dot(p, p.yzx + 33.33);
    return fract((p.x + p.y) * p.z);
}

float hash21(vec2 p) {
    p = fract(p * vec2(0.1031, 0.1030));
    p += dot(p, p.yx + 33.33);
    return fract((p.x + p.y) * p.x);
}
#endif

#if VOVKLOD_IRIS
vec3 acesToneMap(vec3 x) {
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}
#endif

void main() {
    // Hardware Early-Z / Hi-Z handles both vanilla occlusion (via depth reprojection) and LOD self-occlusion with zero discard!
    // Compute screen-space derivatives in uniform control flow for sharp pixel-art AA + mipmapped textureGrad sampling
    vec2 dUdx = dFdx(v_FaceUv);
    vec2 dUdy = dFdy(v_FaceUv);

    float relDistSq = max(dot(v_RelPos, v_RelPos), 1e-6);
    float invDist = inversesqrt(relDistSq);
    float eyeDist = relDistSq * invDist;

#if VOVKLOD_IRIS
    vec2 screenUv = clamp(gl_FragCoord.xy * u_InvViewportSize, vec2(0.001), vec2(0.999));
    // Mip-5 on half-res sky capture == exact mip-6 blur at 4x faster blit & mipmap cost
    vec3 irisSkySmooth = textureLod(u_IrisSkyTex, screenUv, 5.0).rgb;
#endif

    float nightGlow = (v_NightGlowBase > 0.001)
            ? (v_NightGlowBase * smoothstep(96.0, 220.0, eyeDist))
            : 0.0;

    vec3 lit;

#if VOVKLOD_PASS_WATER
    vec3 viewDir = -v_RelPos * invDist;
    // Soften coarse seafloor depth jumps on distant stride >= 4 tiles so ocean never shows blocky light-blue patches
    float coarseWaterSmooth = smoothstep(2.0, 8.0, v_VoxelScale) * 0.68;
    float depthFactor = mix(v_DepthFactor, max(v_DepthFactor, 0.56), coarseWaterSmooth);
    vec3 baseWaterN = v_WaterBaseNormal;
    bool isHorizWater = abs(baseWaterN.y) > 0.5;
    vec3 waterNormal = baseWaterN;
    vec3 waterBase;

    if (eyeDist < 420.0) {
        float rippleFade = 1.0 - smoothstep(160.0, 420.0, eyeDist);
        float waterMipBoost = 1.0 + smoothstep(120.0, 380.0, eyeDist) * 0.65;
        vec2 wUvA = v_FaceUv * 0.50 + vec2(u_TimeSec * 0.08, u_TimeSec * 0.05);
        vec2 wUvB = v_FaceUv * 0.35 - vec2(u_TimeSec * 0.05, u_TimeSec * 0.07);
        vec3 texA = textureGrad(u_BlockTexArray, vec3(wUvA, float(v_TexLayer)), dUdx * (0.50 * waterMipBoost), dUdy * (0.50 * waterMipBoost)).rgb;
        vec3 texB = textureGrad(u_BlockTexArray, vec3(wUvB, float(v_TexLayer)), dUdx * (0.35 * waterMipBoost), dUdy * (0.35 * waterMipBoost)).rgb;
        vec3 waterTex = (texA + texB) * 0.5;

        float lumA = dot(texA, vec3(0.299, 0.587, 0.114));
        float lumB = dot(texB, vec3(0.299, 0.587, 0.114));
        float n1 = (lumA - lumB) * 0.36 * rippleFade;
        float n2 = ((texA.g - texB.b) * 0.52 + (lumA - 0.5) * 0.22) * rippleFade;
        if (isHorizWater) {
            waterNormal = normalize(vec3(n1, baseWaterN.y, n2));
        } else {
            vec3 tang = (abs(baseWaterN.x) > 0.5) ? vec3(0.0, 0.0, 1.0) : vec3(1.0, 0.0, 0.0);
            waterNormal = normalize(baseWaterN + tang * (n1 * 0.55) + vec3(0.0, n2 * 0.55, 0.0));
        }

        vec3 shallowTint = v_Color * mix(vec3(1.02), waterTex * 1.12, rippleFade);
        vec3 deepTint = v_Color * vec3(0.42, 0.56, 0.78) * mix(vec3(1.0), waterTex, 0.55 * rippleFade);
        waterBase = mix(shallowTint, deepTint, depthFactor);
    } else {
        // Zero-texture-fetch analytic far-ocean shimmer past 420 blocks
        float farShimmer = (1.0 - smoothstep(420.0, 1400.0, eyeDist)) * 0.045;
        float wPhaseA = v_FaceUv.x * 0.18 + v_FaceUv.y * 0.11 + u_TimeSec * 0.9;
        float wPhaseB = v_FaceUv.x * 0.13 - v_FaceUv.y * 0.16 - u_TimeSec * 0.7;
        if (isHorizWater) {
            waterNormal = normalize(vec3(sin(wPhaseA) * farShimmer, baseWaterN.y, cos(wPhaseB) * farShimmer));
        } else {
            waterNormal = baseWaterN;
        }
        vec3 shallowTint = v_Color * 1.02;
        vec3 deepTint = v_Color * vec3(0.42, 0.56, 0.78);
        waterBase = mix(shallowTint, deepTint, depthFactor);
    }

    float ndv = max(dot(waterNormal, viewDir), 0.0);
    float fresnel = pow(1.0 - ndv, 2.8);
    float weatherDim = u_WaterParams.x;

    vec3 halfVec = normalize(u_SunDir + viewDir);
    float ndh = max(dot(waterNormal, halfVec), 0.0);
    float s2 = ndh * ndh;
    float s4 = s2 * s2;
    float s8 = s4 * s4;
    float s16 = s8 * s8;
    float s32 = s16 * s16;
    float s64 = s32 * s32;

    lit = waterBase * v_QuadLight;

#if VOVKLOD_IRIS
    // 100% world-space-stable sky reflection tinted by mip-6 shader sky palette: zero jumping clouds when walking or jumping!
    vec3 reflDir = reflect(-viewDir, waterNormal);
    float reflUp = clamp(reflDir.y, 0.0, 1.0);
    vec3 horizonBase = mix(u_FogColor.rgb * weatherDim, irisSkySmooth, 0.45);
    vec3 zenithBase = u_FogColor.rgb * vec3(0.58, 0.74, 1.04) * weatherDim + u_SkyLightTint * vec3(0.05, 0.09, 0.16);
    vec3 skyRefl = mix(horizonBase, zenithBase, pow(reflUp, 0.65));
    float sunRefl = max(dot(reflDir, u_SunDir), 0.0);
    float sr2 = sunRefl * sunRefl;
    float sr4 = sr2 * sr2;
    float sr8 = sr4 * sr4;
    float sunsetFactor = u_WaterParams.w;
    vec3 sunGlowTint = mix(vec3(1.0, 0.95, 0.85), vec3(1.18, 0.72, 0.40), sunsetFactor);
    skyRefl += sunGlowTint * (sr8 * u_WaterParams.z);

    float spec = (s64 * s32) * u_WaterParams.y;
    lit = mix(lit, acesToneMap(lit * 1.08), 0.35);
    lit = mix(lit, skyRefl, clamp(fresnel * 0.70 + 0.08, 0.0, 0.84));
    vec3 sunSpecTint = mix(vec3(1.0, 0.96, 0.88), vec3(1.12, 0.78, 0.48), sunsetFactor);
    lit += mix(irisSkySmooth, sunSpecTint, 0.70) * spec * u_SkyLightTint;
#else
    vec3 skyRefl = u_FogColor.rgb * (1.05 * weatherDim) + u_SkyLightTint * vec3(0.06, 0.09, 0.15);
    float spec = s64 * u_WaterParams.y;
    lit = mix(lit, skyRefl, fresnel * 0.55);
    lit += (u_FogColor.rgb * 0.55 + vec3(0.45)) * spec * u_SkyLightTint;
#endif
    float outAlpha = clamp(mix(0.46, 0.90, depthFactor) + fresnel * 0.22 + coarseWaterSmooth * 0.14, 0.42, 0.96);

#else
    float detailScale = u_RenderParams.x;
    if (eyeDist < 1800.0 && detailScale > 0.02) {
        // Native Minecraft / Voxy sharp pixel-art AA texel filter:
        // ONLY snaps texels when magnifying / near-1:1 (fw < 1.0 texel/px) and smoothly disables before fw == 1.0
        // so distant mipmapped slopes get 100% pure 16x AF linear-space mipmaps with ZERO discontinuities or stipple!
        vec2 sampleUv = v_FaceUv;
        float sharpMag = 0.0;
        if (eyeDist < 384.0) {
            // Half-texel shifted sharp bilinear pixel-art AA (paired with GL_LINEAR mag filter in BlockTextureArray):
            // flattens UV interiors onto exact texel centers (i + 0.5) and anti-aliases cleanly across boundaries!
            vec2 p = v_FaceUv * 16.0 + 0.5;
            vec2 fw = max(abs(dUdx) + abs(dUdy), vec2(1e-4)) * 16.0;
            vec2 f = fract(p);
            vec2 sharpOffset = clamp((f - 0.5) / fw + 0.5, 0.0, 1.0);
            vec2 magWeight = 1.0 - smoothstep(0.55, 0.98, fw);
            sampleUv = (floor(p) + mix(f, sharpOffset, magWeight) - 0.5) * (1.0 / 16.0);
            sharpMag = min(magWeight.x, magWeight.y);
        }

        // Keep crisp 16x anisotropic mipmaps across visible mountains (gentle 0.78x gradient sharpening prevents premature mip-4 collapse)
        float gradMult = u_RenderParams.y * 0.78;
        vec4 texFull = textureGrad(u_BlockTexArray, vec3(sampleUv, float(v_TexLayer)), dUdx * gradMult, dUdy * gradMult);
#if VOVKLOD_PASS_CUTOUT
        // Distance-compensated alpha-cutout keeps crisp grass blades & flower petals close up without thinning out at distance!
        float alphaRef = mix(0.42, 0.16, smoothstep(48.0, 420.0, eyeDist));
        if (texFull.a < alphaRef) {
            discard;
        }
#endif
        float blendOut = smoothstep(1400.0, 1800.0, eyeDist);

        // Multi-scale Voxy-grade macro texture detail on coarse voxels (stride >= 2):
        // When 1-block UV compresses past mip-3 toward a flat 1x1 color, blend in the same authentic block texture
        // at voxel-appropriate scale (1/2x or 1/4x) so far mountains, blackstone & terracotta keep crisp rock grain!
#if !VOVKLOD_PASS_CUTOUT
        if (v_VoxelScale > 1.5 && v_TexLayer > 0 && blendOut < 0.99) {
            float uvFootprint = max(max(abs(dUdx.x) + abs(dUdy.x), abs(dUdx.y) + abs(dUdy.y)), 0.0);
            float macroBlend = smoothstep(0.26, 0.85, uvFootprint) * (1.0 - blendOut) * 0.74;
            if (macroBlend > 0.01) {
                float invMacro = 1.0 / min(v_VoxelScale, 4.0);
                vec4 texMacro = textureGrad(
                        u_BlockTexArray,
                        vec3(v_FaceUv * invMacro, float(v_TexLayer)),
                        dUdx * (invMacro * gradMult),
                        dUdy * (invMacro * gradMult));
                texFull = mix(texFull, texMacro, macroBlend);
            }
        }
#endif

        vec4 texSample = (blendOut > 0.001 || detailScale < 1.0)
                ? mix(v_TexAvg, texFull, min(detailScale, 1.0) * (1.0 - blendOut))
                : texFull;

        vec3 albedo;
        if (v_OpaqueFlags.x > 0.5 && v_TexLayer > 0) {
            // On coarse distant slopes (stride >= 2), lift grass-side overlay coverage so green hills stay lush
            // like Voxy instead of exposing 4m/8m brown dirt staircases when grass_block_side averages to dirt!
            float grassMask = texSample.a;
            if (v_VoxelScale > 1.5) {
                float topFrac = 1.0 - fract(-v_FaceUv.y / v_VoxelScale);
                float coarseTopBand = smoothstep(0.32, 0.72, topFrac);
                float distGrassLift = clamp((v_VoxelScale - 1.0) * 0.16 + smoothstep(240.0, 680.0, eyeDist) * 0.28, 0.0, 0.62);
                grassMask = max(grassMask, max(coarseTopBand * 0.88, distGrassLift));
            }
            albedo = texSample.rgb * mix(vec3(1.0), v_Color, grassMask);
        } else {
            albedo = texSample.rgb * v_Color;
        }

        // Screen-space micro-relief + per-block voxel variation across active LoD range (220..760m, with 28m dFdx margin)
        if (eyeDist < 788.0) {
            float blockFade = 1.0 - smoothstep(220.0, 760.0, eyeDist);
            float texLum = dot(texFull.rgb, vec3(0.299, 0.587, 0.114));
            float microBevel = clamp((dFdx(texLum) - dFdy(texLum)) * 0.42, -0.075, 0.075);
            albedo *= 1.0 + microBevel * v_SunCatch * blockFade * max(sharpMag, 0.40);

            vec3 samplePos;
            if (v_AxisGroup == 0) {
                samplePos = vec3(v_FaceUv.x, v_PlaneCoord, v_FaceUv.y);
            } else if (v_AxisGroup == 1) {
                samplePos = vec3(v_FaceUv.x, -v_FaceUv.y, v_PlaneCoord);
            } else {
                samplePos = vec3(v_PlaneCoord, -v_FaceUv.y, v_FaceUv.x);
            }
            float blockNoise = hash31(floor(samplePos));
            albedo *= 1.0 + (blockNoise - 0.5) * (v_OpaqueFlags.y * 1.15) * blockFade;
        } else {
            // Crisp voxel-aligned rock/foliage grain so distant greedy quads never collapse into flat plastic sheets
            float midGrainFade = (1.0 - smoothstep(788.0, 1750.0, eyeDist)) * min(detailScale, 1.0);
            float grainScale = 1.0 / max(1.0, min(v_VoxelScale, 2.0));
            float midGrain = hash21(floor(v_FaceUv * grainScale));
            albedo *= 1.0 + (midGrain - 0.5) * (v_OpaqueFlags.y * 1.25 * midGrainFade);
        }

        // Translucent sunlit leaf-canopy backlighting for foliage blocks (native Fancy-forest feel!)
        if (v_OpaqueFlags.z > 0.5) {
            float b = max(dot(v_RelPos * invDist, u_SunDir), 0.0);
            float backSun = b * b * b;
            float canopyGlow = backSun * v_SunCatch * 0.14 * (1.0 - smoothstep(180.0, 560.0, eyeDist));
            albedo *= 1.0 + vec3(1.15, 1.08, 0.72) * canopyGlow;
        }

#if VOVKLOD_IRIS
        vec3 shadowAmbient = mix(vec3(0.84, 0.89, 0.98), clamp(irisSkySmooth * 0.65 + vec3(0.38), 0.45, 1.05), 0.30);
        vec3 shaderLight = mix(shadowAmbient * 0.86, u_IrisSunColor, v_DirectSunFactor);
        lit = albedo * v_ShadeAo * shaderLight * v_QuadLight;
        lit = mix(lit, acesToneMap(lit * 1.12), 0.38);
#else
        lit = albedo * v_ShadeAo * v_QuadLight;
#endif
    } else {
#if VOVKLOD_PASS_CUTOUT
        discard;
#endif
        // Ultra-fast extreme-horizon path past 1800m: zero block texture fetches + voxel-aligned rock/foliage grain
        float farFade = (1.0 - smoothstep(1800.0, 3600.0, eyeDist)) * min(detailScale, 1.0);
        float farGrain = 1.0 + (hash21(floor(v_FaceUv * 0.25)) - 0.5) * (v_OpaqueFlags.y * 1.35 * farFade);
#if VOVKLOD_IRIS
        vec3 shadowAmbient = mix(vec3(0.84, 0.89, 0.98), clamp(irisSkySmooth * 0.65 + vec3(0.38), 0.45, 1.05), 0.30);
        vec3 shaderLight = mix(shadowAmbient * 0.86, u_IrisSunColor, v_DirectSunFactor);
        lit = (v_FarBase * farGrain) * v_ShadeAo * shaderLight;
        lit = mix(lit, acesToneMap(lit * 1.12), 0.38);
#else
        lit = (v_FarBase * farGrain) * v_ShadeAo;
#endif
    }

    // Subtle cool desaturation in heavy rain/thunderstorms
    float stormDesat = u_RenderParams.z;
    if (stormDesat > 0.005) {
        float lum = dot(lit, vec3(0.299, 0.587, 0.114));
        lit = mix(lit, vec3(lum) * vec3(0.94, 0.97, 1.03), stormDesat);
    }
#endif

    if (u_DebugOverlay == 1) {
        vec3 overlayTint = v_DebugMasked > 0.25 ? vec3(0.2, 0.85, 0.35) : vec3(0.95, 0.55, 0.15);
        lit = mix(lit, overlayTint, 0.35);
    }

    // Gentle configurable horizon fade + weather storm mist + warm night glow punch-through for distant village lights
#if VOVKLOD_IRIS
    float aerial = smoothstep(u_FogParams.z, u_FogParams.w, eyeDist) * (0.26 * u_FogColor.a);
#else
    float aerial = smoothstep(u_FogParams.z, u_FogParams.w, eyeDist) * (0.16 * u_FogColor.a);
#endif
    float fogFactor = clamp((eyeDist - u_FogParams.x) * u_FogParams.y, 0.0, 1.0) * u_FogColor.a;
    float weatherMist = u_RenderParams.w * smoothstep(140.0, 900.0, eyeDist);
    float combinedFog = clamp(max(max(aerial, fogFactor), weatherMist), 0.0, 1.0);
    float effectiveFog = combinedFog * (1.0 - nightGlow * 0.62);

#if VOVKLOD_IRIS
    // Lazy mip-0 sky fetch ONLY at far horizon (effectiveFog > 0.40) -> eliminates ~80% of full-res framebuffer reads!
    vec3 fogTarget = irisSkySmooth;
    if (effectiveFog > 0.40) {
        vec3 irisSkyExact = textureLod(u_IrisSkyTex, screenUv, 0.0).rgb;
        fogTarget = mix(irisSkySmooth, irisSkyExact, smoothstep(0.40, 0.95, effectiveFog));
    }
#else
    vec3 fogTarget = u_FogColor.rgb;
#endif

    vec3 finalRgb = mix(lit, fogTarget, effectiveFog);
    // Warm golden emissive bloom on distant torches, lanterns, and village lights at night
    if (nightGlow > 0.001) {
#if VOVKLOD_IRIS
        finalRgb += vec3(0.525, 0.30, 0.0875) * nightGlow * (1.0 - combinedFog * 0.45);
#else
        finalRgb += vec3(0.42, 0.24, 0.07) * nightGlow * (1.0 - combinedFog * 0.45);
#endif
    }

#if VOVKLOD_PASS_WATER
    fragColor = vec4(finalRgb, mix(outAlpha, 1.0, effectiveFog));
#else
    fragColor = vec4(finalRgb, 1.0);
#endif
}
