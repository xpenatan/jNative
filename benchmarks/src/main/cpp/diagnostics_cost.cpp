#include "jn_runtime.hpp"
#include <chrono>
#include <cstdint>
#include <iostream>
#include <string>
#ifdef _WIN32
#include <windows.h>
#include <psapi.h>
#include <tlhelp32.h>
#endif

namespace {
volatile std::uint64_t sink = 0;

#if defined(_MSC_VER)
__declspec(noinline)
#elif defined(__GNUC__)
__attribute__((noinline))
#endif
std::uint64_t tick(std::uint64_t value) {
#if JNATIVE_JAVA_TRACES
    jnative::JavaFrame frame("game.Cost.tick", "Cost.java");
#endif
    return ((value ^ (value >> 11)) * 6364136223846793005ULL) + 1442695040888963407ULL;
}

#ifdef _WIN32
void report_helper_memory() {
    HANDLE snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snapshot == INVALID_HANDLE_VALUE) return;
    PROCESSENTRY32W entry{};
    entry.dwSize = sizeof(entry);
    if (Process32FirstW(snapshot, &entry)) {
        do {
            if (entry.th32ParentProcessID != GetCurrentProcessId()
                    || std::wstring(entry.szExeFile) != L"jnative-diagnostics.exe") continue;
            HANDLE process = OpenProcess(PROCESS_QUERY_INFORMATION | PROCESS_VM_READ, FALSE, entry.th32ProcessID);
            if (!process) continue;
            PROCESS_MEMORY_COUNTERS counters{};
            counters.cb = sizeof(counters);
            if (GetProcessMemoryInfo(process, &counters, sizeof(counters)))
                std::cout << " helper_working_set=" << counters.WorkingSetSize;
            CloseHandle(process);
        } while (Process32NextW(snapshot, &entry));
    }
    CloseHandle(snapshot);
}
#endif
}

extern "C" std::int32_t measure_cost(std::int32_t iterations) {
    // Verification exercises frame creation and exception capture without timing a loop.
    if (iterations == 0) {
        jnative::Throwable error;
        sink = tick(error.stack.size());
        return 7;
    }
    using Clock = std::chrono::steady_clock;
    auto begin = Clock::now();
    auto value = sink;
    for (std::int32_t i = 0; i < iterations; ++i) value = tick(value);
    sink = value;
    auto loop = Clock::now();
    for (int i = 0; i < 1000; ++i) {
        jnative::Throwable error;
        sink += error.stack.size();
    }
    auto exceptions = Clock::now();
    std::cout << "loop_ms=" << std::chrono::duration<double, std::milli>(loop - begin).count()
              << " capture_us=" << std::chrono::duration<double, std::micro>(exceptions - loop).count() / 1000;
#ifdef _WIN32
    report_helper_memory();
#endif
    std::cout << std::endl;
    return 7;
}
