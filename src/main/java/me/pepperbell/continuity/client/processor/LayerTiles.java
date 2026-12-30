package me.pepperbell.continuity.client.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jetbrains.annotations.Nullable;

import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import me.pepperbell.continuity.api.client.QuadProcessor;
import me.pepperbell.continuity.client.model.CtmBlockStateModel;
import me.pepperbell.continuity.client.model.ModelObjectsContainer;
import me.pepperbell.continuity.client.model.QuadProcessors;
import me.pepperbell.continuity.client.processor.simple.SimpleQuadProcessor;
import me.pepperbell.continuity.client.util.RenderUtil;
import me.pepperbell.continuity.impl.client.ProcessingContextImpl;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * Makes connect=layer possible: finds the tile that a neighbor got from the passes before the current one. The tile of
 * a neighbor can itself depend on the tiles of its neighbors, but only on those of still earlier passes, so this always
 * comes to an end, at most one block further away per pass.
 *
 * <p>There is one instance per thread.
 */
public class LayerTiles {
	/** How far away a block can change a tile: one block per pass. */
	private static final int REACH = CtmBlockStateModel.LAYER_PASSES;
	/** Blocks for which connect=layer has been evaluated. A change next to one of them can be visible REACH blocks away. */
	private static final Set<Block> LAYERED_BLOCKS = ConcurrentHashMap.newKeySet();

	private final List<Scratch> scratches = new ArrayList<>(REACH);
	/** For each number of passes, the tiles of the blocks around the current quad. */
	@SuppressWarnings("unchecked")
	private final Long2ReferenceOpenHashMap<TextureAtlasSprite>[] found = new Long2ReferenceOpenHashMap[REACH];
	private boolean anyFound;
	private final WideView wideView = new WideView();
	private int depth;

	@Nullable
	private QuadView quad;
	private TextureAtlasSprite baseSprite;
	private BlockPos origin;
	private int pass;

	/** The quad must not have been changed by any pass yet. */
	public void beginQuad(QuadView quad, TextureAtlasSprite baseSprite, BlockPos origin) {
		this.quad = quad;
		this.baseSprite = baseSprite;
		this.origin = origin;
		if (anyFound) {
			for (Long2ReferenceOpenHashMap<TextureAtlasSprite> map : found) {
				if (map != null) {
					map.clear();
				}
			}
			anyFound = false;
		}
	}

	public void beginPass(int pass) {
		this.pass = pass;
	}

	public void end() {
		quad = null;
		baseSprite = null;
		origin = null;
		wideView.level = null;
	}

	/** Whether the block at otherPos is the same block, and showed the same tile on this face when this pass began. */
	public static boolean isSameTile(BlockAndTintGetter level, BlockState appearanceState, BlockPos otherPos, BlockState otherAppearanceState, BlockState otherState, TextureAtlasSprite tile) {
		Block block = appearanceState.getBlock();
		LAYERED_BLOCKS.add(block);
		if (block != otherAppearanceState.getBlock()) {
			return false;
		}
		LayerTiles tiles = ModelObjectsContainer.get().layerTiles;
		// Without a quad there are no passes either
		return tiles.quad == null || tiles.getTile(level, otherPos.immutable(), otherState) == tile;
	}

	private TextureAtlasSprite getTile(BlockAndTintGetter level, BlockPos pos, BlockState state) {
		Long2ReferenceOpenHashMap<TextureAtlasSprite> known = found[pass];
		if (known == null) {
			known = found[pass] = new Long2ReferenceOpenHashMap<>();
		}
		TextureAtlasSprite knownTile = known.get(pos.asLong());
		if (knownTile != null) {
			return knownTile;
		}

		if (scratches.size() == depth) {
			scratches.add(new Scratch());
		}
		Scratch scratch = scratches.get(depth);
		level = wideView.of(level);
		BlockState appearanceState = state.getAppearance(level, pos, Direction.DOWN, state, pos);
		long seed = state.getSeed(pos);
		TextureAtlasSprite tile = baseSprite;

		int endPass = pass;
		depth++;
		try {
			for (pass = 0; pass < endPass; pass++) {
				TextureAtlasSprite newTile = applyPass(level, pos, appearanceState, state, seed, tile, scratch);
				if (newTile == null) {
					break;
				}
				tile = newTile;
			}
		} finally {
			depth--;
			pass = endPass;
			scratch.context.reset();
		}
		known.put(pos.asLong(), tile);
		anyFound = true;
		return tile;
	}

	/** Same choice as CtmQuadTransform#transformOnce, without touching the quad. Returns null if nothing changes anymore. */
	@Nullable
	private TextureAtlasSprite applyPass(BlockAndTintGetter level, BlockPos pos, BlockState appearanceState, BlockState state, long seed, TextureAtlasSprite tile, Scratch scratch) {
		QuadProcessors.Slice slice = QuadProcessors.getCache(appearanceState).apply(tile);
		for (QuadProcessor processor : slice.forPass(pass)) {
			// Overlays never change the tile. Other methods that cut quads up (ctm_compact) or are not simple replacements
			// (top) are not supported as an earlier layer.
			if (!(processor instanceof SimpleQuadProcessor simple) || !simple.replacesSprite()) {
				continue;
			}
			if (!simple.processingPredicate().shouldProcessQuad(quad, tile, level, pos, appearanceState, state, scratch.context)) {
				continue;
			}
			scratch.random.setSeed(seed);
			TextureAtlasSprite newTile = simple.spriteProvider().getSprite(quad, tile, level, pos, appearanceState, state, scratch.random, scratch.context);
			if (newTile == null) {
				return null;
			}
			if (!RenderUtil.isMissingSprite(newTile)) {
				return newTile;
			}
		}
		return null;
	}

	/**
	 * The renderer rebuilds the sections within one block of a changed block. With connect=layer, tiles further away can
	 * change too.
	 */
	public static void onBlockChanged(LevelRenderer renderer, BlockGetter level, BlockPos pos, BlockState oldState, BlockState newState) {
		if (LAYERED_BLOCKS.isEmpty() || oldState == newState || !isNearLayeredBlock(level, pos, oldState)) {
			return;
		}
		renderer.setSectionRangeDirty(
				SectionPos.blockToSectionCoord(pos.getX() - REACH), SectionPos.blockToSectionCoord(pos.getY() - REACH), SectionPos.blockToSectionCoord(pos.getZ() - REACH),
				SectionPos.blockToSectionCoord(pos.getX() + REACH), SectionPos.blockToSectionCoord(pos.getY() + REACH), SectionPos.blockToSectionCoord(pos.getZ() + REACH));
	}

	private static boolean isNearLayeredBlock(BlockGetter level, BlockPos pos, BlockState oldState) {
		if (LAYERED_BLOCKS.contains(oldState.getBlock())) {
			return true;
		}
		// The block can also be one that a layered block connects to by tag.
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			if (LAYERED_BLOCKS.contains(level.getBlockState(near).getBlock())) {
				return true;
			}
		}
		return false;
	}

	public static void clearLayeredBlocks() {
		LAYERED_BLOCKS.clear();
	}

	/** Per neighbor, since the position and the caches in the context belong to one block. */
	private static class Scratch {
		final ProcessingContextImpl context = new ProcessingContextImpl();
		final RandomSource random = RandomSource.createThreadLocalInstance();
	}

	/**
	 * Sodium copies only two blocks around the section it builds and returns air for everything beyond, which is too
	 * little for a third layer. Those blocks are read from the world itself. This is safe off the main thread, as block
	 * storage is replaced as a whole when it is resized; a change made meanwhile rebuilds the section again.
	 */
	private class WideView implements BlockAndTintGetter {
		private static final String SODIUM_LEVEL_SLICE = "net.caffeinemc.mods.sodium.client.world.LevelSlice";
		private static final int SODIUM_RADIUS = 2;
		private static final ClassValue<Boolean> IS_SODIUM_LEVEL_SLICE = new ClassValue<>() {
			@Override
			protected Boolean computeValue(Class<?> type) {
				return type.getName().equals(SODIUM_LEVEL_SLICE);
			}
		};

		private BlockAndTintGetter level;

		BlockAndTintGetter of(BlockAndTintGetter level) {
			if (level == this || !IS_SODIUM_LEVEL_SLICE.get(level.getClass())) {
				return level;
			}
			this.level = level;
			return this;
		}

		private static boolean isBeyond(int coord, int originCoord) {
			int local = coord - SectionPos.sectionToBlockCoord(SectionPos.blockToSectionCoord(originCoord));
			return local < -SODIUM_RADIUS || local > 15 + SODIUM_RADIUS;
		}

		@Nullable
		private ClientLevel worldFor(BlockPos pos) {
			if (isBeyond(pos.getX(), origin.getX()) || isBeyond(pos.getY(), origin.getY()) || isBeyond(pos.getZ(), origin.getZ())) {
				return Minecraft.getInstance().level;
			}
			return null;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			ClientLevel world = worldFor(pos);
			return world != null ? world.getBlockState(pos) : level.getBlockState(pos);
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return getBlockState(pos).getFluidState();
		}

		@Override
		@Nullable
		public BlockEntity getBlockEntity(BlockPos pos) {
			return level.getBlockEntity(pos);
		}

		@Override
		public CardinalLighting cardinalLighting() {
			return level.cardinalLighting();
		}

		@Override
		public int getBlockTint(BlockPos pos, ColorResolver resolver) {
			return level.getBlockTint(pos, resolver);
		}

		@Override
		public LevelLightEngine getLightEngine() {
			return level.getLightEngine();
		}

		@Override
		public int getHeight() {
			return level.getHeight();
		}

		@Override
		public int getMinY() {
			return level.getMinY();
		}

		@Override
		@Nullable
		public Object getBlockEntityRenderData(BlockPos pos) {
			return level.getBlockEntityRenderData(pos);
		}

		@Override
		public boolean hasBiomes() {
			return level.hasBiomes();
		}

		@Override
		public Holder<Biome> getBiomeFabric(BlockPos pos) {
			return level.getBiomeFabric(pos);
		}
	}
}
