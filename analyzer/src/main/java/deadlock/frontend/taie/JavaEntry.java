package deadlock.frontend.taie;

import pascal.taie.World;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.Type;

import java.util.ArrayList;
import java.util.List;

/** Shared entry conventions for Tai-e, compiled classes and single-source inputs. */
public final class JavaEntry {
    private JavaEntry() {}

    /** Preference order for automatic discovery. Other scalar methods require an explicit name. */
    public enum Kind { STANDARD_MAIN, SCALAR_MAIN, LAB, NAMED, UNSUPPORTED }

    static Kind classify(JMethod method) {
        return classify(method.getDeclaringClass().getName(), method.getName(),
                method.getReturnType().getName(), method.getParamTypes().stream().map(Type::getName).toList());
    }

    public static Kind classify(String owner, String name, String result, List<String> params) {
        if (name.equals("main") && result.equals("void") && params.equals(List.of("java.lang.String[]"))) {
            return Kind.STANDARD_MAIN;
        }
        if (name.startsWith("<") || !(result.equals("void") || result.equals("int"))
                || !params.stream().allMatch(p -> p.equals("int") || p.equals("boolean"))) {
            return Kind.UNSUPPORTED;
        }
        if (name.equals("main")) return Kind.SCALAR_MAIN;
        if (name.equals(owner.substring(owner.lastIndexOf('.') + 1)) && !params.isEmpty()) return Kind.LAB;
        return Kind.NAMED;
    }

    public static String resolve(World world, String className, String methodName) {
        return resolve(world, className, methodName, false);
    }

    /** The B1 --input-classes convention prefers Foo.Foo(...) if present. */
    public static String resolve(World world, String className, String methodName, boolean preferLab) {
        if (methodName != null && methodName.startsWith("<")) return methodName;
        if (className == null) throw new IllegalArgumentException("Specify -m or one --input-classes entry");
        var owner = world.getClassHierarchy().getClass(className);
        if (owner == null || !owner.isApplication() || owner.isPhantom()) {
            throw new IllegalArgumentException("Missing application class " + className);
        }
        var matches = new ArrayList<String>();
        int best = Integer.MAX_VALUE;
        for (var method : owner.getDeclaredMethods()) {
            if (!method.isStatic() || method.isNative() || method.isAbstract()) continue;
            if (methodName != null && !methodName.equals(method.getName())) continue;
            var kind = classify(method);
            if (kind == Kind.UNSUPPORTED || (methodName == null && kind == Kind.NAMED)) continue;
            int rank = preferLab && kind == Kind.LAB ? -1 : kind.ordinal();
            if (rank < best) {
                best = rank;
                matches.clear();
            }
            if (rank == best) matches.add(method.getSignature());
        }
        if (matches.isEmpty()) {
            throw new IllegalArgumentException("No supported static entry in " + className
                    + (methodName == null ? "" : " named " + methodName));
        }
        if (matches.size() > 1) {
            matches.sort(String::compareTo);
            throw new IllegalArgumentException("Ambiguous entry. Specify a full method signature from " + matches);
        }
        return matches.get(0);
    }
}
