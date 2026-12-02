package com.disareus.vovklod.platform.mixin;

import com.disareus.vovklod.platform.sodium.ChunkRenderReadinessBridge;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks Sodium 0.6.x–0.8.x {@link RenderSectionManager} to mark uploaded sections (including empty sections) ready
 * and clear readiness on chunk unloads or renderer resets.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public class MixinRenderSectionManager {

    @Inject(
            method = "updateSectionInfo(Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;Lnet/caffeinemc/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)Z",
            at = @At("TAIL"))
    private void vovklod$onUpdateSectionInfo(
            RenderSection render,
            BuiltSectionInfo info,
            CallbackInfoReturnable<Boolean> cir) {
        if (render != null && info != null && info != BuiltSectionInfo.EMPTY && info.flags != 0) {
            ChunkRenderReadinessBridge.onSectionCommitted(
                    render.getChunkX(),
                    render.getChunkY(),
                    render.getChunkZ());
        }
    }

    @Inject(method = "onChunkRemoved(II)V", at = @At("TAIL"))
    private void vovklod$onChunkRemoved(int x, int z, CallbackInfo ci) {
        ChunkRenderReadinessBridge.onChunkUnloaded(x, z);
    }

    @Inject(method = "destroy()V", at = @At("HEAD"))
    private void vovklod$onDestroy(CallbackInfo ci) {
        ChunkRenderReadinessBridge.onRendererReset();
    }
}
