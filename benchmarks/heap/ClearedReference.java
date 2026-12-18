public class ClearedReference {
    private Object pending = new Object();

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        ClearedReference holder = new ClearedReference();
        Thread reader = new Thread(() -> {
            // join() is called while holding a different monitor.
            Object value;
            synchronized (holder) { value = holder.pending; }
            if (value == null) synchronized (holder.gate) {}
        });
        synchronized (holder.gate) {
            synchronized (holder) {
                reader.start();
                if (x == 31) holder.pending = null;
            }
            reader.join();
        }
    }

    private final Object gate = new Object();
}
