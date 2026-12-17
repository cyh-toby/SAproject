import java.nio.file.Files;
import java.nio.file.Path;

/** Reuse JVM startup for a list of CLI invocations, keeping the two tools in separate JVMs. */
public final class Batch {
    public static void main(String[] args) throws Exception {
        var entry = Class.forName(args[0]).getMethod("main", String[].class);
        int index = 0;
        for (String row : Files.readAllLines(Path.of(args[1]))) {
            System.out.println("=== INPUT " + index++ + " ===");
            entry.invoke(null, (Object) row.split("\t"));
        }
    }
}
