package me.pepperbell.continuity.client.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.pepperbell.continuity.client.processor.LayerTiles;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;

@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
	@Inject(method = "blockChanged(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;I)V", at = @At("RETURN"))
	private void continuity$onReturnBlockChanged(BlockGetter level, BlockPos pos, BlockState oldState, BlockState newState, int updateFlags, CallbackInfo ci) {
		LayerTiles.onBlockChanged((LevelRenderer) (Object) this, level, pos, oldState, newState);
	}

	// Called for changes that are not sent as an update too
	@Inject(method = "setBlockDirty(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;)V", at = @At("RETURN"))
	private void continuity$onReturnSetBlockDirty(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
		BlockGetter level = Minecraft.getInstance().level;
		if (level != null) {
			LayerTiles.onBlockChanged((LevelRenderer) (Object) this, level, pos, oldState, newState);
		}
	}
}
