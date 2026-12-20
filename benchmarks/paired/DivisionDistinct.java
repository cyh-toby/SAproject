public class DivisionDistinct {
    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        int y = Integer.parseInt(args[1]);
        Object gate = new Object();
        Object[] slots = {gate, new Object()};
        Thread child = new Thread(() -> {
            if (y / 4 == -2 && y % 4 == -3) {
                synchronized (slots[y & 1]) {}
            }
        });
        synchronized (slots[x & 1]) {
            child.start();
            if (x != 0 && x / -1 == x) child.join();
        }
        child.join();
    }
}
