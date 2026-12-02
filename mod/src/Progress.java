package exploration.preview;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

final class Progress implements AutoCloseable {
	static final short UNKNOWN = -1;

	record Partial(int samples, int step, int origin, short[] heights, short[] biomes, List<Holder<Biome>> biomeList,
			JsonObject world) {
	}

	private final Path out;
	private final ScheduledExecutorService writer;
	private final AtomicInteger done = new AtomicInteger();
	private volatile String pass = "";
	private volatile int step;
	private volatile int total;
	private volatile Partial partial;
	private String written = "";
	private int partialWritten = -1;
	private long partialAt;

	Progress(Path out) {
		this.out = out;
		this.writer = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "world-preview progress");
			thread.setDaemon(true);
			return thread;
		});
		writer.scheduleWithFixedDelay(this::write, 500, 500, TimeUnit.MILLISECONDS);
	}

	void begin(String pass, int step, int total, Partial partial) {
		this.done.set(0);
		this.step = step;
		this.total = total;
		this.partial = partial;
		this.pass = pass;
		write();
	}

	void tileDone() {
		done.incrementAndGet();
	}

	private synchronized void write() {
		JsonObject json = new JsonObject();
		json.addProperty("pass", pass);
		json.addProperty("step", step);
		json.addProperty("done", done.get());
		json.addProperty("total", total);
		String text = json.toString();
		if (!text.equals(written) && replace(out.resolve("progress.json"), text.getBytes(StandardCharsets.UTF_8))) {
			written = text;
		}
		writePartial();
	}

	private void writePartial() {
		Partial p = partial;
		int now = done.get();
		if (p == null || now == partialWritten || System.nanoTime() - partialAt < 1_000_000_000L) {
			return;
		}
		ByteBuffer heights = ByteBuffer.allocate(p.heights().length * 2).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer biomes = ByteBuffer.allocate(p.biomes().length * 2).order(ByteOrder.LITTLE_ENDIAN);
		for (short height : p.heights()) {
			heights.putShort(height);
		}
		for (short biome : p.biomes()) {
			biomes.putShort(biome);
		}
		JsonObject json = p.world().deepCopy();
		json.addProperty("done", now);
		json.addProperty("total", total);
		// The json last: its presence tells a reader the two binary files beside it are whole.
		if (replace(out.resolve("partial-heights.bin"), heights.array())
				&& replace(out.resolve("partial-biomes.bin"), biomes.array())
				&& replace(out.resolve("partial.json"), json.toString().getBytes(StandardCharsets.UTF_8))) {
			partialWritten = now;
			partialAt = System.nanoTime();
		}
	}

	static JsonObject world(Sampler.Generator source, int samples, int step, int origin, List<Holder<Biome>> biomeList) {
		JsonObject json = new JsonObject();
		json.addProperty("samples", samples);
		json.addProperty("step", step);
		json.addProperty("originX", origin);
		json.addProperty("originZ", origin);
		json.addProperty("seaLevel", source.generator().getSeaLevel());
		json.addProperty("minY", source.level().getMinY());
		json.addProperty("maxY", source.level().getMaxY());
		JsonArray list = new JsonArray();
		for (Holder<Biome> biome : biomeList) {
			JsonObject entry = new JsonObject();
			entry.addProperty("id", biome.getRegisteredName());
			entry.addProperty("temperature", biome.value().getBaseTemperature());
			list.add(entry);
		}
		json.add("biomes", list);
		return json;
	}

	private static boolean replace(Path target, byte[] bytes) {
		try {
			OutFile.write(target, bytes);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	@Override
	public void close() {
		writer.shutdownNow();
		try {
			writer.awaitTermination(2, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
