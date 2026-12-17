#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <iostream>
#include <numeric>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
std::atomic<int*> shared{nullptr};

void sample(const std::string& op, int size, int rounds, bool report) {
    std::int64_t checksum = 0;
    Clock::duration duration;
    if (op == "byte-put") {
        std::vector<std::int8_t> target(size);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < size; ++i) target[i] = static_cast<std::int8_t>(unsigned(r) + i);
            checksum += target[r % size];
        }
        duration = Clock::now() - start;
        for (int i = 0; i < size; ++i) checksum += target[i] * std::int64_t(i + 1);
    } else if (op == "byte-get") {
        std::vector<std::int8_t> source(size);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = static_cast<std::int8_t>(r);
            for (auto value : source) checksum += value;
        }
        duration = Clock::now() - start;
    } else if (op == "float-get" || op == "float-array-cast") {
        std::vector<float> source(size);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = static_cast<float>(r & 255);
            for (auto value : source) checksum += static_cast<int>(value);
        }
        duration = Clock::now() - start;
    } else if (op == "float-sum") {
        std::vector<float> source(size);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = static_cast<float>(r & 255);
            float sum = 0;
            for (auto value : source) sum += value;
            checksum += static_cast<int>(sum);
        }
        duration = Clock::now() - start;
    } else if (op == "int-update") {
        std::vector<std::uint32_t> values(size);
        std::iota(values.begin(), values.end(), 0u);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r)
            for (auto& value : values) value = value * 1664525u + 1013904223u;
        duration = Clock::now() - start;
        for (int i = 0; i < size; ++i) checksum += std::int64_t(values[i]) * (1 + i % 7);
    } else {
        std::vector<int> source(size), target(size);
        const bool observed = op == "array-observed";
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = r;
            std::copy(source.begin(), source.end(), target.begin());
            if (observed) {
                shared = target.data();
                checksum += shared.load()[r % size];
            } else checksum += target[r % size];
        }
        duration = Clock::now() - start;
        if (observed) shared = nullptr;
        for (int i = 0; i < size; ++i) checksum += std::int64_t(target[i]) * (1 + i % 7);
    }
    if (report) {
        auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count();
        std::cout << "BENCH," << op << ',' << size << ',' << rounds << ',' << elapsed << ',' << checksum << '\n';
    }
}
}

int main(int argc, char** argv) {
    if (argc != 5) return 2;
    const std::string op = argv[1];
    const int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]), samples = std::stoi(argv[4]);
    if (op != "byte-put" && op != "byte-get" && op != "float-get" && op != "int-update"
            && op != "float-sum" && op != "float-array-cast"
            && op != "array-private" && op != "array-observed") return 2;
    if (size < 1 || size > 65536 || rounds < 1 || samples < 1) return 2;
    for (int i = 0; i < 3; ++i) sample(op, size, rounds, false);
    for (int i = 0; i < samples; ++i) sample(op, size, rounds, true);
}
