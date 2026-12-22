package me.bechberger.testorder.nativecov;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import me.bechberger.testorder.TestOrderLogger;

/**
 * Scans native source roots for JNI exported functions and demangles the
 * mechanical {@code Java_<class>_<method>} naming into {@code FQCN#method}
 * member keys.
 *
 * <p>
 * Mangling rules (JNI spec): segments are separated by {@code _}; a literal
 * {@code _} inside a name is escaped as {@code _1}; overloaded methods carry a
 * signature suffix after a double underscore. The parse is mechanical — an
 * exported name whose class part mixes separators ambiguously (e.g. nested
 * classes vs. underscore-containing packages) may demangle to an FQCN that
 * matches no Java member; such entries simply never intersect with the
 * MEMBER-mode dependency index and are harmless.
 */
public final class JniExportScanner {

	/** Matches JNI export identifiers inside native source text. */
	private static final Pattern JNI_FUNCTION = Pattern.compile("\\bJava_[A-Za-z][A-Za-z0-9_]*");

	/**
	 * Files larger than this are skipped (a 5 MB source file is not a JNI map
	 * source).
	 */
	private static final int MAX_FILE_BYTES = 5_000_000;

	private JniExportScanner() {
	}

	/**
	 * Demangles a JNI export identifier (the full {@code Java_...} name) into a
	 * {@code FQCN#methodName} member key, or {@code null} when the name cannot be
	 * demangled.
	 */
	public static String demangle(String jniName) {
		if (jniName == null || !jniName.startsWith("Java_")) {
			return null;
		}
		String body = jniName.substring("Java_".length());
		// Strip the overload signature suffix ("...__II" → "..._method").
		// The delimiter is "__" followed by a parameter-type encoding character
		// (I J Z B C S F D L [ or end), NOT "__1" which is an escaped underscore
		// inside the method name (e.g. Java_Foo__1run → method `_run`).
		int overload = findOverloadDelimiter(body);
		if (overload >= 0) {
			body = body.substring(0, overload);
		}
		// Token-scan: "_1" is a literal underscore inside the current segment,
		// "_0hhhh" is a unicode escape for the character, any other "_" ends
		// the current segment.
		List<String> segments = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		for (int i = 0; i < body.length(); i++) {
			char c = body.charAt(i);
			if (c == '_') {
				if (i + 2 < body.length() && body.charAt(i + 1) == '0') {
					// _0hhhh: unicode escape — decode and append to the current segment
					if (i + 5 < body.length()) {
						try {
							int cp = Integer.parseInt(body.substring(i + 2, i + 6), 16);
							current.append((char) cp);
							i += 5;
							continue;
						} catch (NumberFormatException ignored) {
							// fall through to separator handling
						}
					}
				}
				if (i + 1 < body.length() && body.charAt(i + 1) == '1') {
					current.append('_');
					i++;
				} else {
					if (current.length() == 0) {
						return null; // empty segment — not a valid mangled name
					}
					segments.add(current.toString());
					current.setLength(0);
				}
			} else if (Character.isJavaIdentifierPart(c)) {
				current.append(c);
			} else {
				return null;
			}
		}
		if (current.length() == 0 || segments.isEmpty()) {
			return null; // method name missing or no class segments
		}
		segments.add(current.toString());
		String method = segments.get(segments.size() - 1);
		String clazz = String.join(".", segments.subList(0, segments.size() - 1));
		return clazz + "#" + method;
	}

	/**
	 * Finds the overload-signature delimiter: the first {@code __} followed by a
	 * JNI parameter-type encoding start — a raw type char (I J Z B C S F D L), an
	 * escaped array marker {@code _3} (JNI escapes {@code [} as {@code _3}), or end
	 * of string. {@code __} followed by other escapes ({@code _0hhhh} unicode,
	 * {@code _1}/{@code _2}) is part of the method name, not a delimiter.
	 */
	private static int findOverloadDelimiter(String body) {
		int idx = 0;
		while ((idx = body.indexOf("__", idx)) >= 0) {
			int after = idx + 2;
			if (after >= body.length()) {
				return idx; // trailing __ — treat as delimiter
			}
			char next = body.charAt(after);
			if (next == 'I' || next == 'J' || next == 'Z' || next == 'B' || next == 'C' || next == 'S' || next == 'F'
					|| next == 'D' || next == 'L' || next == '[') {
				return idx;
			}
			if (next == '_' && after + 1 < body.length() && body.charAt(after + 1) == '3') {
				// __ followed by _3: escaped [ starting an array parameter signature
				return idx;
			}
			idx = after;
		}
		return -1;
	}

	/**
	 * Scans all declared native source roots for JNI exports.
	 *
	 * @param projectRoot
	 *            project root; file keys are produced via
	 *            {@link me.bechberger.testorder.changes.NativeChangeDetector#nativeKey}
	 * @param sourceRoots
	 *            declared native source roots
	 * @return map of native file key → set of demangled {@code FQCN#method} keys
	 */
	public static Map<String, Set<String>> scan(Path projectRoot, List<Path> sourceRoots) {
		return scan(projectRoot, sourceRoots, null);
	}

	/**
	 * Scans for JNI exports, optionally skipping files whose unit key is not in
	 * {@code compiledKeys} (used by compiled-source scoping to avoid reading
	 * sources outside the compiled inventory). {@code null} scans everything.
	 */
	public static Map<String, Set<String>> scan(Path projectRoot, List<Path> sourceRoots, Set<String> compiledKeys) {
		Map<String, Set<String>> exports = new TreeMap<>();
		for (Path root : sourceRoots) {
			if (root == null || !Files.isDirectory(root)) {
				continue;
			}
			// Walk the real target (Files.walk does not descend into a symlinked
			// root); keys stay in the DECLARED-root form so they match the gcov
			// artifacts and change detection.
			Path walkRoot;
			try {
				walkRoot = root.toRealPath();
			} catch (IOException e) {
				walkRoot = root.toAbsolutePath().normalize();
			}
			List<Path> files;
			try (Stream<Path> walk = Files.walk(walkRoot)) {
				files = walk.filter(Files::isRegularFile).toList();
			} catch (IOException e) {
				TestOrderLogger.warn("Failed to scan native root {} for JNI exports: {}", root, e.getMessage());
				continue;
			}
			for (Path file : files) {
				String name = file.getFileName().toString();
				if (!me.bechberger.testorder.changes.NativeChangeDetector.isNativeSourceFile(name)) {
					continue;
				}
				Path declaredFile = root.resolve(walkRoot.relativize(file));
				if (compiledKeys != null) {
					String key = me.bechberger.testorder.changes.NativeChangeDetector.nativeKey(projectRoot,
							declaredFile);
					if (!compiledKeys.contains(key)) {
						continue;
					}
				}
				try {
					if (Files.size(file) > MAX_FILE_BYTES) {
						continue;
					}
					// UTF-8 with replacement: valid UTF-8 keeps its identifier boundaries,
					// malformed files no longer abort scanning (the String constructor
					// replaces malformed sequences with U+FFFD, which is not a word char).
					Set<String> found = scanFile(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
					if (!found.isEmpty()) {
						exports.computeIfAbsent(me.bechberger.testorder.changes.NativeChangeDetector
								.nativeKey(projectRoot, declaredFile), k -> new TreeSet<>()).addAll(found);
					}
				} catch (IOException e) {
					TestOrderLogger.warn("Failed to read {} for JNI export scan: {}", file, e.getMessage());
				}
			}
		}
		return exports;
	}

	/**
	 * Visible for testing: extracts demangled member keys from one source file's
	 * text.
	 */
	public static Set<String> scanFile(String source) {
		Set<String> result = new TreeSet<>();
		Matcher m = JNI_FUNCTION.matcher(source);
		while (m.find()) {
			String demangled = demangle(m.group());
			if (demangled != null) {
				result.add(demangled);
			}
		}
		return result;
	}
}
