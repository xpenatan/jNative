import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ReadOnlyBufferException;

public class IndexedBufferLoops {
    static volatile float[] published;

    static void write(FloatBuffer target, float[] source) {
        for (int i = 0; i < source.length; ++i) target.put(i, source[i]);
    }

    static void fill(ByteBuffer target, int first, int end) {
        for (int i = first; i < end; ++i) target.put(i, (byte) (i - 137));
    }

    static long sum(ByteBuffer source, int end) {
        long result = 0;
        for (int i = 0; i < end; ++i) result += source.get(i);
        return result;
    }

    static void changing(ByteBuffer target, int end) {
        for (int i = 0; i < end; ++i) {
            if (i == 7) target.limit(i);
            target.put(i, (byte) i);
        }
    }

    static void putBytes(ByteBuffer dst, int first, int end) {
        for (int i = first; i < end; ++i) dst.put((byte) (i - 57));
    }

    static long readBytes(ByteBuffer src, int end) {
        long hash = 0;
        for (int i = 0; i < end; ++i) hash = hash * 31 + src.get();
        return hash;
    }

    static void putFloats(FloatBuffer dst, float[] values) {
        for (int i = 0; i < values.length; ++i) dst.put(values[i]);
    }

    static void getFloats(FloatBuffer src, float[] values) {
        for (int i = 0; i < values.length; ++i) values[i] = src.get();
    }

    static void accumulate(FloatBuffer src, float[] values) {
        for (int i = 0; i < values.length; ++i) values[i] += src.get();
    }

    static void accumulatePublished(FloatBuffer src, float[] values) {
        for (int i = 0; i < values.length; ++i) values[i] += src.get();
    }

    static void translate(FloatBuffer dst, float[] values, float offset) {
        for (int i = 0; i < values.length; ++i) dst.put(values[i] + offset);
    }

    static void subtract(FloatBuffer src, float[] values) {
        for (int i = 0; i < values.length; ++i) values[i] -= src.get();
    }

    static long checkAccumulation(FloatBuffer src, int size) {
        float[] sums = new float[size];
        for (int i = 0; i < size; ++i) sums[i] = (i - 48) * 0.0625f;
        src.position(1);
        accumulate(src, sums);
        long hash = src.position();
        for (int i = 0; i < size; ++i) hash = hash * 31 + Float.floatToIntBits(sums[i]);
        src.position(0);
        subtract(src, sums);
        for (int i = 0; i < size; ++i) hash = hash * 31 + Float.floatToIntBits(sums[i]);
        return hash;
    }

    static void writeFailing(ByteBuffer dst, int count, int fail) {
        for (int i = 0; i < count; ++i) dst.put((byte) (42 / (fail - i)));
    }

    static int readFailing(ByteBuffer src, int count, int fail) {
        int sum = 0;
        for (int i = 0; i < count; ++i) sum += src.get() / (fail - i);
        return sum;
    }

    static void relativeBytes(ByteBuffer buffer) {
        buffer.position(3).mark();
        putBytes(buffer, 9, 137);
        System.out.println(buffer.position());
        buffer.reset();
        System.out.println(readBytes(buffer, 128) + ":" + buffer.position());
        buffer.reset();
        try { writeFailing(buffer, 100, 67); }
        catch (ArithmeticException expected) { System.out.println("before " + buffer.position()); }
        buffer.reset();
        try { readFailing(buffer, 100, 67); }
        catch (ArithmeticException expected) { System.out.println("after " + buffer.position()); }
        buffer.reset();
        putBytes(buffer, -1, 1);
        System.out.println(buffer.position() + ":" + buffer.get(3));
    }

    static void relativeFloats(FloatBuffer buffer, int size) {
        float[] input = new float[size];
        for (int i = 0; i < input.length; ++i) input[i] = (i - 65) * 0.125f;
        buffer.position(3).mark();
        for (int i = 0; i < input.length; ++i) buffer.put(input[i]);
        System.out.println("wrote " + buffer.position());
        buffer.reset();
        FloatBuffer view = buffer.asReadOnlyBuffer();
        float[] output = new float[input.length];
        for (int i = 0; i < output.length; ++i) output[i] = view.get();
        for (int i = 0; i < input.length; ++i)
            if (input[i] != output[i]) throw new AssertionError();
        System.out.println(view.position() + ":" + buffer.position());
        partialFloats(buffer, input, output);
        buffer.limit(size + 3).position(3);
        input[7] = Float.NaN;
        input[8] = Float.POSITIVE_INFINITY;
        translate(buffer, input, -0.75f);
        System.out.println("translated " + buffer.position());
        for (int i = 0; i < input.length; ++i)
            if (Float.floatToIntBits(buffer.get(i + 3)) != Float.floatToIntBits(input[i] - 0.75f))
                throw new AssertionError();
    }

    // Keep exception handlers outside the allocation site so the compiler
    // can prove that the two payloads are confined to these methods.
    static void partialFloats(FloatBuffer buffer, float[] input, float[] output) {
        try { putFloats(buffer.asReadOnlyBuffer(), input); }
        catch (ReadOnlyBufferException expected) { System.out.println("read only"); }
        buffer.limit(68);
        input[64] = 105;
        try { putFloats(buffer, input); }
        catch (BufferOverflowException expected) {
            System.out.println("overflow " + buffer.position() + ":" + buffer.get(67));
        }
        buffer.reset();
        try { getFloats(buffer, output); }
        catch (BufferUnderflowException expected) {
            System.out.println("underflow " + buffer.position() + ":" + output[64] + ":" + output[65]);
        }
    }

    static void bytes(ByteBuffer buffer) {
        buffer.position(1);
        ByteBuffer slice = buffer.slice();
        fill(slice, 0, 130);
        System.out.println(sum(slice, 130) + ":" + slice.position() + ":" + buffer.position());
        slice.limit(65);
        try { fill(slice, 63, 67); }
        catch (IndexOutOfBoundsException expected) { System.out.println(slice.get(64)); }
        try { fill(slice, -1, 1); }
        catch (IndexOutOfBoundsException expected) { System.out.println("negative"); }
        try { sum(slice, 66); }
        catch (IndexOutOfBoundsException expected) { System.out.println("read limit"); }
        try { fill(slice.asReadOnlyBuffer(), -1, 2); }
        catch (ReadOnlyBufferException expected) { System.out.println("readonly"); }
        try { changing(slice, 10); }
        catch (IndexOutOfBoundsException expected) { System.out.println(slice.limit()); }
    }

    static long sumInts(FloatBuffer source, int first, int end, long result) {
        int i = first;
        for (; i < end; ++i) result += (int) source.get(i);
        return result ^ i;
    }

    static int sumWrapped(FloatBuffer source, int end, int result) {
        for (int i = 0; i < end; ++i) result = (int) source.get(i) + result;
        return result;
    }

    static long sumLongs(FloatBuffer source, int end) {
        long result = 0;
        for (int i = 0; i < end; ++i) result += (long) source.get(i);
        return result;
    }

    static long withSideEffect(FloatBuffer source, int end) {
        long result = 0;
        for (int i = 0; i < end; ++i) {
            result += (int) source.get(i);
            result ^= i;
        }
        return result;
    }

    static void checkSums(FloatBuffer buffer) {
        float[] values = {0x1p31f, -0x1p31f, 0x1.fffffep30f, -0x1.000002p31f,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN, Float.intBitsToFloat(0xffc00071),
                4.75f, -3.75f, Float.MIN_VALUE, -0.0f, 0.0f, 1.25f, 0x1p30f, 0x1p30f, 0x1p30f};
        for (int i = 0; i < 130; ++i) buffer.put(i, values[i % values.length]);
        FloatBuffer view = buffer.asReadOnlyBuffer();
        long hash = 0;
        for (int end = 0; end <= 130; ++end) {
            hash = hash * 31 + sumInts(view, 1, end, Long.MAX_VALUE - 4);
            hash = hash * 31 + sumWrapped(view, end, Integer.MAX_VALUE - 2);
        }
        System.out.println(hash + ":" + view.position() + ":" + sumLongs(view, 130) + ":" + withSideEffect(view, 130));
        for (int size : new int[] {0, 1, 3, 4, 5, 63, 64, 65, 127, 129})
            System.out.println(checkAccumulation(view, size));
        published = new float[65];
        view.position(0);
        accumulatePublished(view, published);
        System.out.println(published[64] + ":" + view.position());
        published = null;
        view.limit(64);
        try { sumInts(view, 1, 65, 0); }
        catch (IndexOutOfBoundsException expected) { System.out.println("float limit"); }
        try { sumInts(view, -1, 3, 0); }
        catch (IndexOutOfBoundsException expected) { System.out.println("float negative"); }
    }

    static void floats(ByteBuffer bytes, ByteOrder order) {
        FloatBuffer buffer = bytes.position(1).order(order).asFloatBuffer();
        float[] input = new float[130];
        for (int i = 0; i < input.length; ++i) input[i] = i - 3.25f;
        input[1] = Float.intBitsToFloat(0x7fc00071);
        input[2] = -0.0f;
        buffer.position(3).limit(65);
        try { write(buffer, input); }
        catch (IndexOutOfBoundsException expected) {
            buffer.limit(130);
            System.out.println(buffer.get(64) + ":" + buffer.get(65) + ":" + buffer.position());
        }
        write(buffer, input);
        for (int i = 0; i < input.length; ++i) {
            int bits = Float.floatToRawIntBits(input[i]);
            if (bits != Float.floatToRawIntBits(buffer.get(i)) || bits != bytes.getInt(1 + i * 4))
                throw new AssertionError();
        }
        try { write(buffer.asReadOnlyBuffer(), input); }
        catch (ReadOnlyBufferException expected) { System.out.println("immutable"); }
        checkSums(buffer);
        relativeFloats(buffer, 127);
    }

    public static void main(String[] args) {
        write(null, new float[0]);
        putBytes(null, 0, 0);
        try { readBytes(null, 1); }
        catch (NullPointerException expected) { System.out.println("relative null"); }
        relativeBytes(ByteBuffer.allocateDirect(131));
        relativeBytes(ByteBuffer.allocate(131));
        fill(null, 3, 2);
        System.out.println(sum(null, 0));
        System.out.println(sumInts(null, 5, 5, 17));
        try { sumInts(null, 0, 1, 0); }
        catch (NullPointerException expected) { System.out.println("float null"); }
        try { write(null, new float[1]); }
        catch (NullPointerException expected) { System.out.println("null"); }
        bytes(ByteBuffer.allocateDirect(131));
        bytes(ByteBuffer.allocate(131));
        floats(ByteBuffer.allocateDirect(521), ByteOrder.nativeOrder());
        floats(ByteBuffer.allocateDirect(521), ByteOrder.BIG_ENDIAN);
        floats(ByteBuffer.allocate(521), ByteOrder.LITTLE_ENDIAN);
        for (int size : new int[] {1023, 1024, 1025}) {
            FloatBuffer buffer = ByteBuffer.allocateDirect((size + 3) * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            relativeFloats(buffer, size);
        }
    }
}
