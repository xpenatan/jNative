#include <atomic>
#include <chrono>
#include <cstdint>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;

void sample(const std::string& operation, int size, int rounds, bool report) {
    std::int64_t checksum = 0;
    Clock::duration duration;
    if (operation == "worker-handoff") {
        std::atomic<int> request{0}, reply{0};
        std::atomic<bool> ready{false};
        std::thread worker([&] {
            ready = true;
            for (int next = 1; ; ++next) {
                int value;
                while ((value = request.load()) < next) {
                    if (value < 0) return;
                    std::this_thread::yield();
                }
                reply = value;
            }
        });
        while (!ready) std::this_thread::yield();
        const int messages = size * rounds;
        const auto start = Clock::now();
        for (int i = 1; i <= messages; ++i) {
            request = i;
            while (reply != i) std::this_thread::yield();
            checksum += reply.load();
        }
        duration = Clock::now() - start;
        request = -1;
        worker.join();
    } else if (operation == "worker-start") {
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            std::int64_t sum = 0;
            std::thread worker([&] {
                for (int i = 0; i < size; ++i) sum += i + 1;
            });
            worker.join();
            checksum += sum;
        }
        duration = Clock::now() - start;
    } else {
        const bool churn = operation == "gc-churn";
        std::vector<std::unique_ptr<int>> cells(size);
        for (int i = 0; i < size; ++i) cells[i] = std::make_unique<int>(i);
        const auto start = Clock::now();
        for (int r = 0; r < rounds; ++r) {
            if (churn) {
                for (int i = r & 3; i < size; i += 4) cells[i] = std::make_unique<int>(r + i);
            }
            ++*cells[r % size];
            // Replaced objects are reclaimed at assignment. There is no tracing phase.
            for (const auto& cell : cells) checksum += *cell;
        }
        duration = Clock::now() - start;
    }
    if (report) {
        auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count();
        std::cout << "BENCH," << operation << ',' << size << ',' << rounds << ',' << elapsed << ',' << checksum << '\n';
    }
}
}

int main(int argc, char** argv) {
    if (argc != 5) return 2;
    const std::string op = argv[1];
    const int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]), samples = std::stoi(argv[4]);
    if (op != "worker-handoff" && op != "worker-start" && op != "gc-live" && op != "gc-churn") return 2;
    if (size < 1 || rounds < 1 || samples < 1 || std::int64_t(size) * rounds >= INT32_MAX) return 2;
    for (int i = 0; i < 3; ++i) sample(op, size, rounds, false);
    for (int i = 0; i < samples; ++i) sample(op, size, rounds, true);
}
