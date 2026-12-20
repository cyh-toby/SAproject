public class SignalSwitch {
    private Object selected;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        SignalSwitch box = new SignalSwitch();
        Object initial = new Object();
        Object alternate = new Object();
        box.selected = initial;
        Thread choose = new Thread(() -> {
            synchronized (box) {
                box.notify();
                if (mode == 34) box.selected = alternate;
            }
        });
        Thread signal = new Thread(() -> {
            synchronized (initial) { initial.notify(); }
        });
        Object current;
        synchronized (box) {
            choose.start();
            box.wait();
            current = box.selected;
        }
        synchronized (current) {
            signal.start();
            current.wait();
        }
    }
}
