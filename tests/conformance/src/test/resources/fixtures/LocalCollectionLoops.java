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
        for(int i = 0; i < 4; i++) map.put(i, i);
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
        try {
            append(null, 1, 2, marker);
            throw new AssertionError();
        } catch(NullPointerException expected) {}
        System.out.println("collections-ok");
    }
}
