package com.github.xpenatan.jnative.backend.cpp;

import com.github.xpenatan.jnative.compiler.NativeBinding;
import com.github.xpenatan.jnative.compiler.PlatformBindings;
import com.github.xpenatan.jnative.compiler.Program;
import com.github.xpenatan.jnative.compiler.Program.MethodId;
import java.util.List;
import org.objectweb.asm.tree.MethodInsnNode;

import static org.objectweb.asm.Opcodes.INVOKEVIRTUAL;

/** Only the four built-in absolute accessors have the indexed_data contract. */
enum IndexedBufferAccess {
    BYTE_READ('B', false, "load_byte"),
    BYTE_WRITE('B', true, "store_byte"),
    FLOAT_READ('F', false, "load_float"),
    FLOAT_WRITE('F', true, "store_float");

    final char element;
    final boolean write;
    final String helper;

    IndexedBufferAccess(char element, boolean write, String helper) {
        this.element = element;
        this.write = write;
        this.helper = helper;
    }

    static IndexedBufferAccess verified(Program program, MethodInsnNode call) {
        if (call.getOpcode() != INVOKEVIRTUAL) return null;
        IndexedBufferAccess access = switch (call.owner + "." + call.name + call.desc) {
            case "java/nio/ByteBuffer.get(I)B" -> BYTE_READ;
            case "java/nio/ByteBuffer.put(IB)Ljava/nio/ByteBuffer;" -> BYTE_WRITE;
            case "java/nio/FloatBuffer.get(I)F" -> FLOAT_READ;
            case "java/nio/FloatBuffer.put(IF)Ljava/nio/FloatBuffer;" -> FLOAT_WRITE;
            default -> null;
        };
        if (access == null) return null;
        MethodId api = new MethodId(call.owner, call.name, call.desc);
        var route = program.bindings().find(api);
        if (route == null || !route.equals(PlatformBindings.find(api))) return null;
        var method = program.methods().get(route.helper());
        return method != null && route.binding() != null && route.binding().boundedAccess()
                && route.binding().equals(method.nativeBinding())
                && NativeBinding.trivialInitialization(program.classes().get(route.helper().owner()))
                ? access : null;
    }

    String guard(String receiver, String start, String end) {
        return "::jnative::buffer_detail::indexed_data<'" + element + "', " + write
                + ">(" + receiver + ", " + start + ", " + end + ")";
    }

    String render(String data, List<String> operands) {
        return "::jnative::buffer_detail::" + helper + "(" + data + ", " + String.join(", ", operands) + ")";
    }
}
