package pku;

import deadlock.Analyzer;
import pascal.taie.analysis.ProgramAnalysis;
import pascal.taie.config.AnalysisConfig;

/** Opt-in whole-program analysis of the shared Java heap under sequential consistency. */
public final class SharedDeadlockAnalysis extends ProgramAnalysis<Analyzer.Result> {
    public static final String ID = "deadlock-shared";

    public SharedDeadlockAnalysis(AnalysisConfig config) {
        super(config);
    }

    @Override
    public Analyzer.Result analyze() {
        return DeadlockAnalysis.run(getOptions(), true);
    }
}
