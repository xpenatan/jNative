package com.github.xpenatan.jnative.backend.cpp;

import com.github.xpenatan.jnative.compiler.NativeBinding;
import com.github.xpenatan.jnative.compiler.PlatformBindings;
import com.github.xpenatan.jnative.compiler.Program;
import com.github.xpenatan.jnative.compiler.Program.MethodId;
import java.util.List;
import org.objectweb.asm.tree.MethodInsnNode;

import static org.objectweb.asm.Opcodes.INVOKEVIRTUAL;

/** Built-in one-element accessors eligible for a single range check. */
enum IndexedBufferAccess {
    BYTE_READ('B', false, false),
    BYTE_WRITE('B', true, false),
    FLOAT_READ('F', false, false),
    FLOAT_WRITE('F', true, false),
    NEXT_BYTE_READ('B', false, true),
    NEXT_BYTE_WRITE('B', true, true),
    NEXT_FLOAT_READ('F', false, true),
    NEXT_FLOAT_WRITE('F', true, true);

    final char element;
    final boolean write;
    final boolean relative;
    final String helper;

    IndexedBufferAccess(char element, boolean write, boolean relative) {
        this.element = element;
        this.write = write;
        this.relative = relative;
        this.helper = (write ? "store_" : "load_") + (element == 'F' ? "float" : "byte");
    }

    static IndexedBufferAccess verified(Program program, MethodInsnNode call) {
        if (call.getOpcode() != INVOKEVIRTUAL) return null;
        IndexedBufferAccess access = switch (call.owner + "." + call.name + call.desc) {
            case "java/nio/ByteBuffer.get(I)B" -> BYTE_READ;
            case "java/nio/ByteBuffer.put(IB)Ljava/nio/ByteBuffer;" -> BYTE_WRITE;
            case "java/nio/FloatBuffer.get(I)F" -> FLOAT_READ;
            case "java/nio/FloatBuffer.put(IF)Ljava/nio/FloatBuffer;" -> FLOAT_WRITE;
            case "java/nio/ByteBuffer.get()B" -> NEXT_BYTE_READ;
            case "java/nio/ByteBuffer.put(B)Ljava/nio/ByteBuffer;" -> NEXT_BYTE_WRITE;
            case "java/nio/FloatBuffer.get()F" -> NEXT_FLOAT_READ;
            case "java/nio/FloatBuffer.put(F)Ljava/nio/FloatBuffer;" -> NEXT_FLOAT_WRITE;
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

    String guard(String name, String receiver, String start, String end) {
        String types = "<'" + element + "', " + write + ">";
        String arguments = receiver + ", " + start + ", " + end;
        if (relative)
            return "::jnative::buffer_detail::RelativeSpan" + types + " " + name + "{" + arguments + "}";
        return "auto* " + name + " = ::jnative::buffer_detail::indexed_data" + types + "(" + arguments + ")";
    }

    String render(String data, List<String> operands) {
        if (relative) return data + "." + helper + "(" + String.join(", ", operands) + ")";
        return "::jnative::buffer_detail::" + helper + "(" + data + ", " + String.join(", ", operands) + ")";
    }
}
