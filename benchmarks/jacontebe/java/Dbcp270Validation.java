// DBCP-270. Validation registers a statement while the pool is locked.
public class Dbcp270Validation {
    static final class Pool {
        synchronized void returnConnection() {}

        synchronized void evict(Connection connection, int checkIdle) {
            if (checkIdle == 1) connection.validate();
        }
    }

    static final class Connection {
        final Pool pool;
        final int hasQuery;

        Connection(Pool pool, int hasQuery) {
            this.pool = pool;
            this.hasQuery = hasQuery;
        }

        synchronized void close() {
            pool.returnConnection();
        }

        void validate() {
            if (hasQuery == 1) addTrace();
        }

        void addTrace() {
            synchronized (this) {}
        }
    }

    public static void main(int checkIdle, int hasQuery) {
        Pool pool = new Pool();
        Connection connection = new Connection(pool, hasQuery);
        new Thread(connection::close).start();
        new Thread(() -> pool.evict(connection, checkIdle)).start();
    }
}
