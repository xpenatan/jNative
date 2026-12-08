#include "jn_diagnostics.hpp"
#include "jn_runtime.hpp"
#include "jnative_identity.hpp"
#include <emscripten.h>
#include <pthread.h>

namespace jnative {
namespace {
thread_local std::string thread_name;

EM_JS(int, browser_stack, (char* dest, int capacity), {
    return stringToUTF8(new Error().stack || '', dest, capacity);
});
EM_JS_DEPS(jnative_stack_dependencies, "$stringToUTF8,$UTF8ToString");
EM_JS(void, browser_thread, (const char* name, const char* build), {
    globalThis.jnativeThread = UTF8ToString(name);
    globalThis.jnativeBuild = UTF8ToString(build);
});
EM_JS(void, browser_report, (const char* event, const char* message, const char* stack,
                             const char* name, const char* site, const char* file, unsigned line, const char* managed), {
    globalThis.jnativeCapture?.(UTF8ToString(event), UTF8ToString(message), UTF8ToString(stack),
                                UTF8ToString(site), UTF8ToString(name), file ? UTF8ToString(file) : '', line,
                                managed ? JSON.parse(UTF8ToString(managed)) : []);
});
}

NativeTrace capture_native_trace() noexcept {
    NativeTrace trace;
#if JNATIVE_NATIVE_TRACES
    try {
        trace.browser_stack.resize(16384);
        int count = browser_stack(&trace.browser_stack[0], trace.browser_stack.size());
        trace.browser_stack.resize(count);
        trace.thread = pthread_self();
        trace.thread_name = thread_name;
    } catch(...) {}
#endif
    return trace;
}
void mark_wasm_trap(const char* file, unsigned line) noexcept {
    EM_ASM({ globalThis.jnativeTrapSite = ({file: UTF8ToString($0), line: $1}); }, file, line);
}
void print_native_trace(const NativeTrace& trace, std::ostream& output) {
    if(!trace.browser_stack.empty()) output << trace.browser_stack << '\n';
}
std::string save_native_report(const char* event, const std::string& message, const NativeTrace& trace,
                               const char* site, const std::vector<NativeCause>&) noexcept {
#if JNATIVE_CRASH_REPORTS
    browser_report(event, message.c_str(), trace.browser_stack.c_str(), trace.thread_name.c_str(), site,
                   trace.construction_file, trace.construction_line, nullptr);
#endif
    return {};
}
#if JNATIVE_CRASH_REPORTS
void report_web_throwable(const char* event, const std::string& message, const Throwable& error) {
    std::string frames = "[";
    for(std::size_t i = 0; i < error.stack.size() && i < 64; ++i) {
        const auto& frame = error.stack[i];
        if(i) frames += ',';
        frames += "{\"type\":\"java\",\"method\":" + diagnostics::quote(frame.method)
                + ",\"source\":" + diagnostics::quote(frame.source) + ",\"line\":" + std::to_string(frame.line) + '}';
    }
    frames += ']';
#if JNATIVE_NATIVE_TRACES
    const auto& trace = error.native_stack;
    const char* site = error.native_capture_site;
#else
    NativeTrace trace;
    const char* site = "managed-exception";
#endif
    browser_report(event, message.c_str(), trace.browser_stack.c_str(), trace.thread_name.c_str(), site,
                   trace.construction_file, trace.construction_line, frames.c_str());
}
#endif
void report_native_exception(const std::exception& error, std::ostream& output) noexcept {
    try {
        auto owned = dynamic_cast<const NativeException*>(&error);
        auto trace = owned ? owned->native_trace() : capture_native_trace();
        auto site = owned ? "native-construction" : "native-boundary-catch";
        output << error.what() << '\n';
        print_native_trace(trace, output);
        save_native_report("native-exception", error.what(), trace, site);
    } catch(...) {}
}
void diagnostics_thread_name(const std::string& name) noexcept {
    thread_name = name;
    browser_thread(name.c_str(), JNATIVE_BUILD_ID);
}
void diagnostics_attach_thread() noexcept { browser_thread(thread_name.c_str(), JNATIVE_BUILD_ID); }
void diagnostics_detach_thread() noexcept { diagnostics_thread_name(""); }
platform::Path diagnostics_report_directory() { return {}; }
const char* diagnostics_capability() noexcept { return JNATIVE_CRASH_REPORTS ? "browser-local" : "browser-trace"; }
const char* diagnostics_build_id() noexcept { return JNATIVE_BUILD_ID; }
DiagnosticSession::DiagnosticSession() noexcept = default;
DiagnosticSession::~DiagnosticSession() = default;
}
