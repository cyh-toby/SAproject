public class TransferInversion {
    private final int id;

    private TransferInversion(int id) {
        this.id = id;
    }

    private synchronized void sendTo(TransferInversion destination) {
        synchronized (destination) {}
    }

    public static void main(int sourceId, int destinationId) {
        TransferInversion a = new TransferInversion(635);
        TransferInversion b = new TransferInversion(407);
        new Thread(() -> {
            if (sourceId == a.id) a.sendTo(b);
        }).start();
        new Thread(() -> {
            if (destinationId == b.id) b.sendTo(a);
        }).start();
    }
}
