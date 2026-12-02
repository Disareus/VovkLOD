package com.disareus.vovklod.platform.mixin;

import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@code sectionPos} from {@link ClientboundSectionBlocksUpdatePacket} for multi-block chunk edit notifications.
 */
@Mixin(ClientboundSectionBlocksUpdatePacket.class)
public interface AccessorSectionBlocksUpdatePacket {
    @Accessor("sectionPos")
    SectionPos vovklod$getSectionPos();
}
