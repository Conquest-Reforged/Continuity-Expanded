package me.pepperbell.continuity.client.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import me.pepperbell.continuity.api.client.QuadProcessor;
import me.pepperbell.continuity.client.model.CtmBakedModel;
import me.pepperbell.continuity.client.model.ModelObjectsContainer;
import me.pepperbell.continuity.client.model.QuadProcessors;
import me.pepperbell.continuity.client.processor.simple.SimpleQuadProcessor;
import me.pepperbell.continuity.client.util.TextureUtil;
import me.pepperbell.continuity.impl.client.ProcessingContextImpl;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadView;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.fluid.FluidState;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.BlockRenderView;
import net.minecraft.world.BlockView;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.ColorResolver;
import net.minecraft.world.chunk.light.LightingProvider;

/**
 * Makes connect=layer possible: finds the tile that a neighbor got from the passes before the current one. The tile of
 * a neighbor can itself depend on the tiles of its neighbors, but only on those of still earlier passes, so this always
 * comes to an end, at most one block further away per pass.
 *
 * <p>There is one instance per thread.
 */
public class LayerTiles {
	/** How far away a block can change a tile: one block per pass. */
	private static final int REACH = CtmBakedModel.LAYER_PASSES;
	/** Blocks for which connect=layer has been evaluated. A change next to one of them can be visible REACH blocks away. */
	private static final Set<Block> LAYERED_BLOCKS = ConcurrentHashMap.newKeySet();

	private final List<Scratch> scratches = new ArrayList<>(REACH);
	/** For each number of passes, the tiles of the blocks around the current quad. */
	@SuppressWarnings("unchecked")
	private final Long2ReferenceOpenHashMap<Sprite>[] found = new Long2ReferenceOpenHashMap[REACH];
	private boolean anyFound;
	private final WideView wideView = new WideView();
	private int depth;

	@Nullable
	private QuadView quad;
	private Sprite baseSprite;
	private BlockPos origin;
	private int pass;

	/** The quad must not have been changed by any pass yet. */
	public void beginQuad(QuadView quad, Sprite baseSprite, BlockPos origin) {
		this.quad = quad;
		this.baseSprite = baseSprite;
		this.origin = origin;
		if (anyFound) {
			for (Long2ReferenceOpenHashMap<Sprite> map : found) {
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
		wideView.blockView = null;
	}

	/** Whether the block at otherPos is the same block, and showed the same tile on this face when this pass began. */
	public static boolean isSameTile(BlockRenderView blockView, BlockState appearanceState, BlockPos otherPos, BlockState otherAppearanceState, BlockState otherState, Sprite tile) {
		Block block = appearanceState.getBlock();
		LAYERED_BLOCKS.add(block);
		if (block != otherAppearanceState.getBlock()) {
			return false;
		}
		LayerTiles tiles = ModelObjectsContainer.get().layerTiles;
		// Without a quad there are no passes either
		return tiles.quad == null || tiles.getTile(blockView, otherPos.toImmutable(), otherState) == tile;
	}

	private Sprite getTile(BlockRenderView blockView, BlockPos pos, BlockState state) {
		Long2ReferenceOpenHashMap<Sprite> known = found[pass];
		if (known == null) {
			known = found[pass] = new Long2ReferenceOpenHashMap<>();
		}
		Sprite knownTile = known.get(pos.asLong());
		if (knownTile != null) {
			return knownTile;
		}

		if (scratches.size() == depth) {
			scratches.add(new Scratch());
		}
		Scratch scratch = scratches.get(depth);
		blockView = wideView.of(blockView);
		BlockState appearanceState = state.getAppearance(blockView, pos, Direction.DOWN, state, pos);
		// As in CtmBakedModel#emitBlockQuads
		scratch.random.setSeed(state.getRenderingSeed(pos));
		scratch.seed = scratch.random.nextLong();
		Sprite tile = baseSprite;

		int endPass = pass;
		depth++;
		try {
			for (pass = 0; pass < endPass; pass++) {
				Sprite newTile = applyPass(blockView, appearanceState, state, pos, tile, scratch);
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
	private Sprite applyPass(BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Sprite tile, Scratch scratch) {
		QuadProcessors.Slice slice = QuadProcessors.getCache(appearanceState).apply(tile);
		for (QuadProcessor processor : slice.forPass(pass)) {
			// Overlays never change the tile. Other methods that cut quads up (ctm_compact) or are not simple replacements
			// (top) are not supported as an earlier layer.
			if (!(processor instanceof SimpleQuadProcessor simple) || !simple.replacesSprite()) {
				continue;
			}
			if (!simple.processingPredicate().shouldProcessQuad(quad, tile, blockView, appearanceState, state, pos, scratch.context)) {
				continue;
			}
			Sprite newTile = simple.spriteProvider().getSprite(quad, tile, blockView, appearanceState, state, pos, scratch, scratch.context);
			if (newTile == null) {
				return null;
			}
			if (!TextureUtil.isMissingSprite(newTile)) {
				return newTile;
			}
		}
		return null;
	}

	/**
	 * The renderer rebuilds the sections within one block of a changed block. With connect=layer, tiles further away can
	 * change too.
	 */
	public static void onBlockChanged(WorldRenderer renderer, BlockView blockView, BlockPos pos, BlockState oldState, BlockState newState) {
		if (LAYERED_BLOCKS.isEmpty() || oldState == newState || !isNearLayeredBlock(blockView, pos, oldState)) {
			return;
		}
		int minX = ChunkSectionPos.getSectionCoord(pos.getX() - REACH);
		int minY = ChunkSectionPos.getSectionCoord(pos.getY() - REACH);
		int minZ = ChunkSectionPos.getSectionCoord(pos.getZ() - REACH);
		int maxX = ChunkSectionPos.getSectionCoord(pos.getX() + REACH);
		int maxY = ChunkSectionPos.getSectionCoord(pos.getY() + REACH);
		int maxZ = ChunkSectionPos.getSectionCoord(pos.getZ() + REACH);
		for (int z = minZ; z <= maxZ; z++) {
			for (int x = minX; x <= maxX; x++) {
				for (int y = minY; y <= maxY; y++) {
					renderer.scheduleBlockRender(x, y, z);
				}
			}
		}
	}

	private static boolean isNearLayeredBlock(BlockView blockView, BlockPos pos, BlockState oldState) {
		if (LAYERED_BLOCKS.contains(oldState.getBlock())) {
			return true;
		}
		// The block can also be one that a layered block connects to by tag.
		for (BlockPos near : BlockPos.iterate(pos.add(-1, -1, -1), pos.add(1, 1, 1))) {
			if (LAYERED_BLOCKS.contains(blockView.getBlockState(near).getBlock())) {
				return true;
			}
		}
		return false;
	}

	public static void clearLayeredBlocks() {
		LAYERED_BLOCKS.clear();
	}

	/** Per neighbor, since the position and the caches in the context belong to one block. */
	private static class Scratch implements Supplier<Random> {
		final ProcessingContextImpl context = new ProcessingContextImpl();
		final Random random = Random.createLocal();
		long seed;

		@Override
		public Random get() {
			random.setSeed(seed);
			return random;
		}
	}

	/**
	 * Sodium and Embeddium copy only two blocks around the section they build and return air for everything beyond, which is too
	 * little for a third layer. Those blocks are read from the world itself. This is safe off the main thread, as block
	 * storage is replaced as a whole when it is resized; a change made meanwhile rebuilds the section again.
	 */
	private class WideView implements BlockRenderView {
		private static final Set<String> SLICES = Set.of(
				"net.caffeinemc.mods.sodium.client.world.LevelSlice", // Sodium 0.6
				"me.jellysquid.mods.sodium.client.world.WorldSlice", // Sodium 0.5 and Embeddium 0.3
				"org.embeddedt.embeddium.impl.world.WorldSlice"); // Embeddium 1.0
		private static final int SLICE_RADIUS = 2;
		private static final ClassValue<Boolean> IS_SLICE = new ClassValue<>() {
			@Override
			protected Boolean computeValue(Class<?> type) {
				return SLICES.contains(type.getName());
			}
		};

		private BlockRenderView blockView;

		BlockRenderView of(BlockRenderView blockView) {
			if (blockView == this || !IS_SLICE.get(blockView.getClass())) {
				return blockView;
			}
			this.blockView = blockView;
			return this;
		}

		private static boolean isBeyond(int coord, int originCoord) {
			int local = coord - ChunkSectionPos.getBlockCoord(ChunkSectionPos.getSectionCoord(originCoord));
			return local < -SLICE_RADIUS || local > 15 + SLICE_RADIUS;
		}

		@Nullable
		private ClientWorld worldFor(BlockPos pos) {
			if (isBeyond(pos.getX(), origin.getX()) || isBeyond(pos.getY(), origin.getY()) || isBeyond(pos.getZ(), origin.getZ())) {
				return MinecraftClient.getInstance().world;
			}
			return null;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			ClientWorld world = worldFor(pos);
			return world != null ? world.getBlockState(pos) : blockView.getBlockState(pos);
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return getBlockState(pos).getFluidState();
		}

		@Override
		@Nullable
		public BlockEntity getBlockEntity(BlockPos pos) {
			return blockView.getBlockEntity(pos);
		}

		@Override
		public float getBrightness(Direction direction, boolean shaded) {
			return blockView.getBrightness(direction, shaded);
		}

		@Override
		public int getColor(BlockPos pos, ColorResolver resolver) {
			return blockView.getColor(pos, resolver);
		}

		@Override
		public LightingProvider getLightingProvider() {
			return blockView.getLightingProvider();
		}

		@Override
		public int getHeight() {
			return blockView.getHeight();
		}

		@Override
		public int getBottomY() {
			return blockView.getBottomY();
		}

		@Override
		@Nullable
		public Object getBlockEntityRenderData(BlockPos pos) {
			return blockView.getBlockEntityRenderData(pos);
		}

		@Override
		public boolean hasBiomes() {
			return blockView.hasBiomes();
		}

		@Override
		public RegistryEntry<Biome> getBiomeFabric(BlockPos pos) {
			return blockView.getBiomeFabric(pos);
		}
	}
}
