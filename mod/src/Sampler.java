package exploration.preview;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

final class Sampler {
	private static final int TILE = 16;
	private static final int[] COARSE = {16, 4, 2};
	private static final int COARSE_MIN = 128;
	private static final TagKey<Biome> UNDERGROUND = TagKey.create(Registries.BIOME,
			Identifier.fromNamespaceAndPath("c", "is_underground"));

	private Sampler() {
	}

	record Generator(ServerLevel level, NoiseBasedChunkGenerator generator, NoiseGeneratorSettings settings,
			NoiseGeneratorSettings dry, NoiseSettings noise, RandomState randomState,
			Supplier<Aquifer.FluidPicker> fluidPicker) {
	}

	record Grid(int samples, int step, int origin, short[] heights, Holder<Biome>[] biomes, long millis) {
	}

	// disableMobGeneration() is deprecated; it is only passed through to the copy of the settings.
	@SuppressWarnings("deprecation")
	static void run(MinecraftServer server, Path out, int samples, int step, int detail) throws IOException {
		ServerLevel level = server.overworld();
		ChunkGenerator chunkGenerator = level.getChunkSource().getGenerator();
		if (!(chunkGenerator instanceof NoiseBasedChunkGenerator generator)) {
			throw new IllegalStateException("The overworld generator is not a noise generator: " + chunkGenerator);
		}
		NoiseGeneratorSettings settings = generator.generatorSettings().value();
		NoiseGeneratorSettings dry = new NoiseGeneratorSettings(settings.noiseSettings(), settings.defaultBlock(),
				settings.defaultFluid(), settings.noiseRouter(), settings.materialRule(), settings.spawnTarget(),
				settings.seaLevel(), settings.disableMobGeneration(), Optional.empty(),
				settings.useLegacyRandomSource(), settings.debugFunctions());
		Generator source = new Generator(level, generator, settings, dry,
				settings.noiseSettings().clampToHeightAccessor(level),
				level.getChunkSource().randomState(), fluidPicker(generator));

		int origin = -(samples * step) / 2;
		Files.createDirectories(out);
		ForkJoinPool pool = new ForkJoinPool(threads());
		WorldPreview.LOG.info("World preview: {} threads of {}", pool.getParallelism(),
				Runtime.getRuntime().availableProcessors());
		long began = System.nanoTime();
		List<String> failed = new ArrayList<>();
		try (Progress progress = new Progress(out)) {
			Grid full = run(out, source, pool, progress, samples, step, origin, detail);
			if (full.step() != step) {
				return;
			}
			progress.begin("extras", step, 0, null);
			try {
				Section.write(out, source, full, pool);
			} catch (Throwable e) {
				failed.add("section");
				WorldPreview.LOG.error("World preview: no section", e);
			}
			try {
				Ores.write(server, out);
			} catch (Throwable e) {
				failed.add("ores");
				WorldPreview.LOG.error("World preview: no ores", e);
			}
			try {
				Structures.write(server, out, source, full, pool);
			} catch (Throwable e) {
				failed.add("structures");
				WorldPreview.LOG.error("World preview: no structures", e);
			}
		} finally {
			pool.shutdown();
			JsonObject timing = new JsonObject();
			timing.addProperty("workMillis", (System.nanoTime() - began) / 1_000_000);
			JsonArray failedNames = new JsonArray();
			failed.forEach(failedNames::add);
			timing.add("failed", failedNames);
			OutFile.write(out.resolve("timing.json"), timing.toString());
		}
	}

	private static int threads() {
		int asked = Integer.getInteger("worldpreview.threads", 0);
		return asked > 0 ? asked : Math.max(1, Runtime.getRuntime().availableProcessors() * 3 / 4);
	}

	private static Grid run(Path out, Generator source, ForkJoinPool pool, Progress progress, int samples, int step,
			int origin, int detail) throws IOException {
		for (int coarse : COARSE) {
			if (step * coarse < detail || samples % coarse != 0) {
				continue;
			}
			if (step * coarse == detail) {
				Grid last = sample(source, pool, progress, samples / coarse, detail, origin, false, true);
				write(out, "preview", source, last);
				return last;
			}
			if (samples / coarse >= COARSE_MIN) {
				write(out, "coarse", source,
						sample(source, pool, progress, samples / coarse, step * coarse, origin, false, false));
			}
		}
		Grid full = sample(source, pool, progress, samples, step, origin, true, true);
		write(out, "preview", source, full);
		return full;
	}

	@SuppressWarnings("unchecked")
	private static Supplier<Aquifer.FluidPicker> fluidPicker(NoiseBasedChunkGenerator generator) {
		// Tectonic replaces the vanilla fluid picker (it moves the lava level): read the generator's own.
		try {
			Field field = NoiseBasedChunkGenerator.class.getDeclaredField("globalFluidPicker");
			field.setAccessible(true);
			return (Supplier<Aquifer.FluidPicker>) field.get(generator);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot read the generator's fluid picker", e);
		}
	}

	private static Grid sample(Generator source, ForkJoinPool pool, Progress progress, int samples, int step,
			int origin, boolean exact, boolean map) {
		long started = System.nanoTime();
		short[] heights = new short[samples * samples];
		@SuppressWarnings("unchecked")
		Holder<Biome>[] biomes = new Holder[samples * samples];

		// A parallel stream started from inside a pool runs on that pool, hence the submit.
		NoiseGeneratorSettings settings = exact ? source.settings() : source.dry();
		int tiles = (samples + TILE - 1) / TILE;
		Progress.Partial partial = null;
		Map<String, Integer> partialIndex = new HashMap<>();
		if (map) {
			List<Holder<Biome>> possible = possible(source);
			for (Holder<Biome> biome : possible) {
				partialIndex.put(biome.getRegisteredName(), partialIndex.size());
			}
			short[] shown = new short[samples * samples];
			Arrays.fill(shown, Progress.UNKNOWN);
			partial = new Progress.Partial(samples, step, origin, heights, shown, possible,
					Progress.world(source, samples, step, origin, possible));
		}
		progress.begin(map ? "map" : "sketch", step, tiles * tiles, partial);
		Progress.Partial draft = partial;
		int seaLevel = source.generator().getSeaLevel();
		pool.submit(() -> IntStream.range(0, tiles * tiles).parallel().forEach(tile -> {
			int col0 = (tile % tiles) * TILE, row0 = (tile / tiles) * TILE;
			int sizeX = Math.min(TILE, samples - col0), sizeZ = Math.min(TILE, samples - row0);
			sampleTile(source, settings, samples, step, origin, col0, row0, sizeX, sizeZ, heights);
			if (draft != null) {
				BiomeResolver resolver = source.generator().getBiomeSource().createUncachedResolver(source.randomState());
				for (int iz = 0; iz < sizeZ; iz++) {
					for (int ix = 0; ix < sizeX; ix++) {
						int i = (row0 + iz) * samples + col0 + ix;
						int surface = Math.max(heights[i], seaLevel);
						Holder<Biome> biome = resolver.getNoiseBiome(QuartPos.fromBlock(origin + (col0 + ix) * step),
								QuartPos.fromBlock(surface), QuartPos.fromBlock(origin + (row0 + iz) * step));
						draft.biomes()[i] = (short) (int) partialIndex.getOrDefault(biome.getRegisteredName(), 0);
					}
				}
			}
			progress.tileDone();
		})).join();

		// Row by row from west to east: the biome source starts each search from the last biome found on the
		// thread, so where two biomes fit equally the first found wins, and another order changes a few points.
		pool.submit(() -> IntStream.range(0, samples).parallel().forEach(row -> {
			BiomeResolver resolver = source.generator().getBiomeSource().createUncachedResolver(source.randomState());
			int z = origin + row * step;
			for (int col = 0; col < samples; col++) {
				int x = origin + col * step, i = row * samples + col;
				int surface = Math.max(heights[i], seaLevel);
				biomes[i] = resolver.getNoiseBiome(
						QuartPos.fromBlock(x), QuartPos.fromBlock(surface), QuartPos.fromBlock(z));
			}
		})).join();
		return new Grid(samples, step, origin, heights, biomes, (System.nanoTime() - started) / 1_000_000);
	}

	private static void sampleTile(Generator source, NoiseGeneratorSettings settings, int samples, int step,
			int origin, int col0, int row0, int sizeX, int sizeZ, short[] heights) {
		ServerLevel level = source.level();
		NoiseSettings noise = source.noise();
		Predicate<BlockState> solid = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
		BlockState defaultBlock = settings.defaultBlock();
		DensityVolume volume = new DensityVolume(sizeX, noise.height(), sizeZ,
				origin + col0 * step, noise.minY(), origin + row0 * step, step, 1, step);
		try (NoiseChunk chunk = new NoiseChunk(source.randomState(), null, settings,
				source.fluidPicker().get(), Blender.empty(), volume)) {
			Aquifer aquifer = chunk.aquifer();
			DensitySampler.Bound finalDensity = chunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
			for (int iz = 0; iz < sizeZ; iz++) {
				for (int ix = 0; ix < sizeX; ix++) {
					int x = volume.blockX(ix), z = volume.blockZ(iz);
					// One column at a time, as vanilla: over the whole tile the density is also computed at every
					// interpolation corner, ten times slower.
					DensityVolume column = new DensityVolume(1, noise.height(), 1, x, noise.minY(), z);
					int ground = level.getMinY();
					try (ScopedDensityBuffer density = finalDensity.sampleVolume(column)) {
						for (int iy = column.sizeY() - 1; iy >= 0; iy--) {
							int y = column.blockY(iy);
							BlockState block = aquifer.computeSubstance(x, y, z, density.get(column.indexUnchecked(0, iy, 0)));
							if (solid.test(block == null ? defaultBlock : block)) {
								ground = y + 1;
								break;
							}
						}
					}
					heights[(row0 + iz) * samples + col0 + ix] = (short) ground;
				}
			}
		}
	}

	private static JsonArray possibleBiomes(Generator source) {
		JsonArray list = new JsonArray();
		for (Holder<Biome> biome : possible(source)) {
			JsonObject entry = new JsonObject();
			entry.addProperty("id", biome.getRegisteredName());
			entry.addProperty("underground", biome.is(UNDERGROUND));
			list.add(entry);
		}
		return list;
	}

	private static List<Holder<Biome>> possible(Generator source) {
		List<Holder<Biome>> possible = new ArrayList<>(source.generator().getBiomeSource().possibleBiomes());
		possible.sort((a, b) -> a.getRegisteredName().compareTo(b.getRegisteredName()));
		return possible;
	}

	private static void write(Path out, String name, Generator source, Grid grid) throws IOException {
		Map<String, Integer> indexOf = new HashMap<>();
		List<Holder<Biome>> biomeList = new ArrayList<>();
		ByteBuffer biomeBytes = ByteBuffer.allocate(grid.biomes().length * 2).order(ByteOrder.LITTLE_ENDIAN);
		for (Holder<Biome> biome : grid.biomes()) {
			Integer index = indexOf.get(biome.getRegisteredName());
			if (index == null) {
				index = biomeList.size();
				indexOf.put(biome.getRegisteredName(), index);
				biomeList.add(biome);
			}
			biomeBytes.putShort((short) (int) index);
		}

		ByteBuffer heightBytes = ByteBuffer.allocate(grid.heights().length * 2).order(ByteOrder.LITTLE_ENDIAN);
		for (short height : grid.heights()) {
			heightBytes.putShort(height);
		}

		JsonObject json = new JsonObject();
		json.addProperty("seed", Long.toString(source.level().getSeed()));
		Progress.world(source, grid.samples(), grid.step(), grid.origin(), biomeList)
				.entrySet().forEach(entry -> json.add(entry.getKey(), entry.getValue()));
		json.add("possible", possibleBiomes(source));
		json.addProperty("sampleMillis", grid.millis());

		String prefix = name.equals("preview") ? "" : name + "-" + grid.step() + "-";
		OutFile.write(out.resolve(prefix + "heights.bin"), heightBytes.array());
		OutFile.write(out.resolve(prefix + "biomes.bin"), biomeBytes.array());
		OutFile.write(out.resolve(name + ".json"), new GsonBuilder().setPrettyPrinting().create().toJson(json));

		WorldPreview.LOG.info("World preview ({}): {} x {} points every {} blocks, {} biomes, {} ms",
				name, grid.samples(), grid.samples(), grid.step(), biomeList.size(), grid.millis());
	}
}
