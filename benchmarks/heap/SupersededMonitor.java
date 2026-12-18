public class SupersededMonitor {
    private Object monitor = new Object();

    public static void main(String[] args) throws InterruptedException {
        int route = Integer.parseInt(args[0]);
        SupersededMonitor holder = new SupersededMonitor();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            Object lock;
            synchronized (holder) { lock = holder.monitor; }
            synchronized (lock) {}
        });
        synchronized (gate) {
            synchronized (holder) {
                reader.start();
                if (route == 17) holder.monitor = gate;
                holder.monitor = new Object();
            }
            reader.join();
        }
    }
}
