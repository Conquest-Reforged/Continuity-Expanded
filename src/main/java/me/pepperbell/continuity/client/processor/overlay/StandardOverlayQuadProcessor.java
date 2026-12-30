package me.pepperbell.continuity.client.processor.overlay;

import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import me.pepperbell.continuity.api.client.OverlaySourceTag;
import me.pepperbell.continuity.api.client.ProcessingDataProvider;
import me.pepperbell.continuity.api.client.QuadProcessor;
import me.pepperbell.continuity.client.processor.AbstractQuadProcessor;
import me.pepperbell.continuity.client.processor.AbstractQuadProcessorFactory;
import me.pepperbell.continuity.client.processor.ConnectionPredicate;
import me.pepperbell.continuity.client.processor.DirectionMaps;
import me.pepperbell.continuity.client.processor.ProcessingDataKeys;
import me.pepperbell.continuity.client.processor.ProcessingPredicate;
import me.pepperbell.continuity.client.properties.overlay.OverlayPropertiesSection;
import me.pepperbell.continuity.client.properties.overlay.StandardOverlayCtmProperties;
import me.pepperbell.continuity.client.util.QuadUtil;
import me.pepperbell.continuity.client.util.RenderUtil;
import me.pepperbell.continuity.client.util.SpriteCalculator;
import me.pepperbell.continuity.client.util.TextureUtil;
import net.fabricmc.fabric.api.renderer.v1.material.BlendMode;
import net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial;
import net.fabricmc.fabric.api.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadView;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.texture.Sprite;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockRenderView;

public class StandardOverlayQuadProcessor extends AbstractQuadProcessor {
	@Nullable
	protected Set<Identifier> matchTilesSet;
	@Nullable
	protected Predicate<BlockState> matchBlocksPredicate;
	@Nullable
	protected Set<Identifier> connectTilesSet;
	@Nullable
	protected Predicate<BlockState> connectBlocksPredicate;
	protected ConnectionPredicate connectionPredicate;

	protected int tintIndex;
	@Nullable
	protected BlockState tintBlock;
	protected RenderMaterial material;
	/** Whether full blocks count as contact sources beside a face, like shapes (overlay property fullBlockContacts). */
	protected boolean fullBlockContacts;

	public StandardOverlayQuadProcessor(Sprite[] sprites, ProcessingPredicate processingPredicate, @Nullable Set<Identifier> matchTilesSet, @Nullable Predicate<BlockState> matchBlocksPredicate, @Nullable Set<Identifier> connectTilesSet, @Nullable Predicate<BlockState> connectBlocksPredicate, ConnectionPredicate connectionPredicate, int tintIndex, @Nullable BlockState tintBlock, BlendMode layer) {
		super(sprites, processingPredicate);
		this.matchTilesSet = matchTilesSet;
		this.matchBlocksPredicate = matchBlocksPredicate;
		this.connectTilesSet = connectTilesSet;
		this.connectBlocksPredicate = connectBlocksPredicate;
		this.connectionPredicate = connectionPredicate;

		this.tintIndex = tintIndex;
		this.tintBlock = tintBlock;
		material = RenderUtil.findOverlayMaterial(layer, this.tintBlock);

		// Turn all missing sprites into null, since it is more efficient to check for a null sprite than a missing
		// sprite. There is no functional difference between missing and null sprites for this processor.
		for (int i = 0; i < sprites.length; i++) {
			Sprite sprite = sprites[i];
			if (TextureUtil.isMissingSprite(sprite)) {
				sprites[i] = null;
			}
		}
	}

	@Override
	public ProcessingResult processQuadInner(MutableQuadView quad, Sprite sprite, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Supplier<Random> randomSupplier, int pass, ProcessingContext context) {
		Direction lightFace = quad.lightFace();
		SpriteCollector collector = getSprites(blockView, appearanceState, state, pos, lightFace, sprite, quad, DirectionMaps.getMap(lightFace)[0], context);
		if (collector != null) {
			int tintColor = RenderUtil.getTintColor(tintBlock, blockView, pos, tintIndex);
			for (int i = 0; i < collector.spriteAmount; i++) {
				QuadUtil.emitOverlayQuad(context.getExtraQuadEmitter(), quad, collector.sprites[i], tintColor, material, collector.sources[i]);
				context.markHasExtraQuads();
			}
			collector.clear();
		}
		if (ShapeContacts.mode != ShapeContacts.Mode.OFF && QuadUtil.isQuadOnBlockBoundary(quad)) {
			emitShapeContacts(quad, blockView, appearanceState, state, pos, lightFace, sprite, context);
		}
		return ProcessingResult.NEXT_PROCESSOR;
	}

	// Side tiles by DirectionMaps position (left, down, right, up).
	protected static final int[] SIDE_TILES = { 9, 1, 7, 15 };
	// Corner tiles between DirectionMaps positions k and k + 1: left+down, down+right, right+up, up+left.
	protected static final int[] CORNER_TILES = { 2, 0, 14, 16 };

	/**
	 * Overlays from shapes (vertical slabs and the like) that touch this face's plane without filling the block in front
	 * of it, which the standard 17-tile logic never sees:
	 * <ul>
	 *     <li>A shape in the block in front ({@code pos + lightFace}) covers part of this face. In {@link ShapeContacts.Mode#EDGE}
	 *     a side tile runs out from each edge of the part it covers, its edge moved onto the shape's edge; in
	 *     {@link ShapeContacts.Mode#WRAP} the rest of the face is filled with the shape's own texture (and the
	 *     neighbouring faces of this block take a side tile, in appliesOverlayAlongEdge).</li>
	 *     <li>With {@link ShapeContacts#ends}, a shape in front of an in-plane neighbour that is set against that
	 *     neighbour and reaches this face's edge spreads a side tile across the edge, only as wide as the shape, as
	 *     the slab's top end does onto the block above the one it is set against.</li>
	 * </ul>
	 * Full blocks only count for the second case, and only with the overlay property fullBlockContacts, so grass and
	 * ore overlays on and next to full blocks are unchanged.
	 */
	protected void emitShapeContacts(QuadView quad, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, ProcessingContext context) {
		BlockPos.Mutable mutablePos = context.getData(ProcessingDataKeys.MUTABLE_POS);
		Direction[] directions = DirectionMaps.getMap(lightFace)[0];
		Direction back = lightFace.getOpposite();
		int tintColor = Integer.MIN_VALUE;

		boolean filled = false;
		// The shape in front of this face.
		mutablePos.set(pos, lightFace);
		BlockState frontState = blockView.getBlockState(mutablePos);
		if (!frontState.isAir() && !isFullBlock(frontState, blockView, mutablePos)) {
			BlockState frontAppearance = frontState.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (isOverlaySource(frontAppearance, frontState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				VoxelShape contact = frontState.getOutlineShape(blockView, mutablePos).getFace(back);
				if (!contact.isEmpty()) {
					tintColor = RenderUtil.getTintColor(tintBlock, blockView, pos, tintIndex);
					int tag = OverlaySourceTag.of(lightFace);
					Sprite fill = null;
					if (ShapeContacts.mode == ShapeContacts.Mode.WRAP) {
						for (Sprite s : SpriteCalculator.getSprites(frontAppearance, lightFace)) {
							fill = s;
							break;
						}
					}
					if (fill != null) {
						// The fill already plasters the whole face, so tiles from the shapes' ends would only overlap it
						// and z-fight with it.
						filled = true;
					}
					for (Box box : contact.getBoundingBoxes()) {
						float[] r = faceRect(lightFace, box, 0, 0, 0);
						if (fill != null) {
							// The rest of the face, around the covered rectangle.
							emitOverlayRect(context, quad, fill, tintColor, material, tag, 0, r[0], 0, 1, 0, 0);
							emitOverlayRect(context, quad, fill, tintColor, material, tag, r[1], 1, 0, 1, 0, 0);
							emitOverlayRect(context, quad, fill, tintColor, material, tag, r[0], r[1], 0, r[2], 0, 0);
							emitOverlayRect(context, quad, fill, tintColor, material, tag, r[0], r[1], r[3], 1, 0, 0);
						} else {
							// Side tiles from each edge of the covered rectangle that lies inside the face. The tile
							// that names the side the rectangle is on, moved so that its block edge is the shape's edge.
							if (r[0] > 0.001f) { // covers the right part: strip on the left, overlay from the right
								emitOverlayRect(context, quad, sprites[SIDE_TILES[2]], tintColor, material, tag, 0, r[0], r[2], r[3], r[0] - 1, 0);
							}
							if (r[1] < 0.999f) {
								emitOverlayRect(context, quad, sprites[SIDE_TILES[0]], tintColor, material, tag, r[1], 1, r[2], r[3], r[1], 0);
							}
							if (r[2] > 0.001f) { // covers the lower part: strip above, overlay from below
								emitOverlayRect(context, quad, sprites[SIDE_TILES[1]], tintColor, material, tag, r[0], r[1], 0, r[2], 0, r[2] - 1);
							}
							if (r[3] < 0.999f) {
								emitOverlayRect(context, quad, sprites[SIDE_TILES[3]], tintColor, material, tag, r[0], r[1], r[3], 1, 0, r[3]);
							}
						}
					}
				}
			}
		}

		if (!ShapeContacts.ends || filled) {
			return;
		}
		// Shapes in front of an in-plane neighbour, set against it and reaching this face's edge.
		boolean[] sideTiles = new boolean[4];
		for (int k = 0; k < 4; k++) {
			Direction dir = directions[k];
			if (sprites[SIDE_TILES[k]] == null) {
				continue;
			}
			mutablePos.set(pos, dir);
			BlockState sideState = blockView.getBlockState(mutablePos);
			// The shape must be set against a block that takes this overlay too, not floating beside an opening; a
			// neighbour that is itself a source already applies the full side tile.
			if (!isFullBlock(sideState, blockView, mutablePos)) {
				continue;
			}
			BlockState sideAppearance = sideState.getAppearance(blockView, mutablePos, lightFace, state, pos);
			// The neighbour may also be a source itself, such as the plaster wall a brick stands on, when the block in
			// front of it is a full source too: the standard rule skips the neighbour then, because it is covered.
			boolean sideIsSource = !hasSameOverlay(sideAppearance, lightFace);
			if (sideIsSource && (!fullBlockContacts || !isOverlaySource(sideAppearance, sideState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite))) {
				continue;
			}
			mutablePos.move(lightFace);
			BlockState otherState = blockView.getBlockState(mutablePos);
			boolean otherFull = isFullBlock(otherState, blockView, mutablePos);
			if (otherState.isAir() || (!fullBlockContacts && otherFull) || (sideIsSource && !otherFull)) {
				continue;
			}
			BlockState otherAppearance = otherState.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (!isOverlaySource(otherAppearance, otherState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				continue;
			}
			VoxelShape contact = otherState.getOutlineShape(blockView, mutablePos).getFace(back);
			if (contact.isEmpty()) {
				continue;
			}
			int tag = OverlaySourceTag.of(lightFace, dir);
			if (ShapeContacts.mode == ShapeContacts.Mode.WRAP) {
				// Wrap plasters the whole face the shape is set against, so the side tile runs the full width of
				// this face, as it would from a full block there.
				if (tintColor == Integer.MIN_VALUE) {
					tintColor = RenderUtil.getTintColor(tintBlock, blockView, pos, tintIndex);
				}
				emitOverlayRect(context, quad, sprites[SIDE_TILES[k]], tintColor, material, tag, 0, 1, 0, 1, 0, 0);
				sideTiles[k] = true;
				continue;
			}
			for (Box box : contact.getBoundingBoxes()) {
				float[] r = faceRect(lightFace, box, dir.getOffsetX(), dir.getOffsetY(), dir.getOffsetZ());
				float u0 = 0, u1 = 1, v0 = 0, v1 = 1;
				boolean touches;
				switch (k) {
					case 0 -> { touches = r[1] > -0.001f; v0 = r[2]; v1 = r[3]; } // left: rectangle ends at u = 0
					case 1 -> { touches = r[2] < 1.001f; u0 = r[0]; u1 = r[1]; } // down: starts at v = 1
					case 2 -> { touches = r[0] < 1.001f; v0 = r[2]; v1 = r[3]; }
					default -> { touches = r[3] > -0.001f; u0 = r[0]; u1 = r[1]; }
				}
				if (!touches) {
					continue;
				}
				if (tintColor == Integer.MIN_VALUE) {
					tintColor = RenderUtil.getTintColor(tintBlock, blockView, pos, tintIndex);
				}
				emitOverlayRect(context, quad, sprites[SIDE_TILES[k]], tintColor, material, tag, u0, u1, v0, v1, 0, 0, QuadUtil.CLIPPED_LIFT * 2);
				sideTiles[k] = true;
			}
		}
		if (ShapeContacts.mode == ShapeContacts.Mode.WRAP) {
			emitShapeEndCorners(quad, blockView, appearanceState, state, pos, lightFace, quadSprite, directions, sideTiles, tintColor, context, mutablePos);
		}
	}

	/**
	 * Wrap: corner tiles round a shape's ends (and, with fullBlockContacts, a full block's). A shape set against the diagonal neighbour (pos + two in-plane
	 * directions) plasters that block's face, so this face takes the corner tile, as from a full source block there:
	 * above a vertical slab, the blocks beside the one its top end gives a side tile to. Only where both in-plane
	 * neighbours are blocks that take this overlay themselves and neither gave this face a side tile already.
	 */
	protected void emitShapeEndCorners(QuadView quad, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, Direction[] directions, boolean[] sideTiles, int tintColor, ProcessingContext context, BlockPos.Mutable mutablePos) {
		Direction back = lightFace.getOpposite();
		for (int k = 0; k < 4; k++) {
			int k1 = (k + 1) & 3;
			if (sideTiles[k] || sideTiles[k1] || sprites[CORNER_TILES[k]] == null) {
				continue;
			}
			Direction dir0 = directions[k];
			Direction dir1 = directions[k1];
			if (!takesOverlay(pos.offset(dir0), blockView, lightFace, state, pos) || !takesOverlay(pos.offset(dir1), blockView, lightFace, state, pos)) {
				continue;
			}
			// The in-plane neighbours' own fronts must be open: a source there already gives this face its tiles.
			mutablePos.set(pos, dir0).move(lightFace);
			if (!blockView.getBlockState(mutablePos).isAir()) {
				continue;
			}
			mutablePos.set(pos, dir1).move(lightFace);
			if (!blockView.getBlockState(mutablePos).isAir()) {
				continue;
			}
			mutablePos.set(pos, dir0).move(dir1);
			if (!takesOverlay(mutablePos.toImmutable(), blockView, lightFace, state, pos)) {
				continue;
			}
			mutablePos.move(lightFace);
			BlockState otherState = blockView.getBlockState(mutablePos);
			// Full blocks count only with fullBlockContacts, as for the side tiles from their ends.
			if (otherState.isAir() || (!fullBlockContacts && isFullBlock(otherState, blockView, mutablePos))) {
				continue;
			}
			BlockState otherAppearance = otherState.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (!isOverlaySource(otherAppearance, otherState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)
					|| otherState.getOutlineShape(blockView, mutablePos).getFace(back).isEmpty()) {
				continue;
			}
			if (tintColor == Integer.MIN_VALUE) {
				tintColor = RenderUtil.getTintColor(tintBlock, blockView, pos, tintIndex);
			}
			emitOverlayRect(context, quad, sprites[CORNER_TILES[k]], tintColor, material, OverlaySourceTag.of(dir0.getOffsetX() + dir1.getOffsetX() + lightFace.getOffsetX(), dir0.getOffsetY() + dir1.getOffsetY() + lightFace.getOffsetY(), dir0.getOffsetZ() + dir1.getOffsetZ() + lightFace.getOffsetZ()), 0, 1, 0, 1, 0, 0);
		}
	}

	protected static void emitOverlayRect(ProcessingContext context, QuadView quad, Sprite sprite, int color, RenderMaterial material, int tag, float clipU0, float clipU1, float clipV0, float clipV1, float du, float dv) {
		emitOverlayRect(context, quad, sprite, color, material, tag, clipU0, clipU1, clipV0, clipV1, du, dv, QuadUtil.CLIPPED_LIFT);
	}

	protected static void emitOverlayRect(ProcessingContext context, QuadView quad, Sprite sprite, int color, RenderMaterial material, int tag, float clipU0, float clipU1, float clipV0, float clipV1, float du, float dv, float lift) {
		if (QuadUtil.emitOverlayRect(context.getExtraQuadEmitter(), quad, sprite, color, material, tag, clipU0, clipU1, clipV0, clipV1, du, dv, lift)) {
			context.markHasExtraQuads();
		}
	}

	// A full block that takes this overlay (its face matches this rule), as the wall a shape is set against.
	protected boolean takesOverlay(BlockPos otherPos, BlockRenderView blockView, Direction lightFace, BlockState state, BlockPos pos) {
		BlockState otherState = blockView.getBlockState(otherPos);
		if (!isFullBlock(otherState, blockView, otherPos)) {
			return false;
		}
		return hasSameOverlay(otherState.getAppearance(blockView, otherPos, lightFace, state, pos), lightFace);
	}

	// Face rectangle {u0, u1, v0, v1} of a box (in the block space of the block offset by (ox, oy, oz) from this one).
	protected static float[] faceRect(Direction face, Box box, int ox, int oy, int oz) {
		float ua = QuadUtil.faceU(face, box.minX + ox, box.minZ + oz);
		float ub = QuadUtil.faceU(face, box.maxX + ox, box.maxZ + oz);
		float va = QuadUtil.faceV(face, box.minY + oy, box.minZ + oz);
		float vb = QuadUtil.faceV(face, box.maxY + oy, box.maxZ + oz);
		return new float[] { Math.min(ua, ub), Math.max(ua, ub), Math.min(va, vb), Math.max(va, vb) };
	}

	protected static boolean matchesAny(Set<Identifier> tiles, Set<Sprite> sprites) {
		for (Sprite sprite : sprites) {
			if (tiles.contains(sprite.getContents().getId())) {
				return true;
			}
		}
		return false;
	}

	protected boolean appliesOverlay(BlockState otherAppearanceState, BlockState otherState, BlockPos otherPos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction face, Sprite quadSprite) {
		if (!isFullBlock(otherState, blockView, otherPos)) {
			return false;
		}
		return isOverlaySource(otherAppearanceState, otherState, otherPos, blockView, appearanceState, state, pos, face, quadSprite);
	}

	// Similar to appliesOverlay for the in-plane neighbor in the given direction, but non-full-block neighbors, such
	// as a layers/slabs, also apply the overlay if its shape borders the quad's entire edge on that side.
	protected boolean appliesOverlayAlongEdge(QuadView quad, Direction dir, BlockState otherAppearanceState, BlockState otherState, BlockPos otherPos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction face, Sprite quadSprite) {
		if (isFullBlock(otherState, blockView, otherPos)) {
			return isOverlaySource(otherAppearanceState, otherState, otherPos, blockView, appearanceState, state, pos, face, quadSprite);
		}
		if (otherState.isAir() || !isOverlaySource(otherAppearanceState, otherState, otherPos, blockView, appearanceState, state, pos, face, quadSprite)) {
			return false;
		}
		VoxelShape otherShape = otherState.getOutlineShape(blockView, otherPos);
		if (QuadUtil.isQuadEdgeBorderedBy(quad, dir, otherShape)) {
			return true;
		}
		// Wrap: a shape set against this block's side plasters that whole side (see emitShapeContacts), so the
		// overlay carries on round the corner onto this face as if the shape were a full block.
		return ShapeContacts.mode == ShapeContacts.Mode.WRAP && !otherShape.getFace(dir.getOpposite()).isEmpty();
	}

	// OptiFine and Continuity never apply overlays from blocks with dynamic bounds. For mod compatibility, call isFullBlock
	// with the correct values and do not explictly check for dynamic bounds. For vanilla blocks, this change only makes
	// it so inactive pistons and shulkerboxes can apply overlays. Blocks that look like full blocks but have a smaller
	// collision shape, such as full-height layers (ie: property layers=8), count as "full blocks" too.
	protected static boolean isFullBlock(BlockState state, BlockRenderView blockView, BlockPos pos) {
		return state.isFullCube(blockView, pos) || (!state.isAir() && Block.isShapeFullCube(state.getOutlineShape(blockView, pos)));
	}

	protected boolean isOverlaySource(BlockState otherAppearanceState, BlockState otherState, BlockPos otherPos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction face, Sprite quadSprite) {
		if (connectBlocksPredicate != null) {
			if (!connectBlocksPredicate.test(otherAppearanceState)) {
				return false;
			}
		}
		if (connectTilesSet != null) {
			if (!matchesAny(connectTilesSet, SpriteCalculator.getSprites(otherAppearanceState, face))) {
				return false;
			}
		}
		return !connectionPredicate.shouldConnect(blockView, appearanceState, state, pos, otherAppearanceState, otherState, otherPos, face, quadSprite);
	}

	protected boolean hasSameOverlay(@Nullable BlockState otherAppearanceState, Direction face) {
		if (otherAppearanceState == null) {
			return false;
		}
		if (matchBlocksPredicate != null) {
			if (!matchBlocksPredicate.test(otherAppearanceState)) {
				return false;
			}
		}
		if (matchTilesSet != null) {
			if (!matchesAny(matchTilesSet, SpriteCalculator.getSprites(otherAppearanceState, face))) {
				return false;
			}
		}
		return true;
	}

	protected boolean appliesOverlayCorner(Direction dir0, Direction dir1, BlockPos.Mutable mutablePos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, boolean onBoundary) {
		mutablePos.set(pos, dir0).move(dir1);
		BlockState otherState = blockView.getBlockState(mutablePos);
		BlockState otherAppearanceState = otherState.getAppearance(blockView, mutablePos, lightFace, state, pos);
		if (appliesOverlay(otherAppearanceState, otherState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)
				|| appliesOverlayCornerWrap(dir0, dir1, otherAppearanceState, otherState, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
			if (!onBoundary) {
				return true;
			}
			mutablePos.move(lightFace);
			return !blockView.getBlockState(mutablePos).isOpaqueFullCube(blockView, mutablePos);
		}
		return false;
	}

	// Wrap: a shape in the diagonal block that is set against either in-plane neighbour plasters that neighbour's side,
	// so it gives the corner tile as a full block would.
	protected boolean appliesOverlayCornerWrap(Direction dir0, Direction dir1, BlockState otherAppearanceState, BlockState otherState, BlockPos otherPos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite) {
		if (ShapeContacts.mode != ShapeContacts.Mode.WRAP || otherState.isAir() || isFullBlock(otherState, blockView, otherPos)
				|| !isOverlaySource(otherAppearanceState, otherState, otherPos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
			return false;
		}
		VoxelShape shape = otherState.getOutlineShape(blockView, otherPos);
		return !shape.getFace(dir0.getOpposite()).isEmpty() || !shape.getFace(dir1.getOpposite()).isEmpty();
	}

	// Handles an inside corner where a partial block, such as a slab, sits in front of this face. The block beyond it in
	// the given direction is covering the in-plane neighbor, but its side faces into the open part of the partial block
	// and meets this face at the corner, so it applies the overlay in place of the in-plane neighbor. This matches the
	// overlay the partial block's own inset face receives from that block. Corners with nothing solid in front, and
	// sources above or below the partial block, are left alone so walls standing on an overlay source are unaffected.
	protected boolean appliesOverlayInsideCorner(Direction dir, BlockPos.Mutable mutablePos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite) {
		if (!dir.getAxis().isHorizontal()) {
			return false;
		}
		mutablePos.set(pos, lightFace);
		BlockState frontState = blockView.getBlockState(mutablePos);
		if (frontState.getCollisionShape(blockView, mutablePos).isEmpty()) {
			return false;
		}
		mutablePos.move(dir);
		BlockPos frontPos = pos.offset(lightFace);
		BlockState otherState = blockView.getBlockState(mutablePos);
		Direction otherFace = dir.getOpposite();
		if (!Block.shouldDrawSide(otherState, blockView, mutablePos, otherFace, frontPos)) {
			return false;
		}
		BlockState otherAppearanceState = otherState.getAppearance(blockView, mutablePos, otherFace, state, pos);
		return appliesOverlay(otherAppearanceState, otherState, mutablePos, blockView, appearanceState, state, pos, otherFace, quadSprite);
	}

	protected SpriteCollector fromTwoSidesAdj(SpriteCollector collector, @Nullable BlockState appearanceState0, @Nullable BlockState appearanceState1, Direction dir0, Direction dir1, int sprite, int spriteC01, int source, BlockPos.Mutable mutablePos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, boolean onBoundary) {
		collector.add(sprites[sprite], source);
		// OptiFine does not check whether the other two adjacent blocks have the same overlay before trying to apply
		// the corner overlay. I consider this a bug since it is inconsistent with other cases, so it is fixed here by
		// checking those blocks.
		if ((hasSameOverlay(appearanceState0, lightFace)
				|| hasSameOverlay(appearanceState1, lightFace))
				&& appliesOverlayCorner(dir0, dir1, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary)) {
			collector.add(sprites[spriteC01], OverlaySourceTag.of(dir0, dir1));
		}
		return collector;
	}

	protected SpriteCollector fromOneSide(SpriteCollector collector, @Nullable BlockState appearanceState0, @Nullable BlockState appearanceState1, @Nullable BlockState appearanceState2, Direction dir0, Direction dir1, Direction dir2, int sprite, int spriteC01, int spriteC12, int source, BlockPos.Mutable mutablePos, BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, boolean onBoundary) {
		boolean c01;
		boolean c12;
		if (hasSameOverlay(appearanceState1, lightFace)) {
			c01 = true;
			c12 = true;
		} else {
			c01 = hasSameOverlay(appearanceState0, lightFace);
			c12 = hasSameOverlay(appearanceState2, lightFace);
		}

		collector.add(sprites[sprite], source);
		if (c01 && appliesOverlayCorner(dir0, dir1, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary)) {
			collector.add(sprites[spriteC01], OverlaySourceTag.of(dir0, dir1));
		}
		if (c12 && appliesOverlayCorner(dir1, dir2, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary)) {
			collector.add(sprites[spriteC12], OverlaySourceTag.of(dir1, dir2));
		}
		return collector;
	}

	protected static SpriteCollector getCollector(ProcessingDataProvider dataProvider) {
		return dataProvider.getData(ProcessingDataKeys.SPRITE_COLLECTOR);
	}

	protected SpriteCollector prepareCollector(SpriteCollector collector, int sprite0, int source0) {
		collector.add(sprites[sprite0], source0);
		return collector;
	}

	protected SpriteCollector prepareCollector(SpriteCollector collector, int sprite0, int source0, int sprite1, int source1) {
		collector.add(sprites[sprite0], source0);
		collector.add(sprites[sprite1], source1);
		return collector;
	}

	/*
	0:	CORNER D+R
	1:	D
	2:	CORNER L+D
	3:	D R
	4:	L D
	5:	L D R
	6:	L D U
	7:	R
	8:	L D R U
	9:	L
	10:	R U
	11:	L U
	12:	D R U
	13:	L R U
	14:	CORNER R+U
	15:	U
	16:	CORNER L+U
	 */
	@Nullable
	protected SpriteCollector getSprites(BlockRenderView blockView, BlockState appearanceState, BlockState state, BlockPos pos, Direction lightFace, Sprite quadSprite, QuadView quad, Direction[] directions, ProcessingDataProvider dataProvider) {
		BlockPos.Mutable mutablePos = dataProvider.getData(ProcessingDataKeys.MUTABLE_POS);
		boolean onBoundary = QuadUtil.isQuadOnBlockBoundary(quad);

		// neighbor is normally skipped when the block in front of it is solid, because it hides/culls the neighbor next to
		// this face. A face inset from the block boundary, such as the top of a bottom slab, instead sees the side of
		// the neighbor between the face and the boundary, which that block does not hide, so the check only applies to
		// faces on the boundary.

		// [up] | [right] | [down] | [left]
		//     8
		// 1   *   4
		//     2
		int applications = 0;
		// The neighbour that applies the overlay on each side (OverlaySourceTag), for mods that colour by position.
		int source0 = 0;
		int source1 = 0;
		int source2 = 0;
		int source3 = 0;

		mutablePos.set(pos, directions[0]).move(lightFace);
		BlockState appearanceState0;
		if (!onBoundary || !blockView.getBlockState(mutablePos).isOpaqueFullCube(blockView, mutablePos)) {
			mutablePos.set(pos, directions[0]);
			BlockState state0 = blockView.getBlockState(mutablePos);
			appearanceState0 = state0.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (appliesOverlayAlongEdge(quad, directions[0], appearanceState0, state0, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0001;
				source0 = OverlaySourceTag.of(directions[0]);
			}
		} else {
			appearanceState0 = null;
			if (appliesOverlayInsideCorner(directions[0], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0001;
				source0 = OverlaySourceTag.of(lightFace, directions[0]);
			}
		}

		mutablePos.set(pos, directions[1]).move(lightFace);
		BlockState appearanceState1;
		if (!onBoundary || !blockView.getBlockState(mutablePos).isOpaqueFullCube(blockView, mutablePos)) {
			mutablePos.set(pos, directions[1]);
			BlockState state1 = blockView.getBlockState(mutablePos);
			appearanceState1 = state1.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (appliesOverlayAlongEdge(quad, directions[1], appearanceState1, state1, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0010;
				source1 = OverlaySourceTag.of(directions[1]);
			}
		} else {
			appearanceState1 = null;
			if (appliesOverlayInsideCorner(directions[1], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0010;
				source1 = OverlaySourceTag.of(lightFace, directions[1]);
			}
		}

		mutablePos.set(pos, directions[2]).move(lightFace);
		BlockState appearanceState2;
		if (!onBoundary || !blockView.getBlockState(mutablePos).isOpaqueFullCube(blockView, mutablePos)) {
			mutablePos.set(pos, directions[2]);
			BlockState state2 = blockView.getBlockState(mutablePos);
			appearanceState2 = state2.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (appliesOverlayAlongEdge(quad, directions[2], appearanceState2, state2, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0100;
				source2 = OverlaySourceTag.of(directions[2]);
			}
		} else {
			appearanceState2 = null;
			if (appliesOverlayInsideCorner(directions[2], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b0100;
				source2 = OverlaySourceTag.of(lightFace, directions[2]);
			}
		}

		mutablePos.set(pos, directions[3]).move(lightFace);
		BlockState appearanceState3;
		if (!onBoundary || !blockView.getBlockState(mutablePos).isOpaqueFullCube(blockView, mutablePos)) {
			mutablePos.set(pos, directions[3]);
			BlockState state3 = blockView.getBlockState(mutablePos);
			appearanceState3 = state3.getAppearance(blockView, mutablePos, lightFace, state, pos);
			if (appliesOverlayAlongEdge(quad, directions[3], appearanceState3, state3, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b1000;
				source3 = OverlaySourceTag.of(directions[3]);
			}
		} else {
			appearanceState3 = null;
			if (appliesOverlayInsideCorner(directions[3], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite)) {
				applications |= 0b1000;
				source3 = OverlaySourceTag.of(lightFace, directions[3]);
			}
		}

		return switch (applications) {
			// A sprite covering several sides names the first of them (left, down, right, up) as its source.
			case 0b1111 -> prepareCollector(getCollector(dataProvider), 8, source0);
			case 0b0111 -> prepareCollector(getCollector(dataProvider), 5, source0);
			case 0b1011 -> prepareCollector(getCollector(dataProvider), 6, source0);
			case 0b1101 -> prepareCollector(getCollector(dataProvider), 13, source0);
			case 0b1110 -> prepareCollector(getCollector(dataProvider), 12, source1);
			//
			case 0b0101 -> prepareCollector(getCollector(dataProvider), 9, source0, 7, source2);
			case 0b1010 -> prepareCollector(getCollector(dataProvider), 1, source1, 15, source3);
			//
			case 0b0011 -> fromTwoSidesAdj(getCollector(dataProvider), appearanceState2, appearanceState3, directions[2], directions[3], 4, 14, source0, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b0110 -> fromTwoSidesAdj(getCollector(dataProvider), appearanceState3, appearanceState0, directions[3], directions[0], 3, 16, source1, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b1100 -> fromTwoSidesAdj(getCollector(dataProvider), appearanceState0, appearanceState1, directions[0], directions[1], 10, 2, source2, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b1001 -> fromTwoSidesAdj(getCollector(dataProvider), appearanceState1, appearanceState2, directions[1], directions[2], 11, 0, source0, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			//
			case 0b0001 -> fromOneSide(getCollector(dataProvider), appearanceState1, appearanceState2, appearanceState3, directions[1], directions[2], directions[3], 9, 0, 14, source0, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b0010 -> fromOneSide(getCollector(dataProvider), appearanceState2, appearanceState3, appearanceState0, directions[2], directions[3], directions[0], 1, 14, 16, source1, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b0100 -> fromOneSide(getCollector(dataProvider), appearanceState3, appearanceState0, appearanceState1, directions[3], directions[0], directions[1], 7, 16, 2, source2, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			case 0b1000 -> fromOneSide(getCollector(dataProvider), appearanceState0, appearanceState1, appearanceState2, directions[0], directions[1], directions[2], 15, 2, 0, source3, mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
			//
			case 0b0000 -> {
				boolean s0 = hasSameOverlay(appearanceState0, lightFace);
				boolean s1 = hasSameOverlay(appearanceState1, lightFace);
				boolean s2 = hasSameOverlay(appearanceState2, lightFace);
				boolean s3 = hasSameOverlay(appearanceState3, lightFace);

				boolean c01 = (s0 | s1) && appliesOverlayCorner(directions[0], directions[1], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
				boolean c12 = (s1 | s2) && appliesOverlayCorner(directions[1], directions[2], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
				boolean c23 = (s2 | s3) && appliesOverlayCorner(directions[2], directions[3], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);
				boolean c30 = (s3 | s0) && appliesOverlayCorner(directions[3], directions[0], mutablePos, blockView, appearanceState, state, pos, lightFace, quadSprite, onBoundary);

				if (c01 | c12 | c23 | c30) {
					SpriteCollector collector = getCollector(dataProvider);
					if (c01) {
						collector.add(sprites[2], OverlaySourceTag.of(directions[0], directions[1]));
					}
					if (c12) {
						collector.add(sprites[0], OverlaySourceTag.of(directions[1], directions[2]));
					}
					if (c23) {
						collector.add(sprites[14], OverlaySourceTag.of(directions[2], directions[3]));
					}
					if (c30) {
						collector.add(sprites[16], OverlaySourceTag.of(directions[3], directions[0]));
					}
					yield collector;
				}

				yield null;
			}
			//
			default -> throw new IllegalStateException("Unexpected value: " + applications);
		};
	}

	public static class SpriteCollector {
		protected static final Sprite[] EMPTY_SPRITES = new Sprite[4];

		protected Sprite[] sprites = new Sprite[4];
		/** The {@link OverlaySourceTag} of each sprite, 0 when unknown. */
		protected int[] sources = new int[4];
		protected int spriteAmount;

		public void add(@Nullable Sprite sprite) {
			add(sprite, 0);
		}

		public void add(@Nullable Sprite sprite, int source) {
			if (sprite != null) {
				sources[spriteAmount] = source;
				sprites[spriteAmount++] = sprite;
			}
		}

		public void clear() {
			System.arraycopy(EMPTY_SPRITES, 0, sprites, 0, EMPTY_SPRITES.length);
			spriteAmount = 0;
		}
	}

	public static class Factory extends AbstractQuadProcessorFactory<StandardOverlayCtmProperties> {
		@Override
		public QuadProcessor createProcessor(StandardOverlayCtmProperties properties, Sprite[] sprites) {
			OverlayPropertiesSection overlaySection = properties.getOverlayPropertiesSection();
			StandardOverlayQuadProcessor processor = new StandardOverlayQuadProcessor(sprites, OverlayProcessingPredicate.fromProperties(properties), properties.getMatchTilesSet(), properties.getMatchBlocksPredicate(), properties.getConnectTilesSet(), properties.getConnectBlocksPredicate(), properties.getConnectionPredicate(), overlaySection.getTintIndex(), overlaySection.getTintBlock(), overlaySection.getLayer());
			processor.fullBlockContacts = overlaySection.hasFullBlockContacts();
			return processor;
		}

		@Override
		public int getTextureAmount(StandardOverlayCtmProperties properties) {
			return 17;
		}

		@Override
		public boolean supportsNullSprites(StandardOverlayCtmProperties properties) {
			return false;
		}
	}
}
