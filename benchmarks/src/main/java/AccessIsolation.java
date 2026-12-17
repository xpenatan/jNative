import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Indexed reads, writes, arithmetic and array ownership have separate timed regions. */
public class AccessIsolation {
    static volatile int[] shared;

    static void sample(String operation, int size, int rounds, boolean report) {
        if (operation.equals("byte-put")) putBytes(size, rounds, report);
        else if (operation.equals("byte-get")) getBytes(size, rounds, report);
        else if (operation.equals("float-get")) getFloats(size, rounds, report);
        else if (operation.equals("float-sum")) sumFloats(size, rounds, report);
        else if (operation.equals("float-array-cast")) castArray(size, rounds, report);
        else if (operation.equals("int-update")) updateInts(size, rounds, report);
        else if (operation.equals("array-private")) copyPrivate(size, rounds, report);
        else if (operation.equals("array-observed")) copyObserved(size, rounds, report);
        else throw new IllegalArgumentException(operation);
    }

    static void emit(String operation, int size, int rounds, long elapsed, long checksum, boolean report) {
        if (report) System.out.println("BENCH," + operation + "," + size + "," + rounds + "," + elapsed + "," + checksum);
    }

    static void putBytes(int size, int rounds, boolean report) {
        long checksum = 0;
        ByteBuffer target = ByteBuffer.allocateDirect(size);
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < size; ++i) target.put(i, (byte) (r + i));
            checksum += target.get(r % size);
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < size; ++i) checksum += target.get(i) * (long) (i + 1);
        emit("byte-put", size, rounds, elapsed, checksum, report);
    }

    static void getBytes(int size, int rounds, boolean report) {
        long checksum = 0;
        ByteBuffer source = ByteBuffer.allocateDirect(size);
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source.put(r % size, (byte) r);
            for (int i = 0; i < size; ++i) checksum += source.get(i);
        }
        long elapsed = System.nanoTime() - start;
        emit("byte-get", size, rounds, elapsed, checksum, report);
    }

    static void getFloats(int size, int rounds, boolean report) {
        long checksum = 0;
        FloatBuffer source = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source.put(r % size, r & 255);
            for (int i = 0; i < size; ++i) checksum += (int) source.get(i);
        }
        long elapsed = System.nanoTime() - start;
        emit("float-get", size, rounds, elapsed, checksum, report);
    }

    // All input values are integers in [0, 255]. Even the largest per-round
    // sum fits exactly in a float, so all three float probes agree.
    static void sumFloats(int size, int rounds, boolean report) {
        long checksum = 0;
        FloatBuffer source = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source.put(r % size, r & 255);
            float sum = 0;
            for (int i = 0; i < size; ++i) sum += source.get(i);
            checksum += (int) sum;
        }
        long elapsed = System.nanoTime() - start;
        emit("float-sum", size, rounds, elapsed, checksum, report);
    }

    static void castArray(int size, int rounds, boolean report) {
        long checksum = 0;
        float[] source = new float[size];
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = r & 255;
            for (int i = 0; i < source.length; ++i) checksum += (int) source[i];
        }
        long elapsed = System.nanoTime() - start;
        emit("float-array-cast", size, rounds, elapsed, checksum, report);
    }

    static void updateInts(int size, int rounds, boolean report) {
        long checksum = 0;
        int[] values = new int[size];
        for (int i = 0; i < size; ++i) values[i] = i;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < values.length; ++i) values[i] = values[i] * 1664525 + 1013904223;
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < size; ++i) checksum += (values[i] & 0xffffffffL) * (1 + i % 7);
        emit("int-update", size, rounds, elapsed, checksum, report);
    }

    static void copyPrivate(int size, int rounds, boolean report) {
        long checksum = 0;
        int[] source = new int[size];
        int[] target = new int[size];
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = r;
            System.arraycopy(source, 0, target, 0, size);
            checksum += target[r % size];
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < size; ++i) checksum += (long) target[i] * (1 + i % 7);
        emit("array-private", size, rounds, elapsed, checksum, report);
    }

    static void copyObserved(int size, int rounds, boolean report) {
        long checksum = 0;
        int[] source = new int[size];
        int[] target = new int[size];
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            source[r % size] = r;
            System.arraycopy(source, 0, target, 0, size);
            shared = target;
            checksum += shared[r % size];
        }
        long elapsed = System.nanoTime() - start;
        shared = null;
        for (int i = 0; i < size; ++i) checksum += (long) target[i] * (1 + i % 7);
        emit("array-observed", size, rounds, elapsed, checksum, report);
    }

    public static void main(String[] args) {
        String operation = args[0];
        int size = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        if (size < 1 || size > 65536 || rounds < 1 || samples < 1) throw new IllegalArgumentException();
        for (int i = 0; i < 3; ++i) sample(operation, size, rounds, false);
        for (int i = 0; i < samples; ++i) sample(operation, size, rounds, true);
    }
}
