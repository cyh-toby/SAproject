import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Compile a separate analysis input with one explicit event per source loop entry.
 * Uses only the JDK. No input file is modified and no target method is executed.
 */
public final class MarkLoops {
    private static final String ENTER = "deadlock.markers.LoopBody.enter();";

    private static JavaFileObject unit(URI uri, String source) {
        return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreErrors) { return source; }
        };
    }

    private record Insert(int at, String text) {}

    private static JavaFileObject mark(CompilationUnitTree file, Trees trees) throws IOException {
        var positions = trees.getSourcePositions();
        var source = new StringBuilder(file.getSourceFile().getCharContent(false));
        var edits = new ArrayList<Insert>();
        new TreeScanner<Void, Void>() {
            @Override public Void scan(Tree node, Void ignored) {
                StatementTree body = null;
                if (node instanceof WhileLoopTree loop) body = loop.getStatement();
                if (node instanceof DoWhileLoopTree loop) body = loop.getStatement();
                if (node instanceof ForLoopTree loop) body = loop.getStatement();
                if (node instanceof EnhancedForLoopTree loop) body = loop.getStatement();
                if (body != null) {
                    int start = Math.toIntExact(positions.getStartPosition(file, body));
                    int end = Math.toIntExact(positions.getEndPosition(file, body));
                    if (start < 0 || end <= start) throw new IllegalArgumentException("Unknown source position");
                    // Wrap the complete statement, even for unbraced, labeled or nested loops.
                    // No line feeds are added; the original statement line numbers survive.
                    edits.add(new Insert(start, "{" + ENTER));
                    edits.add(new Insert(end, "}"));
                }
                return super.scan(node, ignored);
            }
        }.scan(file, null);
        edits.sort(Comparator.comparingInt(Insert::at).reversed());
        for (var edit : edits) source.insert(edit.at(), edit.text());
        return unit(file.getSourceFile().toUri(), source.toString());
    }

    static void compile(Path output, List<Path> sources) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A JDK is required");
        Files.createDirectories(output);
        var options = List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", output.toString(), "-d", output.toString());
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, options, null,
                    files.getJavaFileObjectsFromPaths(sources));
            var trees = Trees.instance(task);
            var marked = new ArrayList<JavaFileObject>();
            var units = task.parse();
            if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR)) {
                throw new IllegalArgumentException("Invalid Java source: " + diagnostics.getDiagnostics());
            }
            for (var file : units) marked.add(mark(file, trees));
            marked.add(unit(URI.create("string:///deadlock/markers/LoopBody.java"),
                    "package deadlock.markers; public final class LoopBody { public static native void enter(); }"));
            if (!compiler.getTask(null, files, diagnostics, options, null, marked).call()) {
                throw new IllegalArgumentException("Compilation failed: " + diagnostics.getDiagnostics());
            }
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 2) throw new IllegalArgumentException("Usage: MarkLoops OUT_DIR INPUT.java ...");
        var output = Path.of(args[0]);
        if (Files.exists(output)) {
            try (var entries = Files.list(output)) {
                if (entries.findAny().isPresent()) throw new IllegalArgumentException("Use an empty output directory");
            }
        }
        compile(output, Arrays.stream(args).skip(1).map(Path::of).toList());
    }
}
