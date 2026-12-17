/** The JVM is the checksum oracle. Only the measured interval emits elapsed time. */
public class LifecycleIsolation {
    static final class Cell {
        int value;
        Cell(int value) { this.value = value; }
    }

    static final class Worker implements Runnable {
        final int size;
        long sum;
        Worker(int size) { this.size = size; }
        public void run() {
            for (int i = 0; i < size; ++i) sum += i + 1;
        }
    }

    static final class Channel implements Runnable {
        volatile int request;
        volatile int reply;
        volatile boolean ready;

        public void run() {
            ready = true;
            for (int next = 1; ; ++next) {
                int value;
                while ((value = request) < next) {
                    if (value < 0) return;
                    Thread.yield();
                }
                reply = value;
            }
        }
    }

    static void sample(String operation, int size, int rounds, boolean report) throws InterruptedException {
        long checksum = 0;
        long elapsed;
        if (operation.equals("worker-handoff")) {
            Channel channel = new Channel();
            Thread worker = new Thread(channel);
            worker.start();
            while (!channel.ready) Thread.yield();
            int messages = size * rounds;
            long start = System.nanoTime();
            for (int i = 1; i <= messages; ++i) {
                channel.request = i;
                while (channel.reply != i) Thread.yield();
                checksum += channel.reply;
            }
            elapsed = System.nanoTime() - start;
            channel.request = -1;
            worker.join();
        } else if (operation.equals("worker-start")) {
            long start = System.nanoTime();
            for (int r = 0; r < rounds; ++r) {
                Worker task = new Worker(size);
                Thread worker = new Thread(task);
                worker.start();
                worker.join();
                checksum += task.sum;
            }
            elapsed = System.nanoTime() - start;
        } else {
            boolean churn = operation.equals("gc-churn");
            if (!churn && !operation.equals("gc-live")) throw new IllegalArgumentException(operation);
            Cell[] cells = new Cell[size];
            for (int i = 0; i < size; ++i) cells[i] = new Cell(i);
            long start = System.nanoTime();
            for (int r = 0; r < rounds; ++r) {
                if (churn) {
                    for (int i = r & 3; i < size; i += 4) cells[i] = new Cell(r + i);
                }
                ++cells[r % size].value;
                System.gc();
                for (int i = 0; i < size; ++i) checksum += cells[i].value;
            }
            elapsed = System.nanoTime() - start;
        }
        if (report) System.out.println("BENCH," + operation + "," + size + "," + rounds + "," + elapsed + "," + checksum);
    }

    public static void main(String[] args) throws InterruptedException {
        String operation = args[0];
        int size = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        int samples = Integer.parseInt(args[3]);
        if (size < 1 || rounds < 1 || samples < 1 || (long) size * rounds >= Integer.MAX_VALUE)
            throw new IllegalArgumentException();
        for (int i = 0; i < 3; ++i) sample(operation, size, rounds, false);
        for (int i = 0; i < samples; ++i) sample(operation, size, rounds, true);
    }
}
