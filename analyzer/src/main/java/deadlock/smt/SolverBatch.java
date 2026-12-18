package deadlock.smt;

import org.sosy_lab.common.ShutdownManager;
import org.sosy_lab.common.configuration.Configuration;
import org.sosy_lab.common.configuration.InvalidConfigurationException;
import org.sosy_lab.common.log.LogManager;
import org.sosy_lab.java_smt.SolverContextFactory;
import org.sosy_lab.java_smt.api.SolverContext;

/**
 * Optional, lexical scope for repeated Java analyses on one thread. Use
 * try-with-resources. Each query still gets a fresh prover and deadline.
 * Closing the scope frees the last native context on its creating thread.
 */
public final class SolverBatch implements AutoCloseable {
    private static final ThreadLocal<SolverBatch> CURRENT = new ThreadLocal<>();
    private final SolverBatch parent = CURRENT.get();
    private Session idle;

    private SolverBatch() {
        CURRENT.set(this);
    }

    public static SolverBatch open() {
        return new SolverBatch();
    }

    @Override public void close() {
        if (CURRENT.get() != this) {
            throw new IllegalStateException("Close solver batches in order on the creating thread");
        }
        if (parent == null) CURRENT.remove();
        else CURRENT.set(parent);
        if (idle != null) {
            idle.context.close();
            idle = null;
        }
    }

    static Session acquire(boolean javaAnalysis) throws InvalidConfigurationException {
        var batch = javaAnalysis ? CURRENT.get() : null;
        if (batch == null || batch.idle == null) return new Session(batch);
        var session = batch.idle;
        batch.idle = null; // A nested analysis must get its own context.
        session.reusable = false;
        return session;
    }

    static final class Session implements AutoCloseable {
        final ShutdownManager shutdown = ShutdownManager.create();
        final SolverContext context;
        private final SolverBatch batch;
        private int uses;
        private boolean reusable;

        private Session(SolverBatch batch) throws InvalidConfigurationException {
            this.batch = batch;
            context = SolverContextFactory.createSolverContext(Configuration.defaultConfiguration(),
                    LogManager.createNullLogManager(), shutdown.getNotifier(), SolverContextFactory.Solvers.Z3);
        }

        // Called only after the timer has stopped and the prover closed successfully.
        // Rotate even on small queries to bound the lifetime of native formula nodes.
        void allowReuse() {
            reusable = batch != null && ++uses < 16 && !shutdown.getNotifier().shouldShutdown();
        }

        @Override public void close() {
            if (reusable && CURRENT.get() == batch && batch.idle == null) batch.idle = this;
            else context.close();
        }
    }
}
