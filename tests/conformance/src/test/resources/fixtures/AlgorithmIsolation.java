/** One sample owns its array. Only the algorithm and its loop are timed. */
public class AlgorithmIsolation {
    static int lowerBound(int[] values, int key) {
        int low = 0;
        int high = values.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (values[middle] < key) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    static long search(int[] values, int rounds) {
        long sum = 0;
        int state = 42;
        for (int r = 0; r < rounds; r++) {
            for (int i = 0; i < values.length; i++) {
                state = state * 1664525 + 1013904223;
                int key = (state >>> 16) % (2 * values.length + 1) - 1;
                sum += lowerBound(values, key);
            }
        }
        return sum;
    }

    static void prefixSum(int[] values, int rounds) {
        for (int r = 0; r < rounds; r++) {
            int sum = 0;
            for (int i = 0; i < values.length; i++) {
                sum += values[i];
                values[i] = sum;
            }
        }
    }

    static void sample(String operation, int size, int rounds, boolean report) {
        boolean scan = operation.equals("prefix-sum");
        int[] values = new int[size];
        for (int i = 0; i < size; i++) values[i] = scan ? i + 1 : 2 * i;
        long checksum = 0;
        long start = System.nanoTime();
        if (scan) prefixSum(values, rounds);
        else checksum = search(values, rounds);
        long elapsed = System.nanoTime() - start;
        if (scan) {
            for (int i = 0; i < size; i++) checksum += (values[i] & 0xffffffffL) * (1 + i % 7);
        }
        if (report) System.out.println("BENCH," + operation + "," + size + "," + rounds + "," + elapsed + "," + checksum);
    }

    public static void main(String[] args) {
        String operation = args[0];
        int size = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        if (!operation.equals("lower-bound") && !operation.equals("prefix-sum"))
            throw new IllegalArgumentException(operation);
        if (size < 1 || size > 32767 || rounds < 1 || samples < 1) throw new IllegalArgumentException();
        for (int i = 0; i < 3; i++) sample(operation, size, rounds, false);
        for (int i = 0; i < samples; i++) sample(operation, size, rounds, true);
    }
}
