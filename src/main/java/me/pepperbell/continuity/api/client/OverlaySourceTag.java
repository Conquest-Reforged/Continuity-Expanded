package me.pepperbell.continuity.api.client;

import net.minecraft.util.math.Direction;

/**
 * Quad tag carried by every quad a standard overlay ({@code method=overlay}) emits: it names the neighbour that applied
 * the overlay, as an offset from the block the quad belongs to. Mods that recolour blocks per position (such as
 * Conquest Hues) read it to colour an overlay like the block it comes from rather than the block it is drawn on. When
 * several neighbours apply one overlay sprite, the first applying side in the order left, down, right, up is named.
 *
 * <p>Layout: the high 16 bits are {@link #MARK}; bits 0-1, 2-3 and 4-5 hold dx + 1, dy + 1 and dz + 1. Other mods
 * that only need to recognise the tag can copy these constants instead of depending on Continuity.
 */
public final class OverlaySourceTag {
	public static final int MARK = 0x4F560000;
	public static final int MARK_MASK = 0xFFFF0000;

	private OverlaySourceTag() {
	}

	public static int of(int dx, int dy, int dz) {
		return MARK | (dx + 1) | (dy + 1) << 2 | (dz + 1) << 4;
	}

	public static int of(Direction dir) {
		return of(dir.getOffsetX(), dir.getOffsetY(), dir.getOffsetZ());
	}

	public static int of(Direction dir0, Direction dir1) {
		return of(dir0.getOffsetX() + dir1.getOffsetX(), dir0.getOffsetY() + dir1.getOffsetY(), dir0.getOffsetZ() + dir1.getOffsetZ());
	}

	public static boolean isSource(int tag) {
		return (tag & MARK_MASK) == MARK;
	}

	public static int dx(int tag) {
		return (tag & 3) - 1;
	}

	public static int dy(int tag) {
		return (tag >> 2 & 3) - 1;
	}

	public static int dz(int tag) {
		return (tag >> 4 & 3) - 1;
	}
}
