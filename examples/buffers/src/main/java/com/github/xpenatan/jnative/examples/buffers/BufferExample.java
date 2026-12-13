package com.github.xpenatan.jnative.examples.buffers;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Store cumulative distances in a packet with a one-byte header. */
public final class BufferExample {
    private static void encode(int count) {
        int[] values = new int[count];
        for (int i = 0; i < count; ++i) values[i] = i + 1;

        int sum = 0;
        for (int i = 0; i < values.length; ++i) {
            sum += values[i];
            values[i] = sum;
        }
        ByteBuffer packet = ByteBuffer.allocateDirect(1 + count * 4).order(ByteOrder.nativeOrder());
        packet.put((byte) 1);
        FloatBuffer payload = packet.asFloatBuffer();
        write(payload, values);
        System.out.println("Packet version " + packet.get(0));
        System.out.println("Last distance " + (int) payload.get(count - 1));
        System.out.println("Distance checksum " + wholeDistanceSum(payload, count));
        System.out.println("View position " + payload.position());
    }

    private static void write(FloatBuffer target, int[] values) {
        for (int i = 0; i < values.length; ++i) target.put(values[i]);
        target.flip();
    }

    private static long wholeDistanceSum(FloatBuffer source, int count) {
        long sum = 0;
        for (int i = 0; i < count; ++i) sum += (int) source.get(i);
        return sum;
    }

    public static void main(String[] args) {
        encode(131);
    }
}
