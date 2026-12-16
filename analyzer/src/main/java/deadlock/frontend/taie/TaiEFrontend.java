package deadlock.frontend.taie;

import deadlock.model.Program;
import pascal.taie.Main;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.MethodHandle;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.StringReps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tai-e's World is global. Serialize access and reuse only immutable program data. */
public final class TaiEFrontend {
    private static World world;
    private static Path root;
    private static Map<String, JMethod> appMethods;
    private static Map<String, Program.Method> methods;

    public record CallSite(int irIndex, int line, String description) {}
    public record MethodView(String signature, int cfgNodes, List<CallSite> calls) {}

    /** The classes directory is a snapshot. Multiple entries share the same normalized methods. */
    public static synchronized Program load(Path classesDir, String signature) {
        open(classesDir, signature);
        if (methods == null) {
            var result = new HashMap<String, Program.Method>();
            for (var method : appMethods.values()) {
                if (method.isStatic() && !method.isAbstract() && !method.isNative()
                        && !method.isStaticInitializer()) {
                    result.put(method.getSignature(), MethodLowering.lower(method));
                }
            }
            methods = Map.copyOf(result);
        }
        return new Program(signature, methods);
    }

    private static void open(Path classesDir, String signature) {
        if (!Files.isDirectory(classesDir)) {
            throw new IllegalArgumentException("Missing classes directory: " + classesDir);
        }
        var path = classesDir.toAbsolutePath().normalize();
        if (!path.equals(root) || world != World.get()) {
            Main.buildWorld("-acp", path.toString(), "--input-classes",
                    StringReps.getClassNameOf(signature));
            var loaded = new HashMap<String, JMethod>();
            for (var owner : World.get().getClassHierarchy().applicationClasses().toList()) {
                for (var method : BytecodePreparation.prepare(owner).getDeclaredMethods()) {
                    loaded.put(method.getSignature(), method);
                }
            }
            appMethods = Map.copyOf(loaded);
            root = path;
            world = World.get();
            methods = null;
        }
    }

    static CFG<Stmt> normalCfg(IR ir) {
        var config = AnalysisConfig.of("cfg", "exception", null, "dump", false);
        return new CFGBuilder(config).analyze(ir);
    }

    public static synchronized MethodView inspect(Path classesDir, String signature) {
        open(classesDir, signature);
        JMethod method = appMethods.get(signature);
        if (method == null || method.isAbstract() || method.isNative()) {
            throw new IllegalArgumentException("No method body for " + signature);
        }

        var ir = method.getIR();
        var cfg = normalCfg(ir);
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
