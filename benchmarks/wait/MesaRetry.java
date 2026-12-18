public class MesaRetry {
    private int count;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        MesaRetry gate = new MesaRetry();
        Thread signal = new Thread(() -> {
            synchronized (gate) {
                gate.count = 1;
                gate.notify();
                if (mode == 73) gate.count--; // Still owns the gate after notifying.
            }
        });
        synchronized (gate) {
            signal.start();
            while (gate.count == 0) gate.wait();
            gate.count--;
        }
        signal.join();
    }
}
