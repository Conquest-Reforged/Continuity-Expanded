package me.pepperbell.continuity.client.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.pepperbell.continuity.client.processor.LayerTiles;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.BlockView;

@Mixin(WorldRenderer.class)
abstract class WorldRendererMixin {
	@Inject(method = "updateBlock(Lnet/minecraft/world/BlockView;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;Lnet/minecraft/block/BlockState;I)V", at = @At("RETURN"))
	private void continuity$onReturnUpdateBlock(BlockView world, BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
		LayerTiles.onBlockChanged((WorldRenderer) (Object) this, world, pos, oldState, newState);
	}

	// Called for changes that are not sent as an update too
	@Inject(method = "scheduleBlockRerenderIfNeeded(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;Lnet/minecraft/block/BlockState;)V", at = @At("RETURN"))
	private void continuity$onReturnScheduleBlockRerenderIfNeeded(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
		BlockView world = MinecraftClient.getInstance().world;
		if (world != null) {
			LayerTiles.onBlockChanged((WorldRenderer) (Object) this, world, pos, oldState, newState);
		}
	}
}
