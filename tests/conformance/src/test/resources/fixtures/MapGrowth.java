import java.util.HashMap;

public class MapGrowth {
    public static void main(String[] args) {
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
