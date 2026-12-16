package deadlock.model;

import java.util.List;

/** Call site IR indices from outermost to innermost and preceding local ITER count. */
public record SourceSite(String method, int index, int line, List<Integer> calls, int iteration) {
    public SourceSite {
        calls = List.copyOf(calls);
    }

    @Override
    public String toString() {
        return method + (line > 0 ? ":" + line : "") + " ir=" + index
                + (calls.isEmpty() ? "" : " calls=" + calls)
                + (iteration == 0 ? "" : " iter=" + iteration);
    }
}
