import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public class MapGrowth {
    static final class Ordered extends LinkedHashMap<Integer, Integer> {}
    static volatile Object held;

    static void detach(int size, int index) {
        // Distinct buckets isolate the two order links from collision chains.
        Ordered map = new Ordered();
        for (int i = 0; i < size; ++i) map.put(i, i);
        Iterator<Map.Entry<Integer, Integer>> entries = map.entrySet().iterator();
        for (int i = 0; i < index; ++i) entries.next();
        held = entries.next();
        entries.remove();
        if (map.size() != size - 1 || map.containsKey(index)) throw new AssertionError();
        if (entries.hasNext() != (index + 1 < size)) throw new AssertionError();
        if (entries.hasNext() && entries.next().getKey() != index + 1) throw new AssertionError();
    }

    static void inheritedHooks() {
        Ordered map = new Ordered();
        for (int i = 40; i >= 0; --i) map.put(i << 16, i + 1000);
        map.put(null, 5000);
        Map.Entry<Integer, Integer> first = map.entrySet().iterator().next();
        if (map.put(40 << 16, -1) != 1040 || first.getValue() != -1)
            throw new AssertionError();
        if (map.remove(17 << 16) != 1017 || map.remove(null) != 5000)
            throw new AssertionError();
        map.put(17 << 16, 17);
        System.gc();
        Iterator<Map.Entry<Integer, Integer>> entries = map.entrySet().iterator();
        if (entries.next() != first) throw new AssertionError();
        entries.remove();
        System.gc();
        for (int i = 39; i >= 0; --i) {
            if (i == 17) continue;
            Map.Entry<Integer, Integer> entry = entries.next();
            if (entry.getKey() != (i << 16) || entry.getValue() != i + 1000) throw new AssertionError();
        }
        if (entries.next().getValue() != 17 || entries.hasNext() || map.size() != 40)
            throw new AssertionError();
    }

    static void presized() {
        // The first two keys share a raw bucket but spread apart. Keep
        // the values alive only through the map across collection.
        HashMap<Integer, Integer> map = new HashMap<>(512);
        Integer[] keys = {-1, 511, null, 0, 65536, -65536};
        for (int i = 0; i < keys.length; i++) {
            if (map.put(keys[i], i + 1000) != null) throw new AssertionError();
        }
        System.gc();
        for (int i = 0; i < keys.length; i++) {
            Integer value = map.get(keys[i]);
            if (value == null || value != i + 1000 || map.put(keys[i], i) != value)
                throw new AssertionError();
        }
        if (map.size() != keys.length) throw new AssertionError();
    }

    public static void main(String[] args) {
        if (args.length == 2) {
            detach(Integer.parseInt(args[0]), Integer.parseInt(args[1]));
            System.gc();
            if (held == null) throw new AssertionError();
            return;
        }
        inheritedHooks();
        presized();
        HashMap<Integer, Integer> map = new HashMap<>(1);
        for(int i = 0; i < 2300; ++i) map.put(i * 65536, i + 1000);
        System.gc();
        for(int i = 0; i < 2300; i += 2) map.remove(i * 65536);
        System.gc();
        for(int i = 0; i < 2300; ++i) {
            Integer prior = map.put(i * 65536, i - 10);
            if((i & 1) == 0 ? prior != null : prior == null || prior != i + 1000)
                throw new AssertionError();
        }
        System.gc();
        long sum = 0;
        for(int i = 0; i < 2300; ++i) {
            int value = map.get(i * 65536);
            if(value != i - 10) throw new AssertionError();
            sum += value;
        }
        System.out.println(map.size());
        System.out.println(sum);
    }
}
