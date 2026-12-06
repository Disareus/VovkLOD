package com.disareus.vovklod.platform.mixin;

import com.disareus.vovklod.platform.OverworldLodSession;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks edited chunks dirty in {@link OverworldLodSession} when block updates arrive on the client in the Overworld.
 */
@Mixin(ClientPacketListener.class)
public class MixinClientPacketListener {

    @Shadow
    private ClientLevel level;

    @Inject(method = "handleBlockUpdate", at = @At("TAIL"))
    private void vovklod$onBlockUpdate(ClientboundBlockUpdatePacket packet, CallbackInfo ci) {
        OverworldLodSession session = OverworldLodSession.active();
        if (packet == null || this.level == null || session == null || !this.level.dimension().equals(session.dimension())) {
            return;
        }
        BlockPos pos = packet.getPos();
        if (pos != null) {
            OverworldLodSession.onClientBlockUpdated(pos.getX() >> 4, pos.getZ() >> 4);
        }
    }

    @Inject(method = "handleChunkBlocksUpdate", at = @At("TAIL"))
    private void vovklod$onChunkBlocksUpdate(ClientboundSectionBlocksUpdatePacket packet, CallbackInfo ci) {
        OverworldLodSession session = OverworldLodSession.active();
        if (packet == null || this.level == null || session == null || !this.level.dimension().equals(session.dimension())) {
            return;
        }
        SectionPos pos = ((AccessorSectionBlocksUpdatePacket) packet).vovklod$getSectionPos();
        if (pos != null) {
            OverworldLodSession.onClientBlockUpdated(pos.x(), pos.z());
        }
    }
}
