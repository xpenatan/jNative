public class WorkerArrayRoot {
    static volatile int[] shared;

    static void publish(int length) {
        int[] values = new int[length];
        values[0] = 123;
        shared = values;
    }

    public static void main(String[] args) throws InterruptedException {
        publish(257);
        Thread reader = new Thread(() -> System.out.println(shared[0]));
        reader.start();
        reader.join();
    }
}
