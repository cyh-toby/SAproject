package deadlock.frontend;

import deadlock.frontend.taie.JavaEntry;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Isolated one-file javac input. Never load or run application classes. */
public final class JavaSource implements AutoCloseable {
    private final Path classes;
    private boolean closed;

    private JavaSource(Path classes) {
        this.classes = classes;
    }

    public static JavaSource compile(Path file) throws IOException {
        if (!Files.isRegularFile(file) || !file.getFileName().toString().endsWith(".java")) {
            throw new IllegalArgumentException("Expected a Java source file: " + file);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("Compiling source requires a JDK");

        var input = new JavaSource(Files.createTempDirectory("deadlock-classes-"));
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            // An empty classpath prevents accidental resolution against analyzer dependencies
            // and implicit compilation of neighboring sources.
            var output = input.classes.toString();
            var options = List.of("-proc:none", "-g", "-encoding", "UTF-8", "--release", "17",
                    "-classpath", output, "-d", output);
            var units = files.getJavaFileObjectsFromPaths(List.of(file));
            if (!compiler.getTask(null, files, diagnostics, options, null, units).call()) {
                var errors = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(d -> file + ":" + d.getLineNumber() + ": " + d.getMessage(Locale.ROOT))
                        .collect(Collectors.joining(System.lineSeparator()));
                throw new IllegalArgumentException("Compilation failed" + System.lineSeparator() + errors);
            }
            return input;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                input.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public Path classes() {
        return classes;
    }

    /** Inspect bytecode rather than guessing the package or entry class from the filename. */
    public String mainClass() throws IOException {
        var names = new TreeSet<String>();
        var best = JavaEntry.Kind.NAMED;
        try (var files = Files.walk(classes)) {
            for (var file : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type,
                        ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                String owner = type.name.replace('/', '.');
                for (var method : type.methods) {
                    if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE))
                            != Opcodes.ACC_STATIC) continue;
                    var kind = JavaEntry.classify(owner, method.name, Type.getReturnType(method.desc).getClassName(),
                            Arrays.stream(Type.getArgumentTypes(method.desc)).map(Type::getClassName).toList());
                    if (kind == JavaEntry.Kind.NAMED || kind == JavaEntry.Kind.UNSUPPORTED) continue;
                    if (kind.compareTo(best) < 0) {
                        best = kind;
                        names.clear();
                    }
                    if (kind == best) names.add(owner);
                }
            }
        }
        if (names.size() != 1) {
            String message = names.isEmpty() ? "No static void main(String[]), scalar main or lab entry found"
                    : "Multiple main classes " + names;
            throw new IllegalArgumentException(message + ". Specify an explicit entry signature.");
        }
        return names.first();
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        // Only the private directory allocated in compile() is owned by this instance.
        List<Path> paths;
        try (var files = Files.walk(classes)) {
            paths = files.sorted(Comparator.reverseOrder()).toList();
        }
        for (var path : paths) Files.deleteIfExists(path);
        closed = true;
    }
}
