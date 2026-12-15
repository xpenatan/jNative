public class StaticArraySources {
    private static final class Storage {
        private static final Object[] OBJECTS = new Object[1];
        private static final Object[] STRINGS = new String[1];
        private static Object[] current = new Object[1];
    }

    private Object[] objects = Storage.OBJECTS;
    private Object[] strings = Storage.STRINGS;
    private Object[] current = Storage.current;

    void safe(Object value) { objects[0] = value; }
    void covariant(Object value) { strings[0] = value; }
    void replaceable(Object value) { current[0] = value; }

    public static void main(String[] args) {
        Storage.current = new String[1];
        var holder = new StaticArraySources();
        Object value = new Object();
        holder.safe(value);
        System.gc();
        if(holder.objects[0] != value) throw new AssertionError();
        try { holder.covariant(value); throw new AssertionError(); }
        catch(ArrayStoreException expected) {}
        try { holder.replaceable(value); throw new AssertionError(); }
        catch(ArrayStoreException expected) {}
        System.out.println("stores-ok");
    }
}
