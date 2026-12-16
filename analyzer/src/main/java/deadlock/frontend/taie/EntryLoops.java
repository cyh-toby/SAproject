package deadlock.frontend.taie;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import pascal.taie.World;
import pascal.taie.frontend.java.FrontendTypeSystem;
import pascal.taie.frontend.java.classes.AsmClassSource;
import pascal.taie.frontend.java.classes.BytecodeClassBuilder;
import pascal.taie.language.classes.JClass;

/**
 * In this course snapshot the bytecode frontend can miss a loop-carried
 * parameter when the first bytecode block jumps to itself. For example
 * do { --n; } while (n > 0) may repeatedly read the original n.
 * Give such loops a separate entry block before Tai-e builds the IR.
 */
final class EntryLoops {
    static JClass withPreheader(JClass owner) {
        if (!(owner.getClassSource() instanceof AsmClassSource source)) return owner;
        var node = new ClassNode();
        source.reader().accept(node, ClassReader.SKIP_FRAMES);
        boolean changed = false;
        for (var method : node.methods) {
            if ((method.access & Opcodes.ACC_STATIC) == 0) continue;
            for (var insn : method.instructions) {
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
}
