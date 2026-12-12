# jNative

jNative converts Java bytecode into C++ and compiles standalone executables
without a JVM. It includes garbage collection, threading, basic reflection and
C/C++ native interop.

The [project-owned comparison suite](tests/conformance/README.md) compares jNative
with GraalVM Native Image and standalone C++ on 192 cases. Run
`./gradlew :tests:conformance:listComparisonCases` to see each Java source,
C++ counterpart, operation and input size. The timed runner uses Windows and MSVC.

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

jNative publishes snapshots to the [Central snapshot repository](https://central.sonatype.com/repository/maven-snapshots/)
using the first seven characters of the Git commit hash followed by `-SNAPSHOT`.
Use the same version for every jNative module, for example
`com.github.xpenatan.jNative:jnative-core:<7-character-hash>-SNAPSHOT`.
Gradle reads the commit from the checkout. When building from a source archive,
pass `-PjNativeSnapshot=<7-character-hash>-SNAPSHOT` with the archive's commit hash.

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

The [Platform examples workflow](.github/workflows/workflow_examples.yml) builds
Release and runs all eight examples on Windows, Linux, macOS, iOS Simulator, an
Android emulator and Chrome. It also compiles every example for Android ARM64
and iPhoneOS ARM64 and links the iPhoneOS portability host. Each runnable target
checks the example output and exports and decodes main- and worker-thread crashes.
The desktop jobs also run library tests, Debug and Release C++ runtime contracts
and focused JVM comparisons covering reflection, garbage collection, threads,
arrays and buffers. The native library tests exercise generated code in both
C++11 portable mode and C++17. A manual release must pass the entire platform workflow for
the release commit before staging or publishing. The two mobile ARM64 builds do
not exercise physical devices.

Run the desktop checks locally from the repository root. On Windows use
`gradlew.bat` in place of `./gradlew`. On macOS use `verify_macos` in place of
`verify_host`.

```text
./gradlew verify_host checkLibrary :tests:conformance:platformTest -PnativeBuildType=RELEASE
```

Run `:examples:diagnostics:verify_web` for the browser checks. The full
`:tests:conformance:test` task has additional compiler and runtime tests
and compiles many native executables.

Licensed under the [Apache License 2.0](LICENSE).
