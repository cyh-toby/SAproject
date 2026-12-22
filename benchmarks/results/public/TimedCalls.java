// Time full invocations after the JVM has started.
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Time repeated calls in one JVM. No target program is invoked on the host. */
public final class TimedCalls {
    public static void main(String[] args) throws Exception {
        long entered = System.currentTimeMillis();
        System.out.println("PROBE_ENTER " + entered);
        var entry = Class.forName(args[0]).getMethod("main", String[].class);
        entry.setAccessible(true);
        for (String row : Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8)) {
            String[] parts = row.split("\t");
            String[] argv = Arrays.copyOfRange(parts, 1, parts.length);
            System.out.println("PROBE_START " + parts[0]);
            long start = System.nanoTime();
            entry.invoke(null, (Object) argv);
            long elapsed = System.nanoTime() - start;
            System.out.println("PROBE_END " + parts[0] + " " + elapsed);
            System.out.flush();
        }
    }
}
