public class WorkerArrayRoot {
    static volatile int[] shared;
    static final Object[] references = new Object[2];

    static void publish(int length) {
        int[] values = new int[length];
        values[0] = 123;
        shared = values;
        int sum = 23;
        for (int i = 0; i < values.length; ++i) {
            sum += values[i];
            values[i] = sum;
        }
    }

    public static void main(String[] args) throws InterruptedException {
        publish(257);
        references[0] = shared;
        Thread reader = new Thread(() -> {
            if (references[0] == shared) references[1] = references[0];
            System.out.println(shared[shared.length - 1]);
        });
        reader.start();
        reader.join();
        if (references[1] != shared) throw new AssertionError();
    }
}
