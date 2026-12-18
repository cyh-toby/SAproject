public class DistinctAccounts {
    private int balance = 11;

    public static void main(String[] args) throws InterruptedException {
        int delta = Integer.parseInt(args[0]);
        DistinctAccounts first = new DistinctAccounts();
        DistinctAccounts second = new DistinctAccounts();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            boolean ready;
            synchronized (first) { ready = first.balance == 84 && second.balance == 84; }
            if (ready) synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (first) {
                reader.start();
                first.balance += delta;
            }
            reader.join();
        }
    }
}
