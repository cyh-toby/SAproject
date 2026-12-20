public class AckRound {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Thread partner = new Thread(() -> {
            synchronized (gate) {
                gate.notify();
                try { gate.wait(); } catch (InterruptedException ignored) {}
                if (mode != 78) gate.notify();
            }
        });
        synchronized (gate) {
            partner.start();
            gate.wait();
            gate.notify();
            gate.wait();
        }
    }
}
