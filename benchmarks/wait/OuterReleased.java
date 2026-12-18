public class OuterReleased {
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
        OuterReleased gate = new OuterReleased();
        Thread signal = new Thread(() -> {
            synchronized (outer) { gate.publish(); }
        });
        synchronized (outer) {
            if (mode == 31) signal.start();
        }
        if (mode != 31) signal.start();
        gate.awaitReady();
        signal.join();
    }
}
