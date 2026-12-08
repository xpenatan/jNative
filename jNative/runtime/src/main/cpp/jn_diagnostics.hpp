#pragma once
#include <array>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <ostream>
#include <string>
#include <vector>
#include <exception>
#include "jn_diagnostic_common.hpp"

#ifndef JNATIVE_NATIVE_TRACES
#define JNATIVE_NATIVE_TRACES 0
#endif
#ifndef JNATIVE_JAVA_TRACES
#define JNATIVE_JAVA_TRACES 1
#endif
#ifndef JNATIVE_CRASH_REPORTS
#define JNATIVE_CRASH_REPORTS 0
#endif

namespace jnative {
#if defined(__EMSCRIPTEN__) && JNATIVE_CRASH_REPORTS
struct Throwable;
void report_web_throwable(const char* event, const std::string& message, const Throwable& error);
void mark_wasm_trap(const char* file, unsigned line) noexcept;
// Some engines expose only the Wasm function index. Record the exact source
// for an explicitly raised trap immediately before executing the instruction.
#define JNATIVE_DIAGNOSTIC_TRAP() do { ::jnative::mark_wasm_trap(__FILE__, __LINE__); __asm__ volatile("unreachable"); } while (false)
#elif defined(__EMSCRIPTEN__)
#define JNATIVE_DIAGNOSTIC_TRAP() __asm__ volatile("unreachable")
#else
#define JNATIVE_DIAGNOSTIC_TRAP() std::abort()
#endif
struct NativeFrame {
    std::uintptr_t pc=0;
    std::shared_ptr<const diagnostics::Module> module;
};
struct NativeTrace {
#ifdef __EMSCRIPTEN__
    std::string browser_stack;
    const char* construction_file = nullptr;
    unsigned construction_line = 0;
#endif
    std::array<NativeFrame,64> frames{};
    unsigned count=0;
    std::uint64_t thread=0;
    std::string thread_name;
    bool truncated=false;
};
NativeTrace capture_native_trace() noexcept;
void print_native_trace(const NativeTrace&, std::ostream&);
struct NativeCause { std::string message; const NativeTrace* trace; const char* capture_site; };
std::string save_native_report(const char* event,const std::string& message,const NativeTrace&,
        const char* capture_site="construction",const std::vector<NativeCause>& causes={}) noexcept;
class NativeException : public std::exception {
    std::string message_;
    NativeTrace trace_;
public:
#if defined(__EMSCRIPTEN__) && JNATIVE_NATIVE_TRACES
    // Wasm source maps record one location per instruction. Keep the original
    // caller even if the optimizer inlines this constructor into a native import.
    explicit NativeException(std::string message, const char* file = __builtin_FILE(), unsigned line = __builtin_LINE())
        : message_(std::move(message)), trace_(capture_native_trace()) {
        trace_.construction_file = file;
        trace_.construction_line = line;
    }
#else
    explicit NativeException(std::string message) : message_(std::move(message)),trace_(capture_native_trace()) {}
#endif
    const char* what() const noexcept override {return message_.c_str();}
    const NativeTrace& native_trace() const noexcept {return trace_;}
};
void report_native_exception(const std::exception&,std::ostream&) noexcept;
void diagnostics_attach_thread() noexcept;
void diagnostics_detach_thread() noexcept;
void diagnostics_thread_name(const std::string&) noexcept;
::jnative::platform::Path diagnostics_report_directory();
const char* diagnostics_capability() noexcept;
const char* diagnostics_build_id() noexcept;
class DiagnosticSession {
public:
    DiagnosticSession() noexcept;
    ~DiagnosticSession();
    DiagnosticSession(const DiagnosticSession&)=delete;
};
}
