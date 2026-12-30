# Changelog

## 3.0.1+1.20.1-expanded.2-fix

Fixes a crash with ArdaGrass 1.2 in 3.0.1+1.20.1-expanded.2. If you use ArdaGrass, update to this version. ArdaGrass itself does not need an update.

- Restored the `SpriteCalculator.getSprite` and `calculateSprite` methods of Continuity 3.0.0, which ArdaGrass calls and Continuity 3.0.1 had removed.
- Everything else is the same as in 3.0.1+1.20.1-expanded.2.

## 3.0.1+1.20.1-expanded.2

First release of Continuity Expanded for Minecraft 1.20.1, based on Continuity 3.0.1. It has all features of 3.0.1+26.1-expanded.2, and also the sound based connection types at the end of this list.

- Overlays fit slabs, layers, stairs, vertical slabs and other axis-aligned shapes, flush and clipped to each face.
- Inset faces and inside corners above partial blocks receive overlays.
- Full-height layers and other shaped blocks can apply overlays.
- Block tags with optional state filters in `matchBlocks` and `connectBlocks`, with warnings for unknown or empty tags.
- `connect_to_tag` and `connect_to_states` connection rules.
- Overlays default to `prioritize=true`.
- Shapes set against a block, such as vertical slabs against a wall, give it their overlay: the bare strip beside the shape is filled, and the overlay wraps round its edge and past its end, corners included.
- `fullBlockContacts=true` lets full blocks in front of a wall spread their overlay onto the wall faces next to them. It is off by default, so existing overlays look the same.
- `connect=layer` connects blocks that got the same tile from the rules before it, so one block can have wings, bays and a centre.
- Overlay quads record which neighbour they came from, so mods that tint by position can match an overlay to its source.
- `connect=stone`, `wood`, `metal`, `soil`, `plants`, `leaves` and `vine`, which Conquest Reforged packs for these Minecraft versions use.
