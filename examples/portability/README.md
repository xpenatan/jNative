# Portability

`./gradlew :examples:portability:run_native` builds a standalone executable.
`./gradlew :examples:portability:run_web` builds the standalone application with Emscripten and opens it in a browser.
`./gradlew :examples:portability:run_host` builds a native parent that links the
same generated classes using `jNative::Application`. The host retains control
after Java main returns and checks shutdown before unloading.

The example covers objects, arrays, strings, reflection, threads and a C++ callback
into Java. Add `-PnativeBuildType=RELEASE` for Release. The compiler's default
language mode is retained; `-PcppStandard=20` explicitly selects another mode for
both builds. Custom native settings use `cmakeDefine`, `cmakeArgs`,
`cmakeBuildArgs`, `buildToolArgs`, and `cmakeToolchain` on `NativeBuilder`.
