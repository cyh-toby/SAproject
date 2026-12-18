public class JoinBeforeUnlock {
    private boolean waiting;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        JoinBeforeUnlock gate = new JoinBeforeUnlock();
        Thread worker = new Thread(() -> {
            synchronized (gate) {
                gate.waiting = true;
                gate.notify();
                try { gate.wait(); } catch (InterruptedException ignored) {}
            }
        });
        synchronized (gate) {
            worker.start();
            while (!gate.waiting) gate.wait();
            gate.notify();
            if (mode == 19) worker.join(); // The signalled worker still needs gate.
        }
        worker.join();
    }
}
