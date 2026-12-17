public class PrefixSumLoops {
    static int scan(int[] values, int sum) {
        int i = 0;
        for (; i < values.length; ++i) {
            sum += values[i];
            values[i] = sum;
        }
        return sum ^ i;
    }

    static int subtract(int[] values, int sum) {
        for (int i = 0; i < values.length; ++i) {
            sum -= values[i];
            values[i] = sum;
        }
        return sum;
    }

    static int withSideEffect(int[] values, int sum) {
        int xor = 0;
        for (int i = 0; i < values.length; ++i) {
            sum += values[i];
            values[i] = sum;
            xor ^= sum;
        }
        return xor;
    }

    static volatile int[] external;

    static void observed(int count) {
        int[] values = new int[count];
        values[0] = 123;
        external = values;
        int sum = 23;
        for (int i = 0; i < values.length; ++i) {
            sum += values[i];
            values[i] = sum;
        }
        System.out.println(external[count - 1]);
    }

    static void run(int size) {
        int[] values = new int[size];
        for (int i = 0; i < size; ++i) values[i] = i * 0x7fff1234 + 57;
        System.out.println(scan(values, 0x7ffffffd));
        long hash = 0;
        for (int i = 0; i < size; ++i) hash = 31 * hash + values[i];
        System.out.println(hash);
        System.out.println(subtract(values, -5));
        System.out.println(withSideEffect(values, 5));
    }

    public static void main(String[] args) {
        for (int n : new int[] {0, 1, 2, 3, 4, 5, 63, 64, 65, 127, 128, 131, 1025}) run(n);
        observed(67);
    }
}
