public class EmbeddedTwinArrays {
    private final int[] incoming = {7};
    private final int[] outgoing = {7};

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        EmbeddedTwinArrays box = new EmbeddedTwinArrays();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            int value;
            synchronized (box) { value = box.outgoing[0]; }
            if (value == 49) synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (box) {
                reader.start();
                box.incoming[0] += x;
            }
            reader.join();
        }
    }
}
