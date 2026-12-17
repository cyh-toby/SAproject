// LOG4J-41214. Formatting a message can recursively log through the root logger.
public class Log4j41214Callback {
    static final class Logger {
        final Object appender;
        final int threshold;

        Logger(Object appender, int threshold) {
            this.appender = appender;
            this.threshold = threshold;
        }

        synchronized void log(int level, Object message) {
            if (level < threshold) return;
            synchronized (appender) {
                if (message != null) message.toString();
            }
        }
    }

    static final class Message {
        final Logger root;

        Message(Logger root) {
            this.root = root;
        }

        @Override
        public String toString() {
            root.log(2, null);
            return "formatted";
        }
    }

    public static void main(int level, int threshold) {
        if (level < 0 || level > 3 || threshold < 0 || threshold > 3) return;
        Object appender = new Object();
        Logger root = new Logger(appender, threshold);
        Logger child = new Logger(appender, threshold);
        Message message = new Message(root);
        new Thread(() -> child.log(level, message)).start();
        new Thread(() -> root.log(1, null)).start();
    }
}
