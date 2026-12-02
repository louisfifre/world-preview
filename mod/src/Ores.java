package exploration.preview;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

final class Ores {
	private Ores() {
	}

	static void write(MinecraftServer server, Path out) throws IOException {
		RegistryAccess access = server.registryAccess();
		DynamicOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, access);
		Registry<PlacedFeature> placed = access.lookupOrThrow(Registries.PLACED_FEATURE);
		Registry<Biome> biomes = access.lookupOrThrow(Registries.BIOME);

		Map<String, Integer> indexOf = new HashMap<>();
		JsonArray placements = new JsonArray();
		placed.listElements().forEach(holder -> {
			Holder<Feature> feature = holder.value().feature();
			if (!(feature.value() instanceof AbstractOreFeature)) {
				return;
			}
			try {
				JsonObject entry = new JsonObject();
				entry.addProperty("id", holder.getRegisteredName());
				entry.addProperty("feature", feature.getRegisteredName());
				entry.add("config", Feature.DIRECT_CODEC.encodeStart(ops, feature.value()).getOrThrow());
				entry.add("placement",
						PlacementModifier.CODEC.listOf().encodeStart(ops, holder.value().placement()).getOrThrow());
				indexOf.put(holder.getRegisteredName(), placements.size());
				placements.add(entry);
			} catch (RuntimeException e) {
				WorldPreview.LOG.warn("World preview (ores): {} left out, {}", holder.getRegisteredName(), e.getMessage());
			}
		});

		JsonObject perBiome = new JsonObject();
		biomes.listElements().forEach(biome -> {
			JsonArray list = new JsonArray();
			for (HolderSet<PlacedFeature> step : biome.value().getGenerationSettings().features()) {
				for (Holder<PlacedFeature> holder : step) {
					Integer index = indexOf.get(holder.getRegisteredName());
					if (index != null) {
						list.add(index);
					}
				}
			}
			perBiome.add(biome.getRegisteredName(), list);
		});

		JsonObject json = new JsonObject();
		json.add("placements", placements);
		json.add("biomes", perBiome);
		OutFile.write(out.resolve("ores.json"), new GsonBuilder().create().toJson(json));
		WorldPreview.LOG.info("World preview (ores): {} placements", placements.size());
	}
}
