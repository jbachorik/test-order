package me.bechberger.testorder.gradle;

import org.gradle.api.Project;
import org.gradle.api.Action;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.invocation.Gradle;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Nested;

/**
 * Extension DSL for the test-order Gradle plugin.
 * <p>
 * Usage in build.gradle:
 * <pre>
 * testOrder {
 *     mode = "auto"               // auto | learn | order | optimize | skip
 *     instrumentationMode = "MEMBER" // MEMBER (default) | CLASS | METHOD | FULL
 *     includePackages = ""         // comma-separated package prefixes (auto-detected if empty)
 *     changeMode = "auto"          // auto | since-last-run | since-last-commit | uncommitted | explicit
 * }
 * </pre>
 */
public abstract class TestOrderExtension {

    // ---- Mode ----

    /**
     * Operational mode: auto, learn, order, optimize, or skip.
     * <p>
     * Resolution precedence (highest wins):
     * <ol>
     *   <li>CLI system property: {@code -Dtestorder.mode=learn}</li>
     *   <li>Gradle project property: {@code -Ptestorder.mode=learn}</li>
     *   <li>Per-task override: {@code -Dtestorder.mode.integrationTest=order}</li>
     *   <li>This DSL property</li>
     *   <li>Auto-detection (order if index exists, learn otherwise)</li>
     * </ol>
     */
    public abstract Property<String> getMode();

    /** Instrumentation mode: MEMBER (default), CLASS, METHOD, FULL. */
    public abstract Property<String> getInstrumentationMode();

    /**
     * Instrumentation strategy: "offline" (default, build-time — faster, no per-fork agent
     * overhead) or "online" (agent-based, instruments at class load time in each fork).
     */
    public abstract Property<String> getInstrumentation();

    /**
     * LZ4 compression level for index writes: "fast" (default — 10-50x faster writes,
     * ~5-15% larger files) or "hc" (high compression, smallest files).
     */
    public abstract Property<String> getCompression();

    // ---- Paths ----

    /** Binary dependency index file (.test-order/test-dependencies.lz4). */
    public abstract RegularFileProperty getIndexFile();

    /** State file for durations, failures, and run history (.test-order/state.lz4). */
    public abstract RegularFileProperty getStateFile();

    /** Directory for .deps text files produced in learn mode. */
    public abstract DirectoryProperty getDepsDir();

    /** Source hash file for since-last-run change detection. */
    public abstract RegularFileProperty getHashFile();

    /** Test source hash file. */
    public abstract RegularFileProperty getTestHashFile();

    /** Per-method hash file. */
    public abstract RegularFileProperty getMethodHashFile();

    /** Per-file hash file for declared native source roots (native change detection). */
    public abstract RegularFileProperty getNativeHashFile();

    /** Compiled-bytecode hash file (per-class + per-method bytecode SHA-256). */
    public abstract RegularFileProperty getBytecodeHashFile();

    /** Enable bytecode-level change detection at order time. Default: true. */
    public abstract Property<Boolean> getBytecodeChangeDetectionEnabled();

    /** Augment the recorded dependency map with edges from test bytecode. Default: true. */
    public abstract Property<Boolean> getBytecodeAugmentDependencyMapEnabled();

    // ---- Change Detection ----

    /**
     * Change detection mode:
     * <ul>
     *   <li><b>uncommitted</b> (default) — detects changes via {@code git diff} against HEAD</li>
     *   <li><b>since-last-run</b> — compares source hashes against the last test-order run</li>
     *   <li><b>since-last-commit</b> — detects changes since the last git commit</li>
     *   <li><b>explicit</b> — uses only the classes specified in changedClasses/changedTestClasses</li>
     *   <li><b>auto</b> — alias for uncommitted (uses git if available, falls back to since-last-run)</li>
     * </ul>
     */
    public abstract Property<String> getChangeMode();

    /**
     * Explicit changed production source class FQCNs (comma-separated). Only used when
     * changeMode=explicit. Used for dependency-overlap scoring: tests whose dependencies
     * include one of these classes receive a higher priority score.
     * <p>
     * <b>Note:</b> Validation of these classes against the dependency index can only happen
     * at execution time (not configuration time) because the index may not yet exist
     * during Gradle's configuration phase. Use {@code testOrderValidateConfig} or run
     * with {@code --info} to see validation warnings.
     */
    public abstract Property<String> getChangedClasses();

    /**
     * Explicit changed test class FQCNs (comma-separated). Used for CI integrations that
     * detect changed test files externally. These receive a "changed test" bonus score.
     */
    public abstract Property<String> getChangedTestClasses();

    // ---- Instrumentation ----

    /** Comma-separated package prefixes to instrument. Auto-detected from src/main/java if empty. */
    public abstract Property<String> getIncludePackages();

    /**
     * Whether to auto-detect packages from project groupId when source scanning finds nothing.
     * When true and includePackages is empty, the plugin scans src/main/java for top-level packages.
     * If no packages are found (e.g. empty source root), it falls back to the project's groupId
     * as the instrumentation package filter. Set to false to disable this fallback.
     */
    public abstract Property<Boolean> getFilterByGroupId();

    /** Path for verbose agent logging (empty = disabled). */
    public abstract Property<String> getVerboseFile();

    // ---- Ordering ----

    /** Whether method-level ordering is enabled. */
    public abstract Property<Boolean> getMethodOrderingEnabled();

    /** Optional weights override file path. */
    public abstract Property<String> getWeightsFile();

    /**
     * Number of top-scored tests to always select.
     * Use -1 (default) to include all change-affected tests.
     * Use 0 to rely only on selectRandomM for selection.
     */
    public abstract Property<Integer> getSelectTopN();

    /**
     * Number of diverse fast tests to additionally select in auto/order mode.
     * Default: 10 (matches Maven {@code AutoMojo}).
     * For the {@code testOrderAffected} task, use {@link #getAffectedSelectRandomM()} instead.
     */
    public abstract Property<Integer> getSelectRandomM();

    /**
     * Number of diverse fast tests to additionally select in {@code testOrderAffected}.
     * Default: 0 (matches Maven {@code AffectedMojo}).
     * Set this to override the affected-task default independently of {@code selectRandomM}.
     */
    public abstract Property<Integer> getAffectedSelectRandomM();

    /** Optional random seed for deterministic selection. */
    public abstract Property<Long> getSelectSeed();

    /** File containing the selected test classes. */
    public abstract RegularFileProperty getSelectedFile();

    /** File containing deferred test classes for run-remaining. */
    public abstract RegularFileProperty getRemainingFile();

    // ---- Tiered CI ----

    /** Fraction of remaining test duration budget allocated to tier 2 (0–1). */
    public abstract Property<Double> getTieredTier2Fraction();

    /** If true, tier 2 selects by cumulative duration budget; if false, by count fraction. */
    public abstract Property<Boolean> getTieredWeightByDuration();

    /** Output file for tier-1 test class list. */
    public abstract RegularFileProperty getTieredTier1File();

    /** Output file for tier-2 test class list. */
    public abstract RegularFileProperty getTieredTier2File();

    /** Output file for tier-3 test class list. */
    public abstract RegularFileProperty getTieredTier3File();

    // ---- Scoring Weights ----

    public abstract Property<Integer> getScoreNewTest();
    public abstract Property<Integer> getScoreChangedTest();
    public abstract Property<Integer> getScoreMaxFailure();
    public abstract Property<Integer> getScoreSpeed();
    public abstract Property<Integer> getScoreSpeedPenalty();
    public abstract Property<Integer> getScoreDepOverlap();
    public abstract Property<Integer> getScoreChangeComplexity();
    public abstract Property<Integer> getScoreStaticFieldBonus();
    public abstract Property<Integer> getScoreCoverageBonus();
    public abstract Property<Integer> getScoreKillRateBonus();
    public abstract Property<Integer> getScorePackageProximityBonus();
    public abstract Property<Integer> getScoreNameMatchBonus();

    // ---- Auto-learn thresholds ----

    /**
     * In auto mode, forces a full re-learn after this many consecutive order-mode
     * runs (0 = disabled, default: 10). Ensures the dependency index stays fresh
     * as the codebase evolves.
     */
    public abstract Property<Integer> getAutoLearnRunThreshold();

    /** In auto mode, force learn when changed-class count reaches this threshold (0 = disabled). */
    public abstract Property<Integer> getAutoLearnDiffThreshold();

    /** In auto mode, run weight optimisation every N order-mode runs (0 = disabled). */
    public abstract Property<Integer> getAutoOptimizeEvery();

    /** Auto-compact the index every N order-mode runs by rebuilding from .deps files (0 = disabled). */
    public abstract Property<Integer> getAutoCompactEvery();

    // ---- Auto-mode behavior ----

    /** Whether to enable Spring context grouping for test scoring. */
    public abstract Property<Boolean> getSpringContextGrouping();

    /**
     * When true, only instrument classes the static call graph identifies as
     * potentially affected by current changes — that is, changed classes plus
     * their transitive callees (up to 4 hops). Default false.
     */
    public abstract Property<Boolean> getSelectiveLearn();

    /**
     * When true, the auto task attaches the learn-mode agent on every run that
     * would otherwise just be ordered, so the dependency index is incrementally
     * refined over time. Combine with {@link #getSelectiveLearn()} to limit
     * instrumentation to changed classes. Default false.
     */
    public abstract Property<Boolean> getAlwaysLearn();

    /** When true, skip all test-order processing. */
    public abstract Property<Boolean> getSkip();

    /**
     * Enable TDD enforcement: new test classes and methods that pass without
     * having failed first are artificially failed with a descriptive error message.
     */
    public abstract Property<Boolean> getTdd();

    /**
     * Explicit override for the main source root directory. When set, replaces
     * automatic detection from the project's source sets. Useful for non-standard
     * project layouts.
     */
    public abstract Property<String> getSourceRoot();

    /**
     * Explicit override for the test source root directory. When set, replaces
     * automatic detection from the project's source sets.
     */
    public abstract Property<String> getTestSourceRoot();

    /**
     * Enable static call-graph analysis during change detection. When true (default),
     * the plugin expands the changed-class set by traversing transitive callers up to
     * {@code staticAnalysisDepth} hops. Disable to fall back to direct dependency
     * overlap only.
     */
    public abstract Property<Boolean> getStaticAnalysisEnabled();

    /**
     * Maximum depth for static call-graph expansion (0–4 hops, default 2).
     * Only applies when {@code staticAnalysisEnabled = true}.
     */
    public abstract Property<Integer> getStaticAnalysisDepth();

    /**
     * In auto mode, whether to run deferred (remaining) tests after selected tests.
     * <p>
     * Default: {@code true} for the regular 'test' task (runs all tests).
     * The standalone 'testOrderAffected' task defaults to {@code false} (matching Maven's
     * affected goal behavior) — use {@code -Dtestorder.auto.runRemaining=true} to override.
     */
    public abstract Property<Boolean> getAutoRunRemaining();

    // ---- Native (C/C++) tests ----

    /**
     * Native test configuration. Declaring this block enables native support:
     * hashing of the declared native source roots for change detection, the
     * {@code testOrderNativeCollect} task, and Java↔native cross-check scoring.
     * <pre>
     * testOrder {
     *     nativeTests {
     *         sourceRoots = files("src/profiling")   // relative to this project; must stay under its directory
     *         coverageDir = layout.buildDirectory.dir("native-coverage") // per-test gcov artifacts
     *         binaries = files("build/native-build/objects") // optional; scopes collection to compiled sources
     *     }
     * }
     * </pre>
     * Relative source roots and relative paths inside coverage artifacts use the
     * directory of the project declaring {@code nativeTests} as their base. Roots
     * outside that directory are ignored with a warning. Native unit keys use the
     * same project-relative base; subprojects sharing an index can have colliding
     * keys, which may select extra tests but does not miss tests.
     */
    @Nested
    public abstract NativeTests getNativeTests();

    /** Configure the native test block (Gradle DSL: {@code nativeTests { ... }}). */
    public void nativeTests(Action<? super NativeTests> action) {
        action.execute(getNativeTests());
    }

    /** Native test configuration (see {@link #getNativeTests()}). */
    public abstract static class NativeTests {
        /**
         * Native source roots (C/C++ source directories) tracked for change detection.
         * Relative roots are resolved against the project declaring {@code nativeTests};
         * roots outside that project directory are ignored with a warning.
         */
        public abstract ConfigurableFileCollection getSourceRoots();

        /**
         * Directory containing per-test native coverage artifacts consumed by
         * {@code testOrderNativeCollect}. Relative covered-file paths in those artifacts
         * are resolved against the project declaring {@code nativeTests}.
         */
        public abstract DirectoryProperty getCoverageDir();

        /**
         * Optional build outputs (directories walked for gcov notes files, or a
         * single binary with a best-effort same-stem notes sibling). When set,
         * {@code testOrderNativeCollect} resolves the sources that were actually
         * compiled into the tested build from the embedded gcov notes paths and
         * scopes the JNI export scan and coverage parsing to them — sources
         * under {@code sourceRoots} that were never compiled (vendored code,
         * stale artifacts) can no longer contribute edges. Scoping is
         * subtractive only: when no notes files are found the collection runs
         * unscoped with a warning, so this can never suppress a real edge.
         */
        public abstract ConfigurableFileCollection getBinaries();
    }

    // ---- Dump ----

    /** Output file for the dump task. If empty, writes to stdout. */
    public abstract Property<String> getDumpOutputFile();

    // ---- Coverage ----

    /** Minimum number of exercising tests for a class to be "well-tested". */
    public abstract Property<Integer> getCoverageThreshold();

    /**
     * Coverage-closure enforcement for the selection tasks (auto / testOrderAffected):
     * when true, the build fails when the selected test subset does not exercise every
     * changed element (class or member); when false (default), uncovered changed
     * elements only produce a WARN. Maps to the {@code testorder.coverage.enforce}
     * config key (a {@code -Dtestorder.coverage.enforce=} system property or
     * {@code -Ptestorder.coverage.enforce=} Gradle property overrides this DSL value,
     * same precedence as the other boolean properties).
     */
    public abstract Property<Boolean> getTestOrderCoverageEnforce();

    /** Output directory for coverage reports. */
    public abstract DirectoryProperty getCoverageOutputDir();

    /** Apply defaults. Called once during plugin application. */
    void applyDefaults(Project project) {
        getMode().convention("auto");
        getInstrumentationMode().convention("MEMBER");
        getInstrumentation().convention("offline");
        getCompression().convention("fast");
        getStaticAnalysisEnabled().convention(true);
        getStaticAnalysisDepth().convention(2);

        // In multi-module builds, store all test-order data at the root project
        // level (like Maven's ReactorContext). This ensures a single shared index
        // across all subprojects without requiring manual configuration.
        var rootDir = project.getRootProject().getLayout().getProjectDirectory();
        // Included build (composite participant or buildSrc): the PARENT build is where
        // `mode=learn` runs write the index and where the composite's shared test-order
        // state lives. Resolve to the parent build's root so order mode inside an
        // included build sees the composite's index instead of silently degrading to
        // skip mode ("Index file ... not found — skipping order mode"). Conventions
        // only — an explicitly set indexFile/stateFile still wins. If cross-build
        // access is refused (e.g. configuration-cache restrictions), fall back to
        // this build's own root.
        Gradle parentBuild = project.getGradle().getParent();
        if (parentBuild != null) {
            try {
                rootDir = parentBuild.getRootProject().getLayout().getProjectDirectory();
            } catch (RuntimeException e) {
                project.getLogger().debug(
                        "[test-order] Could not resolve parent build root for included-build "
                                + "index sharing: {}", e.getMessage());
            }
        }
        var localDir = rootDir.dir(".test-order");

        getIndexFile().convention(localDir.file("test-dependencies.lz4"));
        getStateFile().convention(localDir.file("state.lz4"));
        getDepsDir().convention(project.getLayout().getBuildDirectory().dir("test-order-deps"));

        // In multi-project builds each subproject must have its OWN hash snapshot so
        // that change detection in module A does not overwrite the baseline used by
        // module B (mirroring Maven's ReactorContext which uses per-module files under
        // <root>/.test-order/hashes/<projectName>-hashes.lz4).
        // Single-project builds keep the traditional flat names for backward compat.
        boolean isSubproject = project.getRootProject() != project;
        if (isSubproject) {
            String name = project.getName();
            var hashesDir = localDir.dir("hashes");
            getHashFile().convention(hashesDir.file(name + "-hashes.lz4"));
            getTestHashFile().convention(hashesDir.file(name + "-test-hashes.lz4"));
            getMethodHashFile().convention(hashesDir.file(name + "-method-hashes.lz4"));
            getBytecodeHashFile().convention(hashesDir.file(name + "-bytecode-hashes.lz4"));
        } else {
            getHashFile().convention(localDir.file("hashes.lz4"));
            getTestHashFile().convention(localDir.file("test-hashes.lz4"));
            getMethodHashFile().convention(localDir.file("method-hashes.lz4"));
            getBytecodeHashFile().convention(localDir.file("bytecode-hashes.lz4"));
        }
        getBytecodeChangeDetectionEnabled().convention(true);
        getBytecodeAugmentDependencyMapEnabled().convention(true);
        getChangeMode().convention("uncommitted");
        getChangedClasses().convention("");
        getChangedTestClasses().convention("");
        getIncludePackages().convention("");
        getFilterByGroupId().convention(true);
        getVerboseFile().convention("");
        getMethodOrderingEnabled().convention(false);
        getWeightsFile().convention("");
        getSelectTopN().convention(-1);
        getSelectRandomM().convention(10);
        getAffectedSelectRandomM().convention(0);
        getSelectSeed().convention((Long) null);
        getSelectedFile().convention(project.getLayout().getBuildDirectory().file("test-order-selected.txt"));
        getRemainingFile().convention(project.getLayout().getBuildDirectory().file("test-order-remaining.txt"));
        getTieredTier2Fraction().convention(0.5);
        getTieredWeightByDuration().convention(true);
        getTieredTier1File().convention(project.getLayout().getBuildDirectory().file("test-order-tier1.txt"));
        getTieredTier2File().convention(project.getLayout().getBuildDirectory().file("test-order-tier2.txt"));
        getTieredTier3File().convention(project.getLayout().getBuildDirectory().file("test-order-tier3.txt"));
        getAutoLearnRunThreshold().convention(10);
        getAutoLearnDiffThreshold().convention(0);
        getAutoOptimizeEvery().convention(10);
        getAutoCompactEvery().convention(50);
        getSpringContextGrouping().convention(false);
        getSelectiveLearn().convention(false);
        getAlwaysLearn().convention(false);
        getSkip().convention(false);
        getTdd().convention(false);
        getAutoRunRemaining().convention(false);
        getDumpOutputFile().convention("");
        getCoverageThreshold().convention(2);
        getCoverageOutputDir().convention(project.getLayout().getBuildDirectory().dir("coverage-reports"));
        getTestOrderCoverageEnforce().convention(false);
        if (isSubproject) {
            // Use the full Gradle path (not just the leaf name) to avoid
            // collisions between sibling subprojects with the same leaf name.
            // Encoding is injective: "-" doubles, ":" singles, so distinct
            // paths (unlike 32-bit hashCode values) never produce one name.
            getNativeHashFile().convention(localDir.dir("hashes")
                    .file(project.getName() + "-" + sanitizeGradlePath(project.getPath()) + "-native-hashes.lz4"));
        } else {
            getNativeHashFile().convention(localDir.file("native-hashes.lz4"));
        }
        // Score weight conventions intentionally omitted — when not explicitly configured,
        // PriorityClassOrderer uses weights from the state file (possibly optimizer-tuned)
        // or its own built-in defaults (newTest=100, changedTest=80, maxFailure=60, etc.).
        // Setting conventions here would always override those, preventing the optimizer
        // from having any effect.
    }

    /**
     * Injective encoding of a Gradle project path for file names: "-" doubles,
     * ":" singles — distinct paths never produce the same encoding (a 32-bit
     * hashCode could still collide across subprojects).
     */
    static String sanitizeGradlePath(String path) {
        return path.replace("-", "--").replace(":", "-");
    }

    /**
     * Validates user-configured values after project evaluation.
     * Logs warnings for invalid or suspicious configuration.
     */
    void validateConfiguration(org.gradle.api.logging.Logger logger) {
        // Validate mode
        java.util.Set<String> validModes = java.util.Set.of("auto", "learn", "order", "optimize", "skip");
        String mode = getMode().getOrElse("auto");
        if (!validModes.contains(mode)) {
            throw new org.gradle.api.GradleException(
                    "[test-order] Invalid mode '" + mode + "'. Valid values: " + validModes);
        }

        // Validate instrumentation mode
        java.util.Set<String> validInstrModes = java.util.Set.of("CLASS", "FULL", "METHOD", "MEMBER");
        String instrMode = getInstrumentationMode().getOrElse("MEMBER");
        if (!validInstrModes.contains(instrMode.toUpperCase())) {
            logger.warn("[test-order] Invalid instrumentationMode '{}'. Valid values: {}.", instrMode, validInstrModes);
        }

        // Validate change mode
        java.util.Set<String> validChangeModes = java.util.Set.of("auto", "since-last-run", "since-last-commit", "uncommitted", "explicit");
        String changeMode = getChangeMode().getOrElse("uncommitted");
        if (!validChangeModes.contains(changeMode)) {
            logger.warn("[test-order] Invalid changeMode '{}'. Valid values: {}.", changeMode, validChangeModes);
        }

        // Validate scoring weights are non-negative
        validateWeightNonNegative(logger, "scoreNewTest", getScoreNewTest());
        validateWeightNonNegative(logger, "scoreChangedTest", getScoreChangedTest());
        validateWeightNonNegative(logger, "scoreMaxFailure", getScoreMaxFailure());
        validateWeightNonNegative(logger, "scoreSpeed", getScoreSpeed());
        validateWeightNonNegative(logger, "scoreSpeedPenalty", getScoreSpeedPenalty());
        validateWeightNonNegative(logger, "scoreDepOverlap", getScoreDepOverlap());
        validateWeightNonNegative(logger, "scoreChangeComplexity", getScoreChangeComplexity());
        validateWeightNonNegative(logger, "scoreStaticFieldBonus", getScoreStaticFieldBonus());
        validateWeightNonNegative(logger, "scoreCoverageBonus", getScoreCoverageBonus());
        validateWeightNonNegative(logger, "scoreKillRateBonus", getScoreKillRateBonus());
        validateWeightNonNegative(logger, "scorePackageProximityBonus", getScorePackageProximityBonus());
        validateWeightNonNegative(logger, "scoreNameMatchBonus", getScoreNameMatchBonus());

        // Validate thresholds are non-negative
        int autoLearnThreshold = getAutoLearnRunThreshold().getOrElse(10);
        if (autoLearnThreshold < 0) {
            logger.warn("[test-order] autoLearnRunThreshold cannot be negative ({}). Use 0 to disable.", autoLearnThreshold);
        }
        int autoLearnDiff = getAutoLearnDiffThreshold().getOrElse(0);
        if (autoLearnDiff < 0) {
            logger.warn("[test-order] autoLearnDiffThreshold cannot be negative ({}). Use 0 to disable.", autoLearnDiff);
        }

        // Validate tiered fraction
        double tier2Fraction = getTieredTier2Fraction().getOrElse(0.5);
        if (tier2Fraction < 0 || tier2Fraction > 1) {
            throw new org.gradle.api.GradleException(
                    "[test-order] tieredTier2Fraction must be in [0, 1], got " + tier2Fraction
                    + ". This must be a fraction representing the proportion of remaining tests for tier 2.");
        }

        // Validate auto-optimize and auto-compact thresholds
        int optimizeEvery = getAutoOptimizeEvery().getOrElse(10);
        if (optimizeEvery < 0) {
            logger.warn("[test-order] autoOptimizeEvery cannot be negative ({}). Use 0 to disable.", optimizeEvery);
        }
        int compactEvery = getAutoCompactEvery().getOrElse(50);
        if (compactEvery < 0) {
            logger.warn("[test-order] autoCompactEvery cannot be negative ({}). Use 0 to disable.", compactEvery);
        }
    }

    private void validateWeightNonNegative(org.gradle.api.logging.Logger logger, String name, Property<Integer> prop) {
        if (prop.isPresent() && prop.get() < 0) {
            logger.warn("[test-order] Negative scoring weight {} = {} — this inverts scoring for that component.",
                    name, prop.get());
        }
    }
}
