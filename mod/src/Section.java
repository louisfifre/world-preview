package exploration.preview;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

final class Section {
	private static final int CUTS = 4;
	private static final int CANDIDATES = 400;
	private static final int TILE = 16;

	static final byte AIR = 0, ROCK = 1, WATER = 2, LAVA = 3;

	private Section() {
	}

	private record Line(int row, double score) {
	}

	static void write(Path out, Sampler.Generator source, Sampler.Grid grid, ForkJoinPool pool) throws IOException {
		long started = System.nanoTime();
		int length = grid.samples() * grid.step();
		NoiseSettings noise = source.noise();
		int sea = source.generator().getSeaLevel();

		JsonArray cuts = new JsonArray();
		int index = 0;
		for (Line line : choose(grid, sea, source.level().getSeed())) {
			int x0 = grid.origin(), z = grid.origin() + line.row() * grid.step();
			String file = "section-" + index++ + ".bin";
			OutFile.write(out.resolve(file), cells(source, pool, x0, z, length));
			JsonObject cut = new JsonObject();
			cut.addProperty("file", file);
			cut.addProperty("x", x0);
			cut.addProperty("z", z);
			cuts.add(cut);
		}

		JsonObject json = new JsonObject();
		json.addProperty("length", length);
		json.addProperty("height", noise.height());
		json.addProperty("minY", noise.minY());
		json.addProperty("seaLevel", sea);
		json.add("cuts", cuts);
		OutFile.write(out.resolve("section.json"), new GsonBuilder().setPrettyPrinting().create().toJson(json));
		WorldPreview.LOG.info("World preview (section): {} cuts of {} blocks, {} ms", cuts.size(), length,
				(System.nanoTime() - started) / 1_000_000);
	}

	private static List<Line> choose(Sampler.Grid grid, int sea, long seed) {
		int n = grid.samples();
		short[] heights = grid.heights();
		Random random = new Random(seed);
		List<Line> lines = new ArrayList<>();
		for (int i = 0; i < CANDIDATES; i++) {
			int row = random.nextInt(n);
			int top = Integer.MIN_VALUE, water = 0, level = 0;
			for (int p = 0; p < n; p++) {
				int h = heights[row * n + p];
				top = Math.max(top, h);
				if (h < sea - 2) {
					water++;
				} else if (p > 0 && heights[row * n + p - 1] >= sea - 2
						&& Math.abs(h - heights[row * n + p - 1]) <= 2) {
					level++;
				}
			}
			double waterShare = (double) water / n, levelShare = (double) level / n;
			double score = (top - sea) + (waterShare >= 0.05 && waterShare <= 0.5 ? 150 : 0)
					+ (levelShare >= 0.2 ? 100 : 0);
			lines.add(new Line(row, score));
		}
		lines.sort((a, b) -> Double.compare(b.score(), a.score()));
		List<Line> kept = new ArrayList<>();
		for (Line line : lines) {
			if (kept.size() < CUTS && kept.stream().noneMatch(k -> Math.abs(k.row() - line.row()) < n / 8)) {
				kept.add(line);
			}
		}
		return kept;
	}

	private static byte[] cells(Sampler.Generator source, ForkJoinPool pool, int x0, int z, int length) {
		NoiseSettings noise = source.noise();
		NoiseGeneratorSettings settings = source.settings();
		BlockState defaultBlock = settings.defaultBlock();
		int height = noise.height();
		byte[] cells = new byte[length * height];
		pool.submit(() -> IntStream.range(0, (length + TILE - 1) / TILE).parallel().forEach(tile -> {
			int first = tile * TILE, size = Math.min(TILE, length - first);
			DensityVolume volume = new DensityVolume(size, height, 1, x0 + first, noise.minY(), z, 1, 1, 1);
			try (NoiseChunk chunk = new NoiseChunk(source.randomState(), null, settings,
					source.fluidPicker().get(), Blender.empty(), volume)) {
				Aquifer aquifer = chunk.aquifer();
				DensitySampler.Bound finalDensity = chunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
				for (int ix = 0; ix < size; ix++) {
					int x = volume.blockX(ix);
					DensityVolume column = new DensityVolume(1, height, 1, x, noise.minY(), z);
					try (ScopedDensityBuffer density = finalDensity.sampleVolume(column)) {
						for (int iy = 0; iy < height; iy++) {
							BlockState block = aquifer.computeSubstance(x, column.blockY(iy), z,
									density.get(column.indexUnchecked(0, iy, 0)));
							if (block == null) {
								block = defaultBlock;
							}
							byte cell = block.is(Blocks.WATER) ? WATER : block.is(Blocks.LAVA) ? LAVA
									: block.isAir() ? AIR : ROCK;
							cells[(height - 1 - iy) * length + first + ix] = cell;
						}
					}
				}
			}
		})).join();
		return cells;
	}
}
