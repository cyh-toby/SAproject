public class RankedTransfer {
    private final int id;

    private RankedTransfer(int id) {
        this.id = id;
    }

    private void sendTo(RankedTransfer destination) {
        RankedTransfer first = id < destination.id ? this : destination;
        RankedTransfer second = id < destination.id ? destination : this;
        synchronized (first) {
            synchronized (second) {}
        }
    }

    public static void main(int sourceId, int destinationId) {
        RankedTransfer a = new RankedTransfer(635);
        RankedTransfer b = new RankedTransfer(407);
        new Thread(() -> {
            if (sourceId == a.id) a.sendTo(b);
        }).start();
        new Thread(() -> {
            if (destinationId == b.id) b.sendTo(a);
        }).start();
    }
}
