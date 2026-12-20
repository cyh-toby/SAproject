public class ReacquireTrio {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object outer = new Object();
        Object gate = new Object();
        Thread sender = new Thread(() -> {
            synchronized (gate) {
                gate.notify();
                Thread last = new Thread(() -> {
                    synchronized (outer) {}
                });
                last.start();
                if (mode == 56) {
                    try { last.join(); } catch (InterruptedException ignored) {}
                }
            }
        });
        synchronized (outer) {
            synchronized (gate) {
                sender.start();
                gate.wait();
            }
        }
    }
}
