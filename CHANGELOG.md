# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.1.2] - 2026-12-11

### Added

- **Coverage-closure selection** — `affected`, `auto`, and `tiered-select` now guarantee every changed class is
  covered. A greedy set-cover core is force-included before the `topN` cap; sole coverers are exempt from
  skip-if-unchanged caching. New property `testorder.coverage.enforce` (Gradle: `testOrderCoverageEnforce`):
  when `true`, uncovered changed elements fail the build.
- **Non-source change detection** — changes to resources, `pom.xml`, or Gradle build files trigger a full
  module run with a warning (git-based change modes only).
- **Native (C/C++) dependency index + Java↔native cross-check** (Gradle only) — a `testOrder { nativeTests { sourceRoots; coverageDir; binaries } }` block enables native-source change detection (`.cpp`/`.cc`/`.c`/`.cxx`/`.c++`/`.hpp`/`.hh`/`.h`/`.hxx` hashed into `.test-order/native-hashes.lz4`; changed native files join the changed-unit universe, so tests with native edges get the usual dep-overlap boost), a `testOrderNativeCollect` task that merges per-test native coverage artifacts (generic `"test"/"coveredFiles"` JSON/JSONL or gcovr JSON) plus Java↔native cross-check edges (JNI exports `Java_<class>_<method>` intersected with MEMBER-mode member deps) into the index, and index format version 2 (dependency units may be project-root-relative native file paths alongside FQCNs; v1 indexes still load and are upgraded on the next save; compaction preserves native edges). Crashing tests lose their gcov data (documented); sancov collection is a follow-up.
 (docs: native index format v2, nativeTests DSL, native collect task)
### Fixed
- **Gradle: derived tasks inherit the convention Test task's classpath** (PR [#110]) — `testOrderAffected`
  etc. were wired from the raw source-set classpath, so convention plugins (e.g. Datadog's `ProfilerTestPlugin`)
  that only configure a generated task left them without JUnit Platform (`Failed to load JUnit Platform`).
  They now mirror the convention task whose classpath carries `junit-platform-launcher`.
- **Gradle: order mode inside an included build no longer silently skips** — index path was resolved against
  the included build root; now resolves to the composite build root.
- **Gradle: offline learn survives classpath replacement by convention plugins** — agent jar is now contributed
  via `testRuntimeOnly` instead of being appended to the task classpath.
- **Gradle: dependency index written even when the learn run fails** — aggregation moved from `doLast`
  (skipped on failure) to a project-level finalizer task.
- **Partially-learned repos no longer bury change-affected tests** — the new-test bonus (+15) now applies
  only on a cold (empty) index; unindexed tests in a warm index no longer outrank affected tests.

## [0.1.1] - 2026-10-19

### Breaking
- **Property namespace renamed:** `testorder.select.*` → `testorder.affected.*`
  (`topN`, `randomM`, `seed`, `selectedFile`, `remainingFile`). No backward-compatibility shim.
- **Gradle task renamed:** `testOrderSelect` → `testOrderAffected`. No alias provided.

### Added
- Source packages from `src/main/java` are **always auto-detected** — zero configuration needed in most
  projects.
- `includePackages` is now **additive** — merged with auto-detected packages instead of replacing them.
- Redundant prefix minimisation (e.g. `com.example` + `com.example.app` → `com.example`).

### Removed
- `detect-dependencies` goal removed from documentation — OD detection not reliable enough to recommend.

### Fixed
- **Quarkus / Narayana NPE in learn mode** ([#79]) — `IndexCollectorServer` stored a `ConcurrentHashMap`
  in `System.getProperties()`; frameworks that call `Properties.setProperty()` to copy properties
  NPE'd on the non-String value. Registry key is now removed once the map drains.
- **Critical: groupId/package mismatch caused empty dependency index** — source packages now always
  auto-detected from `src/main/java`; groupId is only a fallback.
- **Critical: Gradle integration test deadlock** — `configureStateLocking` held a file lock that
  `TelemetryListener` also needed; removed the redundant outer lock.
- **MethodScorer set-cover bonus was a no-op** — bonus was multiplied then immediately divided,
  giving all methods the same value.
- Various NPEs and resource leaks in `TestOrderState`, `FixedOrderClassOrderer`,
  `FixedOrderMethodOrderer`, `TelemetryListener`.
- `TestSelector.selectTopN()` could select up to `topN + newTests` classes; new tests now count
  toward the budget.
- `MavenTestRunner` used simple class names for `-Dtest=` (collision-prone); now uses
  fully-qualified names.

## [0.1.0] - 2026-07-14

Initial release.

- Java agent for recording test–class dependencies via bytecode instrumentation (Javassist)
- JUnit 5 `ClassOrderer` prioritising tests by dependency overlap with changed classes
- LZ4-compressed dependency index with `TestExecutionListener` learn-mode telemetry
- Change detection: `SINCE_LAST_RUN`, `SINCE_LAST_COMMIT`, `UNCOMMITTED`, `EXPLICIT`
- Maven plugin (`prepare`, `aggregate`, `snapshot`; auto/learn/order modes)
- Gradle plugin (`testOrderLearn`, `testOrderAffected`, `testOrderShow`, `testOrderDashboard`)
- CLI tool (`aggregate`, `affected`, `stats`, `hash-snapshot`, `changed`, `run`)
- Interactive HTML dashboard with test-class dependency viewer
- Tiered test selection (`@AlwaysRun`, change-affected, history-weighted baseline)
- SA auto-mode (`changeMode=uncommitted`) — zero-config change detection from `git diff`
- Method-level ordering within selected test classes
- Multi-module Maven reactor support

[Unreleased]: https://github.com/parttimenerd/test-order/compare/v0.1.2...HEAD
[0.1.2]: https://github.com/parttimenerd/test-order/compare/v0.1.1...v0.1.2
[0.1.1]: https://github.com/parttimenerd/test-order/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/parttimenerd/test-order/releases/tag/v0.1.0
[#79]: https://github.com/parttimenerd/test-order/issues/79
[#110]: https://github.com/parttimenerd/test-order/pull/110
