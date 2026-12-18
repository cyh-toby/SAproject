public class MonitorArray {
    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        Object[] locks = {new Object(), new Object()};
        Object[] alias = locks;
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            Object selected;
            synchronized (locks) { selected = locks[1]; }
            synchronized (selected) {}
        });
        synchronized (gate) {
            synchronized (locks) {
                reader.start();
                if (x == 21) alias[x & 1] = gate;
            }
            reader.join();
        }
    }
}
