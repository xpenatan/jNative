public class WorkerArrayRoot {
    static volatile int[] shared;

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
        Thread reader = new Thread(() -> System.out.println(shared[shared.length - 1]));
        reader.start();
        reader.join();
    }
}
