# Release diagnostics example

## Run and export a browser crash

Run the following command from the repository root with Emscripten installed.

```powershell
.\gradlew.bat :examples:diagnostics:run_web
```

Click **Crash render**. The saved report shows the thread and the trap's source
location. Once it appears, reload and click
**Export** next to the render-thread crash. The browser downloads a JSON file.
**Crash main** exercises the Java main thread. **Caught exception** records the
construction site of a handwritten C++ exception that Java catches and prints.
The page keeps reports in browser storage on the same origin. If storage is
unavailable, export the report before reloading. The launcher defaults to port
8080. Set `-PwebPort=8081` to choose another stable port.

Decode the downloaded JSON from the repository root. Substitute its actual path.

```powershell
.\gradlew.bat :jNative:cli:run --args='decode --report "C:/Downloads/jnative-REPORT-ID.json" --symbols "examples/diagnostics/build/native/diagnostics"'
```

The decoded stack identifies `user/demo.cpp` and the faulting line. The CLI uses
`emsymbolizer` from `EMSCRIPTEN`, `EMSDK`, or your path. For JSON output add
`--format json`.

Chrome and Firefox provide Wasm instruction offsets, which the matching source
map resolves to file and line. WebKit can supply only function indices. The
decoder then resolves function names. For an explicitly raised
`JNATIVE_DIAGNOSTIC_TRAP()`, the report also records the trap's C++ source
location. The caught native exception records its own construction location.

`build_web` builds the page without opening a browser. Add
`-PnativeBuildType=RELEASE` to build or run the optimized version. To keep the
exact symbols when publishing a release, run:

```powershell
.\gradlew.bat :examples:diagnostics:prepare_web_release -PnativeArchiveStore=D:/Private/GameSymbols
```

Serve the files in `build/native/web/release` over HTTPS (or localhost) with the
`application/wasm` MIME type for the Wasm file and the isolation headers
`Cross-Origin-Opener-Policy: same-origin` and
`Cross-Origin-Embedder-Policy: require-corp`. Keep the private archive on the developer machine.
Point `decode --symbols` at that store for reports from the published build.

Run `:examples:diagnostics:verify_web` to check browser downloads, reloads and CLI
decoding, and to compare the other six examples against their expected output.
It defaults to Chrome and accepts a Chrome or Firefox
executable path via `-PwebTestBrowser`.

## Android, macOS and iOS Simulator

Run one of the following tasks from the repository root. Each launches the example,
catches a native exception, deliberately crashes the main and render threads in
separate runs, exports each report on the next launch and checks the decoded
faulting line in `user/demo.cpp`.

```sh
./gradlew :examples:diagnostics:verify_android
./gradlew :examples:diagnostics:verify_macos
./gradlew :examples:diagnostics:verify_ios_simulator
```

Android uses a connected device or emulator and the NDK's `llvm-addr2line`.
Apple builds use Xcode's `dsymutil` to archive DWARF and `atos` to decode it.
Verification writes the decoded reports under this example's
`build/verification/<platform>/`. Add `-PnativeBuildType=RELEASE` to check optimized code.
For an interactive Android export, run `:examples:diagnostics:run_android -PsampleCommand=worker`
and then `:examples:diagnostics:run_android -PsampleCommand=export`. Use `adb pull`
on the attachment directory printed by the second command. The macOS and simulator
run tasks accept the same arguments. The iPhoneOS library embeds in a signed app.
The final app owns its fatal handlers, report directory and symbol archive.

## Desktop diagnostics

This example generates a native player and a small local report flow. The player
runs without Java. Its C++ native method can deliberately fail on the main or
render thread; the following launch discovers saved reports and can export an
attachment for a support request.

Build Release and retain its private archive outside build output:

~~~powershell
.\gradlew.bat :examples:diagnostics:prepare_release -PnativeArchiveStore=D:/Private/GameSymbols
~~~

The task uses the module's configured build directory. Ship the contents of
build/native/release, including jnative-diagnostics.exe and any dependent DLLs.
The task prints the permanent archive directory. Do not ship that archive.

For development, build_native defaults to Debug and writes to build/native/debug.
Use -PnativeBuildType=RELEASE with build_native for a Release build without permanent
archiving. prepare_release always builds Release. The two output directories coexist.

Run the example from the repository root:

~~~powershell
.\examples\diagnostics\build\native\release\diagnostics-demo.exe reports
.\examples\diagnostics\build\native\release\diagnostics-demo.exe exception
.\examples\diagnostics\build\native\release\diagnostics-demo.exe worker
.\examples\diagnostics\build\native\release\diagnostics-demo.exe reports
.\examples\diagnostics\build\native\release\diagnostics-demo.exe export
~~~

exception constructs an owned native exception and prints it after crossing the
Java native boundary. worker deliberately crashes a render thread. crash performs
the same fault on the main thread. Export copies the most recently written report
and its dump, when present, into a fresh attachment directory and prints its path.
The example sends nothing over the network. A real launcher can ask the player to
submit that attachment using its own support flow.

Reports default to %LOCALAPPDATA%/jNative/diagnostics-demo/crashes on Windows.
Set JNATIVE_REPORT_DIR to choose another writable location. JNATIVE_INCLUDE_DUMP=0
keeps address reports without memory dumps. The helper also supports
--export <report> <destination> --without-dump.

Decode the submitted report with the developer CLI:

~~~powershell
.\gradlew.bat :jNative:cli:run --args="decode --report D:/Submitted/report.json --symbols D:/Private/GameSymbols --from-dump"
~~~

Omit --from-dump to use the raw stacks saved by the helper. Use --format json for
structured output. The expected application fault resolves to user/demo.cpp,
including the native call and generated render-thread callback when available.

Extract the exact archived sources:

~~~powershell
.\gradlew.bat :jNative:cli:run --args="extract-sources --symbols D:/Private/GameSymbols/BUILD_ID --destination D:/CrashSources/BUILD_ID"
~~~

The default PACKAGE_DIRECTORIES layout preserves Java package folders. The
PACKAGE_FILENAME alternative is configured with the builder and keeps the full
package in the filename. Both are covered by conformance tests.

Linux builds use the same native project with CMake. Linux reports contain a
minimal signal/PC record; use the system's configured core collection for complete
thread unwinding. Automated Linux core-file decoding is unavailable; inspect a
collected core manually with GDB and the exact archived image. The `decode`
command still supports the captured signal/PC report.
No core configuration is changed by this example.

The example intentionally uses console pause on normal exit, including Release.
Redirected input/output skips the pause; a fatal crash terminates rather than
entering normal shutdown.
