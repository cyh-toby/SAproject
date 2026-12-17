public class NumericArgs {
    public static void main(String[] args) throws InterruptedException {
        if (args.length != 2) return;
        int x = Integer.parseInt(args[0]);
        int y = Integer.parseInt(args[1]);
        Object gate = new Object();
        Thread worker = new Thread(() -> {
            if (y == x + 1) synchronized (gate) {}
        });
        synchronized (gate) {
            worker.start();
            if (x == 17) worker.join();
        }
    }
}
