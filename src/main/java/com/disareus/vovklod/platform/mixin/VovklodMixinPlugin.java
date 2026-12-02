package com.disareus.vovklod.platform.mixin;

import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Conditionally enables optional Iris compatibility mixins only when Iris is actually present in the modpack,
 * keeping VovKLod 100% free of hard Iris dependencies.
 */
public final class VovklodMixinPlugin implements IMixinConfigPlugin {
    private boolean irisPresent;

    @Override
    public void onLoad(String mixinPackage) {
        try {
            this.irisPresent = FMLLoader.getLoadingModList() != null
                    && FMLLoader.getLoadingModList().getModFileById("iris") != null;
        } catch (Throwable ignored) {
            this.irisPresent = false;
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName != null && mixinClassName.endsWith(".MixinIrisCameraUniforms")) {
            return irisPresent;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
