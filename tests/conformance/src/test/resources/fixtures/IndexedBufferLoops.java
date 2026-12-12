import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ReadOnlyBufferException;

public class IndexedBufferLoops {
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
    }

    public static void main(String[] args) {
        write(null, new float[0]);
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
    }
}
