package me.pepperbell.continuity.client.properties;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jetbrains.annotations.Nullable;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import me.pepperbell.continuity.client.ContinuityClient;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.entry.RegistryEntryList;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.util.Identifier;

/**
 * Block tags referenced by our Optifine/Cotinuity properties files. The issue: tags only exist once a world is loaded,
 * long after properties files are parsed, so a reference to a tag that does not exist would otherwise quietly match with nothing.
 * References are checked whenever tags load, and after a resource reload while a world is loaded. Each problem is logged once per resource
 * reload.
 */
public final class BlockTagReferences {
	private static final List<Reference> PENDING = Collections.synchronizedList(new ArrayList<>());
	private static volatile List<Reference> active = List.of();
	private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

	static void add(TagKey<Block> tag, Map<String, ObjectOpenHashSet<String>> filters, String element, int index, String propertyKey, Identifier fileLocation, String packId) {
		PENDING.add(new Reference(tag, filters, element, index, propertyKey, fileLocation, packId));
	}

	// Called when a resource reload starts, before any properties files are parsed.
	public static void startReload() {
		PENDING.clear();
	}

	// Called when a resource reload is applied. Tags are already loaded if a world is loaded, so check right away.
	public static void finishReload(boolean worldLoaded) {
		synchronized (PENDING) {
			active = List.copyOf(PENDING);
			PENDING.clear();
		}
		WARNED.clear();
		if (worldLoaded) {
			validate(Registries.BLOCK);
		}
	}

	public static void onTagsLoaded(DynamicRegistryManager registries) {
		validate(registries.get(RegistryKeys.BLOCK));
	}

	private static void validate(Registry<Block> registry) {
		for (Reference reference : active) {
			String problem = reference.findProblem(registry);
			if (problem != null) {
				String message = problem + " in '" + reference.propertyKey + "' element '" + reference.element + "' at index " + reference.index + " in file '" + reference.fileLocation + "' in pack '" + reference.packId + "'";
				if (WARNED.add(message)) {
					ContinuityClient.LOGGER.warn(message);
				}
			}
		}
	}

	private record Reference(TagKey<Block> tag, Map<String, ObjectOpenHashSet<String>> filters, String element, int index, String propertyKey, Identifier fileLocation, String packId) {
		@Nullable
		String findProblem(Registry<Block> registry) {
			Optional<RegistryEntryList.Named<Block>> blocks = registry.getEntryList(tag);
			if (blocks.isEmpty()) {
				return "Unknown block tag '#" + tag.id() + "'";
			}
			for (RegistryEntry<Block> holder : blocks.get()) {
				if (filters.isEmpty()) {
					return null;
				}
				for (BlockState state : holder.value().getStateManager().getStates()) {
					if (PropertiesParsingHelper.matchesFilters(state, filters)) {
						return null;
					}
				}
			}
			return filters.isEmpty() ? "Block tag '#" + tag.id() + "' is empty" : "No block in block tag '#" + tag.id() + "' matches the property filters";
		}
	}
}
