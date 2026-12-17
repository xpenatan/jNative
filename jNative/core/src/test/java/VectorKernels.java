/** Integer array windows, vector tails, alias checks and ordered exceptions. */
public class VectorKernels {
    private final int[] input = new int[136];
    private final int[] output = new int[132];

    static int filter(int[] src, int[] dst, int first, int end) {
        int neighbors = -23;
        for (int i = first; i < end; ++i) {
            neighbors = src[i - 1] + src[i + 1];
            dst[i] = (4 * src[i] + neighbors + 4) >>> 3;
        }
        return neighbors;
    }

    static void mix(int[] src, int[] dst, int end) {
        for (int i = 0; i < end; ++i) dst[i] = (src[i] << 33) - (src[i + 1] >>> -1);
    }

    static void strided(int[] src, int[] dst, int end) {
        for (int i = 0; i < end; ++i) dst[i] = src[i * 2] + 3;
    }

    static void dependent(int[] src, int[] dst, int end) {
        int sum = 0;
        for (int i = 0; i < end; ++i) {
            sum += src[i];
            dst[i] = sum;
        }
    }

    static void increment(int[] values, int i) {
        values[i] += 3;
    }

    static void changed(int[] values, int i) {
        int saved = values[i];
        values[i + 1] = saved;
    }

    static void print(int[] values) {
        long hash = 0;
        for (int value : values) hash = hash * 31 + value;
        System.out.println(hash);
    }

    void exercise(int length) {
        for (int i = 0; i < input.length; ++i) input[i] = Integer.MIN_VALUE + i * 123456789;
        input[1] = Integer.MAX_VALUE;
        input[2] = -1;
        int end = 1 + length;
        System.out.println(filter(input, output, 1, end));
        print(output);
        System.out.println(filter(input, input, 1, end));
        print(input);
        mix(input, output, length);
        print(output);
        strided(input, output, length / 2);
        print(output);
        dependent(input, output, length);
        print(output);
    }

    void exceptions() {
        try { filter(input, output, 1, 134); }
        catch (ArrayIndexOutOfBoundsException expected) { print(output); }
        try { filter(input, output, 0, 6); }
        catch (ArrayIndexOutOfBoundsException expected) { print(output); }
        increment(output, 2);
        print(output);
        try { changed(output, output.length - 1); }
        catch (ArrayIndexOutOfBoundsException expected) { System.out.println("changed"); }
        try { increment(output, -1); }
        catch (ArrayIndexOutOfBoundsException expected) { System.out.println("negative"); }
        try { increment(null, 0); }
        catch (NullPointerException expected) { System.out.println("null"); }
    }

    public static void main(String[] args) {
        var kernels = new VectorKernels();
        for (int size : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 63, 64, 65, 66, 67, 68, 128, 130})
            kernels.exercise(size);
        kernels.exceptions();
    }
}
