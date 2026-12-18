public class MonitorNeighbor {
    public static void main(String[] args) throws InterruptedException {
        int slot = Integer.parseInt(args[0]) & 1;
        Object[] locks = {new Object(), new Object()};
        Object[] alias = locks;
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            Object selected;
            synchronized (locks) { selected = locks[1 - slot]; }
            synchronized (selected) {}
        });
        synchronized (gate) {
            synchronized (locks) {
                reader.start();
                alias[slot] = gate;
            }
            reader.join();
        }
    }
}
