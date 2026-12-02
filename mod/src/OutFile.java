package exploration.preview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

// A .json that announces .bin files must be written after them.
final class OutFile {
	private OutFile() {
	}

	static void write(Path target, byte[] bytes) throws IOException {
		Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
		try {
			Files.write(temporary, bytes);
			Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException | RuntimeException e) {
			try {
				Files.deleteIfExists(temporary);
			} catch (IOException ignored) {
			}
			throw e;
		}
	}

	static void write(Path target, String text) throws IOException {
		write(target, text.getBytes(StandardCharsets.UTF_8));
	}
}
