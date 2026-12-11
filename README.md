# jNative

jNative converts Java bytecode into C++ and compiles standalone executables
without a JVM. It includes garbage collection, threading, basic reflection and
C/C++ native interop.

The [project-owned comparison suite](tests/conformance/README.md) compares jNative
with GraalVM Native Image and standalone C++ using repository-owned workloads.

The [substitution API](docs/substitutions.md) lets providers replace complete
classes or exact methods while application bytecode keeps its original imports.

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

Use the same command with `hello-world`, `native-interop`, `native-callbacks`,
`reflection`, `portability`, `substitution`, or `diagnostics`. Use `build_web` to build the
files without starting the server. The HTML, JavaScript, and Wasm files are in
`examples/<example>/build/native/web/debug/`. Add `-PnativeBuildType=RELEASE`
to either task for an optimized build in `web/release/`.

The diagnostics page lets you crash the main or render thread and download the
saved report. Its private build archive resolves the fault to a C++ source line.
See the [diagnostics example](examples/diagnostics/README.md).

## Run native examples on macOS, iOS and Android

All seven examples have the following Gradle tasks. Replace `reflection` with the example name.

| Target | Build | Run or verify |
| --- | --- | --- |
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
to check all seven examples on that target. Add `-PnativeBuildType=RELEASE` for an optimized build.
In the Java build API, select `NativePlatform.MACOS`, `IOS`, `IOS_SIMULATOR` or `ANDROID`
with `NativeBuilder.platform(...)`. The CLI accepts the same targets as `--platform macos`,
`ios`, `ios-simulator` or `android`.

## Example validation

The [Platform examples workflow](.github/workflows/workflow_examples.yml) builds
Release and runs all seven examples on Windows, Linux, macOS, iOS Simulator, an
Android emulator and Chrome. It also compiles every example for Android ARM64
and iPhoneOS ARM64 and links the iPhoneOS portability host. Each runnable target
checks the example output and exports and decodes main- and worker-thread crashes.
Run `verify_host` to repeat the desktop checks locally or
`:examples:diagnostics:verify_web` to repeat the browser checks.

Licensed under the [Apache License 2.0](LICENSE).
