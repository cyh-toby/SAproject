package deadlock.model;

public record Bounds(int maxCallDepth, int maxIterations, int maxThreadDepth, int maxThreads) {
    public static final int DEFAULT_MAX_ITERATIONS = 7;
    public static final Bounds DEFAULT = new Bounds(4, DEFAULT_MAX_ITERATIONS, 3, 16);

    public Bounds {
        if (maxCallDepth < 0 || maxIterations < 0 || maxThreadDepth < 0 || maxThreads < 1) {
            throw new IllegalArgumentException("Depths and loop budget must be nonnegative, threads >= 1");
        }
    }
}
