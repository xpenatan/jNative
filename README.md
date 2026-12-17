# jNative

jNative converts Java bytecode into C++ and compiles standalone executables
without a JVM. It includes garbage collection, threading, basic reflection and
C/C++ native interop.

The [core JUnit tests](jNative/core/src/test/java) compare generated programs
with JVM behavior. The [benchmarks](benchmarks/README.md) compare jNative's
generated code with handwritten C++ on desktop, web, Android and iOS.
Desktop comparisons also run GraalVM Native Image. Run
`./gradlew :benchmarks:listComparisonCases` to see each Java source,
C++ counterpart, operation and input size across 259 cases.

The [substitution API](docs/substitutions.md) lets providers replace complete
classes or exact methods while application bytecode keeps its original imports.

## Runtime and generated code

The compiler starts from the entry point and follows reachable bytecode. Register
classes accessed by name and members used through reflection in the build, as in
the [reflection example](examples/reflection/src/main/java/com/github/xpenatan/jnative/examples/reflection/BuildReflection.java).
The public reflection API requires retained metadata and accessors. Reflective
writes to final fields and general runtime class loading are outside this profile.

Run `./gradlew :examples:portability:generate_native` and inspect the class
implementations in `examples/portability/build/native/src/classes/`.
`src/source-readability.tsv` identifies the methods emitted with structured C++
and the reasons for any lower-level control flow. The
[runtime](jNative/runtime/README.md) supplies Java exceptions, synchronization
and garbage collection. Generated loops keep live references rooted and poll
for collection. Array operations retain checks unless the compiler can establish
safe ranges.

## Maven snapshots

On each push to `master`, the [Snapshot workflow](.github/workflows/workflow_snapshot.yml)
runs the examples and `checkLibrary` for that commit. The publishing job starts only
after all three runners succeed. Manual snapshot runs have the same checks.
Other branches, tags and pull requests run those checks independently.

jNative publishes snapshots to the [Central snapshot repository](https://central.sonatype.com/repository/maven-snapshots/)
using the first seven characters of the Git commit hash followed by `-SNAPSHOT`.
Use the same version for every jNative module, for example
`com.github.xpenatan.jNative:jnative-core:<7-character-hash>-SNAPSHOT`.
Gradle reads the commit from the checkout. When building from a source archive,
pass `-PjNativeSnapshot=<7-character-hash>-SNAPSHOT` with the archive's commit hash.

## Run Hello World

Each example has one application entry point in `src/main/java`. For Hello World,
the JVM, desktop, Android, iOS and web builds all use
[`HelloWorld.main`](examples/hello-world/src/main/java/com/github/xpenatan/jnative/examples/helloworld/HelloWorld.java).
The [builder](examples/hello-world/src/main/java/com/github/xpenatan/jnative/examples/helloworld/BuildHelloWorld.java)
configures jNative on the host. Run these commands from the repository root.

```powershell
.\gradlew.bat :examples:hello-world:run_jvm
.\gradlew.bat :examples:hello-world:run_native
```

Both print `Hello from jNative!`. Use `./gradlew` on Linux and macOS.
In every example, `run` is an alias for `run_jvm`.
With Emscripten and Chromium installed, `:examples:hello-world:verify_web`
checks the output of the same application packaged by `build_web`. Use
`-PwebBrowser=<executable>` if Chrome is unavailable on the command path.

## Run an example in the browser

With the Emscripten SDK installed and `EMSDK` set, run the interop example from the repository root.

```powershell
.\gradlew.bat :examples:native-interop:run_web
```

The task builds the WebAssembly application, serves it on an available localhost
port, and opens it in your browser. Press Ctrl+C to stop the server. On Linux or
macOS, use `./gradlew`.

Use the same command with `hello-world`, `buffers`, `native-interop`, `native-callbacks`,
`reflection`, `portability`, `substitution`, or `diagnostics`. Use `build_web` to build the
files without starting the server. The HTML, JavaScript, and Wasm files are in
`examples/<example>/build/native/web/debug/`. Add `-PnativeBuildType=RELEASE`
to either task for an optimized build in `web/release/`.

The diagnostics page lets you crash the main or render thread and download the
saved report. Its private build archive resolves the fault to a C++ source line.
See the [diagnostics example](examples/diagnostics/README.md).

## Run native examples on desktop, iOS and Android

The [buffers example](examples/buffers/src/main/java/com/github/xpenatan/jnative/examples/buffers/BufferExample.java)
computes cumulative distances and writes them to a direct float view after a
one-byte header. It checks the data and view position on each platform.

All eight examples have the following Gradle tasks. Replace `reflection` with the example name.

| Target | Build | Run or verify |
| --- | --- | --- |
| Windows or Linux | `:examples:reflection:build_native` | `:examples:reflection:verify_host` |
| macOS | `:examples:reflection:build_macos` | `:examples:reflection:run_macos`, `:examples:reflection:verify_macos` |
| iOS Simulator | `:examples:reflection:build_ios_simulator` | `:examples:reflection:run_ios_simulator`, `:examples:reflection:verify_ios_simulator` |
| iPhone or iPad | `:examples:reflection:build_ios` | Link the ARM64 static library into a signed iOS host app |
| Android | `:examples:reflection:build_android` | `:examples:reflection:run_android`, `:examples:reflection:verify_android` |

On Android, start an emulator or connect a device with USB debugging enabled, then run
`.\gradlew.bat :examples:reflection:run_android`. The task selects its ABI and runs the native
executable through `adb`. Set `ANDROID_SERIAL` if multiple devices are connected.
The build-only task defaults to `arm64-v8a`. Override it with `-PandroidAbi=x86_64`.
Install the NDK under `ANDROID_HOME` or set `ANDROID_NDK_HOME` to the desired NDK.
The output is in `examples/<example>/build/native/android/<abi>/<debug-or-release>/`.
Android apps can also embed the generated CMake project through `externalNativeBuild`.
An embedded Android app can set `java.io.tmpdir` to its private cache directory.
[Android NDK CMake guide](https://developer.android.com/ndk/guides/cmake)

On a Mac with Xcode selected, run `./gradlew :examples:reflection:run_macos`.
For iOS, boot an iPhone simulator and run `./gradlew :examples:reflection:run_ios_simulator`.
Set `SIMULATOR_UDID` to choose a specific booted simulator. The `build_ios` task uses the
iPhoneOS SDK to produce a device library. An app can include the generated project with
`add_subdirectory`, link `jNative::Application`, and call `jn_app_initialize`,
`jn_app_main` and `jn_app_shutdown`. The portability example includes a working host
integration. [Host CMake project](examples/portability/src/host/CMakeLists.txt)

Run `./gradlew verify_macos`, `./gradlew verify_ios_simulator` or `./gradlew verify_android`
to check all eight examples on that target. Add `-PnativeBuildType=RELEASE` for an optimized build.
In the Java build API, select `NativePlatform.MACOS`, `IOS`, `IOS_SIMULATOR` or `ANDROID`
with `NativeBuilder.platform(...)`. The CLI accepts the same targets as `--platform macos`,
`ios`, `ios-simulator` or `android`.

## Example validation

The [Platform examples workflow](.github/workflows/workflow_examples.yml)
uses three jobs in parallel. Each job builds the project, runs the Release
examples and runs `checkLibrary` on the same machine.

| Runner | Example checks |
| --- | --- |
| Windows | Windows x64 |
| Linux | Linux x64, Android emulator, Android ARM64 build and Chrome WebAssembly |
| macOS | macOS, iOS Simulator, iPhoneOS ARM64 build and portability host link |

Each runnable target checks all eight examples and decodes crashes from
the main and worker threads. Both mobile ARM64 checks are build-only.
`checkLibrary` runs the library tests, including `:jNative:core:fastTest`,
and the Debug and Release C++ runtime contracts.

Releases also require `:jNative:core:platformTest` on all three hosts before
staging or publishing. It checks C++11 and C++17 and compares generated
programs with the JVM for reflection, garbage collection, threads, arrays
and buffers. To run these tests without publishing, open
[Platform examples](https://github.com/xpenatan/jNative/actions/workflows/workflow_examples.yml),
choose **Run workflow** and leave **Run native platform tests on all three hosts** checked.

Run [Benchmarks](.github/workflows/workflow_benchmarks.yml) manually to
measure a selected platform. See the [benchmark options](benchmarks/README.md#github-actions).

Run the desktop checks locally from the repository root. On Windows use
`gradlew.bat` in place of `./gradlew`. On macOS use `verify_macos` in place of
`verify_host`.

```text
./gradlew verify_host checkLibrary -PnativeBuildType=RELEASE
./gradlew :jNative:core:platformTest
```

The first command runs the desktop snapshot checks. The second runs the
additional release tests. The full `:jNative:core:test` suite builds many native executables.
Use JUnit filters to run individual checks.

```text
./gradlew :jNative:core:test --tests "*NativeMapsTest"
```

The [test harness](jNative/core/src/test/java/com/github/xpenatan/jnative/tests/ProcessHarness.java)
compiles each Java input in isolation with the release required by the test.
Use `-PnativeTestGenerator`, `-PnativeTestReleaseFlags` and `-PnativeTestForks`
to configure native builds and parallel JUnit processes.

With Emscripten and Chromium installed, run `:examples:hello-world:verify_web`
to check the example's own WebAssembly build against its expected output,
`:examples:diagnostics:verify_web` for diagnostics, and
`:jNative:core:verifyWebWorker` for Java workers and exceptions. Set
`-PwebBrowser=<executable>` to select the browser.

Licensed under the [Apache License 2.0](LICENSE).
