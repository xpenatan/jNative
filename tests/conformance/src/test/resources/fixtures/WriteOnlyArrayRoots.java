public class WriteOnlyArrayRoots {
    private static volatile Object sink;
    static volatile int[] observed;
    static volatile int[] local;
    static volatile int[] alias;
    public static volatile int[] exported;
    static class Child extends WriteOnlyArrayRoots {}

    static int publish(int length) {
        int[] values = new int[length];
        sink = values;
        values[0] = 123;
        System.gc();
        return values[0];
    }

    static int observe(int length) {
        int[] values = new int[length];
        observed = values;
        values[0] = 456;
        System.gc();
        return Child.observed[0];
    }

    static void transfer(int[] source, int[] target) {
        System.arraycopy(source, 0, target, 0, source.length);
        sink = target;
    }

    static int copied(int[] source) {
        int[] target = new int[source.length];
        transfer(source, target);
        System.gc();
        return target[0];
    }

    static void publishVisible(int[] array) {
        observed = array;
    }

    static int visible(int length) {
        int[] target = new int[length];
        publishVisible(target);
        Child.observed[0] = 23;
        return target[0];
    }

    static int expose(int length) {
        int[] values = new int[length];
        exported = values;
        values[0] = 789;
        return values[0];
    }

    static int readElements(int length) {
        int[] values = new int[length];
        local = values;
        System.gc();
        local[length - 1] = 87;
        int sum = local.length + values[length - 1] + local[length - 1];
        // The same slot may also hold an ordinary array.
        local = exported;
        return sum + local[0];
    }

    static int[] escape(int length) {
        int[] values = new int[length];
        alias = values;
        return Child.alias;
    }

    public static void main(String[] args) {
        System.out.println(publish(67));
        System.out.println(copied(new int[]{31, 41}));
        System.out.println(visible(4));
        System.out.println(observe(67));
        System.out.println(expose(67));
        System.out.println(readElements(67));
        System.out.println(escape(67).length);
    }
}
