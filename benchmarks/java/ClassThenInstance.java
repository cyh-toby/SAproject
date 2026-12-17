public class ClassThenInstance {
    private static synchronized void snapshot(ClassThenInstance item) {
        item.read();
    }

    private synchronized void read() {}

    private void save() {
        synchronized (ClassThenInstance.class) {
            synchronized (this) {}
        }
    }

    public static void main(String[] args) {
        final ClassThenInstance item = new ClassThenInstance();
        new Thread() {
            @Override public void run() {
                snapshot(item);
            }
        }.start();
        item.save();
    }
}
