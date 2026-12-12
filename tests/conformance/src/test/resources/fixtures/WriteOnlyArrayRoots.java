public class WriteOnlyArrayRoots {
    private static volatile Object sink;
    static volatile int[] observed;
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

    static int expose(int length) {
        int[] values = new int[length];
        exported = values;
        values[0] = 789;
        return values[0];
    }

    public static void main(String[] args) {
        System.out.println(publish(67));
        System.out.println(observe(67));
        System.out.println(expose(67));
    }
}
