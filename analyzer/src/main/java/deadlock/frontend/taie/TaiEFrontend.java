package deadlock.frontend.taie;

import pascal.taie.Main;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.MethodHandle;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.language.classes.StringReps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Inspects one program per JVM because Tai-e uses a process-wide World. */
public final class TaiEFrontend {
    public record CallSite(int irIndex, int line, String description) {}
    public record MethodView(String signature, int cfgNodes, List<CallSite> calls) {}

    public static MethodView inspect(Path classesDir, String signature) {
        if (!Files.isDirectory(classesDir)) {
            throw new IllegalArgumentException("Missing classes directory: " + classesDir);
        }
        Main.buildWorld("-acp", classesDir.toAbsolutePath().toString(),
                "--input-classes", StringReps.getClassNameOf(signature));
        var method = World.get().getClassHierarchy().getMethod(signature);
        if (method == null || method.isAbstract() || method.isNative()) {
            throw new IllegalArgumentException("No method body for " + signature);
        }

        var ir = method.getIR();
        var config = AnalysisConfig.of("cfg", "exception", null, "dump", false);
        var cfg = new CFGBuilder(config).analyze(ir);
        var calls = ir.invokes(true)
                .map(i -> new CallSite(i.getIndex(), i.getLineNumber(), describe(i)))
                .toList();
        return new MethodView(method.getSignature(), cfg.nodeCount(), calls);
    }

    private static String describe(Invoke call) {
        if (!(call.getInvokeExp() instanceof InvokeDynamic dynamic)) {
            return call.getMethodRef().toString();
        }
        // A method reference creates a functional object. It does not call the worker yet.
        var bootstrap = dynamic.getBootstrapMethodRef();
        var args = dynamic.getBootstrapArgs();
        if (bootstrap.getDeclaringClass().getName().equals("java.lang.invoke.LambdaMetafactory")
                && args.size() > 1 && args.get(1) instanceof MethodHandle handle
                && handle.isMethodRef()) {
            return "method reference " + handle.getMethodRef();
        }
        return "invokedynamic via " + bootstrap;
    }
}
