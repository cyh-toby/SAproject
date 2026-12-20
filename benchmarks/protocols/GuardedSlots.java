public class GuardedSlots {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        int[] slots = new int[2];
        int cleared = mode == 45 ? 0 : 1;
        Thread writer = new Thread(() -> {
            synchronized (slots) {
                slots[0] = 1;
                slots.notifyAll();
                slots[cleared] = 0;
            }
        });
        synchronized (slots) {
            writer.start();
            while (slots[0] == 0) slots.wait();
        }
    }
}
