package pku;

import deadlock.Analyzer;
import deadlock.frontend.taie.JavaEntry;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.report.Report;
import pascal.taie.World;
import pascal.taie.analysis.ProgramAnalysis;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.config.AnalysisOptions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Course-style whole-program analysis, run with -m Main or --input-classes Foo. */
public final class DeadlockAnalysis extends ProgramAnalysis<Analyzer.Result> {
    public static final String ID = "deadlock";

    public DeadlockAnalysis(AnalysisConfig config) {
        super(config);
    }

    @Override
    public Analyzer.Result analyze() {
        return run(getOptions(), false);
    }

    static Analyzer.Result run(AnalysisOptions options, boolean shared) {
        var world = World.get();
        var bounds = new Bounds(options.getInt("max-call-depth"), options.getInt("max-iterations"),
                options.getInt("max-thread-depth"), options.getInt("max-threads"));
        int timeout = options.getInt("timeout-ms");
        int argCount = options.getInt("arg-count");
        if (argCount < -1) throw new IllegalArgumentException("arg-count must be -1 or nonnegative");
        String owner = world.getOptions().getMainClass();
        boolean preferLab = owner == null;
        var inputs = world.getOptions().getInputClasses();
        if (owner == null && inputs.size() == 1) owner = inputs.get(0);
        String entry = JavaEntry.resolve(world, owner, options.getString("entry"), preferLab);
        Analyzer.Result result;
        try {
            var program = TaiEFrontend.currentProgram(entry, argCount);
            result = shared ? Analyzer.analyzeShared(program, bounds, Map.of(), timeout)
                    : Analyzer.analyze(program, bounds, Map.of(), timeout);
        } catch (RuntimeException | LinkageError e) {
            result = new Analyzer.Result(Analyzer.Status.UNKNOWN, "Front end failed: " + e,
                    null, null, List.of(), 0, 0);
        }
        var buffer = new ByteArrayOutputStream();
        try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            Report.print(out, entry, bounds, Map.of(), result);
        }
        try {
            var destination = System.getProperty(Report.WORKER_REPORT, world.getOptions().getOutputFile().getPath());
            Files.write(Path.of(destination), buffer.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.print(buffer.toString(StandardCharsets.UTF_8));
        return result;
    }
}
