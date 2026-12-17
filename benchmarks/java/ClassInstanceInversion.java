public class ClassInstanceInversion {
    private static synchronized void snapshot(ClassInstanceInversion item) {
        item.read();
    }

    private synchronized void read() {}

    private synchronized void save() {
        synchronized (ClassInstanceInversion.class) {}
    }

    public static void main(String[] args) {
        final ClassInstanceInversion item = new ClassInstanceInversion();
        new Thread() {
            @Override public void run() {
                snapshot(item);
            }
        }.start();
        item.save();
    }
}
