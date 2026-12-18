public class CopiedReference {
    private Object current = new Object();
    private Object saved;

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        CopiedReference holder = new CopiedReference();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            Object lock;
            synchronized (holder) { lock = holder.saved; }
            synchronized (lock) {}
        });
        synchronized (gate) {
            synchronized (holder) {
                reader.start();
                holder.saved = holder.current;
                if (x == 31) holder.current = gate;
            }
            reader.join();
        }
    }
}
