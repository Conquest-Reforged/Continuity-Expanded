package me.pepperbell.continuity.client.processor.overlay;

import java.util.Locale;

/**
 * How standard overlays treat shapes, such as vertical slabs, set against a block without filling the block space in
 * front of it. Experimental: read from system properties for now ({@code -Dcontinuity.shapeContacts=off|edge|wrap},
 * {@code -Dcontinuity.shapeContacts.ends=true|false}); the fields may be changed at runtime, followed by a chunk rebuild.
 */
public final class ShapeContacts {
	public enum Mode {
		/** Shapes in front of a face apply nothing (upstream behaviour). */
		OFF,
		/** Side tiles run out from the shape's edges across the uncovered part of the face. */
		EDGE,
		/** The uncovered part of the face is filled and the overlay carries on round the block's corners. */
		WRAP
	}

	public static volatile Mode mode = Mode.valueOf(System.getProperty("continuity.shapeContacts", "wrap").toUpperCase(Locale.ROOT));
	/** Whether a shape's ends spread onto the faces of the blocks beyond them, such as the block above a slab's top. */
	public static volatile boolean ends = Boolean.parseBoolean(System.getProperty("continuity.shapeContacts.ends", "true"));

	private ShapeContacts() {
	}
}
