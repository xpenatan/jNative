package com.github.xpenatan.jnative.backend.cpp;

import static org.objectweb.asm.Opcodes.*;

import com.github.xpenatan.jnative.compiler.NativeBinding;
import com.github.xpenatan.jnative.compiler.Program;
import com.github.xpenatan.jnative.compiler.Program.MethodId;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Prove that a factory and the immediately following accessor forward one primitive. */
final class ScalarBox {
    private ScalarBox() {}

    static boolean forwards(Program program, CppEmitter backend, MethodInsnNode factory, MethodInsnNode read) {
        if(factory.getOpcode() != INVOKESTATIC || read.getOpcode() != INVOKEVIRTUAL
                || !factory.owner.equals(read.owner) || !read.desc.startsWith("()")) return false;
        String owner = factory.owner;
        Type type = Type.getReturnType(read.desc);
        if(type.getSort() < Type.INT || type.getSort() > Type.DOUBLE
                || !factory.desc.equals("(" + type + ")L" + owner + ";")) return false;
        var box = program.classes().get(owner);
        if(box == null || (box.access & ACC_FINAL) == 0 || !backend.emptyInitialization(owner)
                || !("java/lang/Object".equals(box.superName) || "java/lang/Number".equals(box.superName))
                || !program.platform(box.superName)) return false;

        // Reject caches, alternate return paths, native substitutions and callbacks.
        String constructor = "(" + type + ")V";
        int load = type.getOpcode(ILOAD);
        var make = body(program, new MethodId(owner, factory.name, factory.desc));
        if(make.size() != 5 || !(make.get(0) instanceof TypeInsnNode allocation)
                || allocation.getOpcode() != NEW || !allocation.desc.equals(owner)
                || make.get(1).getOpcode() != DUP || !local(make.get(2), load, 0)
                || !initializes(make.get(3), owner, constructor) || make.get(4).getOpcode() != ARETURN) return false;

        var init = body(program, new MethodId(owner, "<init>", constructor));
        if(init.size() != 6 || !local(init.get(0), ALOAD, 0)
                || !initializes(init.get(1), box.superName, "()V")
                || !local(init.get(2), ALOAD, 0) || !local(init.get(3), load, 1)
                || !(init.get(4) instanceof FieldInsnNode write) || write.getOpcode() != PUTFIELD
                || !write.owner.equals(owner) || !write.desc.equals(type.getDescriptor())
                || init.get(5).getOpcode() != RETURN) return false;

        var target = program.bindings().find(new MethodId(box.superName, "<init>", "()V"));
        var helper = target == null ? null : program.methods().get(target.helper());
        if(helper == null || target.binding() == null || !target.binding().equals(helper.nativeBinding())
                || !target.binding().symbol().equals("jnative::platform_IOException_initialize_c2f18a8416")
                || !NativeBinding.trivialInitialization(program.classes().get(target.helper().owner()))) return false;

        var get = body(program, new MethodId(owner, read.name, read.desc));
        return get.size() == 3 && local(get.get(0), ALOAD, 0)
                && get.get(1) instanceof FieldInsnNode field && field.getOpcode() == GETFIELD
                && field.owner.equals(owner) && field.name.equals(write.name) && field.desc.equals(write.desc)
                && get.get(2).getOpcode() == type.getOpcode(IRETURN)
                && box.fields.stream().anyMatch(f -> f.name.equals(write.name) && f.desc.equals(write.desc)
                        && (f.access & (ACC_FINAL | ACC_VOLATILE | ACC_STATIC)) == ACC_FINAL);
    }

    private static boolean local(AbstractInsnNode node, int opcode, int index) {
        return node instanceof VarInsnNode variable && node.getOpcode() == opcode && variable.var == index;
    }

    private static boolean initializes(AbstractInsnNode node, String owner, String descriptor) {
        return node instanceof MethodInsnNode call && call.getOpcode() == INVOKESPECIAL
                && call.owner.equals(owner) && call.name.equals("<init>") && call.desc.equals(descriptor);
    }

    private static List<AbstractInsnNode> body(Program program, MethodId id) {
        var method = program.methods().get(id);
        if(method == null || method.nativeSymbol() != null
                || (method.bytecode().access & (ACC_NATIVE | ACC_SYNCHRONIZED | ACC_ABSTRACT)) != 0
                || !method.bytecode().tryCatchBlocks.isEmpty()) return List.of();
        List<AbstractInsnNode> result = new ArrayList<>();
        for(AbstractInsnNode node : method.bytecode().instructions)
            if(node.getOpcode() >= 0) result.add(node);
        return result;
    }
}
