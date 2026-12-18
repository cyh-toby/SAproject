public class CapturedOverwrite {
    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        int[] slots = {0, 0};
        int[] alias = slots;
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            int ticket;
            synchronized (slots) { ticket = slots[1]; }
            if (ticket == 73) synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (slots) {
                reader.start();
                alias[x & 1] = x;
                slots[1] = 0;
            }
            reader.join();
        }
    }
}
