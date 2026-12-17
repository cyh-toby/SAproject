package pku;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.report.Report;
import pascal.taie.World;
import pascal.taie.analysis.ProgramAnalysis;
import pascal.taie.config.AnalysisConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/** Course-style whole-program analysis, run by Tai-e with -m Main -a deadlock. */
public final class DeadlockAnalysis extends ProgramAnalysis<Analyzer.Result> {
    public static final String ID = "deadlock";

    public DeadlockAnalysis(AnalysisConfig config) {
        super(config);
    }

    @Override
    public Analyzer.Result analyze() {
        var world = World.get();
        var options = getOptions();
        var bounds = new Bounds(options.getInt("max-call-depth"), options.getInt("max-iterations"),
                options.getInt("max-thread-depth"), options.getInt("max-threads"));
        int timeout = options.getInt("timeout-ms");
        String entry = options.getString("entry");
        if (entry == null) {
            var main = world.getMainMethod();
            if (main == null) throw new IllegalArgumentException("Use -m with a class declaring main(String[])");
            entry = main.getSignature();
        } else if (!entry.startsWith("<")) {
            var owner = world.getOptions().getMainClass();
            if (owner == null) throw new IllegalArgumentException("Use -m to select the entry class");
            entry = "<" + owner + ": void " + entry + "()>";
        }
        Analyzer.Result result;
        try {
            result = Analyzer.analyze(TaiEFrontend.currentProgram(entry), bounds, Map.of(), timeout);
        } catch (RuntimeException | LinkageError e) {
            result = new Analyzer.Result(Analyzer.Status.UNKNOWN, "Front end failed: " + e,
                    null, null, List.of(), 0, 0);
        }
        var buffer = new ByteArrayOutputStream();
        try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            Report.print(out, entry, bounds, Map.of(), result);
        }
        try {
            Files.write(world.getOptions().getOutputFile().toPath(), buffer.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.print(buffer.toString(StandardCharsets.UTF_8));
        return result;
    }
}
