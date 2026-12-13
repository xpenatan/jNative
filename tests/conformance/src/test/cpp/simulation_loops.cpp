#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
using Hash = std::uint64_t;
struct Result {
    Clock::duration elapsed;
    Hash hash;
};

int seed(int i) {
    return (i * 73 + (i >> 4) * 19 + 13) & 1023;
}

float component(int i) {
    return ((seed(i) & 31) - 16) * 0.0625f;
}

Hash checksum(const std::vector<float>& values) {
    Hash hash = 0;
    for (float f : values) {
        std::uint32_t bits;
        std::memcpy(&bits, &f, sizeof(bits));
        hash = hash * 31 + bits;
    }
    return hash;
}

Result matrices(int size, int rounds) {
    std::array<float, 16> parent;
    std::vector<float> local(16 * size), world(16 * size);
    for (int i = 0; i < 16; ++i) parent[i] = component(i);
    for (int i = 0; i < 16 * size; ++i) local[i] = component(i + 19);
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        parent[r & 15] = (r & 31) * 0.03125f;
        for (int m = 0; m < size; ++m) {
            const float* b = local.data() + 16 * m;
            float* dst = world.data() + 16 * m;
            for (int row = 0; row < 16; row += 4) {
                const float* a = parent.data() + row;
                for (int c = 0; c < 4; ++c)
                    dst[row + c] = a[0] * b[c] + a[1] * b[c + 4] + a[2] * b[c + 8] + a[3] * b[c + 12];
            }
        }
        local[r % (16 * size)] = 0.25f + world[(r + 1) % (16 * size)] * 0.125f;
    }
    auto elapsed = Clock::now() - start;
    return {elapsed, checksum(world)};
}

Result skin(int size, int rounds) {
    std::array<float, 32 * 12> bones;
    std::vector<float> rest(size * 3), pose(size * 3), weights(size);
    std::vector<int> joints(size * 2);
    for (int i = 0; i < 32 * 12; ++i) bones[i] = component(i);
    for (int i = 0; i < size * 3; ++i) rest[i] = component(i + 7);
    for (int i = 0; i < size; ++i) {
        joints[2 * i] = seed(i) & 31;
        joints[2 * i + 1] = seed(i + 1) & 31;
        weights[i] = (seed(i + 2) & 15) * 0.0625f;
    }
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        bones[(r & 31) * 12 + 3] = (r & 63) * 0.125f;
        for (int i = 0; i < size; ++i) {
            const float* v = rest.data() + 3 * i;
            const float* first = bones.data() + joints[2 * i] * 12;
            const float* second = bones.data() + joints[2 * i + 1] * 12;
            auto transform = [v](const float* row) {
                return row[0] * v[0] + row[1] * v[1] + row[2] * v[2] + row[3];
            };
            for (int axis = 0; axis < 3; ++axis)
                pose[3 * i + axis] = transform(first + 4 * axis) * weights[i]
                        + transform(second + 4 * axis) * (1.0f - weights[i]);
        }
        int j = r % (size * 3);
        rest[j] = (r & 15) * 0.125f + pose[j] * 0.125f;
    }
    auto elapsed = Clock::now() - start;
    return {elapsed, checksum(pose)};
}

Result collision(int size, int rounds) {
    std::vector<int> x(size), y(size), side(size);
    for (int i = 0; i < size; ++i) {
        x[i] = seed(i);
        y[i] = seed(i * 17);
        side[i] = 1 + (seed(i + 9) & 31);
    }
    Hash hits = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        int left = r & 1023, top = (r * 11u) & 1023;
        for (int i = 0; i < size; ++i)
            if (x[i] < left + 128 && x[i] + side[i] > left
                    && y[i] < top + 96 && y[i] + side[i] > top) hits += i + 1;
    }
    return {Clock::now() - start, hits};
}

Result grid(int size, int rounds) {
    std::vector<int> x(size), y(size), next(size);
    std::array<int, 1024> heads;
    for (int i = 0; i < size; ++i) {
        x[i] = seed(i);
        y[i] = seed(i * 17);
    }
    Hash visits = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        heads.fill(-1);
        for (int i = 0; i < size; ++i) {
            x[i] = (x[i] + 3) & 1023;
            int cell = (y[i] >> 5) * 32 + (x[i] >> 5);
            next[i] = heads[cell];
            heads[cell] = i;
        }
        for (int i = heads[r & 1023]; i >= 0; i = next[i]) visits += i + 1;
    }
    auto elapsed = Clock::now() - start;
    for (int i : heads) visits = visits * 31 + i;
    for (int i : next) visits = visits * 31 + i;
    return {elapsed, visits};
}

Result path(int size, int rounds) {
    int width = size < 4096 ? 8 : 64;
    std::vector<int> queue(size), distance(size), blocked(size);
    for (int i = 0; i < size; ++i)
        if (i % width != 0 && i / width != (size - 1) / width && (seed(i) & 7) == 0) blocked[i] = 1;
    Hash hash = 0;
    auto start = Clock::now();
    for (int r = 0; r < rounds; ++r) {
        std::fill(distance.begin(), distance.end(), -1);
        int goal = size - 1 - r % size;
        queue[0] = 0;
        distance[0] = 0;
        int tail = 1;
        for (int head = 0; head < tail; ++head) {
            int cell = queue[head];
            if (cell == goal) break;
            for (int n : {cell - width, cell + width, cell % width == 0 ? -1 : cell - 1,
                          (cell + 1) % width == 0 ? -1 : cell + 1}) {
                if (n >= 0 && n < size && !blocked[n] && distance[n] < 0) {
                    queue[tail++] = n;
                    distance[n] = distance[cell] + 1;
                }
            }
        }
        hash = hash * 31 + distance[goal];
    }
    return {Clock::now() - start, hash};
}

Result sample(const std::string& op, int size, int rounds) {
    if (op == "matrix-4x4") return matrices(size, rounds);
    if (op == "skinning") return skin(size, rounds);
    if (op == "collision") return collision(size, rounds);
    if (op == "spatial-grid") return grid(size, rounds);
    if (op == "pathfinding") return path(size, rounds);
    throw std::invalid_argument(op);
}
} // namespace

int main(int argc, char** argv) {
    if (argc != 5) return 2;
    std::string op = argv[1];
    int size = std::stoi(argv[2]), rounds = std::stoi(argv[3]), samples = std::stoi(argv[4]);
    if (size < 1 || size > 65536 || rounds < 1 || samples < 1) return 2;
    for (int i = -3; i < samples; ++i) {
        auto result = sample(op, size, rounds);
        if (i >= 0) {
            auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(result.elapsed).count();
            std::cout << "BENCH," << op << ',' << size << ',' << rounds << ',' << ns << ','
                      << (result.hash & 0x7fffffffffffffffULL) << '\n';
        }
    }
}
