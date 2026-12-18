public class MesaRestored {
    private int count;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        MesaRestored gate = new MesaRestored();
        Thread signal = new Thread(() -> {
            synchronized (gate) {
                gate.count = 1;
                gate.notify();
                if (mode == 73) gate.count--;
            }
            if (mode == 73) {
                synchronized (gate) {
                    gate.count++;
                    gate.notify();
                }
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
