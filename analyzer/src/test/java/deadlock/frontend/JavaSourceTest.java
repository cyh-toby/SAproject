package deadlock.frontend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class JavaSourceTest {
    @TempDir Path sourceDir;

    @Test
    void infersTheBinaryNameAndRemovesOnlyItsOwnOutput() throws IOException {
        var file = Files.writeString(sourceDir.resolve("NotTheEntry.java"), """
                package example;
                class Entry {
                    static { if (true) throw new AssertionError("must not initialize"); }
                    public static void main(String... args) {
                        new Thread() {
                            public void run() { synchronized (Entry.class) {} }
                        }.start();
                    }
                }
                class InstanceOnly { void main(String[] args) {} }
                """);
        var existing = Files.writeString(sourceDir.resolve("Unrelated.class"), "untouched");
        Path compiled;
        try (var source = JavaSource.compile(file)) {
            compiled = source.classes();
            assertEquals("example.Entry", source.mainClass());
            assertTrue(Files.exists(compiled.resolve("example/Entry$1.class")));
        }
        assertFalse(Files.exists(compiled));
        assertTrue(Files.isRegularFile(file));
        assertEquals("untouched", Files.readString(existing));
    }

    @Test
    void acceptsDefaultPackageAndSkipsWrongSignatures() throws IOException {
        var file = Files.writeString(sourceDir.resolve("App.java"), """
                public class App { public static void main(String[] args) {} }
                class Other { public static void main(int arg) {} }
                """);
        try (var source = JavaSource.compile(file)) {
            assertEquals("App", source.mainClass());
        }
    }

    @Test
    void ambiguousOrMissingEntriesStillAllowExplicitSelection() throws IOException {
        var file = Files.writeString(sourceDir.resolve("App.java"), """
                class A { static void main(String[] args) {} }
                class B { static void main(String[] args) {} }
                """);
        try (var source = JavaSource.compile(file)) {
            var ex = assertThrows(IllegalArgumentException.class, source::mainClass);
            assertTrue(ex.getMessage().contains("Multiple main classes"));
            assertTrue(Files.isRegularFile(source.classes().resolve("A.class")));
        }
        Files.writeString(file, "class App { static void helper() {} }");
        try (var source = JavaSource.compile(file)) {
            var ex = assertThrows(IllegalArgumentException.class, source::mainClass);
            assertTrue(ex.getMessage().contains("No static void main"));
        }
    }

    @Test
    void compilerReportsLocationAndCannotSeeTheAnalyzerClasspath() throws IOException {
        var file = Files.writeString(sourceDir.resolve("Broken.java"),
                "class Broken { deadlock.Analyzer accidentalDependency; }");
        var ex = assertThrows(IllegalArgumentException.class, () -> JavaSource.compile(file));
        assertTrue(ex.getMessage().contains("Broken.java:1:"), ex.getMessage());
    }
}
