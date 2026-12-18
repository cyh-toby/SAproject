public class OuterMonitor {
    private boolean ready;

    private synchronized void awaitReady() throws InterruptedException {
        while (!ready) wait();
    }

    private synchronized void publish() {
        ready = true;
        notifyAll();
    }

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object outer = new Object();
        OuterMonitor gate = new OuterMonitor();
        Thread signal = new Thread(() -> {
            synchronized (outer) { gate.publish(); }
        });
        synchronized (outer) {
            signal.start();
            if (mode == 31) gate.awaitReady(); // Only gate is released by wait().
        }
        if (mode != 31) gate.awaitReady();
        signal.join();
    }
}
