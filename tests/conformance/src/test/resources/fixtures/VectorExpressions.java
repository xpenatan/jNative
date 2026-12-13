/** Strict floating-point evaluation, aliasing and Java exception order. */
public class VectorExpressions {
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
