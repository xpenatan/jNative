import java.util.HashMap;
import java.util.Map;

/** Keys, values and the initial map are built before timing. */
public class LookupIsolation {
    static volatile long sink;
    static volatile Object published;
    static volatile Object[] retained;
    static final class Key {
        final int id;
        Key(int id) { this.id = id; }
        public int hashCode() { return id * 0x9e3779b9; }
        public boolean equals(Object other) { return other instanceof Key && ((Key) other).id == id; }
    }
    static final class Value {
        final int number;
        Value(int number) { this.number = number; }
    }
    static final class State {
        final Object[] keys, equal, missing;
        final Value[] values;
        final Map<Object, Value> map;
        State(int size) {
            keys = new Object[size]; equal = new Object[size]; missing = new Object[size];
            values = new Value[size]; map = new HashMap<>(size * 2);
            for (int i = 0; i < size; ++i) {
                keys[i] = new Key(i); equal[i] = new Key(i); missing[i] = new Key(i + size);
                values[i] = new Value(i + 1); map.put(keys[i], values[i]);
            }
        }
    }
    static long hash(Object[] keys, int rounds) {
        long sum = 0;
        for (int r = 0; r < rounds; ++r)
            for (int i = 0; i < keys.length; ++i) sum += keys[i].hashCode();
        return sum;
    }
    static long get(Map<Object, Value> map, Object[] keys, int rounds) {
        long sum = 0;
        for (int r = 0; r < rounds; ++r)
            for (int i = 0; i < keys.length; ++i) {
                Value value = map.get(keys[i]);
                if (value != null) sum += value.number;
            }
        return sum;
    }
    static long replace(State state, int rounds) {
        long sum = 0;
        for (int r = 0; r < rounds; ++r)
            for (int i = 0; i < state.keys.length; ++i)
                sum += state.map.put(state.keys[i], state.values[i]).number;
        return sum;
    }
    // Turn over one entry at a time while the map stays populated.
    static long removeInsert(State state, int rounds) {
        long sum = 0;
        int size = state.keys.length;
        for (int r = 0; r < rounds; ++r) {
            boolean forward = (r & 1) == 0;
            Object[] outgoing = forward ? state.keys : state.missing;
            Object[] incoming = forward ? state.missing : state.keys;
            for (int i = 0; i < size; ++i) {
                sum += state.map.remove(outgoing[i]).number ^ i;
                state.map.put(incoming[i], state.values[forward ? size - 1 - i : i]);
            }
        }
        return sum & Long.MAX_VALUE;
    }
    static void verifyTurnover(State state, int rounds) {
        boolean original = (rounds & 1) == 0;
        int size = state.keys.length;
        if (state.map.size() != size) throw new IllegalStateException("Unexpected map size");
        for (int i = 0; i < size; ++i) {
            Object key = original ? state.keys[i] : state.missing[i];
            if (state.map.get(key) != state.values[original ? i : size - 1 - i])
                throw new IllegalStateException("Incorrect entry after turnover");
        }
    }
    static long scan(Value[] values, int rounds) {
        long sum = 0;
        for (int r = 0; r < rounds; ++r)
            for (int i = 0; i < values.length; ++i) {
                Value value = values[i];
                if ((i & 1) == 0) sum += value.number;
                else sum -= value.number;
            }
        return sum;
    }
    static long run(String operation, State state, int rounds) {
        switch (operation) {
            case "hash": return hash(state.keys, rounds);
            case "get-same": return get(state.map, state.keys, rounds);
            case "get-equal": return get(state.map, state.equal, rounds);
            case "get-miss": return get(state.map, state.missing, rounds);
            case "put-replace": return replace(state, rounds);
            case "remove-insert": return removeInsert(state, rounds);
            case "scan": return scan(state.values, rounds);
            default: throw new IllegalArgumentException(operation);
        }
    }
    // Hold only a bounded number of removed entries. Capture each entry
    // while its map is a singleton so the selected key is deterministic
    // for any bucket order. Never read an entry after structural changes.
    static void retainRemoved(State state, int rounds, boolean report) {
        Object[] held = new Object[16];
        retained = held;
        int size = state.keys.length;
        HashMap<Object, Value> last = null;
        long sum = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; ++r) {
            HashMap<Object, Value> map = new HashMap<>(size * 2);
            map.put(state.keys[0], state.values[0]);
            Object entry = map.entrySet().iterator().next();
            for (int i = 1; i < size; ++i) map.put(state.keys[i], state.values[i]);
            sum += map.remove(state.keys[0]).number + map.size();
            held[r % held.length] = entry;
            published = map;
            last = map;
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < Math.min(rounds, held.length); ++i)
            if (held[i] == null) throw new IllegalStateException("Missing detached entry");
        if (last.size() != size - 1 || last.containsKey(state.keys[0]))
            throw new IllegalStateException("Incorrect removal");
        for (int i = 1; i < size; ++i) {
            Value found = last.get(state.keys[i]);
            if (found != state.values[i]) throw new IllegalStateException("Incorrect survivor");
            sum += found.number;
        }
        published = null;
        retained = null;
        sink = sum;
        if (report) System.out.println("BENCH,retain-removed," + size + "," + rounds + "," + elapsed + "," + sum);
    }

    static void sample(String operation, int size, int rounds, boolean report) {
        State state = new State(size);
        if (operation.equals("retain-removed")) {
            retainRemoved(state, rounds, report);
            return;
        }
        long start = System.nanoTime();
        long sum = run(operation, state, rounds);
        long elapsed = System.nanoTime() - start;
        if (operation.equals("remove-insert")) verifyTurnover(state, rounds);
        sink = sum;
        if (report) System.out.println("BENCH," + operation + "," + size + "," + rounds + "," + elapsed + "," + sum);
    }
    public static void main(String[] args) {
        String operation = args[0];
        int size = Integer.parseInt(args[1]), rounds = Integer.parseInt(args[2]), samples = Integer.parseInt(args[3]);
        if (size < 1 || rounds < 1 || samples < 1) throw new IllegalArgumentException();
        for (int i = 0; i < 3; ++i) sample(operation, size, rounds, false);
        for (int i = 0; i < samples; ++i) sample(operation, size, rounds, true);
    }
}
