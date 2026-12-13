/** Deterministic CPU game workloads. Size counts matrices, vertices, boxes or cells. */
public class SimulationLoops {
    static int seed(int i) {
        return (i * 73 + (i >>> 4) * 19 + 13) & 1023;
    }

    static float component(int i) {
        return ((seed(i) & 31) - 16) * 0.0625f;
    }

    static long checksum(float[] values) {
        long hash = 0;
        for (float value : values) hash = hash * 31 + (Float.floatToRawIntBits(value) & 0xffff_ffffL);
        return hash;
    }

    static void emit(String op, int size, int rounds, long elapsed, long hash, boolean report) {
        if (report)
            System.out.println("BENCH," + op + "," + size + "," + rounds + "," + elapsed + "," + (hash & Long.MAX_VALUE));
    }

    // Multiply a changing parent transform by each local 4x4 matrix, row major.
    static void matrices(int size, int rounds, boolean report) {
        float[] parent = new float[16];
        float[] local = new float[16 * size];
        float[] world = new float[local.length];
        for (int i = 0; i < 16; ++i) parent[i] = component(i);
        for (int i = 0; i < local.length; ++i) local[i] = component(i + 19);
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            parent[r & 15] = (r & 31) * 0.03125f;
            for (int m = 0; m < local.length; m += 16) {
                for (int row = 0; row < 16; row += 4) {
                    for (int c = 0; c < 4; ++c) {
                        int i = m + c;
                        world[i + row] = parent[row] * local[i] + parent[row + 1] * local[i + 4]
                                + parent[row + 2] * local[i + 8] + parent[row + 3] * local[i + 12];
                    }
                }
            }
            // Keep the feedback bounded and away from underflow on long runs.
            local[r % local.length] = 0.25f + world[(r + 1) % world.length] * 0.125f;
        }
        long elapsed = System.nanoTime() - start;
        emit("matrix-4x4", size, rounds, elapsed, checksum(world), report);
    }

    // Two weighted bone transforms per vertex from a palette of 32 affine matrices.
    static void skin(int size, int rounds, boolean report) {
        float[] bones = new float[32 * 12];
        float[] rest = new float[size * 3];
        float[] pose = new float[rest.length];
        int[] joints = new int[2 * size];
        float[] weights = new float[size];
        for (int i = 0; i < bones.length; ++i) bones[i] = component(i);
        for (int i = 0; i < rest.length; ++i) rest[i] = component(i + 7);
        for (int i = 0; i < size; ++i) {
            joints[2 * i] = seed(i) & 31;
            joints[2 * i + 1] = seed(i + 1) & 31;
            weights[i] = (seed(i + 2) & 15) * 0.0625f;
        }
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            bones[(r & 31) * 12 + 3] = (r & 63) * 0.125f;
            for (int i = 0; i < size; ++i) {
                int v = 3 * i;
                float x = rest[v], y = rest[v + 1], z = rest[v + 2], w = weights[i];
                for (int axis = 0; axis < 3; ++axis) {
                    int a = 12 * joints[2 * i] + 4 * axis;
                    int b = 12 * joints[2 * i + 1] + 4 * axis;
                    float p = bones[a] * x + bones[a + 1] * y + bones[a + 2] * z + bones[a + 3];
                    float q = bones[b] * x + bones[b + 1] * y + bones[b + 2] * z + bones[b + 3];
                    pose[v + axis] = p * w + q * (1.0f - w);
                }
            }
            rest[r % rest.length] = (r & 15) * 0.125f + pose[r % pose.length] * 0.125f;
        }
        long elapsed = System.nanoTime() - start;
        emit("skinning", size, rounds, elapsed, checksum(pose), report);
    }

    static void collision(int size, int rounds, boolean report) {
        int[] x = new int[size], y = new int[size], side = new int[size];
        for (int i = 0; i < size; ++i) {
            x[i] = seed(i);
            y[i] = seed(i * 17);
            side[i] = 1 + (seed(i + 9) & 31);
        }
        long hits = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            int left = r & 1023, top = (r * 11) & 1023;
            for (int i = 0; i < size; ++i)
                if (x[i] < left + 128 && x[i] + side[i] > left
                        && y[i] < top + 96 && y[i] + side[i] > top) hits += i + 1;
        }
        long elapsed = System.nanoTime() - start;
        emit("collision", size, rounds, elapsed, hits, report);
    }

    static void grid(int size, int rounds, boolean report) {
        int[] x = new int[size], y = new int[size], next = new int[size];
        int[] heads = new int[32 * 32];
        for (int i = 0; i < size; ++i) {
            x[i] = seed(i);
            y[i] = seed(i * 17);
        }
        long visits = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < heads.length; ++i) heads[i] = -1;
            for (int i = 0; i < size; ++i) {
                x[i] = (x[i] + 3) & 1023;
                int cell = (y[i] >>> 5) * 32 + (x[i] >>> 5);
                next[i] = heads[cell];
                heads[cell] = i;
            }
            for (int i = heads[r & 1023]; i >= 0; i = next[i]) visits += i + 1;
        }
        long elapsed = System.nanoTime() - start;
        for (int i : heads) visits = visits * 31 + i;
        for (int i : next) visits = visits * 31 + i;
        emit("spatial-grid", size, rounds, elapsed, visits, report);
    }

    // Breadth-first search on a four-neighbor grid, including partial final rows.
    static void path(int size, int rounds, boolean report) {
        int width = size < 4096 ? 8 : 64;
        int[] queue = new int[size], distance = new int[size], blocked = new int[size];
        for (int i = 0; i < size; ++i)
            if (i % width != 0 && i / width != (size - 1) / width && (seed(i) & 7) == 0) blocked[i] = 1;
        long hash = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < size; ++i) distance[i] = -1;
            int goal = size - 1 - r % size;
            queue[0] = 0;
            distance[0] = 0;
            int tail = 1;
            for (int head = 0; head < tail; ++head) {
                int cell = queue[head];
                if (cell == goal) break;
                for (int direction = 0; direction < 4; ++direction) {
                    int n;
                    if (direction == 0) n = cell - width;
                    else if (direction == 1) n = cell + width;
                    else if (direction == 2) n = cell % width == 0 ? -1 : cell - 1;
                    else n = (cell + 1) % width == 0 ? -1 : cell + 1;
                    if (n >= 0 && n < size && blocked[n] == 0 && distance[n] < 0) {
                        queue[tail++] = n;
                        distance[n] = distance[cell] + 1;
                    }
                }
            }
            hash = hash * 31 + distance[goal];
        }
        long elapsed = System.nanoTime() - start;
        emit("pathfinding", size, rounds, elapsed, hash, report);
    }

    static void sample(String op, int size, int rounds, boolean report) {
        switch (op) {
            case "matrix-4x4" -> matrices(size, rounds, report);
            case "skinning" -> skin(size, rounds, report);
            case "collision" -> collision(size, rounds, report);
            case "spatial-grid" -> grid(size, rounds, report);
            case "pathfinding" -> path(size, rounds, report);
            default -> throw new IllegalArgumentException(op);
        }
    }

    public static void main(String[] args) {
        int size = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        if (size < 1 || size > 65536 || rounds < 1 || samples < 1) throw new IllegalArgumentException();
        for (int i = 0; i < 3; ++i) sample(args[0], size, rounds, false);
        for (int i = 0; i < samples; ++i) sample(args[0], size, rounds, true);
    }
}
