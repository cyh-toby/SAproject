package deadlock.frontend.taie;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaiEFrontendTest {
    @Test
    void inspectsJ1WithoutExecutingItsNativeMethods() {
        var classes = Path.of(System.getProperty("subjects.dir"));
        var method = TaiEFrontend.inspect(classes, "<Demo: void main(int)>");

        assertTrue(method.cfgNodes() >= method.calls().size() + 2); // entry and exit
        assertTrue(method.calls().stream().allMatch(c -> c.line() > 0));
        assertEquals(List.of(
                "<Sync: void lock_require(int)>",
                "method reference <Demo: void worker(int)>",
                "<Sync: int thread_create(Sync$Target,int)>",
                "<Sync: void thread_join(int)>",
                "<Sync: void lock_release(int)>"
        ), method.calls().stream().map(TaiEFrontend.CallSite::description).toList());
    }
}
