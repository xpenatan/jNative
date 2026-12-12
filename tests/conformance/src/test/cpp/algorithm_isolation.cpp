#include <algorithm>
#include <chrono>
#include <cstdint>
#include <iostream>
#include <numeric>
#include <string>
#include <vector>

namespace {
std::int64_t search(const std::vector<int>& values, int rounds) {
    std::int64_t sum = 0;
    std::uint32_t state = 42;
    const int size = static_cast<int>(values.size());
    for (int r = 0; r < rounds; ++r) {
        for (int i = 0; i < size; ++i) {
            state = state * UINT32_C(1664525) + UINT32_C(1013904223);
            const int key = static_cast<int>(state >> 16) % (2 * size + 1) - 1;
            sum += std::lower_bound(values.begin(), values.end(), key) - values.begin();
        }
    }
    return sum;
}

void sample(const std::string& operation, int size, int rounds, bool report) {
    const bool scan = operation == "prefix-sum";
    // Unsigned scan values give the same modulo-2^32 sums as Java int.
    std::vector<std::uint32_t> sums(scan ? size : 0);
    std::vector<int> keys(scan ? 0 : size);
    if (scan) std::iota(sums.begin(), sums.end(), 1u);
    else for (int i = 0; i < size; ++i) keys[i] = 2 * i;
    std::int64_t checksum = 0;
    const auto start = std::chrono::steady_clock::now();
    if (scan) {
        for (int r = 0; r < rounds; ++r)
            std::partial_sum(sums.begin(), sums.end(), sums.begin());
    } else {
        checksum = search(keys, rounds);
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - start).count();
    if (scan) {
        for (int i = 0; i < size; ++i) checksum += std::int64_t(sums[i]) * (1 + i % 7);
    }
    if (report)
        std::cout << "BENCH," << operation << ',' << size << ',' << rounds << ',' << elapsed << ',' << checksum << '\n';
}
}

int main(int argc, char** argv) {
    if (argc != 5) return 2;
    const std::string operation = argv[1];
    const int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]), samples = std::stoi(argv[4]);
    if (operation != "lower-bound" && operation != "prefix-sum") return 2;
    if (size < 1 || size > 32767 || rounds < 1 || samples < 1) return 2;
    for (int i = 0; i < 3; ++i) sample(operation, size, rounds, false);
    for (int i = 0; i < samples; ++i) sample(operation, size, rounds, true);
}
