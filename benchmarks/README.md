# Benchmarks

[`src/main/java`](src/main/java) contains standalone Java workloads.
[`src/main/cpp`](src/main/cpp) contains the corresponding C++ programs.
Each Java program has its own entry point. The simple class names let the
comparison tools check bytecode against previously built baselines.

The [comparison tools](src/main/java/com/github/xpenatan/jnative/benchmarks)
compile each selected program separately. The JVM verifier, jNative and,
on desktop, GraalVM use identical Java 17 bytecode. Run `./gradlew :benchmarks:compileWorkloads`
to compile all Java 17 inputs. The `classes` task also builds the runners and
the three optional kernels and diagnostics probe with the project's Java 25 toolchain.

Run these commands from the repository root. Use `gradlew.bat` on Windows.

```text
./gradlew :benchmarks:tasks --group benchmark
./gradlew :benchmarks:listComparisonCases
```

The catalogue covers 15 paired suites. The identity hash program supports
older comparison configurations. The three standalone library benchmarks
also remain available outside the paired catalogue.

The [core JUnit tests](../jNative/core/src/test/java) check correctness.
For example, [MapGrowth.java](../jNative/core/src/test/java/MapGrowth.java)
checks map behavior across collections. [MapGrowthIsolation.java](src/main/java/MapGrowthIsolation.java)
measures individual operations. All benchmark tasks write under
`benchmarks/build`. When moving an existing build, update absolute paths in
saved replay configurations to match the new location.

## Implementation comparisons

The workloads and runners belong to this repository. They require no game
framework, renderer, graphics driver, sibling checkout, external application
executable, or another project's build helper. Use the Gradle task
`:benchmarks:compareImplementations` locally. Each target runs jNative's
generated C++ and an independent handwritten C++ program. Desktop also
runs GraalVM Native Image. Only the build host needs a JVM for verification.

| `-PcomparisonPlatform` | Where measurements run | Requirements |
| --- | --- | --- |
| `host` (default) | Windows, Linux or macOS, including ARM64 hosts | CMake, desktop toolchain and Native Image |
| `macos` | macOS with the macOS SDK | Mac with Xcode and Native Image |
| `web` | WebAssembly in headless Chromium | Activated Emscripten SDK and Chrome |
| `android` | Connected device or emulator | Android NDK and adb |
| `ios-simulator` | Booted simulator | Mac with Xcode |
| `ios` | Connected iPhone or iPad | Mac with Xcode 16 or later and development signing |

The default `all` selection runs fifteen suites with **94 operations and 259 default
size combinations**. The `general` suite covers integer arithmetic, interface dispatch,
reference and typed-array allocation, list/map growth, cold string hashing and
string searches. Timers exclude string input preparation and output. They
include allocation and collection growth when measuring those operations.

### GitHub Actions

Open [Benchmarks](https://github.com/xpenatan/jNative/actions/workflows/workflow_benchmarks.yml)
and choose **Run workflow**. Select Linux, Windows, macOS, web, Android
emulator or iOS Simulator. Each run uses one target. Desktop includes
Native Image. Web and mobile run the generated and handwritten programs.

The default runs the `algorithms` suite with three processes per implementation.
Enter a different suite name or `all`, and set the case filter to a regular
expression such as `prefix-sum:4096`. The log includes the verified timings
in milliseconds. Pushes, pull requests and snapshot publication do not
start benchmarks.

### Web and mobile

Run a single case first. Give each run a new name. Omit `comparisonCases`
to run every case, or select a suite with `-PcomparisonSuite=algorithms`.

```text
./gradlew :benchmarks:compareImplementations -PcomparisonPlatform=web -PcomparisonCases=prefix-sum:4096 -PcomparisonRun=web-01
./gradlew :benchmarks:compareImplementations -PcomparisonPlatform=android -PcomparisonCases=prefix-sum:4096 -PcomparisonRun=android-01
./gradlew :benchmarks:compareImplementations -PcomparisonPlatform=ios-simulator -PcomparisonCases=prefix-sum:4096 -PcomparisonRun=simulator-01
./gradlew :benchmarks:compareImplementations -PcomparisonPlatform=ios -PcomparisonCases=prefix-sum:4096 -PcomparisonRun=iphone-01
```

Both programs use [one CMake build](src/main/cpp/platform/CMakeLists.txt)
for the selected SDK, ABI, Release configuration and floating-point rules.
The C++ reference has its own entry point and does not link jNative.
Timing excludes deployment, browser startup and console transport.
These targets need no `comparisonTools` file. Their reports contain two
implementations. Baselines and tuned container variants are desktop options.

- **Web** uses the Emscripten SDK environment. Load it before running Gradle.
  Use `-PwebBrowser=<executable>` to select Chromium. Each process loads a
  fresh WebAssembly instance on a local server with cross-origin isolation.
- **Android** needs `ANDROID_HOME` or `ANDROID_SDK_ROOT`. Select a device
  with `ANDROID_SERIAL` if several are connected. The default ABI comes
  from the device. Override it with `-PandroidAbi=arm64-v8a` for a compatible
  device. Temporary executables are removed after the suite.
- **iOS Simulator** uses the booted simulator. Set `SIMULATOR_UDID` to choose one.
- **iOS devices** require `IOS_DEVICE`, `IOS_DEVELOPMENT_TEAM` and a dedicated
  `IOS_BUNDLE_PREFIX` for which Xcode can sign both apps. The task installs
  or replaces `<prefix>.generated` and `<prefix>.reference` and collects
  their output with [devicectl --console](https://developer.apple.com/documentation/xcode-release-notes/xcode-16-release-notes).
  The apps remain on the device after the run.

### Desktop

The runner uses CMake and GraalVM Native Image. Windows uses MSVC,
Linux uses a C++ toolchain and `taskset`, and macOS uses Apple Clang.
On Linux and macOS, set `nativeImage` in the properties file to the
absolute path of the installed executable. Both default to `Unix Makefiles`.

On Windows, create `benchmarks/build/comparison-tools.properties` with
the paths to your installed tools.

```properties
generator=Visual Studio 18 2026
vcvars=C:/path/to/Visual Studio/VC/Auxiliary/Build/vcvars64.bat
nativeImage=C:/path/to/graalvm/bin/native-image.cmd
```

Run from the repository root, choosing a new run name each time.

```text
./gradlew :benchmarks:compareImplementations -PcomparisonTools=<absolute-properties-path> -PcomparisonRun=full-01
```

### Verification and results

The runner checks small inputs, fixture hashes, JVM checksums for each
size and round count, and every measured sample. A verification failure
stops the comparison for that suite.

Results go to `compare/<run>/` under the benchmark module's configured
build directory. In `all` mode, `suite-status.csv` records every selected suite's
case count, PASS/FAIL, elapsed time, result path and failure-log path. Individual
suites live in short numbered subdirectories. A failed suite does not prevent
the others from running; any failed suite makes the overall task fail.
Short build subdirectories keep native paths within Windows limits.
For each suite, `benchmark.properties` records the inputs and
`measurements/timings.csv` contains raw milliseconds for each implementation.
`samples.csv` and `summary.csv` in that directory contain samples and median
ranges. `verification.txt` records the checks. These are temporary execution
outputs; the persistent performance history is `.performance/HISTORY.md` at the
repository root.

Full runs also write every selected case to one searchable HTML table and one
combined CSV, including failed suites and duration warnings. Use
`reportComparison` to regenerate these files without repeating measurements.

```text
gradlew.bat :benchmarks:reportComparison -PcomparisonRun=full-01
```

Open `build/compare/full-01/all-cases.html` or read the raw table in
`all-cases.csv`. The report uses the actual calibrated rounds and rejects
incomplete or duplicate timing rows from a successful suite. Failed suites
retain every selected case with blank timings and an explicit status.
Desktop reports show reference and tuned C++ results in separate columns.

The case label combines suite, operation and numeric size, for example
`map-probe:get-string:4096`. For map-probe lookups, the report also shows
`LookupCount` (size × measured rounds) and nanoseconds per lookup for each
implementation. Use those units to compare sizes with different work counts.

The default uses three processes per implementation, with three warmups
and five samples per process. The order alternates between processes.
Windows and Linux accept hexadecimal CPU masks without a prefix in the
tools file. The default `affinity=1` pins
single-threaded cases to CPU 0. The default `workerAffinity=3` allows the worker
cases to use CPUs 0 and 1. Use the same masks across builds. Other targets
use the system scheduler. Suites run sequentially. Each suite finishes
building before calibration and measurement. Each sample repeats the
selected operation many times.

`compareImplementations` first runs separate calibration pilots on every
implementation, including an optional prior jNative control. It chooses one
shared round count per case, targeting at least **100 ms** for the fastest
implementation's median sample. Three pilot samples and the usual warmups run
per pilot process. Pilot samples are never included in the reported results.
The JVM verifies checksums for every changed round count before it is timed.

Calibration uses a **2,000 ms** slowest-implementation pilot budget, at most six
attempts, bounded round growth and a **64 MiB** conservative estimate for
cold-hashing inputs that grow with rounds. These are calibration limits, not
hard bounds on process memory or execution time. If a limit prevents reaching
the target, `timings.csv` explicitly reports `below-target` with its reason.
Measured duration status uses the minimum process-median sample across all
implementations; a noisy run can fall below target even after successful pilots.
Do not treat such a row as having met the requested timing duration.

Configure repetition with:

| Property | Default | Purpose |
| --- | ---: | --- |
| `comparisonMinSampleMillis` | 100 | Target duration for the fastest implementation |
| `comparisonMaxSampleMillis` | 2000 | Pilot budget for the slowest implementation, up to 30000 ms |
| `comparisonMaxBatchMillis` | 0 | Optional time budget for totals of repeated samples. Zero disables batching. Otherwise use at least the sample budget and at most 300000 ms. Reserve long budgets for narrowly filtered cases where one implementation needs substantially more time to complete the same work. |
| `comparisonMaxSetupMiB` | 64 | Estimated round-scaled cold-hash input budget |
| `comparisonCalibrate` | true | Set false to retain explicitly configured/default rounds |

For a filtered comparison where a memory, GC or duration cap prevents a
long enough sample, set `comparisonMaxBatchMillis`. Calibration uses the
fastest and slowest pilots to choose a common number of samples per
measurement, up to 5000.
Each process runs three warmups and five measurements. Each sample
repeats setup and cleanup outside the timer and must pass its own JVM
checksum. `samples.csv` retains individual times. In `timings.csv`,
`Rounds` is per sample and `SamplesPerMeasurement` is the number of
elapsed times summed before computing medians. Status values beginning
with `batch-` describe totals and stay outside single-sample counts.
The C++ GC workload measures graph traversal and has no managed collector.

`measurements/calibration.csv` records pilot counts and timings.
`resolved-configuration.properties` in the same directory records the exact
chosen counts, and `timings.csv` includes `Rounds`, `TargetSampleMs` and
`DurationStatus`. To replay exactly those counts, copy the resolved properties
to a new file, set a new `runName` and `calibration.enabled=false`, then use the
`benchmarkScores -PbenchmarkConfig=<absolute-properties-path>` task.
To repeat the original calibration settings, use the saved
`benchmark.properties` file and set a fresh `-PbenchmarkRun` name.
The saved platform determines where the programs run. Older configurations
default to desktop and keep their round counts unless they opt in with
`calibration.enabled=true`.

For a case that reports `slow-implementation-limit`, filter to the affected cases
before increasing `comparisonMaxSampleMillis`. The minimum duration and
shared round count still apply.

Select operations with
`-PcomparisonCases=arithmetic:256` or
`-PcomparisonCases=(dispatch|arithmetic):.*`. Set `-PcomparisonProcesses=6` for
a longer comparison. To include a named prior jNative desktop binary, set
`-PcomparisonBaseline=<absolute-executable-path>` using the same fixture and
settings and select a single suite with `-PcomparisonSuite=<suite>`.
Other implementations remain required comparisons.

In Windows PowerShell, preserve regular-expression metacharacters when invoking
the batch wrapper by using its stop-parsing token and double quotes:

```powershell
.\gradlew.bat --% :benchmarks:compareImplementations -PcomparisonTools=E:/path/to/comparison-tools.properties -PcomparisonRun=repeat-01 "-PcomparisonCases=(arithmetic:256|search-prefix:16)"
```

Select independent probes with `-PcomparisonSuite=<suite>`:

| Suite | Operations | Default cases | Measured work |
| --- | ---: | ---: | --- |
| `general` | 9 | 27 | Arithmetic, dispatch, allocation, collections, strings |
| `numeric` | 6 | 12 | Field updates, table lookups, packing and a numeric pipeline |
| `transfer` | 3 | 9 | Primitive-array and typed-buffer transfers |
| `allocation` | 6 | 18 | Dropped/retained objects, graphs and arrays |
| `lookup` | 8 | 24 | Hashing, hits, misses, replacement, entry turnover, retention and reference scanning |
| `map-probe` | 13 | 39 | Typed/erased/identity hashing and collision groups |
| `map-growth` | 6 | 18 | Boxing, key distribution, presizing, insertion order and table growth |
| `map-iteration` | 3 | 9 | Dense/sparse hash and linked-map iteration |
| `nested-array` | 4 | 12 | Nested versus flat array traversal |
| `runtime-cost` | 5 | 10 | Reference stores and scalar/bulk buffer access |
| `algorithms` | 2 | 6 | In-place prefix sums and binary searches for insertion points |
| `access` | 8 | 16 | Absolute byte reads and writes, float reads and conversions, integer updates and array copies |
| `lifecycle` | 4 | 8 | Live objects, object churn, worker startup and worker handoff |
| `game` | 12 | 36 | Particle loops, culling, indirect reads, sorting, a grid update and vertex buffers |
| `simulation` | 5 | 15 | Matrix products, skinning, collisions, spatial indexing and pathfinding |
| Total | 94 | 259 | Each operation may have several sizes |

Select `-PcomparisonSuite=access` to separate the costs of direct buffer
access and integer arithmetic from allocation. The `array-private` control
keeps both arrays local. In `array-observed`, the target can also be read
through a volatile field. Both cases use the same copy and checksum.
This is a single-threaded test of publication and readback. A separate
worker test checks the storage used when another thread can read the array.

Use `-PcomparisonSuite=access -PcomparisonCases=float-.*:4096` to investigate
float reads. `float-get` reads from a direct native-order FloatBuffer and
converts each value to a Java int before accumulating into a long.
`float-array-cast` performs the same conversions on a confined float array.
`float-sum` adds the buffer values in float order and converts once per round.
All three use exactly representable integer inputs and agree at equal round
counts. Compare implementations within each row. Calibration can select
different round counts across operations.

Use `-PcomparisonSuite=game` to run the following operations at 64, 4096
and 65536 elements. To select one pair at the same size, add
`-PcomparisonCases=read-.*:4096`. To select the combined stream, use
`-PcomparisonCases=vertex-stream:.*`.

| Operations | Work per round |
|---|---|
| `particles-soa`, `particles-packed` | Add velocity to 2D positions in separate arrays or interleaved records |
| `cull` | Collect visible entity indices for a moving rectangular view |
| `gather` | Sum terrain heights along a deterministic indirect index path |
| `histogram`, `counting-sort` | Count tile IDs in 256 buckets, optionally scatter entity indices in stable order |
| `stencil` | Update interior grid cells from their four neighbors and swap grids |
| `write-indexed`, `write-relative` | Change one input, write a native-order direct float buffer and publish it |
| `read-indexed`, `read-relative` | Change one buffer element and accumulate each float into an array |
| `vertex-stream` | Translate coordinates into a direct float buffer, flip it and accumulate its contents |

These CPU workloads require no graphics device. Setup, result hashing and cleanup
are outside the measured region. Each read accumulates into the previous round's
output. Write probes publish a reference each round and hash the final contents.
The C++ counterpart uses contiguous storage and a pointer cursor for relative
operations. JVM comparisons check final positions and limits. The tests also
check that equivalent layouts and addressing modes agree at equal round counts.
Calibration may choose different round counts for different operations.

Use `-PcomparisonSuite=simulation` for larger CPU algorithms. Select one
case with a filter such as `-PcomparisonCases=skinning:4096`. Each operation
runs at 64, 4096 and 65536 items. The matrix and skinning loops feed one
result back into the next round. All five allocate their storage before timing.

| Operation | Input size counts | Work per round |
|---|---|---|
| `matrix-4x4` | Matrices | Multiply each local 4×4 matrix by a changing parent transform |
| `skinning` | Vertices | Blend two affine joint transforms from a 32-bone palette |
| `collision` | Boxes | Test a moving rectangle against axis-aligned boxes |
| `spatial-grid` | Objects | Move objects, rebuild a 32×32 linked grid and query a cell |
| `pathfinding` | Cells | Find the shortest path to a changing goal with breadth-first search |

With `-PcomparisonSuite=lifecycle`, `gc-live` traverses a live object array
and `gc-churn` replaces a quarter of it per round. Both request collection
once per round, capped at 1,024 requests per sample. C++ uses unique ownership,
reclaims replaced objects immediately and has no tracing collector. These
measurements include application work and cannot isolate GC pause time.
`worker-start` times thread creation through join. `worker-handoff` starts
the worker before timing and measures round trips through volatile fields
or sequentially consistent C++ atomics.

For a focused comparison of all six algorithm cases, use a fresh run name.

```text
gradlew.bat :benchmarks:compareImplementations -PcomparisonTools=<absolute-properties-path> -PcomparisonRun=algo-01 -PcomparisonSuite=algorithms
```

[`AlgorithmIsolation.java`](src/main/java/AlgorithmIsolation.java)
and [`algorithm_isolation.cpp`](src/main/cpp/algorithm_isolation.cpp) operate on
16, 256 or 4,096 integers. A `prefix-sum` round replaces every element with
the sum through that position, wrapping at 32 bits. Each round starts with the
preceding round's output. C++ uses `std::partial_sum` with unsigned integers.
The weighted checksum reads every output element after timing.

Each `lower-bound` round makes one query per array element. Both programs use
the same seeded sequence of present and missing keys. The timed work includes
generating keys, finding insertion positions and adding them to a checksum.
C++ uses `std::lower_bound`. Both operations allocate and initialize the array
before timing. Compare elapsed times within a row because the calibrated work
count can vary across sizes.

The desktop `platformTest` task builds both the generated and standalone C++
algorithms using CMake. It checks repeated samples against independent JVM
calculations on 257 elements. This correctness test runs without GraalVM and
sets no timing threshold. Use `compareImplementations` for timed comparisons.

Use `-PcomparisonSuite=all` (the default) for the full selection or name one suite
for focused work. Case filters apply to each suite's operation and size; suites
with no matching cases are not selected. A suite marked PASS has completed its
checksum-verified matrix; inspect each row's duration flag separately. Current
admission results and unresolved failures belong in `.performance/HISTORY.md`.

List every current case without native builds or measurements:

```text
gradlew.bat :benchmarks:listComparisonCases
```

The case list prints source paths relative to the repository root.
[`GeneralPerformanceBenchmark.java`](src/main/java/GeneralPerformanceBenchmark.java)
owns the timed loop and checksum output. Its C++ counterpart is
[`general_performance.cpp`](src/main/cpp/general_performance.cpp).
`ComparisonSuite.java` maps suite IDs to Java main classes, bytecode and C++ sources.
`ProjectComparison.java` orchestrates builds, and `BenchmarkScores.java` performs
verification and starts measured processes. JUnit tests validate semantics and
the harness; they do not assert that one implementation is faster.

C++ references implement equivalent observable workloads with ordinary ownership
and standard containers. Their memory management, exception/type-check contracts,
iterators, layouts and container growth policies differ from Java. Report these
limits alongside raw times; timings are not correctness assertions or evidence
of general performance parity.

For example, `general:list-grow` compares Java `ArrayList<String>` with MSVC's
`std::vector<const std::u16string*>`. Each round creates and grows a fresh
container. Assigning the new C++ owner destroys the previous vector inside the
timer; Java reclamation follows GC scheduling, including any collections that
occur during the sample. Final C++ destruction is outside the timer. Capacity
growth and allocation policies also differ. Label this result as ArrayList
versus the particular C++ vector implementation when interpreting it.

GraalVM Native Image compiles the Java workload to native machine code, with
its runtime and GC linked into the executable. Both comparator executables
contain native code. Their language of origin does not establish their relative
speed. Separating insertion into preallocated storage, capacity expansion and
allocation/reclamation would require additional probes; the current combined
timing does not attribute the observed gap to any one of these costs.

On desktop the focused `compareListGrowth` task builds and measures three native
list candidates while preserving the original `Cpp` vector reference:

```text
gradlew.bat :benchmarks:compareListGrowth -PcomparisonTools=<absolute-properties-path> -PcomparisonRun=list-native-01
```

- `CppStack` holds vector metadata on the stack, starts with capacity ten and
  subsequently grows normally.
- `CppSmall` holds eight pointers inline, doubles capacity and uses `realloc`
  after moving to heap storage. It uses a native list representation with a
  different growth policy.
- `CppSmall32` uses the same representation with 32 inline slots, trading a
  larger stack-held container for fewer heap allocations on short lists.

Every round appends the requested number of pointers to a fresh list; neither
candidate reserves the final size, shares a pool across rounds or replaces the
work with a checksum formula. Previous storage is reclaimed inside timing and
final destruction is outside. Independent native checks cover element contents,
empty lists, growth boundaries, moves and moved-from reuse. The last measured
list's contents are also checked after stopping the timer. The usual independent
small-input and exact-count JVM checksum checks apply before measurement.

Results retain `CppMs` and add separately labelled `CppStackMs`, `CppSmallMs`
and `CppSmall32Ms`.
Calibration and measured process order include each eligible candidate. These
variants participate only in `general:list-grow`; unrelated controls retain their
ordinary implementations. Use `comparisonCases` to select general controls in
the focused task. `compareImplementations` includes the candidates by default
for general list growth; `comparisonCppTuning=false` selects the older reference
alone for that case.
These are tested optimization candidates; no universal optimum or required
winning order is assumed. Other C++ workloads have not been tuned by this task.

## Individual build and timing tasks

`LookupIsolation` separates virtual hashing, same-object map hits, equal-but-distinct
key hits, misses, replacement of an existing value, entry turnover and reference
scanning. Keys have deterministic hashes. Setup creates the keys, values and map
before timing. Both `remove-insert` and `retain-removed` allocate entries during measurement.
Each process runs one operation and size.

The separate Java and Native Image preparation tasks are desktop tools.
For example, a Windows setup with MSVC uses a machine-specific properties
file under this module's build directory.

```properties
generator=Visual Studio 18 2026
vcvars=C:/path/to/Visual Studio/VC/Auxiliary/Build/vcvars64.bat
nativeImage=C:/path/to/graalvm/bin/native-image.cmd
```

Build and preserve a baseline before changing jNative:

```text
gradlew.bat :benchmarks:prepareLookupComparison -PlookupTools=<absolute-properties-path> -PlookupRun=baseline
```

This writes `build/lookup-comparison/baseline/benchmark.properties`, records input
hashes and build logs, and compiles the same Java bytecode with jNative and
GraalVM Native Image. A run name cannot overwrite an existing run.

To compare an edited compiler, copy that generated properties file to another
file under `build`, change `lookup.jNative` to `lookup.Baseline`, and choose a new
`runName`. With no `lookup.jNative` property, the timing task builds the current
compiler. Keep the reference bytecode and comparator paths unchanged. Select one
probe with `cases=lookup:get-equal:256`, or all 24 with `cases=lookup:.*`.

```text
gradlew.bat :benchmarks:benchmarkScores -PbenchmarkConfig=<absolute-properties-path>
```

Despite the legacy task name, results contain raw elapsed times, never normalized
scores. `samples.csv` retains individual nanosecond measurements; `summary.csv`
contains medians and ranges across process medians; `timings.csv` presents
milliseconds for each implementation. The runner verifies fixture hashes and JVM
checksums, uses three warmups and five samples per process, pins each measured
process with `affinity` or `workerAffinity`, and alternates forward/reverse implementation order.
Use `pairs=6` for six processes per implementation. Run without other builds or
benchmarks competing for CPU time.

`profileGc=true` runs separate diagnostic processes for jNative and any
configured `Baseline` and `Previous` builds. The counts in `gc.csv` include setup,
warmups and the measured region. Keep unfavorable timings and
verification failures alongside improvements when reporting results.

The `remove-insert` probe exchanges two sets of prebuilt keys in a populated
map. Each step removes an entry, consumes its previous value and inserts a
different key. The map returns to its original size after each step.
Every sample checks the final key set and value identities outside the timer.

`retain-removed` builds one presized map per round with prepared inputs.
It saves the first entry while the map is a singleton, fills the remaining
slots and removes the first key. The latest 16 detached entries stay live
in a ring. Java holds opaque references without accessing an invalidated
entry. C++ retains extracted node handles. Each map escapes and the last
one is checked after timing. This isolates unintended retention through
private links, including the costs of insertion and reclamation.

Build the C++17 counterpart of the lookup probes with:

```text
gradlew.bat :benchmarks:prepareLookupCppComparison -PcppProbeRun=baseline -PbenchmarkGenerator="Visual Studio 18 2026"
```

Set `lookup.Cpp` to the absolute path of
`build/lookup-cpp-comparison/baseline/native/Release/lookup_cpp.exe`. Its setup and
measured operations match the Java fixture, including separate key/value
allocations, virtual hashing and alternating reference scans. It uses
`std::unordered_map`; bucket policy and Java GC/exception semantics differ.

`MapProbeIsolation` adds typed/erased hashing, stable Object/identity hashing,
cached string hashing, ordinary-object/string lookups, and four/eight-key collision
groups. All key creation and hash priming happen before timing. Identity hashes
are checked against each process's setup values because their numeric values are
implementation-specific. Collision hits visit every key, avoiding a preference
for head-first or tail-first insertion; groups contain at most eight keys and do
not exercise tree bins.

Build its matching comparators with the same tools properties:

```text
gradlew.bat :benchmarks:prepareMapProbeComparison -PlookupTools=<absolute-properties-path> -PlookupRun=map-probes-baseline
```

Use the generated configuration with `benchmarkScores`. Its suite is `map-probe`;
select one operation using `cases=map-probe:get-collision4-same:256`. Preserve the
generated `map-probe.jNative` binary as `map-probe.Baseline` before changing the
compiler. The original `LookupIsolation` bytecode remains unchanged.

Build the corresponding C++17 probes with an explicit task:

```text
gradlew.bat :benchmarks:prepareMapCppComparison -PcppProbeRun=baseline -PbenchmarkGenerator="Visual Studio 18 2026"
```

Set `map-probe.Cpp` to the absolute path of
`build/map-cpp-comparison/baseline/native/Release/map_probe_cpp.exe` in the timing
configuration. This reference uses separately allocated keys and values and
`std::unordered_map`; its bucket policy, identity hashes, memory management and
exception semantics differ from Java. Checksums and measured operations match.

`AllocationIsolation` separates dropped shells, a ring of retained shells, a live
graph created before measurement, and primitive/reference/typed array allocation.
Setup, retained-object verification and final cleanup are untimed. Every allocation
escapes through a volatile reference; ring and graph contents are verified after
measurement. The runner checks both partially filled and wrapped rings against the JVM.

```text
gradlew.bat :benchmarks:prepareAllocationComparison -PlookupTools=<absolute-properties-path> -PallocationRun=allocation-prior
gradlew.bat :benchmarks:prepareAllocationCppComparison -PcppProbeRun=allocation-prior
```

The Java builds are saved under `build/allocation-comparison/<run>`. The generated
benchmark properties use the `allocation` suite and `reference.allocationClasses`.
Set `allocation.Cpp` to the absolute path of
`build/allocation-cpp-comparison/<run>/native/Release/allocation_cpp.exe` and select
individual probes with `cases=allocation:reference-array:256`. Preserve
`allocation.jNative` as `allocation.Baseline` before changing runtime/compiler sources.
Omit `allocation.jNative` to build the current sources when timing a candidate.
Override `allocation.sizes` with comma-separated positive element/retention counts
to probe other working sets or allocator boundaries using the same binaries.
Array probes keep the nominal work near two million elements, with at least
eight allocations at very large sizes. For `shell-drop`, only rounds determine
the allocation count and the size column is a label. Size sets the number of
retained cells for `shell-ring` and the length of the graph built before timing
for `retained-graph`. Array probes have no unrelated retention ring to scan.
`profileGcCases` optionally limits the separate diagnostic processes; their
counts and pauses include setup and warmups, not just the timed sample.

For runtime-only experiments with a revised fixture, an optional `priorRuntime`
directory in the tools properties builds a second jNative executable using that
preserved runtime source snapshot and the new fixture. It records every copied
runtime file's hash in `prior-runtime.csv`. This assumes the compiler and classlib
are unchanged from the prior; it does not reconstruct an older compiler.

Benchmark failures stop a run by default. After recording an unsupported input,
`unavailable.GraalVM` or `unavailable.Cpp` may explicitly name
a case regex to omit that comparator for those inputs. The verification report
lists every omission and its elapsed-time cells stay empty. An omission is not
a verification pass and must be disclosed alongside the results.

Build the complete C++ general-workload counterpart with
`prepareGeneralCppComparison -PcppProbeRun=<new-name>`. Set `general.Cpp` to its
executable under `build/general-cpp-comparison/<run>/native/Release/general_cpp.exe`
and `general.cppCases=.*` to enable its allocation/growth operations. Without that
property, the runner keeps the supported subset for older C++ executables.

C++ uses normal ownership: replacing an allocation reclaims the old value during
measurement, and final destruction is untimed. General map growth uses separately
allocated integer keys/values with caching for the workload's values 0..127.
Vector growth, unordered-map bucket policy, GC timing, object layout, and Java
exception/type-check contracts differ. These compare observable workloads;
they do not imply identical allocation instructions or memory management.

`MapGrowthIsolation` separates boxing and table growth with `boxed-grow`,
`boxed-presized`, `preboxed-grow` and `preboxed-presized`. A fifth operation,
`preboxed-scattered-presized`, uses a deterministic permutation of integer
keys to exercise bucket collisions and less predictable memory access.
It keeps the same values and capacity request as `preboxed-presized` and
includes the keys in the checksum. Input setup and final checks are untimed.
The sixth operation, `preboxed-linked-presized`, inserts prepared keys in
descending order into a presized `LinkedHashMap`. Both C++ controls reserve
an additional vector of pointers to the stored entries and append in order
inside the timed loop. This models an append-only ordered index. Verification
checks every final entry in insertion order and weights its key by position.
Every constructed map escapes, and each implementation performs the same number
of insertions. The probes are independent workloads; subtracting their timings
does not isolate an additive cost because their GC and cache behavior differs.

```text
gradlew.bat :benchmarks:prepareMapGrowthComparison -PlookupTools=<absolute-properties-path> -PmapGrowthRun=<new-name>
gradlew.bat :benchmarks:prepareMapGrowthCppComparison -PcppProbeRun=<new-name>
```

Java-tool builds are under `build/map-growth-comparison/<run>`, with configuration
keys `map-growth.*` and `reference.mapGrowthClasses`. Add `map-growth.Cpp` pointing
to `build/map-growth-cpp-comparison/<run>/native/Release/map_growth_cpp.exe`.
Select one probe with `cases=map-growth:preboxed-presized:4096`; preserve the old
`map-growth.jNative` as `map-growth.Baseline` and omit `map-growth.jNative` to build
the current sources. As with the general C++ map reference, this uses
`std::unordered_map` with explicit box ownership, a different bucket policy,
and deterministic reclamation of previous maps. Final destruction is untimed.

`compareImplementations` also measures `CppValueMs` by default for map growth.
This alternative stores integers directly in `std::unordered_map<int, int>`.
It constructs the same entries from loop indices or the prepared inputs and
keeps the same capacity requests, load factor, publication and final checks.
It uses the standard integer hash, while the pointer reference hashes each
box by its stored value. The value container still allocates nodes and buckets.
The difference includes hashing, layout and ownership as well as boxing.
The pointer reference stays in `CppMs`. Use `-PcomparisonCppTuning=false` to
measure only the reference, or
set `map-growth.CppValue` to the sibling `map_growth_value_cpp.exe` for a
`benchmarkScores` replay.

`MapIterationIsolation` checks the iteration tradeoff independently of insertion.
It provides `hash-dense`, `hash-sparse`, and `linked-sparse`, with table capacities
of 2 or 64 times the entry count. Construction and final entry checks are outside
timing; each measured round creates and consumes a Java iterator.

```text
gradlew.bat :benchmarks:prepareMapIterationComparison -PlookupTools=<absolute-properties-path> -PlookupRun=<new-name>
gradlew.bat :benchmarks:prepareMapIterationCppComparison -PcppRun=<new-name>
```

The Java-tool configuration uses `map-iteration.*` and
`reference.mapIterationClasses` under `build/map-iteration-comparison/<run>`.
Set `map-iteration.Cpp` to the executable under
`build/map-iteration-cpp-comparison/<run>/native/Release/map_iteration_cpp.exe`.
The C++ counterpart uses boxed keys/values, `std::unordered_map` for hash
iteration, and an ordered list alongside its hash index for linked iteration.
Its iterators do not allocate, and its bucket policy differs from the Java tools.
All results remain raw times with checked checksums, not normalized scores.

For a longer confirmation of a very short probe, set
`rounds.general.search-prefix.16=100000` (or
`rounds.<suite>.<operation>.<size>` for another case). The override applies the
same round count to every implementation and is recorded in the configuration
and raw result rows. Keep the default-duration results separately; do not mix
elapsed times from different round counts.

## Standalone kernel builds

The three optional builds create Release executables. Each one saves the Java
source, class files and `executable.txt` under the listed directory in this
module's `build` folder. The array program takes `bench`. The float and
sprite programs take `bench CASE passes samples` and the sprite program
also accepts an optional collection flag. The core JUnit tests run each
program's verification mode separately.

| Gradle task under `:benchmarks` | Java program | Output directory |
| --- | --- | --- |
| `prepareArrayBenchmark` | [NativeArrayKernels](src/main/java/NativeArrayKernels.java) | `native-array-benchmark` |
| `prepareFloatBenchmark` | [FloatConversionKernels](src/main/java/FloatConversionKernels.java) | `float-conversion-benchmark` |
| `prepareSpriteBenchmark` | [SpriteOptimizationKernels](src/main/java/SpriteOptimizationKernels.java) | `sprite-optimization-benchmark` |

```text
./gradlew :benchmarks:prepareArrayBenchmark -PbenchmarkRun=baseline
./gradlew :benchmarks:prepareArrayBenchmark -PbenchmarkRun=candidate
```

For array builds, a saved `baseline/NativeArrayKernels.java` takes precedence
over the current source for subsequent labels. Float and sprite builds use
the current source. Choose a run name with `-PbenchmarkRun` or the matching
`JNATIVE_ARRAY_BENCHMARK`, `JNATIVE_FLOAT_BENCHMARK` or
`JNATIVE_SPRITE_BENCHMARK` environment variable. These tasks use jNative's
default generator unless you set `CMAKE_GENERATOR` or `-PbenchmarkGenerator`.
Use `-PbenchmarkReleaseFlags` to override Release flags.

## Diagnostics

Run `./gradlew :benchmarks:benchmarkDiagnostics -PbenchmarkRun=diagnostics-01`
to measure loop time and exception capture, and to record executable, source
archive and symbol sizes. The runner builds four Release configurations and
checks each process result. Choose a fresh run name. The task uses the jNative
toolchain with separate debug symbols, which requires MinGW on Windows.
The core JUnit test checks the four builds without running the timing loop.

## Runtime isolation probes

Run one layer with `./gradlew :benchmarks:benchmarkIsolation
-PisolationRun=adopt-before -PisolationCases=adopt` (use `gradlew.bat` on Windows).
Each run name must be new. The task builds a Release executable and saves raw
samples, process-median ranges, binary hashes and command lines under
`benchmarks/build/isolation/<run>/`. It uses six processes, three warmups and
five samples per process. Windows runs pin the measured process to CPU affinity 1.
Set `-PisolationBaseline=<previous runtime_isolation_benchmark executable>` to
interleave previous/current measurements. `-PisolationGenerator=<CMake generator>`
overrides the platform default.

Select `pool` for shell allocation, `adopt` for publication of already-created
shells, `allocate` for the complete allocation path without collection during
timing, `allocate-gc` for allocation with automatic collection, `roots` for root
registration, or `poll` for the pre-allocation check. Filters are regular expressions.
Setup and final cleanup are outside the timer. The no-GC probes use larger live
working sets than the GC probe. Adding or subtracting the times cannot give
an exact cost breakdown. Root/poll results also include loop and probe overhead.
Use these measurements to diagnose runtime costs only.
`array-calloc` and `array-new` isolate zero initialization of eight atomic reference
payloads. Their release is untimed. These probes do not relax Java initialization
requirements or establish an application speedup.
