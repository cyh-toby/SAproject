public class WrongWaiter {
    private boolean go;
    private boolean done;

    private synchronized void first() {
        try {
            while (!go) wait();
            done = true;
            notifyAll();
        } catch (InterruptedException ignored) {}
    }

    private synchronized void second() {
        try {
            while (!done) wait();
        } catch (InterruptedException ignored) {}
    }

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        WrongWaiter gate = new WrongWaiter();
        Thread a = new Thread(() -> gate.first());
        Thread b = new Thread(() -> gate.second());
        a.start();
        b.start();
        synchronized (gate) {
            gate.go = true;
            if (mode == 55) gate.notify(); // May choose b, whose predicate is still false.
            else gate.notifyAll();
        }
        a.join();
        b.join();
    }
}
