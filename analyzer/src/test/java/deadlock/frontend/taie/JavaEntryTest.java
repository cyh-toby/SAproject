package deadlock.frontend.taie;

import deadlock.frontend.JavaSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import pascal.taie.Main;
import pascal.taie.World;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@Isolated("The Tai-e World is global")
class JavaEntryTest {
    @Test
    void recognizesScalarMainAndLabSourcesWithoutGuessingFileNames(@TempDir Path dir) throws IOException {
        var file = Files.writeString(dir.resolve("Examples.java"), """
                package demo;
                class Scalar { static void main(int x, boolean b) {} }
                class Lab { static int Lab(int x) { return x; } }
                """);
        try (var source = JavaSource.compile(file)) {
            assertEquals("demo.Scalar", source.mainClass());
        }
        Files.writeString(file, "package demo; class Lab { static int Lab(int x) { return x; } }");
        try (var source = JavaSource.compile(file)) {
            assertEquals("demo.Lab", source.mainClass());
        }
    }

    @Test
    void resolvesEntriesByConventionAndRejectsAmbiguousOverloads(@TempDir Path dir) throws IOException {
        var file = Files.writeString(dir.resolve("Entries.java"), """
                package demo;
                class Both {
                    static void main(String[] args) {}
                    static void main(int x) {}
                    static int Both(int x, int y) { return x + y; }
                    static void scenario(int x, boolean flag) {}
                    static void m4() {}
                }
                class Choices {
                    static void main(int x) {}
                    static void main(boolean b) {}
                }
                """);
        try (var source = JavaSource.compile(file)) {
            Main.buildWorld("-acp", source.classes().toString(), "--input-classes", "demo.Both");
            var world = World.get();
            assertEquals("<demo.Both: void main(java.lang.String[])>", JavaEntry.resolve(world, "demo.Both", null));
            assertEquals("<demo.Both: int Both(int,int)>", JavaEntry.resolve(world, "demo.Both", null, true));
            assertEquals("<demo.Both: void scenario(int,boolean)>", JavaEntry.resolve(world, "demo.Both", "scenario"));
            assertEquals("<demo.Both: void m4()>", JavaEntry.resolve(world, "demo.Both", "m4"));
            var error = assertThrows(IllegalArgumentException.class,
                    () -> JavaEntry.resolve(world, "demo.Choices", null));
            assertTrue(error.getMessage().contains("main(int)"));
            assertTrue(error.getMessage().contains("main(boolean)"));
            String explicit = "<demo.Choices: void main(boolean)>";
            assertEquals(explicit, JavaEntry.resolve(world, "demo.Choices", explicit));
        }
    }
}
