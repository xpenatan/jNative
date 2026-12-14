package com.github.xpenatan.jnative.backend.cpp;

import static org.objectweb.asm.Opcodes.*;

import com.github.xpenatan.jnative.compiler.Annotations;
import com.github.xpenatan.jnative.compiler.Program;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Scalar replacement for the standard entry iterator when its identity cannot be observed. */
final class LocalEntryIteration {
    private static final String MAP = "java/util/HashMap";
    private static final String IMPLEMENTATION = "com/github/xpenatan/jnative/classlib/java/util/HashMap$";
    private static final String VIEW = IMPLEMENTATION + "Entries";
    private static final String CURSOR = IMPLEMENTATION + "EntryCursor";
    private static final String NODE = IMPLEMENTATION + "Node";

    private LocalEntryIteration() {}

    static void plan(Program program, Program.Method method, CppEmitter backend, CppNames names,
                     List<AbstractInsnNode> code, Map<AbstractInsnNode, Integer> positions,
                     Set<Integer> starts, Set<String> usedNames,
                     List<String> declarations, Map<MethodInsnNode, String> operations) {
        // Parameter slots may contain an unrelated iterator on a path bypassing the store.
        int firstLocal = (method.bytecode().access & ACC_STATIC) == 0 ? 1 : 0;
        for(Type type : Type.getArgumentTypes(method.id().descriptor())) firstLocal += type.getSize();
        for(int i = 0; i + 1 < code.size(); i++) {
            if(!(code.get(i) instanceof MethodInsnNode factory) || !factory.name.equals("iterator")
                    || !factory.desc.equals("()Ljava/util/Iterator;")
                    || !(code.get(i + 1) instanceof VarInsnNode store) || store.getOpcode() != ASTORE
                    || store.var < firstLocal || starts.contains(i + 1)) continue;
            var target = backend.directTarget(factory);
            if(target == null || !target.owner().equals(VIEW)) continue;
            var map = program.classes().get(MAP);
            var node = program.classes().get(NODE);
            if(map == null || !program.classes().containsKey(CURSOR) || node == null
                    || !node.interfaces.contains("java/util/Map$Entry")
                    || !"jn_maps.hpp".equals(Annotations.value(
                            Annotations.all(map.visibleAnnotations, map.invisibleAnnotations), "NativeInclude"))
                    || !backend.emptyInitialization(CURSOR)) continue;
            var producer = program.methods().get(target);
            if(producer == null || producer.nativeSymbol() != null) continue;
            // Use the actual synthetic outer field. Do not assume its compiler-assigned name.
            FieldInsnNode owner = ownerField(producer);
            if(owner == null || !privateUses(code, starts, store)) continue;
            String name = CppNames.unique("entry_cursor", usedNames);
            boolean readOnly = backend.singleEntryThread() && readOnlyTraversal(program, backend, names,
                    code, positions, starts, i + 2, store, operations);
            String cursor = readOnly ? "ReadOnlyEntryCursor" : "LocalEntryCursor";
            declarations.add("::jnative::" + cursor + "<" + names.className(MAP) + ", "
                    + names.className(NODE) + "> " + name + ";");
            if(i > 0 && !starts.contains(i) && code.get(i - 1) instanceof MethodInsnNode view
                    && view.name.equals("entrySet") && view.desc.equals("()Ljava/util/Set;")
                    && new Program.MethodId(MAP, view.name, view.desc).equals(backend.directTarget(view))
                    && backend.emptyInitialization(VIEW)
                    && !backend.externallyObservableField("entriesView", "Ljava/util/Set;")) {
                // The standard entrySet() only caches a view of this map.
                // Its immediate iterator consumes the owner and cannot
                // expose that view. Keep the original receiver null check.
                operations.put(view, "%s");
                operations.put(factory, name + ".start(%s)");
            } else {
                operations.put(factory, name + ".start(static_cast<" + names.className(VIEW)
                        + "*>(%s)->" + names.field(VIEW, owner.name, owner.desc) + ".get())");
            }
            for(int j = 0; j < code.size(); j++) {
                if(code.get(j) instanceof VarInsnNode read && read.var == store.var && read != store) {
                    var call = (MethodInsnNode)code.get(j + 1);
                    operations.put(call, name + (call.name.equals("hasNext") ? ".has_next(%s)" : ".advance(%s)"));
                }
            }
        }
    }

    // Recognize one complete while (it.hasNext()) { ... it.next() ... }
    // with a straight-line, read-only body. No callback, alternate entry,
    // second traversal or map mutation may detach the saved next node.
    private static boolean readOnlyTraversal(Program program, CppEmitter backend, CppNames names,
            List<AbstractInsnNode> code, Map<AbstractInsnNode, Integer> positions, Set<Integer> starts,
            int header, VarInsnNode store, Map<MethodInsnNode, String> operations) {
        if(header + 5 >= code.size()
                || !(code.get(header) instanceof VarInsnNode first) || first.var != store.var
                || !(code.get(header + 1) instanceof MethodInsnNode test) || !test.name.equals("hasNext")
                || !(code.get(header + 2) instanceof JumpInsnNode branch) || branch.getOpcode() != IFEQ
                || !(code.get(header + 3) instanceof VarInsnNode second) || second.var != store.var
                || !(code.get(header + 4) instanceof MethodInsnNode step) || !step.name.equals("next")) return false;
        int exit = positions.get(branch.label);
        if(exit <= header + 5 || !(code.get(exit - 1) instanceof JumpInsnNode back)
                || back.getOpcode() != GOTO || positions.get(back.label) != header) return false;
        for(var op : code) {
            if(op instanceof VarInsnNode use && use.var == store.var
                    && use != store && use != first && use != second) return false;
            if(op instanceof TableSwitchInsnNode || op instanceof LookupSwitchInsnNode) return false;
            if(op != back && op instanceof JumpInsnNode jump) {
                int destination = positions.get(jump.label);
                if(destination >= header && destination < exit) return false;
            }
        }
        Map<MethodInsnNode, String> getters = new IdentityHashMap<>();
        for(int i = header + 5; i < exit - 1; i++) {
            if(i > header + 5 && starts.contains(i)) return false;
            var op = code.get(i);
            int opcode = op.getOpcode();
            if(opcode == CHECKCAST || opcode == IINC
                    || opcode >= ICONST_M1 && opcode <= SIPUSH || opcode >= ILOAD && opcode <= ALOAD
                    || opcode >= ISTORE && opcode <= ASTORE || opcode >= IADD && opcode <= DCMPG) continue;
            if(!(op instanceof MethodInsnNode call) || (opcode != INVOKEINTERFACE && opcode != INVOKEVIRTUAL))
                return false;
            var id = backend.directTarget(call);
            var target = id == null ? null : program.methods().get(id);
            if(target == null || target.nativeSymbol() != null || !call.desc.startsWith("()")
                    || !target.bytecode().tryCatchBlocks.isEmpty()
                    || (target.bytecode().access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0) return false;
            var body = new ArrayList<AbstractInsnNode>();
            for(var instruction : target.bytecode().instructions)
                if(instruction.getOpcode() >= 0) body.add(instruction);
            if(body.size() != 3 || !(body.getFirst() instanceof VarInsnNode self)
                    || self.getOpcode() != ALOAD || self.var != 0
                    || !(body.get(1) instanceof FieldInsnNode field) || field.getOpcode() != GETFIELD
                    || !field.owner.equals(id.owner()) || !call.desc.equals("()" + field.desc)
                    || body.getLast().getOpcode() != Type.getType(field.desc).getOpcode(IRETURN)
                    || program.classes().get(field.owner).fields.stream().noneMatch(
                            f -> f.name.equals(field.name) && f.desc.equals(field.desc))
                    || program.bindings().field(field.owner, field.name, field.desc) != null) return false;
            getters.put(call, "static_cast<" + names.className(field.owner) + "*>(%s)->"
                    + names.field(field.owner, field.name, field.desc) + ".get()");
        }
        operations.putAll(getters);
        return true;
    }

    // The view factory must do nothing except new EntryCursor(this.outer).
    private static FieldInsnNode ownerField(Program.Method producer) {
        var method = producer.bytecode();
        if(!method.tryCatchBlocks.isEmpty() || (method.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0)
            return null;
        var body = new ArrayList<AbstractInsnNode>();
        for(AbstractInsnNode op : method.instructions)
            if(op.getOpcode() >= 0) body.add(op);
        if(body.size() != 6 || !(body.get(0) instanceof TypeInsnNode create)
                || create.getOpcode() != NEW || !create.desc.equals(CURSOR) || body.get(1).getOpcode() != DUP
                || !(body.get(2) instanceof VarInsnNode self) || self.getOpcode() != ALOAD || self.var != 0
                || !(body.get(3) instanceof FieldInsnNode outer) || outer.getOpcode() != GETFIELD
                || !outer.owner.equals(VIEW) || !outer.desc.equals("L" + MAP + ";")
                || !(body.get(4) instanceof MethodInsnNode init) || init.getOpcode() != INVOKESPECIAL
                || !init.owner.equals(CURSOR) || !init.name.equals("<init>") || !init.desc.equals("(L" + MAP + ";)V")
                || body.get(5).getOpcode() != ARETURN) return null;
        return outer;
    }

    // Exactly one assignment. Every load is consumed immediately in the same
    // basic block. Reject aliases, remove(), publication, and reuse of the slot.
    private static boolean privateUses(List<AbstractInsnNode> code, Set<Integer> starts, VarInsnNode store) {
        boolean advances = false;
        for(int i = 0; i < code.size(); ++i) {
            var instruction = code.get(i);
            if(instruction instanceof IincInsnNode update && update.var == store.var) return false;
            if(!(instruction instanceof VarInsnNode read) || read.var != store.var || read == store) continue;
            if(read.getOpcode() != ALOAD || i + 1 >= code.size() || starts.contains(i + 1)
                    || !(code.get(i + 1) instanceof MethodInsnNode call)
                    || call.getOpcode() != INVOKEINTERFACE || !call.owner.equals("java/util/Iterator")) return false;
            if(call.name.equals("next") && call.desc.equals("()Ljava/lang/Object;")) advances = true;
            else if(!call.name.equals("hasNext") || !call.desc.equals("()Z")) return false;
        }
        return advances;
    }
}
