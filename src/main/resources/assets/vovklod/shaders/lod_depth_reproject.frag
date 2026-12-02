#version 330 core

uniform sampler2D u_VanillaDepthTex;
uniform vec3 u_VanillaLinParams; // x = vNear * vFar, y = vFar, z = vFar - vNear
uniform vec4 u_LodProjParams;    // x = lNear, y = lFar, z = lFar / (lFar - lNear), w = (lNear * lFar) / (lFar - lNear)

void main() {
    float vanillaDepth = texelFetch(u_VanillaDepthTex, ivec2(gl_FragCoord.xy), 0).r;
    if (vanillaDepth >= 0.999999) {
        gl_FragDepth = 1.0;
        return;
    }
    float vanillaEyeZ = u_VanillaLinParams.x / max(0.00005, u_VanillaLinParams.y - vanillaDepth * u_VanillaLinParams.z);
    // Conservative bias absorbs 24-bit depth quantization so LOD never Z-fights with live Sodium terrain
    float depthBias = 0.40 + (vanillaEyeZ * vanillaEyeZ) * 0.000022;
    float biasedEyeZ = clamp(vanillaEyeZ - depthBias, u_LodProjParams.x, u_LodProjParams.y);
    gl_FragDepth = clamp(u_LodProjParams.z - u_LodProjParams.w / biasedEyeZ, 0.0, 0.999999);
}
