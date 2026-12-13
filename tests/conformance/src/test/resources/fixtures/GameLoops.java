import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** One operation per process. All storage is allocated before the clock starts. */
public class GameLoops {
    static volatile FloatBuffer published;

    static int seed(int i) {
        return (i * 73 + (i >>> 4) * 19 + 13) & 1023;
    }

    static long mix(long hash, float value) {
        return hash * 31 + (Float.floatToRawIntBits(value) & 0xffff_ffffL);
    }

    static void emit(String op, int size, int rounds, long elapsed, long hash, boolean report) {
        if (report)
            System.out.println("BENCH," + op + "," + size + "," + rounds + "," + elapsed + "," + (hash & Long.MAX_VALUE));
    }

    static void particles(String op, int size, int rounds, boolean report) {
        boolean packed = op.equals("particles-packed");
        float[] x = new float[packed ? 4 * size : size];
        float[] y = new float[packed ? 0 : size];
        float[] vx = new float[packed ? 0 : size];
        float[] vy = new float[packed ? 0 : size];
        for (int i = 0; i < size; ++i) {
            float px = seed(i);
            float py = seed(i + 1);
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
        long start = System.nanoTime();
        if (packed) {
            for (int r = 0; r < rounds; ++r) {
                for (int i = 0; i < x.length; i += 4) {
                    x[i] += x[i + 2];
                    x[i + 1] += x[i + 3];
                }
            }
        } else {
            for (int r = 0; r < rounds; ++r) {
                for (int i = 0; i < x.length; ++i) {
                    x[i] += vx[i];
                    y[i] += vy[i];
                }
            }
        }
        long elapsed = System.nanoTime() - start;
        long hash = 0;
        for (int i = 0; i < size; ++i) {
            hash = mix(hash, packed ? x[4 * i] : x[i]);
            hash = mix(hash, packed ? x[4 * i + 1] : y[i]);
        }
        emit(op, size, rounds, elapsed, hash, report);
    }

    static void cull(int size, int rounds, boolean report) {
        int[] x = new int[size];
        int[] y = new int[size];
        int[] visible = new int[size];
        for (int i = 0; i < size; ++i) {
            x[i] = seed(i);
            y[i] = seed(17 * i);
        }
        int count = 0;
        long hash = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            count = 0;
            for (int i = 0; i < size; ++i)
                if (((x[i] + r) & 1023) < 640 && y[i] < 480) visible[count++] = i;
            hash += count;
            if (count != 0) hash += visible[r % count];
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < count; ++i) hash = hash * 31 + visible[i];
        emit("cull", size, rounds, elapsed, hash, report);
    }

    static void gather(int size, int rounds, boolean report) {
        int[] heights = new int[size];
        int[] path = new int[size];
        int state = 7;
        for (int i = 0; i < size; ++i) {
            heights[i] = seed(i);
            state = 1664525 * state + 1013904223;
            path[i] = (state >>> 1) % size;
        }
        long total = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            heights[r % size] = r & 1023;
            for (int i = 0; i < path.length; ++i) total += heights[path[i]];
        }
        emit("gather", size, rounds, System.nanoTime() - start, total, report);
    }

    // The stable scatter groups entity indices by their current tile.
    static void buckets(String op, int size, int rounds, boolean report) {
        boolean sort = op.equals("counting-sort");
        int[] tile = new int[size];
        int[] offsets = new int[256];
        int[] order = new int[sort ? size : 0];
        for (int i = 0; i < size; ++i) tile[i] = seed(i) & 255;
        long hash = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            tile[r % size] = r & 255;
            for (int k = 0; k < offsets.length; ++k) offsets[k] = 0;
            for (int i = 0; i < tile.length; ++i) ++offsets[tile[i]];
            if (sort) {
                int sum = 0;
                for (int k = 0; k < offsets.length; ++k) {
                    int count = offsets[k];
                    offsets[k] = sum;
                    sum += count;
                }
                for (int i = 0; i < tile.length; ++i) order[offsets[tile[i]]++] = i;
                hash += order[r % size];
            } else {
                hash += offsets[r & 255];
            }
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < offsets.length; ++i) hash = hash * 31 + offsets[i];
        for (int i = 0; i < order.length; ++i) hash = hash * 31 + order[i];
        emit(op, size, rounds, elapsed, hash, report);
    }

    static void stencil(int size, int rounds, boolean report) {
        int width = size >= 4096 ? 64 : size >= 64 ? 8 : 4;
        int[] heat = new int[size];
        int[] next = new int[size];
        for (int i = 0; i < size; ++i) heat[i] = next[i] = seed(i);
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            heat[r % size] = r & 1023;
            for (int row = width; row + 2 * width <= size; row += width) {
                for (int i = row + 1; i < row + width - 1; ++i) {
                    int adjacent = heat[i - 1] + heat[i + 1] + heat[i - width] + heat[i + width];
                    next[i] = (4 * heat[i] + adjacent + 4) >>> 3;
                }
            }
            int[] swap = heat;
            heat = next;
            next = swap;
        }
        long elapsed = System.nanoTime() - start;
        long hash = 0;
        for (int i = 0; i < heat.length; ++i) hash = hash * 31 + heat[i];
        emit("stencil", size, rounds, elapsed, hash, report);
    }

    static void writeIndexed(FloatBuffer dst, float[] data) {
        for (int i = 0; i < data.length; ++i) dst.put(i, data[i]);
    }

    static void writeRelative(FloatBuffer dst, float[] data) {
        for (int i = 0; i < data.length; ++i) dst.put(data[i]);
    }

    static void readIndexed(FloatBuffer src, float[] data) {
        for (int i = 0; i < data.length; ++i) data[i] += src.get(i);
    }

    static void readRelative(FloatBuffer src, float[] data) {
        for (int i = 0; i < data.length; ++i) data[i] += src.get();
    }

    static void translate(FloatBuffer dst, float[] positions, float offset) {
        for (int i = 0; i < positions.length; ++i) dst.put(positions[i] + offset);
    }

    static void buffers(String op, int size, int rounds, boolean report) {
        boolean write = op.startsWith("write-");
        boolean relative = op.equals("read-relative") || op.equals("write-relative");
        boolean stream = op.equals("vertex-stream");
        FloatBuffer buffer = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        float[] data = new float[size];
        float[] positions = new float[stream ? size : 0];
        for (int i = 0; i < size; ++i) {
            float value = (seed(i) - 512) * 0.25f;
            if (stream) positions[i] = value;
            else if (write) data[i] = value;
            else buffer.put(i, value);
        }
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            buffer.position(0);
            if (stream) {
                translate(buffer, positions, (r & 255) * 0.125f);
                buffer.flip();
                readRelative(buffer, data);
            } else if (write) {
                data[r % size] = (r & 255) * 0.125f;
                if (relative) writeRelative(buffer, data);
                else writeIndexed(buffer, data);
                published = buffer;
            } else {
                buffer.put(r % size, (r & 255) * 0.125f);
                if (relative) readRelative(buffer, data);
                else readIndexed(buffer, data);
            }
        }
        long elapsed = System.nanoTime() - start;
        published = null;
        if (buffer.position() != (relative || stream ? size : 0) || buffer.limit() != size)
            throw new IllegalStateException("buffer state");
        long hash = 0;
        for (int i = 0; i < size; ++i) hash = mix(hash, write ? buffer.get(i) : data[i]);
        emit(op, size, rounds, elapsed, hash, report);
    }

    static void sample(String op, int size, int rounds, boolean report) {
        if (op.equals("particles-packed") || op.equals("particles-soa")) particles(op, size, rounds, report);
        else if (op.equals("cull")) cull(size, rounds, report);
        else if (op.equals("gather")) gather(size, rounds, report);
        else if (op.equals("histogram") || op.equals("counting-sort")) buckets(op, size, rounds, report);
        else if (op.equals("stencil")) stencil(size, rounds, report);
        else if (op.equals("read-indexed") || op.equals("read-relative") ||
                op.equals("write-indexed") || op.equals("write-relative") || op.equals("vertex-stream"))
            buffers(op, size, rounds, report);
        else throw new IllegalArgumentException(op);
    }

    public static void main(String[] args) {
        String op = args[0];
        int size = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        if (size < 1 || size > 65536 || rounds < 1 || samples < 1) throw new IllegalArgumentException();
        for (int i = 0; i < 3; ++i) sample(op, size, rounds, false);
        for (int i = 0; i < samples; ++i) sample(op, size, rounds, true);
    }
}
