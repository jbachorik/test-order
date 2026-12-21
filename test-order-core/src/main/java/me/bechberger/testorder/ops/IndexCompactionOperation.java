package me.bechberger.testorder.ops;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import me.bechberger.testorder.DependencyMap;
import me.bechberger.testorder.PersistenceSupport;
import me.bechberger.testorder.changes.NativeChangeDetector;

/**
 * Index compaction operation to rebuild index from .deps files. Useful for
 * cleaning stale entries or fixing corrupted index files.
 */
public final class IndexCompactionOperation {

	private IndexCompactionOperation() {
	}

	/**
	 * Rebuild index from all .deps files in a directory. Merges all test
	 * dependencies and writes a new index file.
	 *
	 * @param depsDir
	 *            directory containing .deps files
	 * @param outputFile
	 *            path to write compacted index
	 * @param log
	 *            logger for messages
	 * @return result with before/after statistics
	 * @throws IOException
	 *             if read/write fails
	 */
	public static CompactionResult compact(Path depsDir, Path outputFile, PluginLog log) throws IOException {
		return PersistenceSupport.withFileLock(outputFile, () -> compactUnderLock(depsDir, outputFile, log));
	}

	private static CompactionResult compactUnderLock(Path depsDir, Path outputFile, PluginLog log) throws IOException {
		if (!Files.exists(depsDir)) {
			log.warn("Deps directory not found: " + depsDir + "\nRun: mvn test -Dtestorder.mode=learn");
			return new CompactionResult(0, 0, 0, "No .deps directory");
		}

		// Count .deps files
		long depsFileCount;
		try (var stream = Files.list(depsDir)) {
			depsFileCount = stream.filter(p -> p.getFileName().toString().endsWith(".deps")).count();
		}

		if (depsFileCount == 0) {
			log.info("No .deps files found in " + depsDir);
			log.info("Run: mvn test -Dtestorder.mode=learn");
			return new CompactionResult(0, 0, 0, "No .deps files");
		}

		log.info("Compacting index from " + depsFileCount + " .deps files");

		// Use DependencyMap.aggregate to merge all dependencies
		DependencyMap mergedMap = DependencyMap.aggregate(depsDir);
		long afterClasses = mergedMap.size();

		// Get before state if index exists
		long beforeSize = 0;
		long beforeClasses = 0;
		if (Files.exists(outputFile)) {
			beforeSize = Files.size(outputFile);
			try {
				beforeClasses = DependencyMap.load(outputFile).size();
			} catch (IOException e) {
				log.debug("Could not read existing index: " + e.getMessage());
			}
		}

		if (afterClasses == 0) {
			log.warn("No test classes found in .deps files");
			return new CompactionResult(beforeClasses, afterClasses, 0, "No test classes to index");
		}

		// Native edges (v2 path-keyed deps) live only in the binary index — the .deps
		// files never carry them. Carry them over from the existing index so compaction
		// does not silently drop the native test→file edges until the next collect run.
		DependencyMap previousIndex = null;
		if (Files.exists(outputFile)) {
			try {
				previousIndex = DependencyMap.load(outputFile);
			} catch (IOException e) {
				beforeClasses = -1;
			}
		}
		if (Files.exists(outputFile)) {
			if (previousIndex == null) {
				// The existing index is the only persisted copy of the native edges.
				// Replacing it after a read failure would make that loss permanent —
				// fail compaction instead; rebuilding is an explicit user action.
				throw new IOException("Cannot compact: existing index " + outputFile + " is unreadable ("
						+ "load failed) — fix or remove it explicitly before compacting, "
						+ "otherwise native coverage edges would be lost");
			}
			DependencyMap previous = previousIndex;
			Map<String, Set<String>> nativeDeps = new java.util.LinkedHashMap<>();
			Set<String> currentTests = mergedMap.testClasses();
			Set<String> droppedNativeTests = new java.util.TreeSet<>();
			int nativeEdgeCount = 0;
			int droppedEdgeCount = 0;
			int unmarkedPathCount = 0;
			int absoluteNativeCount = 0;
			for (String test : previous.testClasses()) {
				Set<String> paths = new java.util.TreeSet<>();
				for (String dep : previous.get(test)) {
					if (previous.isNativeUnit(dep)) {
						if (NativeChangeDetector.isAbsoluteNativeKey(dep)) {
							absoluteNativeCount++;
						} else {
							paths.add(dep);
						}
					} else if (NativeChangeDetector.looksPathLike(dep)) {
						unmarkedPathCount++;
					}
				}
				if (!paths.isEmpty()) {
					// .deps absence is not proof a test is gone: native collect creates
					// coverage-only entries with no .deps file. Preserve their edges
					// and report the count of such carried-over tests separately.
					if (!currentTests.contains(test)) {
						droppedNativeTests.add(test);
						droppedEdgeCount += paths.size();
					}
					nativeDeps.put(test, paths);
					nativeEdgeCount += paths.size();
				}
			}
			if (!nativeDeps.isEmpty()) {
				// Coverage-only tests (created by native collect without a .deps
				// entry) must be inserted explicitly: withAugmentation only merges
				// into keys already present in the rebuilt map.
				for (String test : droppedNativeTests) {
					mergedMap.put(test, nativeDeps.get(test));
				}
				mergedMap = mergedMap.withNativeAugmentation(nativeDeps);
				log.info("Preserved " + nativeEdgeCount + " native edge(s) from the previous index"
						+ (droppedNativeTests.isEmpty()
								? ""
								: " (including " + droppedEdgeCount + " edge(s) for " + droppedNativeTests.size()
										+ " coverage-only test class(es))"));
			}
			if (!droppedNativeTests.isEmpty()) {
				log.info("Carried over " + droppedNativeTests.size()
						+ " coverage-only test class(es) with no rebuilt .deps entry; rerun native collect to reconcile.");
			}
			if (absoluteNativeCount > 0) {
				log.warn("Skipped " + absoluteNativeCount + " absolute native unit key(s) from the previous index");
			}
			if (unmarkedPathCount > 0) {
				log.warn("Did not preserve " + unmarkedPathCount
						+ " unmarked path-like dependency value(s); run native collect to repopulate native edges");
			}
		}

		// Write new index
		Path parentDir = outputFile.toAbsolutePath().getParent();
		if (parentDir != null) {
			Files.createDirectories(parentDir);
		}
		mergedMap.save(outputFile);
		long afterSize = Files.size(outputFile);

		log.info("Compaction complete:");
		log.info("  Before: " + beforeClasses + " test classes (" + formatBytes(beforeSize) + ")");
		log.info("  After:  " + afterClasses + " test classes (" + formatBytes(afterSize) + ")");
		log.info("  Saved index to: " + outputFile.toAbsolutePath());

		String change = beforeClasses == 0
				? "Initial index creation"
				: (afterClasses > beforeClasses
						? "Added " + (afterClasses - beforeClasses) + " new tests"
						: (afterClasses < beforeClasses
								? "Removed " + (beforeClasses - afterClasses) + " stale tests"
								: "No changes"));

		return new CompactionResult(beforeClasses, afterClasses, afterSize, change);
	}

	/**
	 * Statistics from a compaction operation.
	 */
	public record CompactionResult(long beforeTestCount, long afterTestCount, long newIndexSize, String description) {

		public boolean hasChanges() {
			return beforeTestCount != afterTestCount;
		}

		public long addedTests() {
			return Math.max(0, afterTestCount - beforeTestCount);
		}

		public long removedTests() {
			return Math.max(0, beforeTestCount - afterTestCount);
		}
	}

	private static String formatBytes(long bytes) {
		if (bytes <= 0)
			return "0 B";
		final String[] units = new String[]{"B", "KB", "MB", "GB"};
		int digitGroups = Math.min((int) (Math.log10(bytes) / Math.log10(1024)), units.length - 1);
		return String.format(java.util.Locale.US, "%.1f %s", bytes / Math.pow(1024, digitGroups), units[digitGroups]);
	}
}
