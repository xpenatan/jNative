package com.github.xpenatan.jnative.backend.cpp;

import static org.objectweb.asm.Opcodes.*;

import com.github.xpenatan.jnative.compiler.Program;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/** Prove that an allocation site cannot observe an earlier iteration's array. */
final class LoopArrays extends SourceInterpreter {
    private final ArrayBorrowing borrowing;
    private final Set<AbstractInsnNode> candidates = new HashSet<>();

    private LoopArrays(ArrayBorrowing borrowing) {
        super(ASM9);
        this.borrowing = borrowing;
    }

    static Map<AbstractInsnNode, Set<Integer>> reusable(Program.Method method, ArrayBorrowing borrowing,
            List<AbstractInsnNode> code, Map<AbstractInsnNode, Integer> positions) {
        var body = method.bytecode();
        if(!body.tryCatchBlocks.isEmpty() || body.instructions.size() > 4096 || borrowing.opaqueNativeAccess())
            return Map.of();
        BitSet repeated = new BitSet();
        for(int i = 0; i < code.size(); ++i) {
            if(code.get(i) instanceof JumpInsnNode jump && positions.get(jump.label) < i)
                repeated.set(positions.get(jump.label), i);
        }
        LoopArrays flow = new LoopArrays(borrowing);
        for(int i = repeated.nextSetBit(0); i >= 0; i = repeated.nextSetBit(i + 1)) {
            var allocation = code.get(i);
            if(allocation.getOpcode() != NEWARRAY && allocation.getOpcode() != ANEWARRAY) continue;
            // Only a length is on the stack. The immediate store overwrites
            // the sole local holding the previous value before any further use.
            var frame = method.frames()[body.instructions.indexOf(allocation)];
            if(frame != null && frame.getStackSize() == 1 && code.get(i + 1).getOpcode() == ASTORE)
                flow.candidates.add(allocation);
        }
        if(flow.candidates.isEmpty()) return Map.of();
        try {
            var frames = new Analyzer<>(flow).analyze(method.id().owner(), body);
            return flow.resetSlots(body, frames);
        } catch(AnalyzerException | RuntimeException unsupported) {
            return Map.of();
        }
    }

    // The first use allocates a zeroed array. Only these slots can ever
    // differ from their Java defaults. Negative offsets count from the end.
    private Map<AbstractInsnNode, Set<Integer>> resetSlots(MethodNode body, Frame<SourceValue>[] frames) {
        Map<AbstractInsnNode, Set<Integer>> slots = new HashMap<>();
        for(var site : candidates) slots.put(site, new TreeSet<>());
        for(int i = 0; i < frames.length; ++i) {
            int opcode = body.instructions.get(i).getOpcode();
            var frame = frames[i];
            if(frame == null || opcode < IASTORE || opcode > SASTORE) continue;
            for(var site : frame.getStack(frame.getStackSize() - 3).insns) {
                var offsets = slots.get(site);
                if(offsets == null) continue;
                Integer offset = slot(body, frames, site, source(frame, 2));
                if(offset == null) slots.remove(site);
                else {
                    offsets.add(offset);
                    if(offsets.size() > 4) slots.remove(site);
                }
            }
        }
        return slots;
    }

    private static AbstractInsnNode source(Frame<SourceValue> frame, int depth) {
        var sources = frame.getStack(frame.getStackSize() - depth).insns;
        return sources.size() == 1 ? sources.iterator().next() : null;
    }

    private static Integer constant(AbstractInsnNode op) {
        if(op == null) return null;
        if(op.getOpcode() >= ICONST_0 && op.getOpcode() <= ICONST_5) return op.getOpcode() - ICONST_0;
        if(op instanceof IntInsnNode number && (op.getOpcode() == BIPUSH || op.getOpcode() == SIPUSH)
                && number.operand >= 0) return number.operand;
        return null;
    }

    private static Integer slot(MethodNode body, Frame<SourceValue>[] frames,
            AbstractInsnNode site, AbstractInsnNode index) {
        if(index == null || index.getOpcode() != ISUB) return constant(index);
        var operands = frames[body.instructions.indexOf(index)];
        var distance = constant(source(operands, 1));
        if(distance == null || distance == 0
                || !(source(operands, 2) instanceof VarInsnNode base) || base.getOpcode() != ILOAD
                || !(source(frames[body.instructions.indexOf(site)], 1) instanceof VarInsnNode size)
                || size.getOpcode() != ILOAD || size.var != base.var) return null;
        // The size must be an unchanged parameter, even across a back edge.
        for(var op : body.instructions) {
            if(op instanceof IincInsnNode update && update.var == base.var) return null;
            if(op instanceof VarInsnNode write && write.getOpcode() >= ISTORE && write.getOpcode() <= ASTORE
                    && (write.var == base.var || ((write.getOpcode() == LSTORE || write.getOpcode() == DSTORE)
                    && write.var + 1 == base.var))) return null;
        }
        return -distance;
    }

    private void reject(SourceValue value) {
        for(var source : value.insns) candidates.remove(source);
    }

    @Override
    public SourceValue copyOperation(AbstractInsnNode instruction, SourceValue value) {
        // Track the allocation through loads and merges, never through
        // secondary local aliases or stack permutations.
        if(instruction.getOpcode() == ASTORE) {
            var previous = instruction.getPrevious();
            while(previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
            for(var source : value.insns)
                if(source != previous) candidates.remove(source);
        } else if(instruction.getOpcode() != ALOAD) {
            reject(value);
            return super.copyOperation(instruction, value);
        }
        return value;
    }

    @Override
    public SourceValue unaryOperation(AbstractInsnNode instruction, SourceValue value) {
        if(instruction.getOpcode() != ARRAYLENGTH
                && !(instruction instanceof FieldInsnNode field && borrowing.writeOnlyRoot(field))) reject(value);
        return super.unaryOperation(instruction, value);
    }

    @Override
    public SourceValue binaryOperation(AbstractInsnNode instruction, SourceValue first, SourceValue second) {
        if(instruction.getOpcode() < IALOAD || instruction.getOpcode() > SALOAD) reject(first);
        reject(second);
        return super.binaryOperation(instruction, first, second);
    }

    @Override
    public SourceValue ternaryOperation(AbstractInsnNode instruction, SourceValue array,
            SourceValue index, SourceValue value) {
        // Array stores may use the array as the receiver, never as the value.
        reject(value);
        return super.ternaryOperation(instruction, array, index, value);
    }

    @Override
    public SourceValue naryOperation(AbstractInsnNode instruction, List<? extends SourceValue> values) {
        values.forEach(this::reject);
        return super.naryOperation(instruction, values);
    }

    @Override
    public void returnOperation(AbstractInsnNode instruction, SourceValue value, SourceValue expected) {
        reject(value);
    }
}
