public class EmbeddedArray {
    private final int[] counts = {7};

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        EmbeddedArray box = new EmbeddedArray();
        int[] alias = box.counts;
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            int value;
            synchronized (box) { value = box.counts[0]; }
            if (value == 49) synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (box) {
                reader.start();
                alias[0] += x;
            }
            reader.join();
        }
    }
}
