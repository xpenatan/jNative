import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

public class LocalCollectionLoops {
    static void require(boolean condition) {
        if(!condition) throw new AssertionError();
    }

    static int read(HashMap<Integer, Integer> map) {
        int sum = 0;
        for(Map.Entry<Integer, Integer> entry : map.entrySet())
            sum += entry.getKey() + entry.getValue();
        return sum;
    }

    static int walk(HashMap<Integer, Integer> map, boolean mutate) {
        var iterator = map.entrySet().iterator();
        int sum = 0;
        while(iterator.hasNext()) {
            System.gc();
            var entry = iterator.next();
            if(mutate) map.clear();
            entry.setValue(entry.getValue() + 1);
            sum += entry.getValue();
        }
        return sum;
    }

    static void empty(HashMap<Integer, Integer> map) {
        var iterator = map.entrySet().iterator();
        iterator.next();
    }

    static void first(Set<Map.Entry<Integer, Integer>> entries) {
        var iterator = entries.iterator();
        iterator.next();
    }

    static Iterator<Map.Entry<Integer, Integer>> escape(HashMap<Integer, Integer> map) {
        var iterator = map.entrySet().iterator();
        iterator.next();
        return iterator;
    }

    static void alias(HashMap<Integer, Integer> map) {
        var iterator = map.entrySet().iterator();
        var other = iterator;
        iterator.next();
        require(iterator == other && other.hasNext());
    }

    static void removeFirst(HashMap<Integer, Integer> map) {
        var iterator = map.entrySet().iterator();
        iterator.next();
        iterator.remove();
    }

    static void checkMap(HashMap<Integer, Integer> map) {
        try {
            empty(map);
            throw new AssertionError();
        } catch(NoSuchElementException expected) {}
        require(read(map) == 0);
        map.put(0, null);
        try {
            read(map);
            throw new AssertionError();
        } catch(NullPointerException expected) {}
        for(int i = 0; i < 4; i++) map.put(i, i);
        require(read(map) == 12);
        require(walk(map, false) == 10);
        require(walk(map, false) == 14);
        alias(map);
        var iterator = escape(map);
        System.gc();
        iterator.remove();
        removeFirst(map);
        require(map.size() == 2);
        try {
            walk(map, true);
            throw new AssertionError();
        } catch(ConcurrentModificationException expected) {}
        require(map.isEmpty());
    }

    static int append(ArrayList<Object> list, int start, int limit, Object marker) {
        int i;
        for(i = start; i < limit; i++) list.add(marker);
        return i;
    }

    static ArrayList<Object> fresh(int limit, Object marker) {
        var list = new ArrayList<Object>();
        for(int i = 0; i < limit; ++i) list.add(marker);
        return list;
    }

    static void different(ArrayList<Object> list, int limit) {
        for(int i = 0; i < limit; i++) list.add(new Object());
    }

    static void literals(ArrayList<Object> list, int limit) {
        for(int i = 0; i < limit; ++i) list.add("same");
    }

    static final class CountingList extends ArrayList<Object> {
        int changes() { return modCount; }
    }

    public static void main(String[] args) {
        checkMap(new HashMap<>());
        checkMap(new LinkedHashMap<>());
        try {
            first(null);
            throw new AssertionError();
        } catch(NullPointerException expected) {}
        var list = new CountingList();
        Object marker = new Object();
        for(int size : new int[] {-1, 0, 1, 10, 16, 17, 31, 32, 63, 64, 65, 256, 8192, 8193}) {
            var filled = fresh(size, marker);
            require(filled.size() == (size > 0 ? size : 0));
            System.gc();
            for(Object item : filled) require(item == marker);
            filled.add(null);
            require(filled.get(filled.size() - 1) == null);
        }
        require(append(null, 1, 0, marker) == 1);
        require(append(list, -3, 127, marker) == 127);
        require(append(list, Integer.MAX_VALUE - 65, Integer.MAX_VALUE, null) == Integer.MAX_VALUE);
        require(list.size() == 195 && list.changes() == 195);
        System.gc();
        for(int i = 0; i < 195; i++) require(list.get(i) == (i < 130 ? marker : null));
        different(list, 5);
        require(list.size() == 200 && list.get(198) != list.get(199));
        var iterator = list.iterator();
        literals(list, 1025);
        require(list.changes() == 1225 && list.get(1224) == "same");
        try {
            iterator.next();
            throw new AssertionError();
        } catch(ConcurrentModificationException expected) {}
        // Fill a long spare span without growth, then cross its boundary.
        // Keep the induction variable close to the largest Java int.
        var reserved = new CountingList();
        reserved.ensureCapacity(4096);
        reserved.add(null);
        int changes = reserved.changes();
        var stale = reserved.iterator();
        require(append(reserved, Integer.MAX_VALUE - 4095, Integer.MAX_VALUE, marker) == Integer.MAX_VALUE);
        require(reserved.size() == 4096 && reserved.changes() == changes + 4095);
        try {
            stale.next();
            throw new AssertionError();
        } catch(ConcurrentModificationException expected) {}
        require(append(reserved, -2, 1, null) == 1);
        System.gc();
        require(reserved.size() == 4099 && reserved.changes() == changes + 4098);
        for(int i = 0; i < reserved.size(); i++)
            require(reserved.get(i) == (i > 0 && i < 4096 ? marker : null));
        try {
            append(null, 1, 2, marker);
            throw new AssertionError();
        } catch(NullPointerException expected) {}
        System.out.println("collections-ok");
    }
}
