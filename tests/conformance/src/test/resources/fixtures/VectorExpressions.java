/** Strict floating-point evaluation, aliasing and Java exception order. */
public class VectorExpressions {
    static float unbox(float value) {
        return Float.valueOf(value).floatValue();
    }

    static double unboxDouble(double value) {
        return Double.valueOf(value).doubleValue();
    }

    static final class Counter {
        final int number;
        Counter(int number) { this.number = number; ++calls; }
        static Counter of(int number) { return new Counter(number); }
        int read() { return number; }
    }

    static int observable(int value) {
        return Counter.of(value).read();
    }

    static void integrate(float[] x, float[] y, float[] scale, int start, int end) {
        for (int i = start; i < end; ++i) {
            x[i] += scale[i];
            y[i] += x[i] * scale[i];
        }
    }

    static int repeated(float[] x, float[] y, float[] delta, int rounds) {
        int r = 0, i = -1;
        for (; r < rounds; ++r)
            for (i = 0; i < x.length; ++i) {
                x[i] += delta[i];
                y[i] += x[i] * delta[i];
            }
        return r * 31 + i;
    }

    static void changing(float[] x, float[] delta, int rounds) {
        for (int r = 0; r < rounds; ++r) {
            for (int i = 0; i < x.length; ++i) x[i] += delta[i];
            delta[0] += 1.0f;
        }
    }

    private final float[] updates, totals, deltas, shortOutput;

    void repeatChecks(int rounds) {
        float[] x = updates, y = totals, delta = deltas;
        int size = x.length;
        for (int i = 0; i < size; ++i) {
            x[i] = (i & 1) == 0 ? -0.0f : 16777216.0f;
            delta[i] = i * 0.1f;
        }
        int hash = repeated(x, y, delta, rounds);
        hash += repeated(x, x, delta, rounds);
        hash += repeated(x, y, x, rounds);
        if (size > 0) {
            changing(x, delta, rounds);
            try { repeated(x, shortOutput, delta, rounds); }
            catch (ArrayIndexOutOfBoundsException expected) { hash++; }
        }
        for (float value : x) hash = hash * 31 + Float.floatToIntBits(value);
        for (float value : y) hash = hash * 31 + Float.floatToIntBits(value);
        System.out.println(hash);
    }

    static void dependent(float[] x, int end) {
        for (int i = 1; i < end; ++i) x[i] += x[i - 1];
    }

    private final float[] positions = new float[131];
    private final float[] factors = new float[130];

    void exerciseUpdates(int end) {
        float[] x = positions, scale = factors;
        for (int i = 0; i < scale.length; ++i) {
            x[i] = (i - 1) * 1.0000001f;
            scale[i] = (i - 4) * 0.99999994f;
        }
        x[4] = Float.NEGATIVE_INFINITY;
        x[5] = -0.0f;
        try {
            integrate(x, x, scale, 1, end);
            integrate(x, scale, x, 2, end);
            dependent(x, end);
        } catch (ArrayIndexOutOfBoundsException expected) {
            System.out.println("partial");
        }
        int hash = 0;
        for (float value : x) hash = hash * 31 + Float.floatToIntBits(value);
        for (float value : scale) hash = hash * 31 + Float.floatToIntBits(value);
        System.out.println(hash);
    }

    static int transform(float[] x, float[] weights, float[] out, int offset, int first) {
        int lane = first, index = -1;
        for (; lane < 4; ++lane) {
            index = offset + lane;
            out[index + 1] = weights[0] * x[index] + weights[1] * x[index + 4];
        }
        return 100 * lane + index;
    }

    static void strided(float[] x, float[] out) {
        for (int i = 0; i < 4; ++i) out[i] = x[i * 2] + x[i];
    }

    static float sum(float[] x, int index) {
        float a = x[index];
        float b = x[index + 1];
        float c = x[index + 2];
        return a + b + c;
    }

    static int calls;

    static float interrupted(float[] x, int index) {
        float a = x[index];
        ++calls;
        float b = x[index + 1];
        float c = x[index + 2];
        return a + b + c;
    }

    static void print(float[] values) {
        for (float value : values) System.out.println(Float.floatToIntBits(value));
    }

    private final float[] weights = new float[2];
    private final float[] x = new float[9];
    private final float[] out;

    VectorExpressions(int size) {
        updates = new float[size];
        totals = new float[size];
        deltas = new float[size];
        shortOutput = new float[size > 0 ? size - 1 : 0];
        out = new float[size];
        weights[0] = 1.0000001f;
        weights[1] = -1f;
        x[0] = 0.99999994f;
        x[1] = -0.0f;
        x[2] = 7f;
        x[3] = -3f;
        x[4] = 1f;
        x[6] = -2f;
        x[7] = 8f;
        x[8] = 9f;
    }

    void exercise(int offset, int first) {
        try {
            System.out.println(transform(x, weights, out, offset, first));
        } catch (ArrayIndexOutOfBoundsException expected) {
            System.out.println("short");
        }
        print(out);
    }

    void bounds(int index) {
        try {
            System.out.println(Float.floatToIntBits(sum(x, index)));
        } catch (ArrayIndexOutOfBoundsException expected) {
            System.out.println("bounds");
        }
        try {
            interrupted(x, index);
        } catch (ArrayIndexOutOfBoundsException expected) {
            System.out.println(calls);
        }
    }

    static int remainderTests(int value, int divisor) {
        int result = 0;
        if (value % divisor == 0) result++;
        if ((value + 1) % divisor != 0) result += 2;
        return 10 * (value % divisor) + result;
    }

    public static void main(String[] args) {
        for (int size : new int[] {0, 1, 4, 15, 16, 64, 65, 132})
            for (int rounds : new int[] {-1, 0, 1, 3, 4, 5, 8, 11}) new VectorExpressions(size).repeatChecks(rounds);
        for (float value : new float[] {-0.0f, Float.MIN_VALUE, 1.25f, Float.NaN, Float.NEGATIVE_INFINITY}) {
            System.out.println(Float.floatToIntBits(unbox(value)));
            System.out.println(Double.doubleToLongBits(unboxDouble(value)));
        }
        System.out.println(observable(20) + calls);
        for (int end : new int[] {0, 1, 2, 5, 6, 64, 65, 66, 130, 131})
            new VectorExpressions(6).exerciseUpdates(end);
        for (int divisor : new int[] { 1, 2, 8, 64, 7, -1, -8, Integer.MIN_VALUE }) {
            for (int value : new int[] { -3, 0, 8, 63, Integer.MAX_VALUE, Integer.MIN_VALUE })
                System.out.println(remainderTests(value, divisor));
        }
        try {
            remainderTests(42, 0);
        } catch (ArithmeticException expected) {
            System.out.println("zero divisor");
        }
        VectorExpressions values = new VectorExpressions(6);
        values.exercise(0, 0);
        values.exercise(1, 0);
        values.exercise(0, 2);
        values.exercise(0, -1);
        values.exercise(0, 4);
        values.exercise(Integer.MAX_VALUE, 0);
        new VectorExpressions(3).exercise(0, 0);
        transform(values.x, values.x, values.out, 0, 0);
        print(values.out);
        transform(values.x, values.weights, values.x, 0, 0);
        print(values.x);
        transform(values.x, values.out, values.out, 0, 0);
        print(values.out);
        strided(values.x, values.out);
        print(values.out);
        values.bounds(6);
        values.bounds(7);
        values.bounds(8);
        values.bounds(-1);
        values.bounds(Integer.MAX_VALUE);
    }
}
