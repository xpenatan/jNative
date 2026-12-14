public class LocalArrayReuse {
    private static volatile Object sink;
    static Object[] saved;
    static Object[] other;
    static class Child extends LocalArrayReuse {}

    static int numbers(int[] sizes) {
        int sum = 0;
        for (int size : sizes) {
            int[] data = new int[size];
            sink = data;
            if (size == 0) continue;
            sum += data[0] + data[size - 1];
            data[0] = 41;
            if (size > 1) data[1] = 51;
            sum += data[size - 1];
        }
        return sum;
    }

    static int references(int[] sizes) {
        int sum = 0;
        for (int size : sizes) {
            String[] data = new String[size];
            sink = data;
            if (data.length == 0) continue;
            if (data[0] != null) throw new AssertionError();
            data[0] = new String("abc");
            System.gc();
            sum += data[0].length();
        }
        return sum;
    }

    static int local(int size) {
        int sum = 0;
        for (int r = 0; r < 8; ++r) {
            Object[] a = new Object[size];
            if (a[size - 1] == null) ++sum;
            a[size - 1] = "test";
        }
        return sum;
    }

    static void alias() {
        Object[] last = null;
        for (int i = 0; i < 3; ++i) {
            Object[] a = new Object[3];
            if (last != null && last[0] == null) throw new AssertionError();
            a[0] = "a";
            last = a;
        }
    }

    static void observed() {
        for (int i = 0; i < 3; ++i) {
            Object[] a = new Object[3];
            if (i > 0 && Child.saved[0] == null) throw new AssertionError();
            a[0] = "a";
            saved = a;
        }
    }

    static void published(Object[][] all) {
        for (int i = 0; i < all.length; ++i) {
            Object[] a = new Object[3];
            all[i] = a;
        }
        if (all[0] == all[1]) throw new AssertionError();
    }

    static void identity() {
        for (int i = 0; i < 3; ++i) {
            int[] a = new int[i];
            System.identityHashCode(a);
        }
    }

    static void store(Object[] a) {
        if (a == other) throw new AssertionError();
        other = a;
    }

    static void callback() {
        for (int i = 0; i < 3; ++i) {
            Object[] a = new Object[2];
            store(a);
        }
    }

    static int varying(int size) {
        int sum = 0;
        for (int i = 0; i < size; ++i) {
            Object[] a = new Object[size];
            if (a[0] == null) ++sum;
            a[i] = "written";
        }
        return sum;
    }

    static Object[] merged(boolean useLocal) {
        Object[] last = null;
        for (int i = 0; i < 3; ++i) {
            Object[] a = new Object[2];
            last = useLocal ? a : other;
        }
        return last;
    }

    public static void main(String[] args) {
        int[] sizes = {0, 0, 1, 1, 256, 256, 4096, 4096, 20000, 20000};
        System.out.println(numbers(sizes) + references(sizes) + local(4) + varying(8));
        try {
            numbers(new int[]{2, 2, -1});
            throw new AssertionError();
        } catch (NegativeArraySizeException expected) { }
        alias();
        observed();
        published(new Object[3][]);
        identity();
        callback();
        System.out.println(merged(true).length);
    }
}
