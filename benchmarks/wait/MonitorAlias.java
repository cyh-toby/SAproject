public class MonitorAlias {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Object[] gates = {gate, gate};
        int index = mode == 42 ? 1 : 0;
        Thread signal = new Thread(() -> {
            Object selected = gates[index];
            synchronized (selected) { selected.notifyAll(); }
        });
        synchronized (gates[0]) {
            signal.start();
            gates[0].wait();
        }
        signal.join();
    }
}
