package deadlock.frontend.taie;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import pascal.taie.World;
import pascal.taie.frontend.java.FrontendTypeSystem;
import pascal.taie.frontend.java.classes.AsmClassSource;
import pascal.taie.frontend.java.classes.BytecodeClassBuilder;
import pascal.taie.language.classes.JClass;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Normalize loop entries and operand-stack merges for this course snapshot.
 * Only the in-memory class used to build Tai-e IR is changed.
 */
final class BytecodePreparation {
    static JClass prepare(JClass owner) {
        if (!(owner.getClassSource() instanceof AsmClassSource source)) return owner;
        var node = new ClassNode();
        source.reader().accept(node, ClassReader.SKIP_FRAMES);
        boolean changed = false;
        for (var method : node.methods) {
            if ((method.access & Opcodes.ACC_STATIC) == 0) continue;
            changed |= snapshotBranchLoads(method);
            for (var insn : method.instructions) {
                // A self-loop in the initial block can otherwise reuse the
                // original parameter on every iteration of a do-while.
                if (insn instanceof JumpInsnNode jump && jump.label == method.instructions.getFirst()) {
                    method.instructions.insert(new InsnNode(Opcodes.NOP));
                    changed = true;
                    break;
                }
            }
        }
        if (!changed) return owner;

        // The copy is used only as an IR source. The original class files
        // and the World's class hierarchy (including method resolution) stay intact.
        var writer = new ClassWriter(source.reader(), 0);
        node.accept(writer);
        var patched = new AsmClassSource(new ClassReader(writer.toByteArray()), true, source.version());
        var loader = owner.getClassLoader();
        var result = new JClass(loader, owner.getName(), patched);
        new BytecodeClassBuilder((FrontendTypeSystem) World.get().getTypeSystem(),
                loader, patched, result).build(result);
        return result;
    }

    /**
     * Both arms of a ternary can leave the same mutable local on the JVM stack,
     * e.g. (b ? x : --x) + x++. Tai-e can then save the old x on just one
     * predecessor when the later increment overwrites it. Materialize both
     * loads before any increment, without doing arithmetic on opaque handles.
     */
    private static boolean snapshotBranchLoads(MethodNode method) {
        var loads = new LinkedHashSet<AbstractInsnNode>();
        for (var insn : method.instructions) {
            if (insn instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO
                    && method.instructions.indexOf(jump) < method.instructions.indexOf(jump.label)) {
                collectLoad(jump, loads);
                collectLoad(jump.label, loads);
            }
        }
        if (loads.isEmpty() || method.maxLocals == 0xffff) return false;
        int scratch = method.maxLocals++;
        for (var load : loads) {
            // The scratch value is consumed immediately. Net stack effect is zero.
            var copy = new InsnList();
            copy.add(new VarInsnNode(Opcodes.ISTORE, scratch));
            copy.add(new VarInsnNode(Opcodes.ILOAD, scratch));
            method.instructions.insert(load, copy);
        }
        return true;
    }

    private static void collectLoad(AbstractInsnNode end, Set<AbstractInsnNode> loads) {
        for (var n = end.getPrevious(); n != null; n = n.getPrevious()) {
            // Labels, line information and post-increments leave the operand stack intact.
            int op = n.getOpcode();
            if (op < 0 || op == Opcodes.IINC || op == Opcodes.NOP) continue;
            // javac emits DUP / ISTORE for an assignment used as an expression.
            if (op == Opcodes.ISTORE && n.getPrevious() != null
                    && n.getPrevious().getOpcode() == Opcodes.DUP) {
                n = n.getPrevious();
                continue;
            }
            if (op == Opcodes.ILOAD) loads.add(n);
            break;
        }
    }
}
