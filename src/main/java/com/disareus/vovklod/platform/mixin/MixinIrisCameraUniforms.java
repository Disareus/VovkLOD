package com.disareus.vovklod.platform.mixin;

import com.disareus.vovklod.platform.OverworldLodSession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Optional Iris compatibility mixin (loaded only when Iris is present via {@link VovklodMixinPlugin}).
 * Extends Iris's {@code uniform float far} (chunk-border fog distance) out to VovKLod's LOD render distance when
 * {@code Hide Border Fog} is enabled, eliminating shaderpack chunk-border fog rings at the handoff to LOD terrain.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.CameraUniforms", remap = false)
public abstract class MixinIrisCameraUniforms {

    @Inject(method = "getRenderDistanceInBlocks()I", at = @At("RETURN"), cancellable = true, require = 0)
    private static void vovklod$extendShaderFarForLods(CallbackInfoReturnable<Integer> cir) {
        int baseFar = cir.getReturnValueI();
        int extended = OverworldLodSession.effectiveIrisShaderFarBlocks(baseFar);
        if (extended > baseFar) {
            cir.setReturnValue(extended);
        }
    }
}
