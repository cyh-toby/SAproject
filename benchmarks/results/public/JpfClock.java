import gov.nasa.jpf.search.Search;
import gov.nasa.jpf.search.SearchListenerAdapter;

/** The search callbacks bracket state exploration, excluding VM construction. */
public final class JpfClock extends SearchListenerAdapter {
    private long start;

    @Override public void searchStarted(Search search) {
        start = System.nanoTime();
    }

    @Override public void searchFinished(Search search) {
        long elapsed = System.nanoTime() - start;
        System.out.println("PROBE_SEARCH " + elapsed);
    }
}
