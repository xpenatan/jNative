#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
using Hash = std::uint64_t;

int seed(int i) {
    return (i * 73 + (i >> 4) * 19 + 13) & 1023;
}

Hash mix(Hash hash, float value) {
    std::uint32_t bits;
    std::memcpy(&bits, &value, sizeof(bits));
    return hash * 31 + bits;
}

struct Result {
    Clock::duration elapsed;
    Hash hash;
};

Result particles(int size, int rounds, bool packed) {
    std::vector<float> x(packed ? 4 * size : size);
    std::vector<float> y(packed ? 0 : size), vx(y.size()), vy(y.size());
    for (int i = 0; i < size; ++i) {
        float px = static_cast<float>(seed(i));
        float py = static_cast<float>(seed(i + 1));
        float dx = (seed(i + 2) - 512) * 0.015625f;
        float dy = (seed(i + 3) - 512) * 0.015625f;
        if (packed) {
            x[4 * i] = px;
            x[4 * i + 1] = py;
            x[4 * i + 2] = dx;
            x[4 * i + 3] = dy;
        } else {
            x[i] = px;
            y[i] = py;
            vx[i] = dx;
            vy[i] = dy;
        }
    }
    auto start = Clock::now();
    if (packed) {
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < 4 * size; i += 4) {
                x[i] += x[i + 2];
                x[i + 1] += x[i + 3];
            }
        }
    } else {
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < size; ++i) {
                x[i] += vx[i];
                y[i] += vy[i];
            }
        }
    }
    auto elapsed = Clock::now() - start;
    Hash hash = 0;
    for (int i = 0; i < size; ++i) {
        hash = mix(hash, packed ? x[4 * i] : x[i]);
        hash = mix(hash, packed ? x[4 * i + 1] : y[i]);
    }
    return {elapsed, hash};
}

Result cull(int size, int rounds) {
    std::vector<int> x(size), y(size), visible(size);
    for (int i = 0; i < size; ++i) {
        x[i] = seed(i);
        y[i] = seed(17 * i);
    }
    int count = 0;
    Hash hash = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        count = 0;
        for (int i = 0; i < size; ++i)
            if (((x[i] + static_cast<unsigned>(r)) & 1023) < 640 && y[i] < 480) visible[count++] = i;
        hash += count;
        if (count) hash += visible[r % count];
    }
    auto elapsed = Clock::now() - start;
    for (int i = 0; i < count; ++i) hash = hash * 31 + visible[i];
    return {elapsed, hash};
}

Result gather(int size, int rounds) {
    std::vector<int> heights(size), path(size);
    std::uint32_t state = 7;
    for (int i = 0; i < size; ++i) {
        heights[i] = seed(i);
        state = 1664525u * state + 1013904223u;
        path[i] = (state >> 1) % size;
    }
    Hash total = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        heights[r % size] = r & 1023;
        for (int index : path) total += heights[index];
    }
    return {Clock::now() - start, total};
}

Result buckets(int size, int rounds, bool sort) {
    std::vector<int> tile(size), order(sort ? size : 0);
    std::array<int, 256> offsets{};
    for (int i = 0; i < size; ++i) tile[i] = seed(i) & 255;
    Hash hash = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        tile[r % size] = r & 255;
        offsets.fill(0);
        for (int key : tile) ++offsets[key];
        if (sort) {
            int sum = 0;
            for (int& offset : offsets) {
                int count = offset;
                offset = sum;
                sum += count;
            }
            for (int i = 0; i < size; ++i) order[offsets[tile[i]]++] = i;
            hash += order[r % size];
        } else {
            hash += offsets[r & 255];
        }
    }
    auto elapsed = Clock::now() - start;
    for (int value : offsets) hash = hash * 31 + value;
    for (int index : order) hash = hash * 31 + index;
    return {elapsed, hash};
}

Result stencil(int size, int rounds) {
    int width = size >= 4096 ? 64 : size >= 64 ? 8 : 4;
    std::vector<int> heat(size), next(size);
    for (int i = 0; i < size; ++i) heat[i] = next[i] = seed(i);
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        heat[r % size] = r & 1023;
        for (int row = width; row + 2 * width <= size; row += width) {
            for (int i = row + 1; i < row + width - 1; ++i) {
                int adjacent = heat[i - 1] + heat[i + 1] + heat[i - width] + heat[i + width];
                next[i] = (4 * heat[i] + adjacent + 4) >> 3;
            }
        }
        heat.swap(next);
    }
    auto elapsed = Clock::now() - start;
    Hash hash = 0;
    for (int value : heat) hash = hash * 31 + value;
    return {elapsed, hash};
}

float* volatile published;

Result buffers(const std::string& op, int size, int rounds) {
    bool write = op == "write-indexed" || op == "write-relative";
    bool relative = op == "read-relative" || op == "write-relative";
    bool stream = op == "vertex-stream";
    std::vector<float> buffer(size), data(size), positions(stream ? size : 0);
    for (int i = 0; i < size; ++i) {
        float value = (seed(i) - 512) * 0.25f;
        if (stream) positions[i] = value;
        else if (write) data[i] = value;
        else buffer[i] = value;
    }
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        auto cursor = buffer.data();
        float offset = (r & 255) * 0.125f;
        if (stream) {
            for (float p : positions) *cursor++ = p + offset;
            cursor = buffer.data();
            for (float& value : data) value += *cursor++;
        } else if (write) {
            data[r % size] = offset;
            if (relative) {
                for (float value : data) *cursor++ = value;
            } else {
                for (int i = 0; i < size; ++i) buffer[i] = data[i];
            }
            published = buffer.data();
        } else {
            buffer[r % size] = offset;
            if (relative) {
                for (float& value : data) value += *cursor++;
            } else {
                for (int i = 0; i < size; ++i) data[i] += buffer[i];
            }
        }
    }
    auto elapsed = Clock::now() - start;
    published = nullptr;
    Hash hash = 0;
    for (float value : write ? buffer : data) hash = mix(hash, value);
    return {elapsed, hash};
}
} // namespace

int main(int argc, char** argv) {
    if (argc != 5) return 2;
    std::string op = argv[1];
    int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]), samples = std::stoi(argv[4]);
    if (size < 1 || size > 65536 || rounds < 1 || samples < 1) return 2;
    for (int i = -3; i < samples; ++i) {
        Result result;
        if (op == "particles-packed" || op == "particles-soa") result = particles(size, rounds, op == "particles-packed");
        else if (op == "cull") result = cull(size, rounds);
        else if (op == "gather") result = gather(size, rounds);
        else if (op == "histogram" || op == "counting-sort") result = buckets(size, rounds, op == "counting-sort");
        else if (op == "stencil") result = stencil(size, rounds);
        else if (op == "write-indexed" || op == "write-relative" || op == "read-indexed"
                || op == "read-relative" || op == "vertex-stream") result = buffers(op, size, rounds);
        else return 2;
        if (i >= 0) {
            auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(result.elapsed).count();
            std::cout << "BENCH," << op << ',' << size << ',' << rounds << ',' << ns << ','
                      << (result.hash & 0x7fffffffffffffffULL) << '\n';
        }
    }
}
