package exploration.preview;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

final class Structures {
	// maxDepth is private in the game; null when it cannot be read.
	private static final Field JIGSAW_DEPTH = jigsawDepth();

	private Structures() {
	}

	private record Entry(String id, String set, String step) {
	}

	private record Candidate(Holder<StructureSet> set, int chunkX, int chunkZ) {
	}

	private record Context(Sampler.Generator source, ChunkGeneratorStructureState state, RegistryAccess access,
			StructureTemplateManager templates, Map<Entry, Integer> indexOf) {
	}

	private static Entry entryOf(StructureSet.StructureSelectionEntry entry, Holder<StructureSet> set) {
		return new Entry(entry.structure().getRegisteredName(), set.getRegisteredName(),
				entry.structure().value().step().getSerializedName());
	}

	static void write(MinecraftServer server, Path out, Sampler.Generator source, Sampler.Grid grid,
			ForkJoinPool pool) throws IOException {
		long started = System.nanoTime();
		ChunkGeneratorStructureState state = source.level().getChunkSource().getGeneratorState();
		int min = grid.origin(), max = grid.origin() + grid.samples() * grid.step();
		int chunk0 = Math.floorDiv(min, 16), chunk1 = Math.floorDiv(max - 1, 16);

		List<Entry> entries = new ArrayList<>();
		Map<Entry, Integer> indexOf = new HashMap<>();
		List<Candidate> candidates = new ArrayList<>();
		boolean enabled = server.getWorldGenSettings().options().generateStructures();
		for (Holder<StructureSet> set : enabled ? state.possibleStructureSets() : List.<Holder<StructureSet>>of()) {
			for (StructureSet.StructureSelectionEntry entry : set.value().structures()) {
				Entry e = entryOf(entry, set);
				if (!indexOf.containsKey(e)) {
					indexOf.put(e, entries.size());
					entries.add(e);
				}
			}
			candidates(state, set, chunk0, chunk1, candidates);
		}

		Context context = new Context(source, state, server.registryAccess(), server.getStructureTemplateManager(),
				indexOf);
		int[][] found = new int[candidates.size()][];
		boolean[] failed = new boolean[candidates.size()];
		AtomicInteger next = new AtomicInteger();
		pool.submit(() -> IntStream.range(0, pool.getParallelism()).parallel().forEach(worker -> {
			for (int i = next.getAndIncrement(); i < candidates.size(); i = next.getAndIncrement()) {
				try {
					found[i] = tryChunk(context, candidates.get(i));
				} catch (RuntimeException e) {
					failed[i] = true;
				}
			}
		})).join();
		// The game's template caches are plain maps that threads can break (seen as ConcurrentModificationException): retry serially.
		int failures = 0;
		for (int i = 0; i < candidates.size(); i++) {
			if (failed[i]) {
				Candidate candidate = candidates.get(i);
				try {
					found[i] = tryChunk(context, candidate);
				} catch (RuntimeException e) {
					if (failures++ == 0) {
						WorldPreview.LOG.warn("World preview (structures): {} at chunk {} {} left out",
								candidate.set().getRegisteredName(), candidate.chunkX(), candidate.chunkZ(), e);
					}
				}
			}
		}

		JsonArray list = new JsonArray();
		for (Entry e : entries) {
			JsonObject entry = new JsonObject();
			entry.addProperty("id", e.id());
			entry.addProperty("set", e.set());
			entry.addProperty("step", e.step());
			list.add(entry);
		}
		JsonArray points = new JsonArray();
		for (int[] point : found) {
			if (point != null && point[1] >= min && point[1] < max && point[2] >= min && point[2] < max) {
				JsonArray row = new JsonArray();
				row.add(point[0]);
				row.add(point[1]);
				row.add(point[2]);
				points.add(row);
			}
		}
		JsonObject json = new JsonObject();
		json.add("structures", list);
		json.add("points", points);
		OutFile.write(out.resolve("structures.json"), new GsonBuilder().create().toJson(json));
		WorldPreview.LOG.info("World preview (structures): {} starts of {} structures, {} chunks tried, {} left out, {} ms",
				points.size(), entries.size(), candidates.size(), failures, (System.nanoTime() - started) / 1_000_000);
	}

	private static void candidates(ChunkGeneratorStructureState state, Holder<StructureSet> set, int chunk0,
			int chunk1, List<Candidate> into) {
		StructurePlacement placement = set.value().placement();
		if (placement instanceof RandomSpreadStructurePlacement spread) {
			int spacing = spread.spacing();
			for (int rz = Math.floorDiv(chunk0, spacing); rz <= Math.floorDiv(chunk1, spacing); rz++) {
				for (int rx = Math.floorDiv(chunk0, spacing); rx <= Math.floorDiv(chunk1, spacing); rx++) {
					ChunkPos pos = spread.getPotentialStructureChunk(state.getLevelSeed(), rx * spacing, rz * spacing);
					add(state, set, placement, pos.x(), pos.z(), chunk0, chunk1, into);
				}
			}
		} else if (placement instanceof ConcentricRingsStructurePlacement rings) {
			for (ChunkPos pos : state.getRingPositionsFor(rings)) {
				add(state, set, placement, pos.x(), pos.z(), chunk0, chunk1, into);
			}
		} else {
			WorldPreview.LOG.info("World preview (structures): {} has a placement of its own, every chunk asked",
					set.getRegisteredName());
			for (int z = chunk0; z <= chunk1; z++) {
				for (int x = chunk0; x <= chunk1; x++) {
					add(state, set, placement, x, z, chunk0, chunk1, into);
				}
			}
		}
	}

	private static void add(ChunkGeneratorStructureState state, Holder<StructureSet> set, StructurePlacement placement,
			int x, int z, int chunk0, int chunk1, List<Candidate> into) {
		if (x >= chunk0 && x <= chunk1 && z >= chunk0 && z <= chunk1 && placement.isStructureChunk(state, x, z)) {
			into.add(new Candidate(set, x, z));
		}
	}

	private static int[] tryChunk(Context context, Candidate candidate) {
		ChunkPos pos = new ChunkPos(candidate.chunkX(), candidate.chunkZ());
		ChunkGeneratorStructureState state = context.state();
		Climate.Sampler climate = state.randomState().createClimateSampler(SamplerContext.builder().enableCaches().build());
		List<StructureSet.StructureSelectionEntry> entries = candidate.set().value().structures();
		if (entries.size() == 1) {
			return tryStructure(context, candidate, entries.get(0), pos, climate);
		}
		List<StructureSet.StructureSelectionEntry> left = new ArrayList<>(entries);
		WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
		random.setLargeFeatureSeed(state.getLevelSeed(), pos.x(), pos.z());
		int total = 0;
		for (StructureSet.StructureSelectionEntry entry : left) {
			total += entry.weight();
		}
		while (!left.isEmpty()) {
			int draw = random.nextInt(total), k = 0;
			for (StructureSet.StructureSelectionEntry entry : left) {
				draw -= entry.weight();
				if (draw < 0) {
					break;
				}
				k++;
			}
			StructureSet.StructureSelectionEntry entry = left.get(k);
			int[] point = tryStructure(context, candidate, entry, pos, climate);
			if (point != null) {
				return point;
			}
			left.remove(k);
			total -= entry.weight();
		}
		return null;
	}

	private static int[] tryStructure(Context context, Candidate candidate, StructureSet.StructureSelectionEntry entry,
			ChunkPos pos, Climate.Sampler climate) {
		Structure structure = entry.structure().value();
		Sampler.Generator source = context.source();
		Structure.GenerationContext generation = new Structure.GenerationContext(context.access(), source.generator(),
				source.generator().getBiomeSource(), climate, context.state().randomState(), context.templates(),
				context.state().getLevelSeed(), pos, source.level(), structure.biomes()::contains);
		return structure.findValidGenerationPoint(generation)
				.filter(stub -> hasStartPiece(structure)
						|| new StructureStart(structure, pos, 0, stub.getPiecesBuilder().build()).isValid())
				.map(stub -> new int[] {
						context.indexOf().get(entryOf(entry, candidate.set())),
						stub.position().getX(), stub.position().getZ() })
				.orElse(null);
	}

	// A jigsaw structure deeper than 0 always hands its start piece to the builder first, in the game and in Lithostitched.
	private static boolean hasStartPiece(Structure structure) {
		if (!(structure instanceof JigsawStructure) || JIGSAW_DEPTH == null) {
			return false;
		}
		try {
			return JIGSAW_DEPTH.getInt(structure) > 0;
		} catch (IllegalAccessException e) {
			return false;
		}
	}

	private static Field jigsawDepth() {
		try {
			Field field = JigsawStructure.class.getDeclaredField("maxDepth");
			field.setAccessible(true);
			return field;
		} catch (ReflectiveOperationException | RuntimeException e) {
			WorldPreview.LOG.warn("World preview (structures): the depth of jigsaw structures cannot be read, "
					+ "their pieces are built", e);
			return null;
		}
	}
}
