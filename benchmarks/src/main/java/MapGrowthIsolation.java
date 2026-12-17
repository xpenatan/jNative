import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Separates boxing and resizing from insertion; setup and final checks are untimed. */
public class MapGrowthIsolation {
    static volatile Object escaped;
    static volatile long sink;

    // Odd multiplication modulo 2^31 and the xor shift are both
    // invertible. Distinct keys can still collide in a masked table.
    static int scatteredKey(int index) {
        int mixed = (index * 0x9e3779b9) & Integer.MAX_VALUE;
        return mixed ^ (mixed >>> 13);
    }

    static void sample(String operation, int size, int rounds, boolean report) {
        boolean boxed = operation.startsWith("boxed-");
        boolean presized = operation.endsWith("presized");
        boolean scattered = operation.equals("preboxed-scattered-presized");
        boolean linked = operation.equals("preboxed-linked-presized");
        if (!scattered && !linked && !operation.equals("boxed-grow") && !operation.equals("boxed-presized")
                && !operation.equals("preboxed-grow") && !operation.equals("preboxed-presized"))
            throw new IllegalArgumentException(operation);
        Integer[] keys = new Integer[size], values = new Integer[size];
        for (int i = 0; i < size; i++) {
            // Descending keys distinguish insertion order from bucket order.
            keys[i] = scattered ? scatteredKey(i) : linked ? size - 1 - i : i;
            values[i] = i + 1;
        }
        int capacity = presized ? (size * 4 + 2) / 3 : 16;
        HashMap<Integer, Integer> last = null;
        long sum = 0;
        long start = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            HashMap<Integer, Integer> map = linked ? new LinkedHashMap<>(capacity) : new HashMap<>(capacity);
            if (boxed) {
                for (int i = 0; i < size; i++) map.put(i, i + 1);
            } else {
                for (int i = 0; i < size; i++) map.put(keys[i], values[i]);
            }
            escaped = map;
            last = map;
            sum += map.size();
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < size; i++) {
            Integer value = last.get(keys[i]);
            if (value == null || value != i + 1) throw new IllegalStateException("Lost entry");
            sum += value;
            if (scattered) sum += keys[i];
        }
        if (linked) {
            int position = 0;
            for (Map.Entry<Integer, Integer> entry : last.entrySet()) {
                if (entry.getKey() != keys[position] || entry.getValue() != values[position])
                    throw new IllegalStateException("Incorrect insertion order");
                sum += (long) ++position * entry.getKey();
            }
            if (position != size) throw new IllegalStateException("Lost ordered entry");
        }
        sink = sum;
        escaped = null;
        if (report) System.out.println("BENCH," + operation + "," + size + "," + rounds + "," + elapsed + "," + sum);
    }

    public static void main(String[] args) {
        String operation = args[0];
        int size = Integer.parseInt(args[1]), rounds = Integer.parseInt(args[2]);
        int samples = args.length > 3 ? Integer.parseInt(args[3]) : 5;
        for (int i = 0; i < 3; i++) sample(operation, size, rounds, false);
        for (int i = 0; i < samples; i++) sample(operation, size, rounds, true);
    }
}
