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
    }

    public static void main(String[] args) {
        write(null, new float[0]);
        fill(null, 3, 2);
        System.out.println(sum(null, 0));
        try { write(null, new float[1]); }
        catch (NullPointerException expected) { System.out.println("null"); }
        bytes(ByteBuffer.allocateDirect(131));
        bytes(ByteBuffer.allocate(131));
        floats(ByteBuffer.allocateDirect(521), ByteOrder.nativeOrder());
        floats(ByteBuffer.allocateDirect(521), ByteOrder.BIG_ENDIAN);
        floats(ByteBuffer.allocate(521), ByteOrder.LITTLE_ENDIAN);
    }
}
