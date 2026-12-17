#include <atomic>
#include <chrono>
#include <cstdint>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {
std::atomic<void*> escaped{nullptr};
volatile std::int64_t sink;
struct Box { int value; };
#if defined(JNATIVE_MAP_VALUES)
// Same input, capacity policy, publication and lifetime as the pointer
// control. This alternative measures value ownership without Java boxing.
struct Map {
    using Entries = std::unordered_map<int, int>;
    Entries entries;
    std::vector<const Entries::value_type*> order;
    explicit Map(bool) { entries.max_load_factor(.75f); }
};
#else
struct Hash { std::size_t operator()(const Box* box) const { return box->value; } };
struct Equal { bool operator()(const Box* a, const Box* b) const { return a->value == b->value; } };
struct Map {
    using Entries = std::unordered_map<Box*, Box*, Hash, Equal>;
    Entries entries;
    std::vector<const Entries::value_type*> order;
    bool owns_boxes;
    explicit Map(bool owns) : owns_boxes(owns) { entries.max_load_factor(.75f); }
    ~Map() {
        if (owns_boxes) for (const auto& entry : entries) {
            if (entry.first->value >= 128) delete entry.first;
            if (entry.second->value >= 128) delete entry.second;
        }
    }
};
#endif

int scattered_key(int index) {
    const auto mixed = (static_cast<std::uint32_t>(index) * 0x9e3779b9u) & 0x7fffffffu;
    return static_cast<int>(mixed ^ (mixed >> 13));
}

void sample(const std::string& operation, int size, int rounds, bool report) {
    const bool boxed = operation.compare(0, 6, "boxed-") == 0;
    const bool presized = operation.find("presized") != std::string::npos;
    const bool scattered = operation == "preboxed-scattered-presized";
    const bool linked = operation == "preboxed-linked-presized";
    if (!scattered && !linked && operation != "boxed-grow" && operation != "boxed-presized"
            && operation != "preboxed-grow" && operation != "preboxed-presized")
        throw std::invalid_argument(operation);
    std::vector<Box> keys(size), values(size);
#if !defined(JNATIVE_MAP_VALUES)
    Box cache[128];
    for (int i = 0; i < 128; i++) cache[i].value = i;
#endif
    for (int i = 0; i < size; i++) {
        keys[i].value = scattered ? scattered_key(i) : linked ? size - 1 - i : i;
        values[i].value = i + 1;
    }
    std::unique_ptr<Map> last;
    std::int64_t sum = 0;
    const auto start = std::chrono::steady_clock::now();
    for (int r = 0; r < rounds; r++) {
        auto map = std::make_unique<Map>(boxed);
        if (presized) map->entries.reserve(size);
        else map->entries.rehash(16);
        // References to unordered_map entries survive rehashing. An append-only
        // sequence is sufficient for this insertion and traversal workload.
        if (linked) map->order.reserve(size);
        for (int i = 0; i < size; i++) {
#if defined(JNATIVE_MAP_VALUES)
            int key = boxed ? i : keys[i].value;
            int value = boxed ? i + 1 : values[i].value;
#else
            Box* key = boxed ? (i < 128 ? &cache[i] : new Box{i}) : &keys[i];
            Box* value = boxed ? (i + 1 < 128 ? &cache[i + 1] : new Box{i + 1}) : &values[i];
#endif
            auto entry = map->entries.emplace(key, value).first;
            if (linked) map->order.push_back(&*entry);
        }
        escaped.store(map.get());
        sum += map->entries.size();
        last = std::move(map);
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - start).count();
    for (int i = 0; i < size; i++) {
#if defined(JNATIVE_MAP_VALUES)
        int value = last->entries.at(keys[i].value);
#else
        auto found = last->entries.find(&keys[i]);
        if (found == last->entries.end()) throw std::runtime_error("Lost entry");
        int value = found->second->value;
#endif
        if (value != i + 1) throw std::runtime_error("Incorrect entry");
        sum += value;
        if (scattered) sum += keys[i].value;
    }
    if (linked) {
        if (last->order.size() != keys.size()) throw std::runtime_error("Lost ordered entry");
        for (int i = 0; i < size; i++) {
            const auto& entry = *last->order[i];
#if defined(JNATIVE_MAP_VALUES)
            if (entry.first != keys[i].value || entry.second != values[i].value)
#else
            if (entry.first != &keys[i] || entry.second != &values[i])
#endif
                throw std::runtime_error("Incorrect insertion order");
            sum += static_cast<std::int64_t>(i + 1) * keys[i].value;
        }
    }
    sink = sum;
    escaped.store(nullptr);
    if (report) std::cout << "BENCH," << operation << ',' << size << ',' << rounds << ','
            << elapsed << ',' << sum << '\n';
}
}

int main(int argc, char** argv) {
    const std::string operation = argv[1];
    int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]);
    int samples = argc > 4 ? std::stoi(argv[4]) : 5;
    for (int i = 0; i < 3; i++) sample(operation, size, rounds, false);
    for (int i = 0; i < samples; i++) sample(operation, size, rounds, true);
}
