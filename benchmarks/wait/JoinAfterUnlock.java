public class JoinAfterUnlock {
    private boolean waiting;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        JoinAfterUnlock gate = new JoinAfterUnlock();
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
            if (mode == 19) gate.notify();
            else gate.notifyAll();
        }
        worker.join();
    }
}
