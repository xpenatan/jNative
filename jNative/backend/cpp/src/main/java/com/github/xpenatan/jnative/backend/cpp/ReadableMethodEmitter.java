package com.github.xpenatan.jnative.backend.cpp;

import static com.github.xpenatan.jnative.backend.cpp.CppEmitter.*;

import static org.objectweb.asm.Opcodes.*;

import com.github.xpenatan.jnative.NativeBuildRequest;
import com.github.xpenatan.jnative.compiler.*;
import com.github.xpenatan.jnative.compiler.Program.MethodId;
import com.github.xpenatan.jnative.compiler.ReflectionPlan.FieldId;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.SourceInterpreter;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Reconstructs typed values and structured regions before printing C++. Effectful values are
 * sequenced explicitly. A reference that survives an allocation or call remains rooted, even when a
 * shorter expression is possible.
 */
final class ReadableMethodEmitter {
    record Result(String source, String reason, MethodEffects.Summary cooperativeWork,
                  boolean protectsArguments, boolean protectsEntryArguments,
                  boolean protectsTerminalArguments, boolean segmentedRoots, boolean smallWarmEntry) {
        Result(String source, String reason) {
            this(source, reason, null, false, false, false, false, false);
        }
    }

    private static final Type OBJECT = Type.getType(Object.class);
    private final CppEmitter backend;
    private final Program program;
    private final CppNames names;
    private final NativeBuildRequest request;
    private final Program.Method method;
    private final List<AbstractInsnNode> instructions = new ArrayList<>();
    private final List<String> entryCursors = new ArrayList<>();
    private final Map<AbstractInsnNode, String> loopArrays = new LinkedHashMap<>();
    private final List<String> loopArrayDeclarations = new ArrayList<>();
    private final Map<MethodInsnNode, String> entryOperations = new IdentityHashMap<>();
    private final Set<MethodInsnNode> loopHashes = new HashSet<>();
    private final Map<AbstractInsnNode, Expr> checkedReferenceStores = new IdentityHashMap<>();
    private final Map<AbstractInsnNode, Integer> positions = new IdentityHashMap<>();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final List<Block> blocks = new ArrayList<>();
    private final Map<Integer, Block> blockAt = new HashMap<>();
    private final Map<String, Local> locals = new LinkedHashMap<>();
    private final List<Local> parameters = new ArrayList<>();
    private final Set<String> usedNames =
            new HashSet<>(
                    List.of(
                            "java_frame",
                            "keep_alive",
                            "synchronized_method",
                            "synchronized_return",
                            "loop_safepoints",
                            "gc_roots",
                            "entry_heap",
                            "self"));
    private final List<Value> stack = new ArrayList<>();

    private record FieldRead(String owner, String name, String descriptor, Object receiver) {
    }

    private record ArrayRead(int kind, Object array, Object index) {
    }

    private record ArraySnapshot(AbstractInsnNode access, Value value) {
    }

    private final Map<FieldRead, Value> fieldReads = new HashMap<>();
    private final Map<FieldId, Boolean> invariantStaticArrays = new HashMap<>();
    private final Map<FieldId, Boolean> invariantInstanceArrays = new HashMap<>();
    private Set<MethodId> initializationMethods;
    private final Map<ArrayRead, ArraySnapshot> arrayReads = new HashMap<>();
    private final Map<Local, Object> localReadIdentities = new HashMap<>();
    private final Set<Object> checkedReceiverReads = new HashSet<>();
    private final Set<Local> nonNullLocals = new HashSet<>();
    private final Map<Block, Loop> loops = new HashMap<>();
    private final Map<Loop, CountedLoop> countedLoops = new HashMap<>();
    private final Map<Loop, LoopRangePlan> loopRangePlans = new HashMap<>();
    private final Map<Local, ScalarDeclaration> scalarDeclarations = new HashMap<>();
    private final Map<AbstractInsnNode, ScalarArray> scalarArrays = new IdentityHashMap<>();
    private final Map<Block, Set<Block>> postdominators = new HashMap<>();
    private final List<Value> sharedValues = new ArrayList<>();
    private final Set<Block> handlerEntries = new HashSet<>();
    private final List<Protection> protections = new ArrayList<>();
    private final List<TryCatchBlockNode> exceptionTable = new ArrayList<>();
    private final Map<Integer, MonitorRegion> monitorEntries = new LinkedHashMap<>();
    private final Map<Integer, MonitorRegion> monitorExits = new HashMap<>();
    private final BitSet monitorHandlers = new BitSet();
    private final Map<Block, String> exitLabels = new LinkedHashMap<>();
    private final Map<ArrayViewKey, String> arrayViews = new LinkedHashMap<>();
    private final Map<ArrayViewKey, String> arrayLengths = new LinkedHashMap<>();
    private final Set<ArrayViewKey> uncheckedArrayViews = new HashSet<>();
    private ArrayCursor activeArrayCursor;
    private final Map<MethodInsnNode, Expr> bufferCalls = new IdentityHashMap<>();
    private IndexedLoop activeBuffer;
    private final boolean splitExceptionRegions;
    private final boolean initializedEntry;
    private final boolean initializedDependencyEntry;
    private final Set<String> knownInitializers;
    private final boolean tailFastPath;
    private final boolean boundedFastPath;
    private final Set<String> delegationInitializers;
    private boolean rootedReferences;
    private boolean entryOnlyRoots;
    private final boolean boundedNormalReturn;
    private final boolean deferredRoots;
    private final Set<Step> exceptionalSteps = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<AbstractInsnNode> confinedArrays;
    private final ConfinedArrays.Facts confinedFacts;
    private final Set<AbstractInsnNode> ordinaryArrays;
    private final Map<AbstractInsnNode, Type> arrayTypes;
    private Block block;
    private int sourceLine;
    private int emittedBlocks;
    private int rootSlots;
    private boolean scopedColdRoots;
    private boolean scopedRejoiningRoots;
    private boolean lazyRoots;
    private final Set<Loop> lazyLoops = Collections.newSetFromMap(new IdentityHashMap<>());
    private Set<MethodInsnNode> lazyGuardedCopies = Set.of();
    private Set<AbstractInsnNode> rejoiningInstructions = Set.of();
    private Map<Object, Set<Object>> referenceAliases;
    private final Set<Node> collectingBranches =
            Collections.newSetFromMap(new IdentityHashMap<>());

    ReadableMethodEmitter(
            CppEmitter backend,
            Program program,
            CppNames names,
            NativeBuildRequest request,
            Program.Method method) {
        this(backend, program, names, request, method, false, false);
    }

    ReadableMethodEmitter(
            CppEmitter backend, Program program, CppNames names, NativeBuildRequest request,
            Program.Method method, boolean initializedEntry) {
        this(backend, program, names, request, method, false, initializedEntry);
    }

    private ReadableMethodEmitter(
            CppEmitter backend,
            Program program,
            CppNames names,
            NativeBuildRequest request,
            Program.Method method,
            boolean splitExceptionRegions, boolean initializedEntry) {
        this(backend, program, names, request, method, splitExceptionRegions, initializedEntry, false, false);
    }

    private ReadableMethodEmitter(
            CppEmitter backend, Program program, CppNames names, NativeBuildRequest request,
            Program.Method method, boolean splitExceptionRegions, boolean initializedEntry,
            boolean tailFastPath, boolean boundedFastPath) {
        this.backend = backend;
        this.program = program;
        this.names = names;
        this.request = request;
        this.method = method;
        this.splitExceptionRegions = splitExceptionRegions;
        this.initializedEntry = initializedEntry;
        this.initializedDependencyEntry = initializedEntry && backend.initializedDependencyEntry(method.id());
        this.delegationInitializers = backend.delegationInitializationDependencies(method.id());
        this.knownInitializers = boundedFastPath || initializedDependencyEntry
                ? backend.initializationDependencies(method.id()) : tailFastPath ? delegationInitializers : Set.of();
        this.tailFastPath = tailFastPath;
        this.boundedFastPath = boundedFastPath;
        this.rootedReferences = !boundedLeaf() && !tailFastPath
                && (!backend.delegatesRoots(method.id()) || !delegationInitializers.isEmpty());
        this.boundedNormalReturn =
                rootedReferences && backend.boundedAfterInitialization(method.id());
        // A throwing call can collect before entering a handler. Publish handler
        // locals eagerly even if every handler ultimately throws again.
        this.deferredRoots = boundedNormalReturn && method.bytecode().tryCatchBlocks.isEmpty();
        this.confinedFacts = backend.confinedArrayFacts(method);
        this.confinedArrays = new HashSet<>(confinedFacts.origins().keySet());
        this.confinedArrays.addAll(backend.ownedArrayInstructions(method.id()));
        var storage = backend.arrayStorage(method, confinedArrays);
        this.ordinaryArrays = storage.ordinary();
        this.confinedArrays.addAll(storage.confined());
        this.arrayTypes = ArrayTypes.analyze(method.id().owner(), method.bytecode());
    }

    /**
     * The bytecode body cannot collect or wait for collection. A failing runtime check may allocate
     * its exception, but execution cannot resume in this method afterwards. Implicit static class
     * initialization still runs; reference arguments are rooted on its slow path.
     */
    private boolean boundedLeaf() {
        return backend.boundedMethod(method.id());
    }

    /**
     * Runtime operations with no successful allocation, poll or generated override.
     */
    private boolean boundedIntrinsic(AbstractInsnNode instruction) {
        return instruction instanceof MethodInsnNode call && backend.boundedIntrinsic(call);
    }

    Result emit() {
        try {
            if(method.nativeSymbol() != null) fail("native import adapter");
            prepare();
            planScalarArrays();
            if(!request.stackTraces().javaFrames()) {
                var reusable = backend.reusableArrays(method, instructions, positions);
                for(var site : instructions) {
                    if(!reusable.containsKey(site) || scalarArrays.containsKey(site)) continue;
                    if(site.getOpcode() == NEWARRAY && !confinedArrays.contains(site)) continue;
                    String name = CppNames.unique("loop_array", usedNames);
                    loopArrays.put(site, name);
                    var slots = reusable.get(site).stream().map(String::valueOf).toList();
                    loopArrayDeclarations.add("::jnative::LocalArray<" + String.join(", ", slots) + "> " + name + ";");
                    if(loopArrays.size() == 8) break;
                }
            }
            for(Block current : blocks) lower(current);
            connectValues();
            simplify();
            removeUnusedLocals();
            simplify();
            bypassEmptyJumps();
            analyzeRegions();
            Node body = region(blocks.getFirst(), null, Context.EMPTY, new HashSet<>());
            planCountedLoops();
            planLoopRanges();
            planScalarDeclarations();
            if(!exitLabels.isEmpty()) {
                // Labeled Java exits must not jump over a C++ initialization. The
                // values keep their evaluation sites, but their storage is hoisted.
                for(Block current : blocks)
                    for(Step step : current.steps)
                        if(step.kind == Kind.LET && !step.value.shared) {
                            step.value.shared = true;
                            sharedValues.add(step.value);
                        }
            }
            referenceAliases = referenceAliases();
            analyzeReferenceLiveness();
            if(deferredRoots) {
                for(Block current : blocks)
                    if(!backend.returnsThrough(method.id(), instructions.get(current.start)))
                        exceptionalSteps.addAll(current.steps);
            }
            // Acyclic failure branches cannot resume this method. Keep their
            // registration and new local roots inside the branch itself. Shared
            // exits, switch fallthrough, and initialization dependencies keep the
            // existing method-wide frame until their lexical lifetimes are proven.
            scopedColdRoots =
                    deferredRoots
                            && (boundedFastPath || initializedDependencyEntry
                                    || backend.initializationDependencies(method.id()).isEmpty())
                            && exitLabels.isEmpty()
                            && !method.id().name().equals("<clinit>")
                            && instructions.stream()
                            .noneMatch(
                                    instruction ->
                                            instruction instanceof TableSwitchInsnNode
                                                    || instruction
                                                    instanceof
                                                    LookupSwitchInsnNode);
            if(boundedFastPath && !scopedColdRoots)
                fail("bounded returning warm lowering lost scoped failure publication");
            lazyRoots = analyzeLazyRoots(body);
            scopedRejoiningRoots = !lazyRoots && analyzeRejoiningRoots(body);
            entryOnlyRoots = !lazyRoots && analyzeEntryOnlyRoots();
            if(entryOnlyRoots && !scopedRejoiningRoots) {
                rootedReferences = false;
                for(Local local : locals.values()) local.rootedReferences = false;
                for(Block current : blocks) for(Step step : current.steps)
                    if(step.value != null) step.value.canonical().rootedReferences = false;
                for(Value value : sharedValues) value.rootedReferences = false;
            }
            scopedColdRoots |= scopedRejoiningRoots || lazyRoots;
            if(scopedRejoiningRoots || lazyRoots && !collectingBranches.isEmpty()) {
                // The new arm-entry poll precedes every operation in the arm,
                // including uses that die before an original collecting expression.
                // Conservatively publish all outer holders at that earlier point.
                // Their RootValue storage remains unregistered on the warm path.
                for(Local local : locals.values())
                    if(reference(local.type)) local.rootedReferences = true;
                for(Value value : sharedValues)
                    if(reference(value.type)) value.rootedReferences = true;
            }
            StringBuilder out = new StringBuilder();
            String owner = method.id().owner();
            var declarations = new ArrayList<String>();
            if(backend.isInterface(owner) && (method.bytecode().access & ACC_STATIC) == 0)
                declarations.add("::jnative::Object* self");
            for(Local parameter : parameters)
                declarations.add(
                        type(parameter.type)
                                + " "
                                + (reference(parameter.type)
                                ? parameter.name + "_argument"
                                : parameter.name));
            boolean inlineImplementation = !initializedEntry && backend.inlineImplementation(method.id());
            if(inlineImplementation) out.append("JNATIVE_FORCEINLINE ");
            else if(initializedEntry) out.append(backend.initializedEntryQualifier(method.id()));
            out.append(type(Type.getReturnType(method.id().descriptor())))
                    .append(' ')
                    .append(names.definitionName(owner))
                    .append("::")
                    .append(initializedEntry ? names.initializedMethod(method.id())
                            : inlineImplementation ? names.inlineMethod(method.id()) : names.method(method.id()))
                    .append('(')
                    .append(String.join(", ", declarations))
                    .append(") {\n");
            String source = program.classes().get(owner).sourceFile;
            if(request.stackTraces().javaFrames() && !tailFastPath && !boundedFastPath)
                out.append("    ::jnative::JavaFrame java_frame(")
                        .append(quote(owner.replace('/', '.') + "." + method.id().name()))
                        .append(", ")
                        .append(
                                quote(
                                        request.javaSourceLocations() && source != null
                                                ? source
                                                : "Unknown Source"))
                        .append(");\n");
            PackedFloatCopy packedCopy = backend.packedFloatCopy(method);
            if (packedCopy != null) {
                List<String> arguments = parameters.stream()
                        .map(parameter -> parameter.name + (reference(parameter.type) ? "_argument" : "")).toList();
                out.append("    if (").append(packedCopy.guard(arguments)).append(") return;\n");
            }
            for(String cursor : entryCursors) out.append("    ").append(cursor).append('\n');
            for(String array : loopArrayDeclarations) out.append("    ").append(array).append('\n');
            int rootFramePosition = out.length();
            Writer writer = new Writer(out);
            if(rootedReferences && (method.bytecode().access & ACC_STATIC) == 0)
                writer.root(1, "keep_alive", backend.isInterface(owner) ? "self" : "this");
            for(Local local : locals.values()) {
                if(local.receiver) continue;
                if(reference(local.type)) {
                    String initial = local.parameter ? local.name + "_argument" : "nullptr";
                    if(local.rooted()) writer.root(1, local.name, initial);
                    else writer.line(1, "::jnative::Object* " + local.name + " = " + initial + ";");
                }
                else if(!local.parameter && !scalarDeclarations.containsKey(local))
                    out.append("    ")
                            .append(type(local.type))
                            .append(' ')
                            .append(local.name)
                            .append("{};\n");
            }
            for(Value value : sharedValues) {
                if(value.rooted()) writer.root(1, value.name, "nullptr");
                else writer.line(1, type(value.type) + " " + value.name + "{};");
            }
            String initializationGuard = "";
            if(deferredRoots && !boundedFastPath && !initializedDependencyEntry
                    && !backend.initializationDependencies(method.id()).isEmpty()) {
                List<String> pending =
                        backend.initializationDependencies(method.id()).stream()
                                .sorted()
                                .map(
                                        dependency ->
                                                "!"
                                                        + classReference(dependency)
                                                        + "::initialization_complete.load(std::memory_order_acquire)")
                                .toList();
                initializationGuard =
                        "    if (" + String.join(" || ", pending) + ") gc_roots.activate();\n";
                out.append(initializationGuard);
            }
            // Calls can form unbounded recursion without a loop backedge. Publish
            // receiver/argument roots before polling at method entry as well.
            int entryPollPosition = out.length();
            if(entryOnlyRoots && !scopedRejoiningRoots) {
                // No reference survives a protected call. Publish entry arguments
                // only on the requested-collection path, before entering the collector.
                List<String> entryValues = new ArrayList<>();
                if((method.bytecode().access & ACC_STATIC) == 0)
                    entryValues.add(backend.isInterface(owner) ? "self" : "static_cast<::jnative::Object*>(this)");
                for(Local parameter : parameters)
                    if(reference(parameter.type)) entryValues.add(parameter.name);
                writer.line(1, "auto& entry_heap = ::jnative::managed_heap();");
                writer.line(1, "if (entry_heap.collection_pending()) {");
                if(!entryValues.isEmpty()) {
                    writer.line(2, "::jnative::poll_with_roots(entry_heap, "
                            + String.join(", ", entryValues) + ");");
                }
                else writer.line(2, "entry_heap.poll_if_requested();");
                writer.line(1, "}");
            }
            boolean entryPollPublished = rootedReferences && !boundedNormalReturn
                    && !scopedRejoiningRoots && !lazyRoots;
            Set<String> entryPublishedRoots = Set.copyOf(writer.entryRoots);
            if(entryPollPublished)
                out.append(
                        loops.isEmpty()
                                ? "    ::jnative::safepoint();\n"
                                : "    ::jnative::LoopSafepoint loop_safepoints;\n");
            int entryPollEnd = out.length();
            if((method.bytecode().access & ACC_STATIC) != 0
                    && !backend.emptyInitialization(owner)
                    && !initializedEntry
                    && !boundedFastPath
                    && !method.id().name().equals("<clinit>")) {
                List<Local> initializationRoots =
                        !rootedReferences
                                ? parameters.stream()
                                .filter(parameter -> reference(parameter.type))
                                .toList()
                                : List.of();
                if(deferredRoots || scopedRejoiningRoots || lazyRoots) {
                    writer.line(
                            1,
                            "if (!"
                                    + names.simpleName(owner)
                                    + "::initialization_complete.load(std::memory_order_acquire))"
                                    + " {");
                    writer.activateRoots(2);
                    writer.initializationPublished = true;
                    writer.line(2, names.simpleName(owner) + "::ensure_initialized();");
                    writer.line(1, "}");
                    writer.coldRootsActive = false;
                }
                else if(initializationRoots.isEmpty()) {
                    writer.line(1, names.simpleName(owner) + "::ensure_initialized();");
                }
                else {
                    writer.line(
                            1,
                            "if (!"
                                    + names.simpleName(owner)
                                    + "::initialization_complete.load(std::memory_order_acquire))"
                                    + " {");
                    writer.line(
                            2,
                            "// Retain arguments while first-use initialization can collect or"
                                    + " wait.");
                    writer.line(
                            2,
                            "::jnative::RootFrame<"
                                    + initializationRoots.size()
                                    + "> initialization_roots;");
                    for(int i = 0; i < initializationRoots.size(); ++i)
                        writer.line(
                                2,
                                "initialization_roots.slot("
                                        + i
                                        + ") = "
                                        + initializationRoots.get(i).name
                                        + ";");
                    writer.line(2, names.simpleName(owner) + "::ensure_initialized();");
                    writer.line(1, "}");
                }
            }
            if(synchronizedReferenceReturn()) writer.root(1, "synchronized_return", "nullptr");
            if((method.bytecode().access & ACC_SYNCHRONIZED) != 0)
                out.append("    ::jnative::MonitorGuard synchronized_method(")
                        .append(
                                (method.bytecode().access & ACC_STATIC) == 0
                                        ? "keep_alive.get()"
                                        : "::jnative::class_object(" + quote(owner) + ")")
                        .append(");\n");
            writer.beginParameterArrayViews(1);
            body.write(writer, 1);
            if(!writer.labels.equals(exitLabels.keySet()))
                fail(
                        "a named exit has no unique lexical destination: "
                                + exitLabels.keySet().stream()
                                .filter(b -> !writer.labels.contains(b))
                                .map(b -> b.start + ":" + exitLabels.get(b))
                                .toList());
            writer.verifyExits();
            if(rootSlots != 0 && !scopedColdRoots) {
                // The frame already validates and retains this thread's heap.
                // Reuse it instead of looking up and validating TLS a second time.
                if(entryPollPublished)
                    out.replace(
                            entryPollPosition,
                            entryPollEnd,
                            loops.isEmpty()
                                    ? "    gc_roots.heap().poll_if_requested();\n"
                                    : "    ::jnative::LoopSafepoint"
                                    + " loop_safepoints(gc_roots.heap());\n");
                out.insert(
                        rootFramePosition,
                        "    ::jnative::"
                                + (deferredRoots || lazyRoots ? "DeferredRootFrame" : "RootFrame")
                                + "<"
                                + rootSlots
                                + "> gc_roots;\n");
            }
            else if((deferredRoots || lazyRoots) && !scopedColdRoots) {
                // No reference survives a collection in this method.
                if(!initializationGuard.isEmpty()) {
                    int guard = out.indexOf(initializationGuard);
                    out.delete(guard, guard + initializationGuard.length());
                }
                String activation = "gc_roots.activate();";
                int next;
                while((next = out.indexOf(activation)) >= 0)
                    out.delete(next, next + activation.length());
            }
            out.append("}\n\n");
            MethodEffects.Summary cooperativeWork = scopedRejoiningRoots
                    ? backend.cooperativeWork(method.id(), rejoiningInstructions) : null;
            boolean initializationProtected = initializedEntry || backend.emptyInitialization(owner)
                    || writer.initializationPublished;
            boolean protectsArguments = scopedRejoiningRoots
                    && cooperativeWork != null && cooperativeWork.bounded()
                    && (method.bytecode().access & ACC_STATIC) != 0
                    && Type.getReturnType(method.id().descriptor()).equals(Type.VOID_TYPE)
                    && writer.argumentsPublished && initializationProtected
                    && writer.publishedBranches.containsAll(collectingBranches);
            boolean protectsEntryArguments = entryOnlyRoots || entryPollPublished
                    && parameters.stream().filter(parameter -> reference(parameter.type))
                    .allMatch(parameter -> entryPublishedRoots.contains(parameter.name))
                    && ((method.bytecode().access & ACC_STATIC) != 0
                    || entryPublishedRoots.contains("keep_alive"));
            boolean protectsTerminalArguments = lazyRoots && writer.terminalArgumentsPublished
                    && ((method.bytecode().access & ACC_STATIC) == 0
                    || initializationProtected)
                    && writer.publishedBranches.containsAll(collectingBranches)
                    && writer.publishedLazyLoops.containsAll(lazyLoops)
                    && writer.protectedCopies.containsAll(lazyGuardedCopies);
            boolean boundedWarmEntry = !tailFastPath && !boundedFastPath && !initializedDependencyEntry && boundedNormalReturn
                    // A root-free body already checks initialization in place.
                    // Duplicating it adds guards without avoiding any root work.
                    && rootSlots > 0
                    && !backend.initializationDependencies(method.id()).isEmpty()
                    && !method.id().name().startsWith("<")
                    && method.bytecode().tryCatchBlocks.isEmpty() && monitorEntries.isEmpty()
                    && (method.bytecode().access & ACC_SYNCHRONIZED) == 0
                    && loops.isEmpty() && exitLabels.isEmpty()
                    && instructions.stream().noneMatch(instruction ->
                    instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode);
            boolean terminalWarmEntry = !tailFastPath && !boundedFastPath
                    && backend.delegatesRoots(method.id()) && !delegationInitializers.isEmpty();
            if(terminalWarmEntry || boundedWarmEntry) {
                Result fast = new ReadableMethodEmitter(backend, program, names, request, method,
                        splitExceptionRegions, initializedEntry, terminalWarmEntry, boundedWarmEntry).emit();
                if(fast.source() == null)
                    return new Result(out.toString(), null, cooperativeWork, protectsArguments,
                            protectsEntryArguments, protectsTerminalArguments, true, false);
                // Whole-method returning work and terminal-prefix work remain distinct proofs.
                Set<String> initialized = new TreeSet<>(boundedWarmEntry
                        ? backend.initializationDependencies(method.id()) : delegationInitializers);
                // Ordinary static entry can initialize its own class before reaching the prefix.
                if(!initializedEntry && !backend.emptyInitialization(owner)
                        && (method.bytecode().access & ACC_STATIC) != 0)
                    initialized.add(owner);
                String guard = String.join(" && ", initialized.stream().map(dependency ->
                        classReference(dependency)
                                + "::initialization_complete.load(std::memory_order_acquire)").toList());
                String fastBody = fast.source().substring(fast.source().indexOf(" {\n") + 3,
                        fast.source().lastIndexOf("\n}"));
                out.insert(rootFramePosition, "    if (" + guard + ") {\n"
                        + fastBody.indent(4) + "    }\n");
                protectsEntryArguments = false;
            }
            return new Result(out.toString(), null, cooperativeWork, protectsArguments,
                    protectsEntryArguments, protectsTerminalArguments,
                    lazyRoots || scopedRejoiningRoots || scopedColdRoots,
                    boundedWarmEntry && instructions.size() <= 32);
        } catch(Unstructured exception) {
            if(!splitExceptionRegions
                    && !method.bytecode().tryCatchBlocks.isEmpty()
                    && method.nativeSymbol() == null)
                return new ReadableMethodEmitter(backend, program, names, request, method, true, initializedEntry)
                        .emit();
            return new Result(null, exception.getMessage());
        }
    }

    private boolean synchronizedReferenceReturn() {
        return (method.bytecode().access & ACC_SYNCHRONIZED) != 0
                && reference(Type.getReturnType(method.id().descriptor()));
    }

    /** Complete published loop regions plus bounded, noncollecting unpublished paths. */
    private boolean analyzeLazyRoots(Node body) {
        if(!rootedReferences || deferredRoots || tailFastPath || boundedFastPath
                || !method.bytecode().tryCatchBlocks.isEmpty() || !monitorEntries.isEmpty()
                || (method.bytecode().access & ACC_SYNCHRONIZED) != 0
                || !exitLabels.isEmpty() || method.id().name().startsWith("<")
                || instructions.stream().anyMatch(instruction ->
                instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode))
            return false;
        List<Set<AbstractInsnNode>> publishedLoops = new ArrayList<>();
        if(!validateLazyStructure(body, false, publishedLoops)
                || !proveLazyCoverage(body, publishedLoops, true)
                && !proveLazyCoverage(body, publishedLoops, false)) {
            lazyLoops.clear();
            collectingBranches.clear();
            return false;
        }
        return true;
    }

    private boolean proveLazyCoverage(Node body, List<Set<AbstractInsnNode>> publishedLoops,
                                       boolean narrow) {
        collectingBranches.clear();
        Set<MethodInsnNode> guardedCopies = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Block> scopedBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
        if(!findLazyCoverage(body, scopedBlocks, guardedCopies, narrow)
                || lazyLoops.isEmpty() && guardedCopies.isEmpty()) return false;
        Set<AbstractInsnNode> scoped = Collections.newSetFromMap(new IdentityHashMap<>());
        for(Block current : scopedBlocks)
            scoped.addAll(instructions.subList(current.start, current.end));
        if(!backend.boundedOutsideLazyRegions(method.id(), scoped, guardedCopies, publishedLoops))
            return false;
        lazyGuardedCopies = Set.copyOf(guardedCopies);
        return true;
    }

    private boolean validateLazyStructure(Node node, boolean insideLoop,
                                          List<Set<AbstractInsnNode>> publishedLoops) {
        if(node == null) return true;
        if(node instanceof Sequence sequence) {
            for(Node child : sequence.nodes)
                if(!validateLazyStructure(child, insideLoop, publishedLoops)) return false;
            return true;
        }
        if(node instanceof IfNode branch)
            return !branch.block.condition.expression.collects()
                    && validateLazyStructure(branch.yes, insideLoop, publishedLoops)
                    && validateLazyStructure(branch.no, insideLoop, publishedLoops);
        if(node instanceof LoopNode nodeLoop) {
            Loop loop = nodeLoop.loop;
            Block header = loop.header;
            if(insideLoop || !nodeLoop.testAtHead || loop.exit == null
                    || header.condition.expression.collects() || !header.transfers.isEmpty()
                    || header.steps.stream().anyMatch(step -> step.kind != Kind.CONDITION)
                    || header.endKind != End.IF
                    || header.yes != loop.exit && header.no != loop.exit) return false;
            // No body exit, early return, secondary entry, or hidden nested cycle.
            for(Block member : loop.members) {
                if(member.endKind == End.RETURN) return false;
                for(Block next : member.successors())
                    if(!loop.members.contains(next) && (member != header || next != loop.exit))
                        return false;
                for(Block outside : blocks)
                    if(!loop.members.contains(outside) && outside.successors().contains(member)
                            && member != header) return false;
                if(member != header && loops.containsKey(member)) return false;
            }
            Set<AbstractInsnNode> complete = Collections.newSetFromMap(new IdentityHashMap<>());
            for(Block member : loop.members)
                complete.addAll(instructions.subList(member.start, member.end));
            publishedLoops.add(complete);
            lazyLoops.add(loop);
            return validateLazyStructure(nodeLoop.body, true, publishedLoops);
        }
        if(node instanceof TextNode text)
            return text.text.isEmpty() || insideLoop && text.text.equals("continue;");
        return node instanceof StatementsNode || node instanceof TransferNode || node instanceof ExitLabelNode;
    }

    private boolean findLazyCoverage(Node node, Set<Block> scopedBlocks,
                                     Set<MethodInsnNode> guardedCopies, boolean narrow) {
        if(node == null) return true;
        if(node instanceof Sequence sequence) {
            for(Node child : sequence.nodes)
                if(!findLazyCoverage(child, scopedBlocks, guardedCopies, narrow)) return false;
        }
        else if(node instanceof IfNode branch) {
            for(Node arm : Arrays.asList(branch.yes, branch.no)) {
                if(arm == null) continue;
                if(narrow) {
                    // Coverage is transactional: a later unconditional collection
                    // must not leave nested markers behind when its whole arm wins.
                    List<Node> branches = new ArrayList<>(collectingBranches);
                    Set<Block> scoped = new HashSet<>(scopedBlocks);
                    Set<MethodInsnNode> guarded = new HashSet<>(guardedCopies);
                    if(findLazyCoverage(arm, scopedBlocks, guardedCopies, true)) continue;
                    collectingBranches.clear();
                    collectingBranches.addAll(branches);
                    scopedBlocks.clear();
                    scopedBlocks.addAll(scoped);
                    guardedCopies.clear();
                    guardedCopies.addAll(guarded);
                }
                if(containsCollection(arm)) {
                    collectingBranches.add(arm);
                    collectLazyBlocks(arm, scopedBlocks);
                }
                else if(!findLazyCoverage(arm, scopedBlocks, guardedCopies, narrow)) return false;
            }
        }
        else if(node instanceof LoopNode nodeLoop) {
            for(Block member : nodeLoop.loop.members)
                if(member != nodeLoop.loop.header) scopedBlocks.add(member);
        }
        else if(node instanceof StatementsNode statements) {
            for(Step step : statements.steps) {
                if(!step.expression.collects()) continue;
                if(step.expression.guardedCopy == null
                        || step.expression.values.stream().anyMatch(value ->
                        value.inline && value.expression.collects())) return false;
                guardedCopies.add(step.expression.generatedCall);
            }
        }
        return true;
    }

    private void collectLazyBlocks(Node node, Set<Block> result) {
        if(node instanceof LoopNode nodeLoop) result.addAll(nodeLoop.loop.members);
        else if(node instanceof Sequence sequence)
            for(Node child : sequence.nodes) collectLazyBlocks(child, result);
        else if(node instanceof IfNode branch) {
            result.add(branch.block);
            collectLazyBlocks(branch.yes, result);
            collectLazyBlocks(branch.no, result);
        }
        else collectRegionBlocks(node, result);
    }

    /**
     * Publish at the entrance of whole collecting if arms. Their common continuation may
     * use the references after the address frame leaves scope: the proof excludes any
     * collection, initialization, wait or poll there, and bounds its transitive work.
     * Each published arm polls before its body, so recursive collecting calls cannot
     * indefinitely postpone cooperation by repeatedly taking an unpolled method entry.
     */
    private boolean analyzeRejoiningRoots(Node body) {
        if(!rootedReferences || deferredRoots || !loops.isEmpty()
                || !method.bytecode().tryCatchBlocks.isEmpty() || !monitorEntries.isEmpty()
                || (method.bytecode().access & ACC_SYNCHRONIZED) != 0
                || !exitLabels.isEmpty() || method.id().name().startsWith("<")
                || instructions.stream().anyMatch(instruction ->
                instruction instanceof TableSwitchInsnNode
                        || instruction instanceof LookupSwitchInsnNode)) return false;
        Set<Block> scopedBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
        if(!findCollectingBranches(body, scopedBlocks) || collectingBranches.isEmpty()) {
            collectingBranches.clear();
            return false;
        }
        Set<AbstractInsnNode> scoped = Collections.newSetFromMap(new IdentityHashMap<>());
        for(Block current : scopedBlocks)
            scoped.addAll(instructions.subList(current.start, current.end));
        if(!backend.boundedOutsideRegions(method.id(), scoped)) {
            collectingBranches.clear();
            return false;
        }
        rejoiningInstructions = scoped;
        return true;
    }

    private boolean findCollectingBranches(Node node, Set<Block> scopedBlocks) {
        if(node == null) return true;
        if(node instanceof Sequence sequence) {
            for(Node child : sequence.nodes)
                if(!findCollectingBranches(child, scopedBlocks)) return false;
            return true;
        }
        if(node instanceof IfNode branch) {
            if(branch.block.condition.expression.collects()) return false;
            for(Node arm : Arrays.asList(branch.yes, branch.no)) {
                if(arm == null) continue;
                // First cover only nested collecting arms. A guard around a
                // rare allocation must not publish roots on its common path.
                // Roll back partial coverage if an unconditional collection in
                // the remainder requires publishing the complete outer arm.
                List<Node> previousBranches = new ArrayList<>(collectingBranches);
                Set<Block> previousBlocks = new HashSet<>(scopedBlocks);
                if(findCollectingBranches(arm, scopedBlocks)) continue;
                collectingBranches.clear();
                collectingBranches.addAll(previousBranches);
                scopedBlocks.clear();
                scopedBlocks.addAll(previousBlocks);
                if(containsCollection(arm)) {
                    collectingBranches.add(arm);
                    collectRegionBlocks(arm, scopedBlocks);
                }
                else return false;
            }
            return true;
        }
        if(node instanceof StatementsNode statements)
            return statements.steps.stream().noneMatch(step -> step.expression.collects());
        return node instanceof TransferNode || node instanceof ExitLabelNode;
    }

    private boolean containsCollection(Node node) {
        if(node instanceof Sequence sequence)
            return sequence.nodes.stream().anyMatch(this::containsCollection);
        if(node instanceof StatementsNode statements)
            return statements.steps.stream().anyMatch(step -> step.expression.collects());
        if(node instanceof IfNode branch)
            return branch.block.condition.expression.collects()
                    || containsCollection(branch.yes)
                    || containsCollection(branch.no);
        return false;
    }

    private void collectRegionBlocks(Node node, Set<Block> result) {
        if(node instanceof Sequence sequence)
            for(Node child : sequence.nodes) collectRegionBlocks(child, result);
        else if(node instanceof StatementsNode statements) {
            for(Block current : blocks)
                if(current.steps == statements.steps) result.add(current);
        }
        else if(node instanceof IfNode branch) {
            result.add(branch.block);
            collectRegionBlocks(branch.yes, result);
            collectRegionBlocks(branch.no, result);
        }
    }

    private void addReferenceUses(Expr expression, Set<Object> live, Map<String, Local> byName) {
        Map<Value, Integer> values = new IdentityHashMap<>();
        expression.uses(values);
        for(Value value : values.keySet()) if(reference(value.type)) live.add(value.canonical());
        for(String name : expression.reads()) {
            Local local = byName.get(name);
            if(local != null && reference(local.type)) live.add(local);
        }
    }

    /** Follow reference identity through stores, local reads and casts, never through containers. */
    private Map<Object, Set<Object>> referenceAliases() {
        Map<Object, Set<Object>> aliases = new IdentityHashMap<>();
        for(Block current : blocks) for(Step step : current.steps) {
            Object target = step.kind == Kind.STORE && reference(step.local.type) ? step.local
                    : step.kind == Kind.LET && reference(step.value.type) ? step.value.canonical() : null;
            if(target == null) continue;
            Set<Object> sources = new HashSet<>();
            identitySources(step.expression, sources);
            for(Object source : sources) {
                aliases.computeIfAbsent(target, ignored -> new HashSet<>()).add(source);
                aliases.computeIfAbsent(source, ignored -> new HashSet<>()).add(target);
            }
        }
        return aliases;
    }

    private void identitySources(Expr expression, Set<Object> sources) {
        if(expression.directLocal != null) {
            sources.add(expression.directLocal);
        } else if(expression.passThrough || expression.identityReference) {
            for(Value source : expression.values) {
                Value value = source.canonical();
                if(!reference(value.type)) continue;
                if(value.inline) identitySources(value.expression, sources);
                else sources.add(value);
            }
        }
    }

    private boolean liveAlias(Value value, Set<Object> liveAfter) {
        Set<Object> seen = new HashSet<>();
        ArrayDeque<Object> pending = new ArrayDeque<>();
        pending.add(value.canonical());
        while(!pending.isEmpty()) {
            Object next = pending.removeFirst();
            if(!seen.add(next)) continue;
            if(liveAfter.contains(next)) return true;
            pending.addAll(referenceAliases.getOrDefault(next, Set.of()));
        }
        return false;
    }

    private Set<Value> handoffOperands(Block current, Step step, Set<Object> liveAfter, Map<String, Local> byName) {
        if(!method.bytecode().tryCatchBlocks.isEmpty() || !monitorEntries.isEmpty()
                || (method.bytecode().access & ACC_SYNCHRONIZED) != 0)
            return Set.of();
        List<Expr> calls = new ArrayList<>(1);
        if(protectedCalls(step.expression, byName, backend::protectsCallArguments, calls) != 1)
            return Set.of();
        Expr expression = calls.getFirst();
        Set<Value> result = Collections.newSetFromMap(new IdentityHashMap<>());
        for(Value operand : expression.values) {
            Value value = operand.canonical();
            if(!reference(value.type) || value.inline || value.shared || liveAlias(value, liveAfter)) continue;
            for(Step definition : current.steps) {
                if(definition == step) break;
                if(definition.kind == Kind.LET && definition.value.canonical() == value) {
                    result.add(value);
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Root references live through a collecting expression or a loop poll, including handlers.
     */
    private void analyzeReferenceLiveness() {
        if(!rootedReferences
                || !monitorEntries.isEmpty()
                || (method.bytecode().access & ACC_SYNCHRONIZED) != 0) return;
        Map<String, Local> byName = new HashMap<>();
        for(Local local : locals.values()) byName.put(local.name, local);
        Map<Block, Set<Object>> incoming = new IdentityHashMap<>();
        for(Block current : blocks) incoming.put(current, new HashSet<>());
        Set<Object> required = new HashSet<>();
        boolean changed;
        do {
            changed = false;
            // A conservative exceptional join is deliberately shared by protected
            // blocks. It includes the old value of a local whose assignment throws.
            Set<Object> exceptional = new HashSet<>();
            for(Block handler : handlerEntries) exceptional.addAll(incoming.get(handler));
            // A successful-path leaf can allocate its exception before unwinding.
            // Handler-visible references must survive that failure even when the
            // ordinary call expression is classified as noncollecting.
            required.addAll(exceptional);
            for(int blockIndex = blocks.size() - 1; blockIndex >= 0; --blockIndex) {
                Block current = blocks.get(blockIndex);
                Set<Object> live = new HashSet<>();
                for(Block next : current.successors()) live.addAll(incoming.get(next));
                // LoopNode polls at the loop header (after a simple head test,
                // before a complex head/body). Other blocks do not introduce a
                // poll just because the method contains a loop. Keep both sides
                // of the actual header conservative for either emitted spelling.
                if(loops.containsKey(current)) required.addAll(live);
                for(int i = current.steps.size() - 1; i >= 0; --i) {
                    Step step = current.steps.get(i);
                    Set<Object> liveAfter = new HashSet<>(live);
                    if(step.kind == Kind.STORE) live.remove(step.local);
                    if(step.kind == Kind.LET || step.kind == Kind.EDGE) live.remove(step.value.canonical());
                    live.addAll(exceptional);
                    addReferenceUses(step.expression, live, byName);
                    if(step.expression.collects()) {
                        Set<Object> boundary = new HashSet<>(live);
                        boundary.removeAll(handoffOperands(current, step, liveAfter, byName));
                        required.addAll(boundary);
                    }
                }
                if(loops.containsKey(current)) required.addAll(live);
                if(!incoming.get(current).equals(live)) {
                    incoming.put(current, live);
                    changed = true;
                }
            }
        } while(changed);
        for(Local local : locals.values())
            if(!local.receiver && !local.parameter)
                local.rootedReferences = required.contains(local);
        for(Block current : blocks)
            for(Step step : current.steps)
                if(step.value != null && reference(step.value.type)) {
                    // String and class literals are already rooted by the runtime
                    // interner. Keep merged and mutable slots conservative.
                    boolean interned = step.kind == Kind.LET && !step.value.shared && step.expression.internedLiteral;
                    step.value.rootedReferences = !interned && required.contains(step.value.canonical());
                }
        for(Value value : sharedValues) value.rootedReferences = required.contains(value.canonical());
    }

    /**
     * Acyclic wrappers whose references die at protected calls need roots only
     * for their own entry poll. Scalar work after the call does not extend a Java
     * reference's lifetime. Nested argument evaluation and exception resumption
     * remain conservative. The poll itself is retained, including recursive calls.
     */
    private boolean analyzeEntryOnlyRoots() {
        if(!rootedReferences || boundedNormalReturn || !loops.isEmpty()
                || instructions.size() > 512 || method.id().name().startsWith("<")
                || !method.bytecode().tryCatchBlocks.isEmpty() || !monitorEntries.isEmpty()
                || (method.bytecode().access & ACC_SYNCHRONIZED) != 0) return false;
        Map<String, Local> byName = new HashMap<>();
        for(Local local : locals.values()) byName.put(local.name, local);
        Map<Block, Set<Object>> incoming = new IdentityHashMap<>();
        for(Block current : blocks) incoming.put(current, new HashSet<>());
        boolean changed, found = false;
        do {
            changed = false;
            for(int index = blocks.size() - 1; index >= 0; --index) {
                Block current = blocks.get(index);
                Set<Object> live = new HashSet<>();
                for(Block next : current.successors()) live.addAll(incoming.get(next));
                for(int i = current.steps.size() - 1; i >= 0; --i) {
                    Step step = current.steps.get(i);
                    if(step.kind == Kind.STORE) live.remove(step.local);
                    if(step.kind == Kind.LET || step.kind == Kind.EDGE) live.remove(step.value.canonical());
                    if(step.expression.collects()) {
                        if(!live.isEmpty() || protectedCalls(step.expression, byName) != 1) return false;
                        found = true;
                    }
                    addReferenceUses(step.expression, live, byName);
                }
                if(!incoming.get(current).equals(live)) {
                    incoming.put(current, live);
                    changed = true;
                }
            }
        } while(changed);
        return found;
    }

    /** Returns -1 for an unprotected boundary or nested collecting argument. */
    private int protectedCalls(Expr expression, Map<String, Local> byName) {
        return protectedCalls(expression, byName, backend::protectsLastUseEntryCall, null);
    }

    private int protectedCalls(Expr expression, Map<String, Local> byName,
                               Predicate<MethodInsnNode> protects, List<Expr> calls) {
        int count = 0;
        if(expression.javaEffects.has(JavaEffects.Kind.SAFEPOINT)) {
            if(expression.generatedCall == null
                    || !protects.test(expression.generatedCall)
                    || expression.values.stream().anyMatch(value -> value.inline && value.expression.collects()))
                return -1;
            if(calls != null) calls.add(expression);
            return 1;
        }
        // A sibling operand may be evaluated after the collecting dispatch in
        // the same C++ expression. Only scalar siblings may remain unprotected.
        if(expression.directLocal != null && reference(expression.directLocal.type)) return -1;
        for(String name : expression.locals) {
            Local local = byName.get(name);
            if(local != null && reference(local.type)) return -1;
        }
        for(Value operand : expression.values) {
            Value value = operand.canonical();
            if(!value.inline) {
                if(reference(value.type)) return -1;
                continue;
            }
            int nested = protectedCalls(value.expression, byName, protects, calls);
            if(nested < 0) return -1;
            count += nested;
        }
        return count;
    }

    private void prepare() {
        int line = -1;
        for(AbstractInsnNode instruction : method.bytecode().instructions) {
            positions.put(instruction, instructions.size());
            if(instruction instanceof LineNumberNode location) line = location.line;
            if(instruction.getOpcode() >= 0) {
                lines.put(instructions.size(), line);
                instructions.add(instruction);
            }
        }
        if(instructions.isEmpty()) fail("method has no instructions");
        prepareMonitors();
        var starts = new TreeSet<Integer>(Set.of(0));
        for(MonitorRegion monitor : monitorEntries.values()) {
            starts.add(monitor.enter);
            starts.add(monitor.enter + 1);
            starts.add(monitor.end);
        }
        for(int i = 0; i < instructions.size(); ++i) {
            AbstractInsnNode instruction = instructions.get(i);
            if(instruction instanceof JumpInsnNode jump) starts.add(positions.get(jump.label));
            if(instruction instanceof TableSwitchInsnNode selection) {
                starts.add(positions.get(selection.dflt));
                for(LabelNode label : selection.labels) starts.add(positions.get(label));
            }
            if(instruction instanceof LookupSwitchInsnNode selection) {
                starts.add(positions.get(selection.dflt));
                for(LabelNode label : selection.labels) starts.add(positions.get(label));
            }
            int opcode = instruction.getOpcode();
            if((instruction instanceof JumpInsnNode
                    || opcode == TABLESWITCH
                    || opcode == LOOKUPSWITCH
                    || opcode == ATHROW
                    || opcode >= IRETURN && opcode <= RETURN)
                    && i + 1 < instructions.size()) starts.add(i + 1);
        }
        for(TryCatchBlockNode handler : exceptionTable) {
            starts.add(positions.get(handler.start));
            starts.add(positions.get(handler.end));
            starts.add(positions.get(handler.handler));
        }
        if(!request.stackTraces().javaFrames() && method.bytecode().tryCatchBlocks.isEmpty())
            LocalEntryIteration.plan(program, method, backend, names, instructions, positions, starts, usedNames,
                    entryCursors, entryOperations);
        var points = new ArrayList<>(starts);
        for(int i = 0; i < points.size(); ++i) {
            int start = points.get(i);
            if(start == instructions.size()) continue; // Exclusive end of a protected interval.
            if(monitorHandlers.get(start)) continue;
            var frame =
                    method.frames()[
                            method.bytecode().instructions.indexOf(instructions.get(start))];
            if(frame == null) continue;
            Block current =
                    new Block(
                            start,
                            i + 1 == points.size() ? instructions.size() : points.get(i + 1));
            for(int n = 0; n < frame.getStackSize(); ++n) {
                Type type = frame.getStack(n).getType();
                if(type == null) fail("control-flow join has an untyped value");
                current.inputs.add(new Value(type, "", null, rootedReferences));
            }
            blocks.add(current);
            blockAt.put(start, current);
        }
        prepareProtections();
        int slot = 0;
        if((method.bytecode().access & ACC_STATIC) == 0)
            local(slot++, OBJECT, true, false, "self");
        Type[] arguments = Type.getArgumentTypes(method.id().descriptor());
        for(int i = 0; i < arguments.length; ++i) {
            Local parameter = local(slot, arguments[i], false, true, "arg" + i);
            parameters.add(parameter);
            slot += arguments[i].getSize();
        }
    }

    private record MonitorRegion(int enter, int handler, int end, int slot, String name) {
        boolean contains(Block block) {
            return block.start >= enter && block.start < handler;
        }
    }

    /**
     * Recognize javac's monitor cleanup handlers before constructing exception regions.
     */
    private void prepareMonitors() {
        exceptionTable.addAll(method.bytecode().tryCatchBlocks);
        for(int i = 0; i < instructions.size(); ++i) {
            if(instructions.get(i).getOpcode() != MONITORENTER) continue;
            if(i < 2
                    || !(instructions.get(i - 1) instanceof VarInsnNode store)
                    || store.getOpcode() != ASTORE
                    || instructions.get(i - 2).getOpcode() != DUP)
                throw new Unstructured("monitor acquisition has no lexical lock variable");
            int enter = i;
            TryCatchBlockNode cleanup =
                    exceptionTable.stream()
                            .filter(h -> h.type == null && positions.get(h.start) == enter + 1)
                            .filter(h -> monitorCleanup(positions.get(h.handler), store.var))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new Unstructured(
                                                    "monitor has no structured cleanup handler"));
            int handler = positions.get(cleanup.handler);
            if(handler + 4 >= instructions.size()
                    || !(instructions.get(handler) instanceof VarInsnNode caught)
                    || caught.getOpcode() != ASTORE
                    || !(instructions.get(handler + 1) instanceof VarInsnNode lock)
                    || lock.getOpcode() != ALOAD
                    || lock.var != store.var
                    || instructions.get(handler + 2).getOpcode() != MONITOREXIT
                    || !(instructions.get(handler + 3) instanceof VarInsnNode rethrow)
                    || rethrow.getOpcode() != ALOAD
                    || rethrow.var != caught.var
                    || instructions.get(handler + 4).getOpcode() != ATHROW)
                fail("monitor cleanup is not a lexical unlock and rethrow");
            MonitorRegion monitor =
                    new MonitorRegion(
                            i,
                            handler,
                            handler + 5,
                            store.var,
                            CppNames.unique("synchronized_block", usedNames));
            monitorEntries.put(i, monitor);
            for(int n = i + 1; n < handler; ++n) {
                AbstractInsnNode instruction = instructions.get(n);
                if(instruction instanceof VarInsnNode write
                        && write.getOpcode() == ASTORE
                        && write.var == store.var)
                    fail("monitor lock variable is reassigned inside its scope");
                if(instruction.getOpcode() == MONITOREXIT
                        && instructions.get(n - 1) instanceof VarInsnNode read
                        && read.getOpcode() == ALOAD
                        && read.var == store.var) monitorExits.put(n, monitor);
            }
            for(TryCatchBlockNode entry : exceptionTable)
                if(entry.handler == cleanup.handler && entry.type != null)
                    fail("monitor cleanup handler has an explicit catch type");
            exceptionTable.removeIf(entry -> entry.handler == cleanup.handler);
            monitorHandlers.set(handler, handler + 5);
        }
    }

    private boolean monitorCleanup(int handler, int slot) {
        return handler + 4 < instructions.size()
                && instructions.get(handler) instanceof VarInsnNode caught
                && caught.getOpcode() == ASTORE
                && instructions.get(handler + 1) instanceof VarInsnNode lock
                && lock.getOpcode() == ALOAD
                && lock.var == slot
                && instructions.get(handler + 2).getOpcode() == MONITOREXIT
                && instructions.get(handler + 3) instanceof VarInsnNode rethrow
                && rethrow.getOpcode() == ALOAD
                && rethrow.var == caught.var
                && instructions.get(handler + 4).getOpcode() == ATHROW;
    }

    private Local local(int slot, Type type, boolean receiver, boolean parameter, String fallback) {
        String key = slot + ":" + CppEmitter.type(type);
        return locals.computeIfAbsent(
                key,
                ignored -> {
                    String name = fallback;
                    if(!receiver && method.bytecode().localVariables != null)
                        for(LocalVariableNode variable : method.bytecode().localVariables)
                            if(variable.index == slot
                                    && CppEmitter.type(Type.getType(variable.desc))
                                    .equals(CppEmitter.type(type))) {
                                name = CppNames.identifier(variable.name);
                                break;
                            }
                    name = CppNames.unique(name, usedNames);
                    if(parameter && reference(type)) usedNames.add(name + "_argument");
                    return new Local(name, type, receiver, parameter, rootedReferences);
                });
    }

    private Local local(VarInsnNode instruction) {
        Type type =
                switch(instruction.getOpcode()) {
                    case ILOAD, ISTORE -> Type.INT_TYPE;
                    case LLOAD, LSTORE -> Type.LONG_TYPE;
                    case FLOAD, FSTORE -> Type.FLOAT_TYPE;
                    case DLOAD, DSTORE -> Type.DOUBLE_TYPE;
                    default -> OBJECT;
                };
        return local(instruction.var, type, false, false, "local" + instruction.var);
    }

    private record ScalarArray(List<Local> elements) {
    }

    private void planScalarArrays() {
        // No stack joins or repeated allocation sites. Confinement proves that
        // every remaining alias is a local copy and the object cannot be observed.
        if (blocks.size() != 1 || !exceptionTable.isEmpty() || !monitorEntries.isEmpty()) return;
        Map<AbstractInsnNode, List<AbstractInsnNode>> uses = new IdentityHashMap<>();
        confinedFacts.origins().forEach((use, allocation) -> {
            if (use != allocation) uses.computeIfAbsent(allocation, ignored -> new ArrayList<>()).add(use);
        });
        for (AbstractInsnNode instruction : instructions) {
            List<AbstractInsnNode> aliases = uses.get(instruction);
            if (aliases == null || confinedFacts.borrowed().contains(instruction)) continue;
            Type element = switch (((IntInsnNode)instruction).operand) {
                case T_INT -> Type.INT_TYPE;
                case T_LONG -> Type.LONG_TYPE;
                case T_FLOAT -> Type.FLOAT_TYPE;
                case T_DOUBLE -> Type.DOUBLE_TYPE;
                default -> null;
            };
            if (element == null) continue;
            Integer length = confinedFacts.range(instruction).exact();
            if (length == null || length < 0 || length > 8) continue;
            boolean supported = true;
            for (AbstractInsnNode alias : aliases) {
                int opcode = alias.getOpcode();
                if (opcode == ALOAD || opcode == ASTORE || opcode == ARRAYLENGTH || opcode >= DUP && opcode <= SWAP)
                    continue;
                if (opcode != element.getOpcode(IALOAD) && opcode != element.getOpcode(IASTORE)
                        || !confinedFacts.range(alias).insideArray(length)
                        || confinedFacts.range(alias).exact() == null) {
                    supported = false;
                    break;
                }
            }
            if (!supported) continue;
            var elements = new ArrayList<Local>();
            for (int index = 0; index < length; ++index) {
                String name = CppNames.unique("array_slot" + index, usedNames);
                Local slot = new Local(name, element, false, false, false);
                locals.put(name, slot);
                elements.add(slot);
            }
            ScalarArray array = new ScalarArray(List.copyOf(elements));
            scalarArrays.put(instruction, array);
            for (AbstractInsnNode alias : aliases) scalarArrays.put(alias, array);
        }
    }

    private static Value virtualArray(ScalarArray array) {
        Value value = new Value(OBJECT, "", expr(List.of(), ignored -> {
            throw new Unstructured("scalar array used as a reference");
        }, JavaEffects.PURE), false);
        value.scalarArray = array;
        value.inline = true;
        return value;
    }

    private void lower(Block current) {
        block = current;
        fieldReads.clear();
        arrayReads.clear();
        localReadIdentities.clear();
        checkedReceiverReads.clear();
        // Facts hold only on straight-line paths. A store replaces the
        // previous fact and a merge starts with no assumptions about locals.
        nonNullLocals.clear();
        stack.clear();
        stack.addAll(current.inputs);
        for(int i = current.start; i < current.end; ++i) {
            AbstractInsnNode instruction = instructions.get(i);
            sourceLine = lines.get(i);
            int opcode = instruction.getOpcode();
            ScalarArray scalar = scalarArrays.get(instruction);
            if(instruction instanceof MethodInsnNode call) {
                // The argument is already on the operand stack. An immediate
                // unbox of a fresh, pure wrapper leaves that same value there.
                if(i + 1 < current.end && instructions.get(i + 1) instanceof MethodInsnNode read
                        && ScalarBox.forwards(program, backend, call, read)) {
                    ++i;
                    continue;
                }
                HeapEffects.Summary memory = backend.heapEffects(method.id(), call, knownInitializers);
                if(memory.barrier()) {
                    fieldReads.clear();
                    arrayReads.clear();
                } else {
                    // Different declarations cannot alias. Receivers of the same
                    // declaration stay conservative, including inherited fields.
                    fieldReads.keySet().removeIf(read -> memory.writes().contains(
                            new FieldId(read.owner, read.name, read.descriptor)));
                    if(memory.arraysWritten()) arrayReads.clear();
                }
            } else if(instruction instanceof InvokeDynamicInsnNode
                    || opcode == NEW
                    || opcode == PUTSTATIC
                    || opcode == PUTFIELD
                    || opcode == ASTORE
                    || opcode == MONITORENTER
                    || opcode == MONITOREXIT) {
                fieldReads.clear();
                arrayReads.clear();
            }
            if((opcode >= ISTORE && opcode <= ASTORE)
                    || opcode == IINC) arrayReads.clear();
            // Recognize the ordinary throw-new idiom without exposing allocation plumbing.
            // Only built-in exceptions with a literal UTF-8-compatible message qualify.
            if(opcode == NEW
                    && i + 4 < current.end
                    && instruction instanceof TypeInsnNode allocation
                    && RuntimeLibrary.throwable(allocation.desc)
                    && program.platform(allocation.desc)
                    && instructions.get(i + 1).getOpcode() == DUP
                    && instructions.get(i + 2) instanceof LdcInsnNode literal
                    && literal.cst instanceof String text
                    && text.indexOf('\0') < 0
                    && text.chars().noneMatch(c -> Character.isSurrogate((char)c))
                    && instructions.get(i + 3) instanceof MethodInsnNode constructor
                    && constructor.owner.equals(allocation.desc)
                    && constructor.name.equals("<init>")
                    && constructor.desc.equals("(Ljava/lang/String;)V")
                    && instructions.get(i + 4).getOpcode() == ATHROW) {
                effect(
                        Expr.text(
                                "::jnative::raise("
                                        + quote(allocation.desc)
                                        + ", "
                                        + quote(text)
                                        + ")",
                                JavaEffects.RUNTIME_CHECK));
                current.endKind = End.RETURN;
                i += 4;
                continue;
            }
            if(opcode == NOP) continue;
            if(opcode == ACONST_NULL) {
                constant(OBJECT, "nullptr");
                continue;
            }
            if(opcode >= ICONST_M1 && opcode <= ICONST_5) {
                constant(Type.INT_TYPE, Integer.toString(opcode - ICONST_0));
                continue;
            }
            if(opcode >= LCONST_0 && opcode <= LCONST_1) {
                constant(Type.LONG_TYPE, longInteger(opcode - LCONST_0));
                continue;
            }
            if(opcode >= FCONST_0 && opcode <= FCONST_2) {
                constant(Type.FLOAT_TYPE, (opcode - FCONST_0) + ".0f");
                continue;
            }
            if(opcode >= DCONST_0 && opcode <= DCONST_1) {
                constant(Type.DOUBLE_TYPE, (opcode - DCONST_0) + ".0");
                continue;
            }
            if(instruction instanceof IntInsnNode value
                    && (opcode == BIPUSH || opcode == SIPUSH)) {
                constant(Type.INT_TYPE, Integer.toString(value.operand));
                continue;
            }
            if(instruction instanceof LdcInsnNode constant) {
                constant(constant.cst);
                continue;
            }
            if(instruction instanceof VarInsnNode variable) {
                if (scalar != null) {
                    if (opcode == ALOAD) stack.add(virtualArray(scalar));
                    else if (opcode != ASTORE || pop().scalarArray != scalar) fail("invalid scalar array alias");
                    continue;
                }
                Local local = local(variable);
                if(opcode >= ILOAD && opcode <= ALOAD) {
                    Value value =
                            value(
                                    opcode == ALOAD ? arrayTypes.getOrDefault(instruction, OBJECT) : local.type,
                                    local.name + "_value",
                                    new Expr(
                                            List.of(),
                                            ignored -> local.read(),
                                            JavaEffects.PURE,
                                            Set.of(local.name)));
                    value.receiver = local.receiver;
                    value.nonNull = local.receiver || (opcode == ALOAD && nonNullLocals.contains(local));
                    value.expression.directLocal = local;
                    value.expression.readIdentity =
                            localReadIdentities.computeIfAbsent(local, ignored -> new Object());
                    value.expression.confinedArray = confinedArrays.contains(instruction);
                    value.expression.ordinaryArray = ordinaryArrays.contains(instruction);
                    stack.add(value);
                }
                else if(opcode >= ISTORE && opcode <= ASTORE) {
                    if(local.receiver) fail("bytecode reassigns its receiver slot");
                    Value stored = pop();
                    block.steps.add(new Step(Kind.STORE, Expr.use(stored), null, local, sourceLine));
                    if(opcode == ASTORE && stored.nonNull) nonNullLocals.add(local);
                    else nonNullLocals.remove(local);
                    localReadIdentities.remove(local);
                }
                else fail("unsupported local instruction " + opcode);
                continue;
            }
            if(instruction instanceof IincInsnNode increment) {
                Local local =
                        local(increment.var, Type.INT_TYPE, false, false, "local" + increment.var);
                Expr expression =
                        new Expr(
                                List.of(),
                                ignored ->
                                        "::jnative::add("
                                                + local.name
                                                + ", "
                                                + increment.incr
                                                + ")",
                                JavaEffects.PURE,
                                Set.of(local.name));
                block.steps.add(new Step(Kind.STORE, expression, null, local, sourceLine));
                expression.incrementLocal = local;
                expression.incrementAmount = increment.incr;
                localReadIdentities.remove(local);
                continue;
            }
            JavaArithmetic arithmetic = JavaArithmetic.decode(opcode);
            if(arithmetic != null) {
                Value right = pop(), left = pop();
                // Only a direct zero test consumes the result. Keep the
                // same trapping effects and evaluate both operands once.
                int next = i + 1 < current.end ? instructions.get(i + 1).getOpcode() : -1;
                boolean test = opcode == IREM && (next == IFEQ || next == IFNE);
                Expr expression =
                        expr(
                                List.of(left, right),
                                v -> test ? "::jnative::has_remainder(" + v.getFirst() + ", " + v.getLast() + ")"
                                        : arithmetic.render(v.get(0), v.get(1)),
                                arithmetic.effects());
                expression.integerOperation = opcode;
                push(left.type, "value", expression);
                continue;
            }
            if(opcode >= INEG && opcode <= DNEG) {
                Value value = pop();
                push(
                        value.type,
                        "value",
                        expr(
                                List.of(value),
                                v ->
                                        reference(value.type)
                                                ? ""
                                                : value.type.equals(Type.INT_TYPE)
                                                || value.type.equals(Type.LONG_TYPE)
                                                ? "::jnative::sub("
                                                + type(value.type)
                                                + "(0), "
                                                + v.getFirst()
                                                + ")"
                                                : "(-" + v.getFirst() + ")",
                                false));
                continue;
            }
            if(opcode >= I2L && opcode <= I2S) {
                convert(opcode);
                continue;
            }
            if(opcode >= LCMP && opcode <= DCMPG) {
                Value right = pop(), left = pop();
                // Comparison may mention an operand repeatedly; materialization preserves reads.
                push(
                        Type.INT_TYPE,
                        "comparison",
                        expr(
                                List.of(left, right),
                                v -> {
                                    String a = v.get(0), b = v.get(1);
                                    String comparison =
                                            "("
                                                    + a
                                                    + " > "
                                                    + b
                                                    + " ? 1 : ("
                                                    + a
                                                    + " == "
                                                    + b
                                                    + " ? 0 : -1))";
                                    return opcode == FCMPG || opcode == DCMPG
                                            ? "("
                                            + a
                                            + " < "
                                            + b
                                            + " ? -1 : ("
                                            + a
                                            + " == "
                                            + b
                                            + " ? 0 : 1))"
                                            : comparison;
                                },
                                false)
                                .repeats());
                stack.getLast().expression.comparisonOpcode = opcode;
                continue;
            }
            if(opcode == POP) {
                pop();
                continue;
            }
            if(opcode == POP2) {
                if(pop().type.getSize() == 1) pop();
                continue;
            }
            if(opcode >= DUP && opcode <= SWAP) {
                permute(opcode);
                continue;
            }
            if(instruction instanceof JumpInsnNode jump) {
                branch(jump, i);
                continue;
            }
            if(instruction instanceof TableSwitchInsnNode selection) {
                for(int n = 0; n < selection.labels.size(); ++n)
                    current.cases.put(
                            selection.min + n, blockAt.get(positions.get(selection.labels.get(n))));
                selection(blockAt.get(positions.get(selection.dflt)));
                continue;
            }
            if(instruction instanceof LookupSwitchInsnNode selection) {
                for(int n = 0; n < selection.labels.size(); ++n)
                    current.cases.put(
                            selection.keys.get(n),
                            blockAt.get(positions.get(selection.labels.get(n))));
                selection(blockAt.get(positions.get(selection.dflt)));
                continue;
            }
            if(opcode >= IRETURN && opcode <= ARETURN) {
                block.steps.add(new Step(Kind.RETURN, Expr.use(pop()), null, null, sourceLine));
                current.endKind = End.RETURN;
                continue;
            }
            if(opcode == RETURN) {
                effect(Expr.text("return", JavaEffects.PURE));
                current.endKind = End.RETURN;
                continue;
            }
            if(opcode == ATHROW) {
                effect(
                        expr(
                                List.of(pop()),
                                v -> "::jnative::throw_object(" + v.getFirst() + ")",
                                JavaEffects.RUNTIME_CHECK));
                current.endKind = End.RETURN;
                continue;
            }
            if(instruction instanceof FieldInsnNode field) {
                field(field);
                continue;
            }
            if(instruction instanceof MethodInsnNode call) {
                call(call);
                continue;
            }
            if(instruction instanceof InvokeDynamicInsnNode dynamic) {
                concatenate(dynamic);
                continue;
            }
            if(instruction instanceof MultiANewArrayInsnNode array) {
                var dimensions = new ArrayList<Value>();
                for(int n = 0; n < array.dims; ++n) dimensions.addFirst(pop());
                push(
                        OBJECT,
                        "array",
                        expr(
                                dimensions,
                                v ->
                                        "::jnative::multi_array("
                                                + quote(array.desc)
                                                + ", {"
                                                + String.join(", ", v)
                                                + "})",
                                JavaEffects.ALLOCATE));
                continue;
            }
            if(instruction instanceof TypeInsnNode type) {
                if(localEntryCast(current, i)) continue;
                objectInstruction(type);
                continue;
            }
            if(instruction instanceof IntInsnNode value && opcode == NEWARRAY) {
                if (scalar != null) {
                    pop();
                    for (Local slot : scalar.elements)
                        block.steps.add(new Step(Kind.STORE, Expr.use(literal(slot.type, "0")), null, slot, sourceLine));
                    stack.add(virtualArray(scalar));
                    continue;
                }
                String descriptor =
                        switch(value.operand) {
                            case T_BOOLEAN -> "[Z";
                            case T_CHAR -> "[C";
                            case T_BYTE -> "[B";
                            case T_SHORT -> "[S";
                            case T_INT -> "[I";
                            case T_LONG -> "[J";
                            case T_FLOAT -> "[F";
                            case T_DOUBLE -> "[D";
                            default -> throw new Unstructured("invalid primitive array type");
                        };
                String storage =
                        switch(value.operand) {
                            case T_CHAR -> "std::uint16_t";
                            case T_SHORT -> "std::int16_t";
                            default -> type(Type.getType(descriptor.substring(1)));
                        };
                push(
                        OBJECT,
                        "array",
                        expr(
                                List.of(pop()),
                                v ->
                                        (confinedArrays.contains(instruction)
                                                ? (loopArrays.containsKey(instruction)
                                                        ? loopArrays.get(instruction) + ".primitive<"
                                                        : "::jnative::new_confined_array<")
                                                + storage
                                                + ">("
                                                : "::jnative::new_array(")
                                                + quote(descriptor)
                                                + ", "
                                                + v.getFirst()
                                                + ")",
                                JavaEffects.ALLOCATE));
                stack.getLast().expression.confinedArray = confinedArrays.contains(instruction);
                stack.getLast().expression.ordinaryArray = ordinaryArrays.contains(instruction);
                continue;
            }
            if(opcode == ARRAYLENGTH) {
                Value array = pop();
                if (scalar != null) {
                    if (array.scalarArray != scalar) fail("invalid scalar array length");
                    constant(Type.INT_TYPE, Integer.toString(scalar.elements.size()));
                    continue;
                }
                push(
                        Type.INT_TYPE,
                        "length",
                        expr(
                                List.of(array),
                                v -> {
                                    ArrayViewKey key = cachedArrayView(array);
                                    if(arrayLengths.containsKey(key)) return arrayLengths.get(key);
                                    // The field load already evaluated the receiver
                                    // and any class initialization. Read the cached
                                    // length, retaining the null-array exception here.
                                    if(key != null && key.field != null && key.stableReference
                                            && !array.canonical().inline) return arrayViews.get(key) + ".length()";
                                    return "::jnative::array_length(" + v.getFirst() + ")";
                                },
                                JavaEffects.CHECK));
                stack.getLast().expression.arrayLength = true;
                continue;
            }
            if(opcode >= IALOAD && opcode <= SALOAD || opcode >= IASTORE && opcode <= SASTORE) {
                arrayInstruction(instruction);
                continue;
            }
            if(opcode == MONITORENTER) {
                block.steps.add(
                        new Step(Kind.MONITOR_ENTER, Expr.use(pop(), JavaEffects.MONITOR), null, null, sourceLine));
                continue;
            }
            if(opcode == MONITOREXIT) {
                MonitorRegion monitor = monitorExits.get(i);
                if(monitor == null) fail("monitor release has no matching lexical scope");
                pop();
                effect(Expr.text(monitor.name + ".unlock()", JavaEffects.MONITOR));
                continue;
            }
            fail("instruction " + opcode + " has no structured lowering yet");
        }
        current.outputs.addAll(stack);
        if(current.endKind == null) {
            current.endKind = End.JUMP;
            current.yes = blockAt.get(current.end);
        }
    }

    private void selection(Block defaultTarget) {
        block.endKind = End.SWITCH;
        block.yes = defaultTarget;
        block.condition = new Step(Kind.CONDITION, Expr.use(pop()), null, null, sourceLine);
        block.steps.add(block.condition);
    }

    private void constant(Object constant) {
        if(constant instanceof Integer value) constant(Type.INT_TYPE, integer(value));
        else if(constant instanceof Long value) constant(Type.LONG_TYPE, longInteger(value));
        else if(constant instanceof Float value) constant(Type.FLOAT_TYPE, floating(value, true));
        else if(constant instanceof Double value)
            constant(Type.DOUBLE_TYPE, floating(value, false));
        else if(constant instanceof String value)
            push(OBJECT, "text", Expr.literal(backend.stringLiteral(value)));
        else if(constant instanceof Type value)
            push(
                    OBJECT,
                    "class_type",
                    Expr.literal(backend.classLiteral(value)));
        else fail("constant has no structured lowering");
    }

    private void field(FieldInsnNode field) {
        int opcode = field.getOpcode();
        boolean put = opcode == PUTFIELD || opcode == PUTSTATIC,
                isStatic = opcode == PUTSTATIC || opcode == GETSTATIC;
        if(opcode == GETSTATIC && program.bindings().field(field.owner, field.name, field.desc) != null) {
            fieldReads.clear();
            arrayReads.clear();
            push(Type.getType(field.desc), "platform_field",
                    Expr.text(backend.platformFieldCall(field, true), JavaEffects.CALL));
            return;
        }
        if(opcode == GETSTATIC
                && program.primitiveClassField(field.owner, field.name, field.desc)) {
            fieldReads.clear();
            arrayReads.clear();
            push(
                    OBJECT,
                    "class_type",
                    Expr.text(
                                    backend.classLiteral(
                                            Type.getType(RuntimeLibrary.primitive(field.owner))),
                                    JavaEffects.READ));
            return;
        }
        String owner = backend.fieldOwner(field.owner, field.name, field.desc);
        Value value = put ? pop() : null;
        Value receiver = isStatic ? null : pop();
        // Static entry checks its owner. An instance may have been published
        // while another thread is still running its class initializer.
        boolean initializedOwner =
                owner.equals(method.id().owner()) && (method.bytecode().access & ACC_STATIC) != 0;
        if(isStatic && !initializedOwner && !knownInitializers.contains(owner) && block.initialized.add(owner)) {
            // Initialization may mutate fields/arrays, publish data or collect.
            // Keep it at this instruction, before considering reuse of the read.
            fieldReads.clear();
            arrayReads.clear();
            effect(Expr.text(classReference(owner) + "::ensure_initialized()", JavaEffects.INITIALIZE));
        }
        FieldRead reusable = null;
        if(!put) {
            ClassNode declaring = program.classes().get(owner);
            FieldNode declaration =
                    declaring == null
                            ? null
                            : declaring.fields.stream()
                            .filter(
                                    f ->
                                            f.name.equals(field.name)
                                                    && f.desc.equals(field.desc))
                            .findFirst()
                            .orElse(null);
            if(declaration == null || (declaration.access & ACC_VOLATILE) != 0) {
                fieldReads.clear();
                arrayReads.clear();
            }
            else {
                reusable = new FieldRead(
                        owner, field.name, field.desc, isStatic ? null : readIdentity(receiver));
                Value earlier = fieldReads.get(reusable);
                if(earlier != null) {
                    stack.add(earlier);
                    return;
                }
            }
        }
        String name = names.field(owner, field.name, field.desc);
        Local stableReceiver = !isStatic && receiver.expression != null
                ? receiver.expression.directLocal : null;
        boolean finalInstance = !put && stableReceiver != null
                && stableReceiver.rooted() && (stableReceiver.parameter || stableReceiver.receiver)
                && unchangedReceiver(stableReceiver)
                && field.desc.startsWith("[")
                && invariantInstanceArrays.computeIfAbsent(
                        new FieldId(owner, field.name, field.desc), this::stableInstanceArray)
                && !initializationMethods().contains(method.id());
        boolean finalStatic = !put && isStatic && invariantStaticArray(owner, field.name, field.desc);
        String invariantSource = finalInstance
                ? "(" + stableReceiver.read() + " ? static_cast<" + names.className(owner)
                + "*>(" + stableReceiver.read() + ")->" + name + ".get() : nullptr)"
                : finalStatic ? classReference(owner) + "::" + name + ".get()" : null;
        var operands = new ArrayList<Value>();
        if(receiver != null && !receiver.receiver) operands.add(receiver);
        if(value != null) operands.add(value);
        Expr expression =
                expr(
                        operands,
                        v -> {
                            String access;
                            if(isStatic) access = classReference(owner) + "::";
                            else if(receiver.receiver && owner.equals(method.id().owner())) access = "this->";
                            else {
                                String target = receiver.receiver ? "this" : v.getFirst();
                                if(!receiver.nonNull) target = "::jnative::require_non_null(" + target + ")";
                                access = "static_cast<" + names.className(owner) + "*>(" + target + ")->";
                            }
                            String ordinary = access
                                    + name
                                    + (put
                                    ? ".set("
                                    + narrow(Type.getType(field.desc), v.getLast())
                                    + ")"
                                    : ".get()");
                            if(invariantSource != null) {
                                for(var cached : arrayViews.entrySet()) {
                                    ArrayViewKey key = cached.getKey();
                                    if(invariantSource.equals(key.field)) {
                                        boolean checkedReceiver = finalInstance && !stableReceiver.receiver
                                                && !uncheckedArrayViews.contains(key);
                                        return (checkedReceiver
                                                ? "(::jnative::require_non_null(" + stableReceiver.read() + "), " : "")
                                                + cached.getValue() + ".object()"
                                                + (checkedReceiver ? ")" : "");
                                    }
                                }
                            }
                            return ordinary;
                        },
                        put ? JavaEffects.WRITE : JavaEffects.READ);
        if(put && (isStatic || receiver.receiver)) expression.afterArguments = true;
        if(!put) expression.confinedArray = confinedArrays.contains(field);
        if(!put) expression.ordinaryArray = ordinaryArrays.contains(field);
        if(!put && isStatic && knownInitializers.contains(owner)
                && field.desc.length() == 2 && field.desc.startsWith("[")
                && "CSIJFD".indexOf(field.desc.charAt(1)) >= 0)
            expression.tableLength = initializedTableLength(new FieldId(owner, field.name, field.desc));
        if(finalInstance || finalStatic) {
            expression.invariantArray = invariantSource;
            expression.invariantArrayName = name;
            expression.stableArrayReference = true;
        }
        if(!put
                && !finalInstance && !finalStatic && !isStatic
                && receiver.receiver
                && expression.confinedArray
                && !method.id().name().equals("<init>")) {
            expression.invariantArray = expression.code();
            expression.invariantArrayName = name;
        }
        if(backend.isInterface(method.id().owner()) && receiver != null && receiver.receiver)
            fail("interface field receiver needs an adapter");
        if(put) effect(expression);
        else {
            push(Type.getType(field.desc), name + "_value", expression);
            if(reusable != null) fieldReads.put(reusable, stack.getLast());
        }
    }

    // Only initialized entries have passed the acquire guard. During
    // recursive initialization the ordinary entry still has to check null.
    private int initializedTableLength(FieldId field) {
        var initializer = program.methods().get(new MethodId(field.owner(), "<clinit>", "()V"));
        if(initializer == null || !initializer.bytecode().tryCatchBlocks.isEmpty()) return 0;
        int count = 0;
        int length = 0;
        AbstractInsnNode allocation = null;
        for(var op : initializer.bytecode().instructions) {
            if(op.getOpcode() < 0) continue;
            ++count;
            if(count == 1) {
                if(op instanceof IntInsnNode push && (op.getOpcode() == BIPUSH || op.getOpcode() == SIPUSH))
                    length = push.operand;
                else if(op instanceof LdcInsnNode push && push.cst instanceof Integer size) length = size;
                else if(op.getOpcode() >= ICONST_1 && op.getOpcode() <= ICONST_5)
                    length = op.getOpcode() - ICONST_0;
                if(length <= 0) return 0;
            }
            if(count == 2) {
                if(op.getOpcode() != NEWARRAY) return 0;
                allocation = op;
            }
            boolean assignment = op instanceof FieldInsnNode write && op.getOpcode() == PUTSTATIC
                    && sameStaticArray(field, write.owner, write.name, write.desc);
            if(assignment != (count == 3)) return 0;
        }
        if(count < 3 || !invariantStaticArrays.computeIfAbsent(field, this::stableStaticArray)
                || !backend.confinedArrayFacts(initializer).origins().containsKey(allocation)) return 0;
        return length;
    }

    private static boolean maskedTableRead(Value array, Value index) {
        var source = array.canonical().expression;
        var offset = index.canonical().expression;
        if(source == null || source.tableLength <= 0 || offset == null || offset.integerOperation != IAND)
            return false;
        for(var operand : offset.values) {
            var expression = operand.canonical().expression;
            if(expression != null && expression.integerConstant != null
                    && expression.integerConstant >= 0 && expression.integerConstant < source.tableLength)
                return true;
        }
        return false;
    }

    private boolean invariantStaticArray(String owner, String name, String descriptor) {
        if(!owner.equals(method.id().owner())
                || (method.bytecode().access & ACC_STATIC) == 0
                || method.id().name().equals("<clinit>")
                || descriptor.length() != 2
                || descriptor.charAt(0) != '['
                || "ZBCSIJFD".indexOf(descriptor.charAt(1)) < 0) return false;
        return invariantStaticArrays.computeIfAbsent(
                new FieldId(owner, name, descriptor), this::stableStaticArray);
    }

    private boolean unchangedReceiver(Local receiver) {
        for(AbstractInsnNode instruction : instructions)
            if(instruction instanceof VarInsnNode store && store.getOpcode() == ASTORE
                    && local(store) == receiver) return false;
        return true;
    }

    private boolean stableInstanceArray(FieldId field) {
        ClassNode declaring = program.classes().get(field.owner());
        FieldNode declaration = declaring == null ? null : declaring.fields.stream()
                .filter(f -> f.name.equals(field.name()) && f.desc.equals(field.descriptor()))
                .findFirst().orElse(null);
        if(declaration == null || (declaration.access & (ACC_STATIC | ACC_FINAL | ACC_VOLATILE)) != ACC_FINAL
                || program.bindings().field(field.owner(), field.name(), field.descriptor()) != null)
            return false;
        for(FieldId reflected : program.reflection().fields())
            if(sameStaticArray(field, reflected.owner(), reflected.name(), reflected.descriptor())) return false;
        for(Program.Method reachable : program.methods().values()) {
            NativeBinding binding = reachable.nativeBinding();
            if(binding != null)
                for(NativeBinding.Field exposed : binding.fields())
                    if(sameStaticArray(field, exposed.owner(), exposed.name(), exposed.descriptor())) return false;
            boolean exported = Annotations.all(reachable.bytecode().visibleAnnotations,
                    reachable.bytecode().invisibleAnnotations).stream().anyMatch(a -> a.desc.equals(
                    "Lcom/github/xpenatan/jnative/interop/NativeExport;"));
            if((binding != null || exported)
                    && (binding == null || (!binding.runtimeOnly() && !binding.registeredReflection()))) return false;
            for(AbstractInsnNode instruction : reachable.bytecode().instructions) {
                if(instruction instanceof MethodInsnNode call && call.name.equals("<init>")
                        && call.owner.equals(field.owner())) {
                    // A normal invokespecial constructor call cannot reinitialize a
                    // published object. Reject malformed explicit constructor calls.
                    if(call.getOpcode() != INVOKESPECIAL) return false;
                }
                if(instruction instanceof FieldInsnNode write && write.getOpcode() == PUTFIELD
                        && sameStaticArray(field, write.owner, write.name, write.desc)
                        && (!reachable.id().owner().equals(field.owner())
                        || !reachable.id().name().equals("<init>"))) return false;
            }
            if(reachable.id().owner().equals(field.owner()) && reachable.id().name().equals("<init>")
                    && !unpublishedBeforeFinalWrite(reachable, field)) return false;
        }
        return true;
    }

    private boolean unpublishedBeforeFinalWrite(Program.Method constructor, FieldId field) {
        MethodNode bytecode = constructor.bytecode();
        int lastWrite = -1;
        for(int i = 0; i < bytecode.instructions.size(); i++)
            if(bytecode.instructions.get(i) instanceof FieldInsnNode write
                    && write.getOpcode() == PUTFIELD
                    && sameStaticArray(field, write.owner, write.name, write.desc)) lastWrite = i;
        if(lastWrite < 0) return true; // This constructor never changes the default null reference.
        if(!bytecode.tryCatchBlocks.isEmpty()) return false;
        try {
            var frames = new Analyzer<>(new SourceInterpreter()).analyze(field.owner(), bytecode);
            for(int i = 0; i <= lastWrite; i++) {
                AbstractInsnNode instruction = bytecode.instructions.get(i);
                int opcode = instruction.getOpcode();
                if(instruction instanceof MethodInsnNode call) {
                    if(opcode != INVOKESPECIAL || !call.owner.equals("java/lang/Object")
                            || !call.name.equals("<init>") || !call.desc.equals("()V")) return false;
                }
                else if(instruction instanceof InvokeDynamicInsnNode
                        || instruction instanceof JumpInsnNode
                        || instruction instanceof TableSwitchInsnNode
                        || instruction instanceof LookupSwitchInsnNode
                        || opcode == PUTSTATIC || opcode == AASTORE || opcode == MONITORENTER
                        || opcode == MONITOREXIT) return false;
                if(opcode == PUTFIELD) {
                    var frame = frames[i];
                    if(frame == null || frame.getStackSize() < 2) return false;
                    var receiver = frame.getStack(frame.getStackSize() - 2);
                    if(receiver.insns.isEmpty() || receiver.insns.stream().anyMatch(source ->
                            !(source instanceof VarInsnNode load) || load.getOpcode() != ALOAD || load.var != 0))
                        return false;
                }
            }
            return true;
        } catch(AnalyzerException invalid) {
            return false;
        }
    }

    private Set<MethodId> initializationMethods() {
        if(initializationMethods != null) return initializationMethods;
        initializationMethods = new HashSet<>();
        Map<String, List<MethodId>> signatures = new HashMap<>();
        ArrayDeque<MethodId> pending = new ArrayDeque<>();
        for(MethodId id : program.methods().keySet()) {
            signatures.computeIfAbsent(id.name() + id.descriptor(), ignored -> new ArrayList<>()).add(id);
            if(id.name().equals("<init>") || id.name().equals("<clinit>")) pending.add(id);
        }
        // Reentrant initialization can observe a final field before its last write.
        // Include every potential virtual implementation, without alias assumptions.
        while(!pending.isEmpty()) {
            MethodId id = pending.removeFirst();
            if(!initializationMethods.add(id)) continue;
            Program.Method reachable = program.methods().get(id);
            if(reachable == null) continue;
            for(AbstractInsnNode instruction : reachable.bytecode().instructions)
                if(instruction instanceof MethodInsnNode call) {
                    if(call.getOpcode() == INVOKEVIRTUAL || call.getOpcode() == INVOKEINTERFACE)
                        pending.addAll(signatures.getOrDefault(call.name + call.desc, List.of()));
                    else pending.add(backend.resolve(call.owner, call.name, call.desc));
                }
        }
        return initializationMethods;
    }

    private boolean stableStaticArray(FieldId field) {
        ClassNode declaring = program.classes().get(field.owner());
        FieldNode declaration = declaring.fields.stream()
                .filter(f -> f.name.equals(field.name()) && f.desc.equals(field.descriptor()))
                .findFirst().orElse(null);
        if(declaration == null
                || (declaration.access & (ACC_STATIC | ACC_FINAL | ACC_VOLATILE))
                != (ACC_STATIC | ACC_FINAL)
                || program.bindings().field(field.owner(), field.name(), field.descriptor()) != null)
            return false;
        for(FieldId reflected : program.reflection().fields())
            if(sameStaticArray(field, reflected.owner(), reflected.name(), reflected.descriptor()))
                return false;
        for(Program.Method reachable : program.methods().values()) {
            NativeBinding binding = reachable.nativeBinding();
            if(binding != null) {
                for(NativeBinding.Field exposed : binding.fields())
                    if(sameStaticArray(field, exposed.owner(), exposed.name(), exposed.descriptor()))
                        return false;
            }
            boolean exported = Annotations.all(reachable.bytecode().visibleAnnotations,
                    reachable.bytecode().invisibleAnnotations).stream().anyMatch(
                    annotation -> annotation.desc.equals(
                            "Lcom/github/xpenatan/jnative/interop/NativeExport;"));
            if((binding != null || exported)
                    && (binding == null || (!binding.runtimeOnly() && !binding.registeredReflection())))
                return false;
            for(AbstractInsnNode instruction : reachable.bytecode().instructions) {
                if(instruction instanceof MethodInsnNode call
                        && call.owner.equals(field.owner()) && call.name.equals("<clinit>"))
                    return false;
                if(instruction instanceof FieldInsnNode write && write.getOpcode() == PUTSTATIC
                        && sameStaticArray(field, write.owner, write.name, write.desc)
                        && (!reachable.id().owner().equals(field.owner())
                        || !reachable.id().name().equals("<clinit>"))) return false;
            }
        }
        // Static entry has initialized this owner, or its same-thread initializer is
        // suspended until return. Its final reference is stable even when still null.
        // The nonthrowing view snapshots metadata only; accesses keep their checks.
        return true;
    }

    private boolean sameStaticArray(FieldId field, String owner, String name, String descriptor) {
        return field.name().equals(name) && field.descriptor().equals(descriptor)
                && field.owner().equals(backend.fieldOwner(owner, name, descriptor));
    }

    private void call(MethodInsnNode original) {
        MethodId declaration = backend.resolve(original.owner, original.name, original.desc);
        // Retain predecessor metadata when resolution leaves the owner unchanged.
        // A detached replacement cannot prove an immediate literal argument.
        MethodInsnNode call =
                program.platform(declaration.owner()) && !declaration.owner().equals(original.owner)
                        ? new MethodInsnNode(
                        original.getOpcode(),
                        declaration.owner(),
                        original.name,
                        original.desc,
                        original.itf)
                        : original;
        Type[] types = Type.getArgumentTypes(call.desc);
        var args = new ArrayList<Value>();
        for(int i = types.length - 1; i >= 0; --i) args.addFirst(pop());
        boolean isStatic = call.getOpcode() == INVOKESTATIC;
        boolean initialized = knownInitializers.contains(declaration.owner())
                || declaration.owner().equals(method.id().owner()) && (method.bytecode().access & ACC_STATIC) != 0;
        if (isStatic && initialized && !request.javaSourceLocations() && !program.platform(declaration.owner())
                && !backend.hasBinding(call)) {
            PrimitiveInline inline = backend.primitiveInline(declaration);
            if (inline != null) {
                // Keep effectful argument evaluation in Java order, even for
                // repeated or unused parameters in the substituted expression.
                push(Type.getReturnType(call.desc), CppNames.identifier(call.name) + "_result",
                        expr(args, inline::render, JavaEffects.PURE).repeats());
                return;
            }
        }
        PackedFloatCopy packedCopy = isStatic && declaration.owner().equals(method.id().owner())
                ? backend.packedFloatCopy(program.methods().get(declaration)) : null;
        Value receiver = isStatic ? null : pop();
        if(call.owner.equals("java/lang/Object") && call.name.equals("<init>")) {
            if(!receiver.nonNull)
                effect(
                        expr(
                                List.of(receiver),
                                v -> "::jnative::require_non_null(" + v.getFirst() + ")",
                                JavaEffects.CHECK));
            return;
        }
        // The null check follows evaluation of all arguments, as on the JVM.
        // Success cannot collect. A failure unwinds, and handler-visible references
        // are retained separately by exceptional liveness, just like field checks.
        // start() leaves a non-null map in the single-assignment iterator
        // slot. The view passed to the factory still needs its own check.
        if(receiver != null && !receiver.nonNull && !localCursorRead(call)
                && (receiver.expression == null || receiver.expression.directLocal == null
                        || !receiver.type.equals(receiver.expression.directLocal.type)
                        || checkedReceiverReads.add(receiver.expression.readIdentity))) {
            Expr check = expr(List.of(receiver), v -> "::jnative::require_non_null(" + v.getFirst() + ")",
                    JavaEffects.CHECK);
            check.receiverCheck = call;
            effect(check);
        }
        var operands = new ArrayList<Value>();
        if(receiver != null) operands.add(receiver);
        operands.addAll(args);
        Expr expression =
                expr(
                        operands,
                        rendered -> {
                            String self = isStatic ? null : rendered.getFirst();
                            String cursor = entryOperations.get(call);
                            if(cursor != null) return cursor.formatted(self);
                            if(loopHashes.contains(call)) return "::jnative::loop_hash_code(" + self + ")";
                            List<String> values =
                                    rendered.subList(isStatic ? 0 : 1, rendered.size());
                            if(activeBuffer != null && activeBuffer.call == call)
                                return activeBuffer.access.render(activeBuffer.pointer, values);
                            if(program.platform(call.owner)
                                    || !backend.hasBinding(call) && RuntimeLibrary.intrinsic(call.owner, call.name, call.desc)) {
                                if(!isStatic
                                        && !call.name.equals("<init>")
                                        && !call.owner.equals("java/lang/String")
                                        && !backend.boundedRuntimeCall(call)
                                        && call.getOpcode() != INVOKESPECIAL)
                                    return names.call(
                                            new MethodId(call.owner, call.name, call.desc))
                                            + "("
                                            + String.join(", ", rendered)
                                            + ")";
                                CppEmitter.LibraryExpression library =
                                        backend.lowerLibraryCall(call, self, values,
                                                args.stream().map(value -> value.type).toList(),
                                                initializedEntry && backend.initializedCopyBoundary(method.id()));
                                if(library.statements().isEmpty()) return library.expression();
                                String result =
                                        Type.getReturnType(call.desc).equals(Type.VOID_TYPE)
                                                ? library.expression() + ";"
                                                : "return " + library.expression() + ";";
                                return "([&] { "
                                        + String.join(" ", library.statements())
                                        + " "
                                        + result
                                        + " }())";
                            }
                            if(isStatic && !request.stackTraces().javaFrames()) {
                                String nativeInline = backend.inlineBoundedNative(declaration, values);
                                if(nativeInline != null) return nativeInline;
                            }
                            String owner = declaration.owner(), member = names.method(declaration);
                            if((isStatic || call.getOpcode() == INVOKESPECIAL)
                                    && backend.initializedCall(method.id(), call, declaration, knownInitializers))
                                member = names.initializedMethod(declaration);
                            // The inline helper is nonvirtual. An unresolved receiver must
                            // dispatch through the virtual member, including bridge methods.
                            else if((isStatic || call.getOpcode() == INVOKESPECIAL)
                                    && backend.inlineImplementation(declaration)) member = names.inlineMethod(declaration);
                            if(isStatic)
                                return classReference(owner)
                                        + "::"
                                        + member
                                        + "("
                                        + String.join(", ", values)
                                        + ")";
                            MethodId direct = backend.directTarget(call);
                            if(direct != null) {
                                String target = names.className(direct.owner());
                                String directMember = backend.initializedCall(method.id(), call, direct, knownInitializers)
                                        ? names.initializedMethod(direct) : backend.inlineImplementation(direct)
                                        ? names.inlineMethod(direct) : names.method(direct);
                                if(backend.isInterface(direct.owner()))
                                    return target
                                            + "::"
                                            + directMember
                                            + "("
                                            + String.join(", ", rendered)
                                            + ")";
                                return "static_cast<"
                                        + target
                                        + "*>("
                                        + self
                                        + ")->"
                                        + names.simpleName(direct.owner())
                                        + "::"
                                        + directMember
                                        + "("
                                        + String.join(", ", values)
                                        + ")";
                            }
                            if(backend.isInterface(owner) || call.getOpcode() == INVOKEINTERFACE)
                                return (call.getOpcode() == INVOKESPECIAL
                                        || (program.methods()
                                        .get(declaration)
                                        .bytecode()
                                        .access
                                        & ACC_PRIVATE)
                                        != 0
                                        ? names.className(owner) + "::" + member
                                        : names.call(
                                        new MethodId(
                                                call.owner, call.name, call.desc)))
                                        + "("
                                        + String.join(", ", rendered)
                                        + ")";
                            String object =
                                    receiver.receiver && owner.equals(method.id().owner())
                                            ? "this"
                                            : "static_cast<"
                                            + names.className(owner)
                                            + "*>("
                                            + self
                                            + ")";
                            return object
                                    + "->"
                                    + (call.getOpcode() == INVOKESPECIAL
                                    ? names.simpleName(owner) + "::"
                                    : "")
                                    + member
                                    + "("
                                    + String.join(", ", values)
                                    + ")";
                        },
                        JavaEffects.CALL);
        // Library lowering can reuse operands, including arraycopy's count guard.
        // Prevent effectful reads/calls from being duplicated or moved past one
        // another; their existing LET steps preserve Java evaluation order.
        if(packedCopy != null || program.platform(call.owner)
                || RuntimeLibrary.intrinsic(call.owner, call.name, call.desc)) expression.repeats();
        else expression.afterArguments = true;
        if(backend.boundedCall(method.id(), call)) expression.withoutCollection();
        expression.generatedCall = call;
        if(call.owner.equals("java/nio/ByteBuffer") || call.owner.equals("java/nio/FloatBuffer"))
            bufferCalls.put(call, expression);
        expression.packedCopy = packedCopy;
        List<Type> argumentTypes = args.stream().map(value -> value.type).toList();
        if(backend.guardedPrimitiveCopy(call, Collections.nCopies(args.size(), ""), argumentTypes) != null)
            expression.guardedCopy = rendered -> backend.guardedPrimitiveCopy(call, rendered, argumentTypes);
        Type result = Type.getReturnType(call.desc);
        if(result.equals(Type.VOID_TYPE)) effect(expression);
        else push(result, CppNames.identifier(call.name) + "_result", expression);
    }

    private void concatenate(InvokeDynamicInsnNode dynamic) {
        if(!dynamic.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory"))
            fail("invokedynamic has no structured lowering");
        Type[] arguments = Type.getArgumentTypes(dynamic.desc);
        var values = new ArrayList<Value>();
        for(int i = arguments.length - 1; i >= 0; --i) values.addFirst(pop());
        String recipe =
                dynamic.bsm.getName().equals("makeConcat")
                        ? "\u0001".repeat(arguments.length)
                        : (String)dynamic.bsmArgs[0];
        push(
                OBJECT,
                "text",
                expr(
                        values,
                        rendered -> {
                            var parts = new ArrayList<String>();
                            StringBuilder text = new StringBuilder();
                            int argument = 0, constant = 1;
                            for(int i = 0; i < recipe.length(); ++i) {
                                char c = recipe.charAt(i);
                                if(c != 1 && c != 2) {
                                    text.append(c);
                                    continue;
                                }
                                if(!text.isEmpty()) {
                                    parts.add(utf16(text.toString()));
                                    text.setLength(0);
                                }
                                if(c == 1) {
                                    parts.add(
                                            backend.readableTextExpression(
                                                    arguments[argument],
                                                    rendered.get(argument)));
                                    ++argument;
                                }
                                else
                                    parts.add(
                                            utf16(
                                                    String.valueOf(
                                                            dynamic.bsmArgs[constant++])));
                            }
                            if(!text.isEmpty()) parts.add(utf16(text.toString()));
                            return "::jnative::concatenate({"
                                    + String.join(", ", parts)
                                    + "})";
                        },
                        true)
                        .repeats());
    }

    private void objectInstruction(TypeInsnNode instruction) {
        String owner = instruction.desc;
        switch(instruction.getOpcode()) {
            case NEW -> {
                String expression;
                if(!program.platform(owner)) {
                    if(!backend.emptyInitialization(owner))
                        effect(Expr.text(classReference(owner) + "::ensure_initialized()", JavaEffects.INITIALIZE));
                    boolean shell = backend.objectShell(program.classes().get(owner));
                    expression = (shell ? "::jnative::allocate_shell<" : "::jnative::allocate<")
                            + names.className(owner) + ">()";
                }
                else if(RuntimeLibrary.throwable(owner))
                    expression = "::jnative::allocate<::jnative::Throwable>(" + quote(owner) + ")";
                else if(owner.equals("java/lang/String"))
                    expression = "::jnative::allocate<::jnative::String>(std::u16string{})";
                else if(backend.nativeBase(owner) != null)
                    expression = "::jnative::allocate<" + backend.nativeBase(owner) + ">()";
                else throw new Unstructured("allocation has no structured lowering");
                push(OBJECT, "object", Expr.text(expression, JavaEffects.ALLOCATE));
            }
            case ANEWARRAY -> {
                push(
                        OBJECT,
                        "array",
                        expr(
                                List.of(pop()),
                                v -> backend.referenceArrayAllocation(owner, v.getFirst(), loopArrays.get(instruction)),
                                JavaEffects.ALLOCATE));
            }
            case CHECKCAST -> {
                Expr cast = expr(List.of(pop()),
                        v -> (backend.exactTypeCheck(owner) ? "::jnative::check_cast_exact("
                                : "::jnative::check_cast(") + v.getFirst() + ", "
                                + backend.castArgument(owner) + ")", JavaEffects.RUNTIME_CHECK).preservesReference();
                // Successful casts only inspect immutable type metadata.
                // As with an exact cast, a failure constructs the message
                // before raising, with no subsequent use of the operand.
                cast.withoutCollection();
                push(OBJECT, "object", cast);
            }
            case INSTANCEOF -> {
                Expr check = expr(List.of(pop()),
                        v -> (backend.exactTypeCheck(owner) ? "::jnative::instance_of_exact("
                                : "::jnative::instance_of(") + v.getFirst() + ", "
                                + backend.typeCheckArgument(owner) + ")", JavaEffects.RUNTIME_CHECK);
                if(backend.exactTypeCheck(owner)) check.withoutCollection();
                push(Type.INT_TYPE, "instance", check);
            }
            default -> fail("type instruction has no structured lowering");
        }
    }

    private void arrayInstruction(AbstractInsnNode instruction) {
        int opcode = instruction.getOpcode();
        boolean confined = confinedArrays.contains(instruction);
        boolean put = opcode >= IASTORE;
        int kind = opcode - (put ? IASTORE : IALOAD);
        boolean exactStore = opcode == AASTORE && backend.boundedReferenceStore(method.id(), instruction);
        Value value = put ? pop() : null, index = pop(), array = pop();
        ScalarArray scalar = scalarArrays.get(instruction);
        if (scalar != null) {
            if (array.scalarArray != scalar) fail("invalid scalar array access");
            Local slot = scalar.elements.get(confinedFacts.range(instruction).exact());
            if (put) block.steps.add(new Step(Kind.STORE, Expr.use(value), null, slot, sourceLine));
            else {
                Expr read = new Expr(List.of(), ignored -> slot.name, JavaEffects.PURE, Set.of(slot.name));
                read.directLocal = slot;
                push(slot.type, slot.name + "_value", read);
            }
            return;
        }
        ArrayRead reusable = new ArrayRead(kind, readIdentity(array), readIdentity(index));
        // A preceding access to the same array and index in this block
        // already proved its bounds. Keep the store and all value effects.
        boolean checkedIndex = put && arrayReads.containsKey(reusable);
        if (put) {
            // Primitive payload stores do not affect Object[] entries. Keep
            // other primitive snapshots only if typed range/alias facts prove disjointness.
            if (opcode == AASTORE) arrayReads.clear();
            else arrayReads.entrySet().removeIf(entry -> entry.getKey().kind != 4
                    && !confinedFacts.disjoint(entry.getValue().access, instruction));
        }
        if(!put) {
            ArraySnapshot earlier = arrayReads.get(reusable);
            if(earlier != null) {
                stack.add(earlier.value);
                return;
            }
        }
        Type type =
                switch(kind) {
                    case 1 -> Type.LONG_TYPE;
                    case 2 -> Type.FLOAT_TYPE;
                    case 3 -> Type.DOUBLE_TYPE;
                    case 4 -> put ? OBJECT : arrayTypes.getOrDefault(instruction, OBJECT);
                    default -> Type.INT_TYPE;
                };
        String element =
                switch(kind) {
                    case 5 -> "std::int8_t";
                    case 6 -> "std::uint16_t";
                    case 7 -> "std::int16_t";
                    default -> type(type);
                };
        String access =
                kind == 4
                        ? "reference_" + (put ? exactStore ? "set_exact" : "set" : "get")
                        : kind == 5
                        ? "byte_" + (put ? "set" : "get")
                        : (confined ? "confined_array_" : "array_")
                        + (put ? "set" : "get")
                        + "<"
                        + element
                        + ">";
        boolean tableRead = !put && kind != 4 && kind != 5 && maskedTableRead(array, index);
        Expr expression =
                expr(
                        put ? List.of(array, index, value) : List.of(array, index),
                        v -> {
                            String stored = put ? v.get(2) : "";
                            if(put && kind == 7)
                                stored = "std::int16_t(((" + stored + " & 65535) ^ 32768) - 32768)";
                            if(tableRead)
                                return "static_cast<::jnative::ConfinedPrimitiveArray<" + element + ">*>("
                                        + v.getFirst() + ")->elements[" + v.get(1) + "]";
                            ArrayViewKey key = arrayViewKey(array, element);
                            String view = arrayViews.get(key);
                            if(activeArrayCursor != null && activeArrayCursor.matches(key, index)) {
                                String current = "*" + activeArrayCursor.pointer;
                                return put ? current + " = " + stored : current;
                            }
                            if(kind == 4 && put && !exactStore && view != null)
                                return view + ".set_checked(" + v.get(1) + ", " + stored + ")";
                            if(kind != 5 && view != null)
                                return view
                                        + (exactStore ? ".set_exact" : put ? ".set" : ".get")
                                        + (checkedIndex || uncheckedArrayViews.contains(key) ? "_unchecked(" : "(")
                                        + v.get(1)
                                        + (put ? ", " + stored : "")
                                        + ")";
                            return "::jnative::"
                                    + access
                                    + "("
                                    + v.get(0)
                                    + ", "
                                    + v.get(1)
                                    + (put ? ", " + stored : "")
                                    + ")";
                        },
                        put ? kind == 4 && !exactStore ? JavaEffects.REFERENCE_WRITE : JavaEffects.WRITE
                                : JavaEffects.READ);
        if(kind != 5) {
            expression.arrayElement = element;
            expression.arrayStore = put;
        }
        if(put && kind == 4 && !exactStore) checkedReferenceStores.put(instruction, expression);
        if(put) {
            effect(expression);
            // The successful store has performed its null and bounds checks. Forward
            // only exact-width primitives: byte/boolean, char and short stores narrow
            // their input, and reference stores have a separate type/GC contract.
            if(kind >= 0 && kind <= 3) arrayReads.put(reusable, new ArraySnapshot(instruction, value));
        }
        else {
            push(type, "element", expression);
            arrayReads.put(reusable, new ArraySnapshot(instruction, stack.getLast()));
        }
    }

    private static Object readIdentity(Value value) {
        Value canonical = value.canonical();
        if(canonical.expression != null) {
            if(canonical.expression.readIdentity != null) return canonical.expression.readIdentity;
            if(canonical.expression.integerConstant != null)
                return canonical.expression.integerConstant;
        }
        return canonical;
    }

    private void convert(int opcode) {
        Value value = pop();
        Type target =
                switch(opcode) {
                    case I2L, F2L, D2L -> Type.LONG_TYPE;
                    case I2F, L2F, D2F -> Type.FLOAT_TYPE;
                    case I2D, L2D, F2D -> Type.DOUBLE_TYPE;
                    default -> Type.INT_TYPE;
                };
        Expr conversion = expr(
                List.of(value),
                v -> {
                    String input = v.getFirst();
                    if(opcode == L2I)
                        return "::jnative::signed32(static_cast<std::uint32_t>("
                                + input
                                + "))";
                    if(opcode == I2B || opcode == I2S) {
                        int mask = opcode == I2B ? 255 : 65535,
                                sign = opcode == I2B ? 128 : 32768;
                        return "(((" + input + " & " + mask + ") ^ " + sign + ") - " + sign
                                + ")";
                    }
                    if(opcode == I2C) return "(" + input + " & 65535)";
                    if((value.type.equals(Type.FLOAT_TYPE)
                            || value.type.equals(Type.DOUBLE_TYPE))
                            && (target.equals(Type.INT_TYPE)
                            || target.equals(Type.LONG_TYPE)))
                        return "::jnative::float_to_integer<"
                                + type(target)
                                + ">("
                                + input
                                + ")";
                    return "static_cast<" + type(target) + ">(" + input + ")";
                },
                false);
        conversion.conversionOpcode = opcode;
        push(target, "value", conversion);
    }

    private void permute(int opcode) {
        Value a = pop();
        switch(opcode) {
            case DUP -> stack.addAll(List.of(a, a));
            case SWAP -> {
                Value b = pop();
                stack.addAll(List.of(a, b));
            }
            case DUP_X1 -> {
                Value b = pop();
                stack.addAll(List.of(a, b, a));
            }
            case DUP_X2 -> {
                Value b = pop();
                if(b.type.getSize() == 2) stack.addAll(List.of(a, b, a));
                else {
                    Value c = pop();
                    stack.addAll(List.of(a, c, b, a));
                }
            }
            case DUP2 -> {
                if(a.type.getSize() == 2) stack.addAll(List.of(a, a));
                else {
                    Value b = pop();
                    stack.addAll(List.of(b, a, b, a));
                }
            }
            case DUP2_X1, DUP2_X2 -> {
                var top = new ArrayList<Value>();
                if(a.type.getSize() == 1) top.add(pop());
                top.add(a);
                Value b = pop();
                var below = new ArrayList<Value>();
                if(opcode == DUP2_X2 && b.type.getSize() == 1) below.add(pop());
                below.add(b);
                stack.addAll(top);
                stack.addAll(below);
                stack.addAll(top);
            }
            default -> fail("unsupported stack permutation");
        }
    }

    private void branch(JumpInsnNode jump, int position) {
        block.yes = blockAt.get(positions.get(jump.label));
        if(block.yes == null) fail("branch has no reachable target");
        int opcode = jump.getOpcode();
        if(opcode == GOTO) {
            block.endKind = End.JUMP;
            return;
        }
        Value right, left;
        String operator;
        if(opcode >= IFEQ && opcode <= IFLE) {
            right = literal(Type.INT_TYPE, "0");
            left = pop();
            operator = List.of("==", "!=", "<", ">=", ">", "<=").get(opcode - IFEQ);
        }
        else if(opcode >= IF_ICMPEQ && opcode <= IF_ICMPLE) {
            right = pop();
            left = pop();
            operator = List.of("==", "!=", "<", ">=", ">", "<=").get(opcode - IF_ICMPEQ);
        }
        else if(opcode == IFNULL || opcode == IFNONNULL) {
            right = literal(OBJECT, "nullptr");
            left = pop();
            operator = opcode == IFNULL ? "==" : "!=";
        }
        else if(opcode == IF_ACMPEQ || opcode == IF_ACMPNE) {
            right = pop();
            left = pop();
            operator = opcode == IF_ACMPEQ ? "==" : "!=";
        }
        else throw new Unstructured("conditional branch has no structured lowering");
        // A comparison consumed immediately by a branch needs no intermediate -1/0/1.
        // Keep unordered floating-point outcomes in the predicate, including its inverse.
        if(opcode >= IFEQ
                && opcode <= IFLE
                && left.expression.comparisonOpcode >= LCMP
                && !block.steps.isEmpty()
                && block.steps.getLast().value == left) {
            int comparison = left.expression.comparisonOpcode;
            boolean floating = comparison != LCMP;
            boolean unorderedHigh = comparison == FCMPG || comparison == DCMPG;
            boolean negated =
                    floating
                            && switch(opcode) {
                        case IFGE, IFGT -> unorderedHigh;
                        case IFLT, IFLE -> !unorderedHigh;
                        default -> false;
                    };
            String relation = negated ? inverseComparison(operator) : operator;
            Function<List<String>, String> predicate =
                    v -> {
                        String direct = v.get(0) + " " + relation + " " + v.get(1);
                        return negated ? "!(" + direct + ")" : direct;
                    };
            block.condition =
                    new Step(
                            Kind.CONDITION,
                            expr(left.expression.values, predicate, false),
                            null,
                            null,
                            sourceLine);
            block.inverse = v -> "!(" + predicate.apply(v) + ")";
            block.steps.add(block.condition);
            block.no = blockAt.get(position + 1);
            block.endKind = End.IF;
            return;
        }
        block.condition =
                new Step(
                        Kind.CONDITION,
                        expr(
                                List.of(left, right),
                                v -> v.get(0) + " " + operator + " " + v.get(1),
                                false),
                        null,
                        null,
                        sourceLine);
        block.condition.expression.comparisonOperator = operator;
        block.inverse =
                v ->
                        v.get(0)
                                + " "
                                + switch(operator) {
                            case "==" -> "!=";
                            case "!=" -> "==";
                            case "<" -> ">=";
                            case ">=" -> "<";
                            case ">" -> "<=";
                            default -> ">";
                        }
                                + " "
                                + v.get(1);
        block.steps.add(block.condition);
        block.no = blockAt.get(position + 1);
        block.endKind = End.IF;
    }

    private static String inverseComparison(String operator) {
        return switch(operator) {
            case "==" -> "!=";
            case "!=" -> "==";
            case "<" -> ">=";
            case ">=" -> "<";
            case ">" -> "<=";
            default -> ">";
        };
    }

    private void constant(Type type, String expression) {
        stack.add(literal(type, expression));
    }

    private String classReference(String owner) {
        return owner.equals(method.id().owner()) ? names.simpleName(owner) : names.className(owner);
    }

    private Value literal(Type type, String expression) {
        Value value = new Value(type, "", Expr.text(expression, JavaEffects.PURE), rootedReferences);
        if(type.equals(Type.INT_TYPE)) {
            try {
                value.expression.integerConstant = Integer.valueOf(expression);
            } catch(NumberFormatException ignored) {
                // Nonliteral spellings remain on the checked path.
            }
        }
        value.inline = true;
        return value;
    }

    private void push(Type type, String hint, Expr expression) {
        stack.add(value(type, hint, expression));
    }

    private Value value(Type type, String hint, Expr expression) {
        Value value =
                new Value(type, CppNames.unique(hint, usedNames), expression, rootedReferences);
        block.steps.add(new Step(Kind.LET, expression, value, null, sourceLine));
        return value;
    }

    private Value pop() {
        if(stack.isEmpty()) throw new Unstructured("operand-stack join needs materialization");
        return stack.removeLast();
    }

    private void effect(Expr expression) {
        block.steps.add(new Step(Kind.EFFECT, expression, null, null, sourceLine));
    }

    private static Expr expr(
            List<Value> values, Function<List<String>, String> render, boolean effect) {
        return expr(values, render, effect ? JavaEffects.RUNTIME_CHECK : JavaEffects.PURE);
    }

    private static Expr expr(
            List<Value> values, Function<List<String>, String> render, JavaEffects effects) {
        return new Expr(values, render, effects, Set.of());
    }

    private static void fail(String reason) {
        throw new Unstructured(reason);
    }

    private static final class Unstructured extends RuntimeException {
        Unstructured(String reason) {
            super(reason);
        }
    }

    private final class Local {
        final String name;
        final Type type;
        final boolean receiver, parameter;
        boolean rootedReferences;

        Local(
                String name,
                Type type,
                boolean receiver,
                boolean parameter,
                boolean rootedReferences) {
            this.name = name;
            this.type = type;
            this.receiver = receiver;
            this.parameter = parameter;
            this.rootedReferences = rootedReferences;
        }

        boolean rooted() {
            return rootedReferences && reference(type);
        }

        String read() {
            return receiver
                    ? rootedReferences
                    ? "keep_alive.get()"
                    : backend.isInterface(method.id().owner()) ? "self" : "this"
                    : name + (rooted() ? ".get()" : "");
        }
    }

    private static final class Value {
        final Type type;
        String name;
        final Expr expression;
        boolean rootedReferences;
        boolean inline, receiver, nonNull, shared;
        Value alias;
        ScalarArray scalarArray;

        Value(Type type, String name, Expr expression, boolean rootedReferences) {
            this.type =
                    type.getSort() >= Type.BOOLEAN && type.getSort() <= Type.INT
                            ? Type.INT_TYPE
                            : type;
            this.name = name;
            this.expression = expression;
            // The allocation helpers either return a live object or throw.
            nonNull = expression != null && expression.javaEffects.has(JavaEffects.Kind.ALLOCATION);
            this.rootedReferences = rootedReferences;
        }

        boolean rooted() {
            return rootedReferences && reference(type);
        }

        String code() {
            return inline ? expression.code() : name + (rooted() ? ".get()" : "");
        }

        Value canonical() {
            return alias == null ? this : (alias = alias.canonical());
        }
    }

    private static final class Expr {
        List<Value> values;
        final Function<List<String>, String> render;
        JavaEffects javaEffects;
        final Set<String> locals;
        boolean repeated;
        boolean afterArguments;
        MethodInsnNode generatedCall;
        MethodInsnNode receiverCheck;
        Function<List<String>, CppEmitter.GuardedPrimitiveCopy> guardedCopy;
        PackedFloatCopy packedCopy;
        boolean confinedArray;
        int tableLength;
        boolean ordinaryArray;
        boolean stableArrayReference;
        String invariantArray;
        String invariantArrayName;
        Local directLocal;
        Object readIdentity;
        String arrayElement;
        boolean arrayLength;
        boolean arrayStore;
        Integer integerConstant;
        int integerOperation = -1;
        int conversionOpcode = -1;
        Local incrementLocal;
        int incrementAmount;
        String comparisonOperator;
        int comparisonOpcode = -1;
        boolean passThrough;
        boolean identityReference;
        boolean internedLiteral;

        Expr(
                List<Value> values,
                Function<List<String>, String> render,
                JavaEffects effects,
                Set<String> locals) {
            this.values = List.copyOf(values);
            this.render = render;
            this.javaEffects = effects;
            this.locals = locals;
        }

        static Expr text(String text, JavaEffects effects) {
            return new Expr(List.of(), ignored -> text, effects, Set.of());
        }

        static Expr literal(String value) {
            Expr result = text(value, JavaEffects.READ);
            result.internedLiteral = true;
            return result;
        }

        static Expr use(Value value) {
            return use(value, JavaEffects.PURE);
        }

        static Expr use(Value value, JavaEffects effects) {
            Expr expression = expr(List.of(value), List::getFirst, effects);
            expression.passThrough = true;
            return expression;
        }

        Expr repeats() {
            repeated = true;
            return this;
        }

        Expr preservesReference() {
            identityReference = true;
            return this;
        }

        Expr withoutCollection() {
            javaEffects = javaEffects.withoutSafepoint();
            return this;
        }

        boolean collects() {
            return javaEffects.has(JavaEffects.Kind.SAFEPOINT)
                    || values.stream().anyMatch(v -> v.inline && v.expression.collects());
        }

        boolean mayThrow() {
            return javaEffects.has(JavaEffects.Kind.THROW)
                    || values.stream().anyMatch(v -> v.inline && v.expression.mayThrow());
        }

        String code() {
            return render.apply(values.stream().map(Value::code).toList());
        }

        int effects() {
            return (javaEffects.pure() ? 0 : 1)
                    + values.stream()
                    .filter(v -> v.inline)
                    .mapToInt(v -> v.expression.effects())
                    .sum();
        }

        Set<String> reads() {
            Set<String> result = new HashSet<>(locals);
            for(Value value : values) if(value.inline) result.addAll(value.expression.reads());
            return result;
        }

        void uses(Map<Value, Integer> result) {
            for(Value value : values) {
                if(value.inline) value.expression.uses(result);
                else result.merge(value, repeated ? 2 : 1, Integer::sum);
            }
        }
    }

    private enum Kind {
        LET,
        STORE,
        EFFECT,
        RETURN,
        CONDITION,
        EDGE,
        MONITOR_ENTER
    }

    private record Step(Kind kind, Expr expression, Value value, Local local, int line) {
    }

    private enum End {
        JUMP,
        IF,
        SWITCH,
        RETURN
    }

    private static final class Block {
        final int start, end;
        final List<Step> steps = new ArrayList<>();
        final Set<String> initialized = new HashSet<>();
        final List<Value> inputs = new ArrayList<>(), outputs = new ArrayList<>();
        final Map<Integer, Block> cases = new LinkedHashMap<>();
        final Map<Block, List<Step>> transfers = new HashMap<>();
        End endKind;
        Block yes, no;
        Step condition;
        Step caughtStore;
        Function<List<String>, String> inverse;

        Block(int start, int end) {
            this.start = start;
            this.end = end;
        }

        List<Block> successors() {
            if(endKind == End.SWITCH) {
                var targets = new LinkedHashSet<>(cases.values());
                targets.add(yes);
                return new ArrayList<>(targets);
            }
            return endKind == End.RETURN
                    ? List.of()
                    : endKind == End.IF ? List.of(yes, no) : yes == null ? List.of() : List.of(yes);
        }

        String condition(boolean invert) {
            return invert
                    ? inverse.apply(condition.expression.values.stream().map(Value::code).toList())
                    : condition.expression.code();
        }
    }

    /**
     * Resolve block parameters, keeping only actual merges as named C++ values.
     */
    private void connectValues() {
        Map<Value, List<Value>> incoming = new IdentityHashMap<>();
        for(Block current : blocks)
            for(Block next : current.successors()) {
                if(handlerEntries.contains(next))
                    fail("exception handler also has a normal entry");
                if(current.outputs.size() != next.inputs.size())
                    fail("control-flow edge has inconsistent values");
                for(int i = 0; i < next.inputs.size(); ++i)
                    incoming.computeIfAbsent(next.inputs.get(i), ignored -> new ArrayList<>())
                            .add(current.outputs.get(i));
            }
        boolean changed;
        do {
            changed = false;
            for(var entry : incoming.entrySet()) {
                Value input = entry.getKey();
                if(input.alias != null) continue;
                Set<Value> values = Collections.newSetFromMap(new IdentityHashMap<>());
                for(Value value : entry.getValue())
                    if(value.canonical() != input) values.add(value.canonical());
                if(values.size() == 1) {
                    input.alias = values.iterator().next();
                    changed = true;
                }
            }
        } while(changed);
        for(Block current : blocks) {
            for(Value input : current.inputs)
                if(input.alias == null) {
                    input.name =
                            CppNames.unique(
                                    handlerEntries.contains(current)
                                            ? "caught_value"
                                            : "selected_value",
                                    usedNames);
                    input.shared = true;
                    sharedValues.add(input);
                }
            for(Step step : current.steps)
                step.expression.values =
                        step.expression.values.stream().map(Value::canonical).toList();
            for(Block next : current.successors()) {
                var copies = new ArrayList<Step>();
                for(int i = 0; i < next.inputs.size(); ++i) {
                    Value target = next.inputs.get(i), value = current.outputs.get(i).canonical();
                    if(target.alias != null || target == value) continue;
                    Step copy = new Step(Kind.EDGE, Expr.use(value), target, null, -1);
                    copies.add(copy);
                    current.steps.add(
                            copy); // Include edge uses in liveness and expression sequencing.
                }
                if(!copies.isEmpty()) current.transfers.put(next, copies);
            }
        }
        Map<Value, Block> definitions = new IdentityHashMap<>();
        for(Block current : blocks)
            for(Step step : current.steps)
                if(step.kind == Kind.LET) definitions.put(step.value, current);
        for(Block current : blocks)
            for(Step step : current.steps) {
                Map<Value, Integer> uses = new IdentityHashMap<>();
                step.expression.uses(uses);
                for(Value value : uses.keySet())
                    if(definitions.containsKey(value)
                            && definitions.get(value) != current
                            && !value.shared) {
                        value.shared = true;
                        sharedValues.add(value);
                    }
            }
        Map<Value, Integer> uses = new IdentityHashMap<>();
        for(Block current : blocks) for(Step step : current.steps) step.expression.uses(uses);
        for(Block handler : handlerEntries) {
            Value input = handler.inputs.getFirst();
            if(handler.steps.isEmpty() || uses.getOrDefault(input, 0) != 1) continue;
            Step first = handler.steps.getFirst();
            if(first.kind == Kind.STORE && first.expression.values.equals(List.of(input))) {
                handler.caughtStore = first;
                handler.steps.removeFirst();
                sharedValues.remove(input);
            }
        }
        sharedValues.sort(Comparator.comparing(value -> value.name));
    }

    private void simplify() {
        boolean changed;
        do {
            changed = false;
            Map<Value, Integer> uses = new IdentityHashMap<>();
            for(Block current : blocks) for(Step step : current.steps) step.expression.uses(uses);
            for(Block current : blocks) {
                List<Step> steps = current.steps;
                for(int i = steps.size() - 1; i >= 0; --i) {
                    Step step = steps.get(i);
                    if(step.kind != Kind.LET || step.value.shared) continue;
                    Value value = step.value;
                    int count = uses.getOrDefault(value, 0);
                    boolean pure = step.expression.effects() == 0;
                    if(count == 0) {
                        if(pure) steps.remove(i);
                        else
                            steps.set(
                                    i,
                                    new Step(Kind.EFFECT, step.expression, null, null, step.line));
                        changed = true;
                        break;
                    }
                    int lastUse = -1;
                    boolean localsUnchanged = true;
                    Set<String> reads = step.expression.reads();
                    for(int j = i + 1; j < steps.size(); ++j) {
                        Map<Value, Integer> at = new IdentityHashMap<>();
                        steps.get(j).expression.uses(at);
                        if(at.containsKey(value)) lastUse = j;
                    }
                    for(int j = i + 1; j < lastUse; ++j)
                        if(steps.get(j).kind == Kind.STORE
                                && reads.contains(steps.get(j).local.name)) localsUnchanged = false;
                    boolean simple = step.expression.values.isEmpty();
                    boolean inline = pure && localsUnchanged && (count == 1 || simple);
                    if(!pure && count == 1 && i + 1 < steps.size() && lastUse == i + 1) {
                        Step consumer = steps.get(i + 1);
                        // Only fuse an effect into a pure consumer. In particular, a null
                        // receiver check must not overtake evaluation of a field-store RHS.
                        inline =
                                consumer.kind != Kind.EDGE
                                        && !(splitExceptionRegions
                                        && consumer.kind == Kind.CONDITION)
                                        && (consumer.expression.effects() == 0
                                        || !reference(value.type)
                                        && consumer.expression.afterArguments
                                        && consumer.expression.effects() == 1)
                                        && !consumer.expression.repeated
                                        && step.line == consumer.line
                                        && (!reference(value.type)
                                        || consumer.kind == Kind.STORE
                                        || consumer.kind == Kind.RETURN);
                    }
                    if(inline) {
                        value.inline = true;
                        steps.remove(i);
                        changed = true;
                        break;
                    }
                }
            }
        } while(changed);
    }

    private void removeUnusedLocals() {
        Set<String> reads = new HashSet<>();
        for(Block current : blocks) {
            for(Step step : current.steps) reads.addAll(step.expression.reads());
            if(current.caughtStore != null) reads.add(current.caughtStore.local.name);
        }
        Set<Local> unused = new HashSet<>();
        for(Local local : locals.values())
            if(!local.parameter && !local.receiver && !reads.contains(local.name))
                unused.add(local);
        for(Block current : blocks) {
            for(int i = current.steps.size() - 1; i >= 0; --i) {
                Step step = current.steps.get(i);
                if(step.kind != Kind.STORE || !unused.contains(step.local)) continue;
                if(step.expression.effects() == 0) current.steps.remove(i);
                else
                    current.steps.set(
                            i, new Step(Kind.EFFECT, step.expression, null, null, step.line));
            }
        }
        locals.values().removeAll(unused);
    }

    private record Loop(Block header, Set<Block> members, Block exit, List<Block> entries) {
    }

    private record CountedLoop(Step update) {
    }

    private record ScalarDeclaration(Step initializer, boolean immutable) {
    }

    private void planScalarDeclarations() {
        if (!exceptionTable.isEmpty() || !monitorEntries.isEmpty() || !exitLabels.isEmpty()) return;
        Block entry = blocks.getFirst();
        if (loops.containsKey(entry)) return;
        Map<Local, Step> initializers = new LinkedHashMap<>();
        Set<String> reads = new HashSet<>();
        for (Step step : entry.steps) {
            // Array-store versioning may put later statements inside two scopes.
            if (step.expression.arrayStore) break;
            reads.addAll(step.expression.reads());
            if (step.kind == Kind.STORE && !step.local.parameter && !reference(step.local.type)
                    && !reads.contains(step.local.name)) initializers.putIfAbsent(step.local, step);
        }
        if (initializers.isEmpty()) return;
        Map<Local, Integer> stores = new HashMap<>();
        for (Block current : blocks) {
            for (Step step : current.steps) {
                if (step.kind == Kind.STORE && initializers.containsKey(step.local))
                    stores.merge(step.local, 1, Integer::sum);
            }
        }
        initializers.forEach((local, initializer) ->
                scalarDeclarations.put(local, new ScalarDeclaration(initializer, stores.get(local) == 1)));
    }

    private void planCountedLoops() {
        if (!exceptionTable.isEmpty() || !monitorEntries.isEmpty() || !exitLabels.isEmpty()) return;
        for (Loop loop : loops.values()) {
            CountedLoop counted = countedLoop(loop);
            if (counted != null) countedLoops.put(loop, counted);
        }
    }

    private static CountedLoop countedLoop(Loop loop) {
        Block header = loop.header;
        if (header.endKind != End.IF || loop.exit == null || !header.transfers.isEmpty()
                || header.steps.stream().anyMatch(step -> step.kind != Kind.CONDITION)
                || (header.yes != loop.exit && header.no != loop.exit)) return null;
        Expr condition = header.condition.expression;
        if (condition.comparisonOperator == null || condition.values.size() != 2
                || condition.values.stream().anyMatch(value -> !value.type.equals(Type.INT_TYPE))) return null;
        String comparison = header.yes == loop.exit
                ? inverseComparison(condition.comparisonOperator) : condition.comparisonOperator;
        if (!comparison.equals("<") && !comparison.equals(">")) return null;

        Block latch = null;
        for (Block member : loop.members) {
            if (!member.successors().contains(header)) continue;
            if (latch != null || member.endKind != End.JUMP || !member.transfers.isEmpty()) return null;
            latch = member;
        }
        if (latch == null || latch.steps.isEmpty()) return null;
        Step update = latch.steps.getLast();
        if (update.kind != Kind.STORE || update.expression.incrementLocal != update.local
                || Math.abs(update.expression.incrementAmount) != 1) return null;

        // A strict comparison of int values rules out MAX_VALUE before ++
        // and MIN_VALUE before --. The latch must be the only counter write
        // and the only path back to the head, including continue edges.
        int amount = update.expression.incrementAmount;
        int counterOperand = (amount > 0) == comparison.equals("<") ? 0 : 1;
        Value counter = condition.values.get(counterOperand).canonical();
        if (!counter.inline || counter.expression.directLocal != update.local) return null;
        for (Block member : loop.members) {
            for (Step step : member.steps) {
                if (step != update && step.kind == Kind.STORE && step.local == update.local) return null;
            }
        }
        return new CountedLoop(update);
    }

    /**
     * Bound the work between polls, including every branch, without changing memory accesses.
     */
    private boolean boundedLoopBody(Loop loop) {
        return boundedLoopBody(loop, false);
    }

    private boolean boundedCurrentStaticRead(FieldInsnNode field) {
        if((method.bytecode().access & ACC_STATIC) == 0
                || program.platform(field.owner)
                || program.bindings().field(field.owner, field.name, field.desc) != null)
            return false;
        String owner = backend.fieldOwner(field.owner, field.name, field.desc);
        if(!owner.equals(method.id().owner()) || program.platform(owner)
                || program.bindings().field(owner, field.name, field.desc) != null)
            return false;
        ClassNode declaration = program.classes().get(owner);
        return declaration != null && declaration.fields.stream().anyMatch(
                f -> f.name.equals(field.name) && f.desc.equals(field.desc)
                        && (f.access & ACC_STATIC) != 0);
    }

    private boolean localCursorRead(MethodInsnNode call) {
        return call.owner.equals("java/util/Iterator") && entryOperations.containsKey(call);
    }

    // A local entry cursor returns the actual Node, which implements
    // Map.Entry. The same-block requirement excludes alternate producers.
    private boolean localEntryCast(Block current, int index) {
        return index > current.start && instructions.get(index) instanceof TypeInsnNode cast
                && cast.getOpcode() == CHECKCAST && cast.desc.equals("java/util/Map$Entry")
                && instructions.get(index - 1) instanceof MethodInsnNode next
                && next.name.equals("next") && entryOperations.containsKey(next);
    }

    private boolean boundedLoopBody(Loop loop, boolean managedEffects) {
        return boundedLoopBody(loop, managedEffects, null);
    }

    private boolean boundedLoopBody(Loop loop, boolean managedEffects, Set<String> eagerPollConditions) {
        // Preserve existing synchronized-loop eligibility without extending its proof.
        if(managedEffects && (method.bytecode().access & ACC_SYNCHRONIZED) != 0)
            return boundedLoopBody(loop, false);
        if(!method.bytecode().tryCatchBlocks.isEmpty()
                || !monitorEntries.isEmpty()
                || !exitLabels.isEmpty()) return false;
        for(Block header : loops.keySet())
            if(header != loop.header && loop.members.contains(header)) return false;
        int count = 0;
        for(Block member : loop.members) {
            for(int i = member.start; i < member.end; ++i) {
                if(++count > 256) return false;
                AbstractInsnNode instruction = instructions.get(i);
                int opcode = instruction.getOpcode();
                if(boundedIntrinsic(instruction)) continue;
                if(managedEffects && !entryOperations.isEmpty()
                        && instruction instanceof TypeInsnNode cast && opcode == CHECKCAST
                        && (localEntryCast(member, i) || backend.exactTypeCheck(cast.desc))) continue;
                if(managedEffects && instruction instanceof MethodInsnNode call) {
                    // Only the lowered iterator operations have constant work
                    // on success. A failure exits this handler-free method.
                    if(localCursorRead(call)) {
                        if((count += 16) > 256) return false;
                        continue;
                    }
                    int work = backend.boundedCallWork(method.id(), call);
                    if(work == 0) work = backend.cooperativeCallWork(method.id(), call);
                    if(work == 0 && backend.selectLoopHash(call)) {
                        // The dispatcher accepts at most 32 operations per
                        // leaf. Charge for the type switch and hash attempt too.
                        loopHashes.add(call);
                        work = 40;
                    }
                    if(work == 0 || (count += work) > 256) return false;
                    continue;
                }
                // Static entry has initialized its actual declaring class. Keep every
                // read (including volatile reads) in place; this is only a work proof.
                if(managedEffects && instruction instanceof FieldInsnNode field && opcode == GETSTATIC
                        && boundedCurrentStaticRead(field))
                    continue;
                if(instruction instanceof FieldInsnNode field && opcode == GETSTATIC && field.desc.startsWith("[")
                        && invariantStaticArray(backend.fieldOwner(field.owner, field.name, field.desc),
                        field.name, field.desc)) continue;
                if(opcode == JSR || opcode == RET) return false;
                if(opcode == AASTORE && !backend.boundedReferenceStore(method.id(), instruction)) {
                    // Only a poll budget can be conditional. A covariant
                    // destination still polls every iteration and performs
                    // all original store checks, including exception order.
                    if(eagerPollConditions == null) return false;
                    Expr store = checkedReferenceStores.get(instruction);
                    if(store == null) return false;
                    String view = arrayViews.get(arrayViewKey(store.values.getFirst(), store.arrayElement));
                    if(view == null) return false;
                    eagerPollConditions.add("!" + view + ".accepts_all()");
                }
                if(opcode > RETURN
                        && opcode != GETFIELD
                        && opcode != PUTFIELD
                        && opcode != ARRAYLENGTH) return false;
                if(instruction instanceof LdcInsnNode constant
                        && !(constant.cst instanceof Number)) return false;
                if(instruction instanceof JumpInsnNode jump) {
                    int target = positions.get(jump.label);
                    if(target <= i && target != loop.header.start) return false;
                }
                if(instruction instanceof TableSwitchInsnNode selection) {
                    if(positions.get(selection.dflt) <= i) return false;
                    for(LabelNode label : selection.labels)
                        if(positions.get(label) <= i) return false;
                }
                if(instruction instanceof LookupSwitchInsnNode selection) {
                    if(positions.get(selection.dflt) <= i) return false;
                    for(LabelNode label : selection.labels)
                        if(positions.get(label) <= i) return false;
                }
            }
        }
        return true;
    }

    private record Handler(Block entry, List<String> types) {
    }

    private record Protection(Block entry, int end, List<Handler> handlers, int order) {
        boolean contains(Block block) {
            return block != null && block.start >= entry.start && block.start < end;
        }
    }

    private record Selection(Block exit, Set<Block> labels, Block entry, Loop enclosingLoop) {
    }

    private record Context(
            Loop loop,
            List<Protection> protections,
            Selection selection,
            List<MonitorRegion> monitors,
            Context parent) {
        static final Context EMPTY = new Context(null, List.of(), null, List.of(), null);

        Context inside(Protection protection) {
            var nested = new ArrayList<>(protections);
            nested.add(protection);
            return new Context(loop, nested, selection, monitors, this);
        }

        Context inside(Loop nested) {
            return new Context(nested, protections, selection, monitors, this);
        }

        Context inside(Selection nested) {
            return new Context(loop, protections, nested, monitors, this);
        }

        Context inside(MonitorRegion monitor) {
            var nested = new ArrayList<>(monitors);
            nested.add(monitor);
            return new Context(loop, protections, selection, nested, this);
        }
    }

    private void prepareProtections() {
        var groups = new LinkedHashMap<String, List<TryCatchBlockNode>>();
        for(TryCatchBlockNode handler : exceptionTable) {
            int start = positions.get(handler.start), end = positions.get(handler.end);
            if(blockAt.get(start) == null) continue;
            if(splitExceptionRegions && harmlessInterval(start, end)) continue;
            groups.computeIfAbsent(start + ":" + end, ignored -> new ArrayList<>()).add(handler);
        }
        for(var entries : groups.values()) {
            var handlers = new ArrayList<Handler>();
            for(TryCatchBlockNode entry : entries) {
                Block target = blockAt.get(positions.get(entry.handler));
                if(target == null || target.inputs.size() != 1)
                    fail("exception handler has an invalid entry frame");
                handlerEntries.add(target);
                // Adjacent multi-catch entries share one body. Keep exception-table order.
                if(!handlers.isEmpty() && handlers.getLast().entry == target)
                    handlers.getLast().types.add(entry.type);
                else
                    handlers.add(
                            new Handler(
                                    target, new ArrayList<>(Collections.singleton(entry.type))));
            }
            protections.add(
                    new Protection(
                            blockAt.get(positions.get(entries.getFirst().start)),
                            positions.get(entries.getFirst().end),
                            handlers,
                            method.bytecode().tryCatchBlocks.indexOf(entries.getFirst())));
        }
        protections.sort(
                Comparator.comparingInt((Protection p) -> p.entry.start)
                        .thenComparing(Comparator.comparingInt(Protection::end).reversed()));
        if(splitExceptionRegions)
            return; // Preserve the original table order at each throwing block.
        for(int i = 0; i < protections.size(); ++i) {
            Protection first = protections.get(i);
            for(int j = i + 1; j < protections.size(); ++j) {
                Protection second = protections.get(j);
                if(second.entry.start < first.end && second.end > first.end)
                    fail("overlapping exception intervals cannot be nested safely");
                // An outer interval must appear after its inner interval in the JVM
                // table; otherwise it would intercept exceptions before the inner catch.
                if(second.entry.start < first.end && second.end <= first.end) {
                    int outer = first.order, inner = second.order;
                    if(outer < inner)
                        fail("exception-table precedence differs from lexical nesting");
                }
            }
        }
        // javac excludes return instructions from protected ranges and emits
        // another range around the exceptional copy of a finally block. Rejoin
        // identical handlers only across instructions that cannot throw.
        boolean changed;
        do {
            changed = false;
            outer:
            for(int i = 0; i < protections.size(); ++i)
                for(int j = i + 1; j < protections.size(); ++j) {
                    Protection first = protections.get(i), second = protections.get(j);
                    if(first.end > second.entry.start || !first.handlers.equals(second.handlers))
                        continue;
                    boolean safeGap = true;
                    for(int n = first.end; n < second.entry.start; ++n)
                        if(!nonThrowingGap(instructions.get(n).getOpcode())) {
                            safeGap = false;
                            break;
                        }
                    if(!safeGap) continue;
                    protections.set(
                            i,
                            new Protection(first.entry, second.end, first.handlers, first.order));
                    protections.remove(j);
                    changed = true;
                    break outer;
                }
        } while(changed);
        protections.sort(
                Comparator.comparingInt((Protection p) -> p.entry.start)
                        .thenComparing(Comparator.comparingInt(Protection::end).reversed()));
        for(int i = 0; i < protections.size(); ++i)
            for(int j = i + 1; j < protections.size(); ++j) {
                Protection first = protections.get(i), second = protections.get(j);
                if(second.entry.start < first.end && second.end > first.end)
                    fail("disjoint exception intervals cannot be combined into lexical regions");
            }
    }

    private boolean harmlessInterval(int start, int end) {
        for(int i = start; i < end; ++i) {
            int opcode = instructions.get(i).getOpcode();
            if(!nonThrowingGap(opcode)
                    && !(opcode >= IFEQ && opcode <= LOOKUPSWITCH)
                    && opcode != IFNULL
                    && opcode != IFNONNULL) return false;
        }
        return true;
    }

    private static boolean nonThrowingGap(int opcode) {
        return opcode == NOP
                || opcode >= ACONST_NULL && opcode <= SIPUSH
                || opcode >= ILOAD && opcode <= ALOAD
                || opcode >= ISTORE && opcode <= ASTORE
                || opcode >= POP && opcode <= SWAP
                || opcode == IINC
                || opcode == GOTO
                || opcode >= IRETURN && opcode <= RETURN;
    }

    private void bypassEmptyJumps() {
        Block entry = skipEmptyJumps(blocks.getFirst());
        for(Block current : blocks) {
            var transfers = new HashMap<Block, List<Step>>();
            current.transfers.forEach(
                    (target, copies) -> transfers.put(skipEmptyJumps(target), copies));
            current.transfers.clear();
            current.transfers.putAll(transfers);
            current.yes = skipEmptyJumps(current.yes);
            current.no = skipEmptyJumps(current.no);
            current.cases.replaceAll((key, target) -> skipEmptyJumps(target));
        }
        Set<Block> reachable = new HashSet<>();
        var pending = new ArrayDeque<Block>();
        pending.add(entry);
        pending.addAll(handlerEntries);
        while(!pending.isEmpty()) {
            Block current = pending.removeFirst();
            if(reachable.add(current)) pending.addAll(current.successors());
        }
        blocks.removeIf(b -> !reachable.contains(b));
        blocks.remove(entry);
        blocks.addFirst(entry);
    }

    private Block skipEmptyJumps(Block current) {
        Set<Block> seen = new HashSet<>();
        while(current != null
                && current.endKind == End.JUMP
                && current.steps.isEmpty()
                && !anchor(current)
                && current.yes != null
                && current.yes != current
                && seen.add(current)) current = current.yes;
        return current;
    }

    private boolean anchor(Block block) {
        return monitorEntries.containsKey(block.start)
                || monitorEntries.values().stream().anyMatch(m -> m.end == block.start)
                || handlerEntries.contains(block)
                || protections.stream().anyMatch(p -> p.entry == block || p.end == block.start);
    }

    private Set<Block> controlSuccessors(Block block) {
        Set<Block> result = new HashSet<>(block.successors());
        for(Protection protection : protections)
            if(protection.contains(block))
                for(Handler handler : protection.handlers) result.add(handler.entry);
        return result;
    }

    private void analyzeRegions() {
        Set<Block> all = new HashSet<>(blocks);
        Map<Block, Set<Block>> predecessors = new HashMap<>(), dominators = new HashMap<>();
        for(Block current : blocks) {
            predecessors.put(current, new HashSet<>());
            dominators.put(
                    current,
                    current == blocks.getFirst()
                            ? new HashSet<>(Set.of(current))
                            : new HashSet<>(all));
        }
        // Handler paths participate in loop dominance: a catch that continues
        // the loop is reached through its protected body, not a second entry.
        for(Block current : blocks)
            for(Block next : controlSuccessors(current)) predecessors.get(next).add(current);
        boolean changed;
        do {
            changed = false;
            for(Block current : blocks) {
                if(current == blocks.getFirst()) continue;
                Set<Block> next = new HashSet<>(all);
                for(Block previous : predecessors.get(current))
                    next.retainAll(dominators.get(previous));
                next.add(current);
                if(!next.equals(dominators.get(current))) {
                    dominators.put(current, next);
                    changed = true;
                }
            }
        } while(changed);
        Map<Block, Set<Block>> naturalLoops = new HashMap<>();
        for(Block tail : blocks)
            for(Block head : tail.successors())
                if(dominators.get(tail).contains(head)) {
                    Set<Block> members =
                            naturalLoops.computeIfAbsent(
                                    head, ignored -> new HashSet<>(Set.of(head)));
                    var pending = new ArrayDeque<Block>();
                    pending.add(tail);
                    while(!pending.isEmpty()) {
                        Block member = pending.removeFirst();
                        if(members.add(member)) pending.addAll(predecessors.get(member));
                    }
                }
        for(var entry : naturalLoops.entrySet()) {
            Set<Block> exits = new HashSet<>();
            for(Block member : entry.getValue())
                for(Block next : member.successors())
                    if(!entry.getValue().contains(next)) exits.add(next);
            // A return can first release a monitor acquired inside the loop.
            // Keep that tail inside the monitor's C++ scope instead of turning
            // it into a break followed by an out-of-scope unlock.
            exits.removeIf(
                    exit ->
                            monitorEntries.values().stream()
                                    .anyMatch(
                                            monitor ->
                                                    monitor.contains(exit)
                                                            && !entry.getValue().stream()
                                                            .allMatch(monitor::contains)));
            Block head = entry.getKey();
            // Prefer the lexical loop condition's exit. Other exits can be early
            // returns, throws, or labeled exits to an enclosing loop/switch.
            Block exit =
                    head.endKind == End.IF && exits.contains(head.yes)
                            ? head.yes
                            : head.endKind == End.IF && exits.contains(head.no)
                            ? head.no
                            : exits.stream()
                            .filter(b -> b.start > head.start)
                            .max(Comparator.comparingInt(b -> b.start))
                            .orElse(null);
            List<Block> entries = predecessors.get(head).stream()
                    .filter(previous -> !entry.getValue().contains(previous))
                    .toList();
            loops.put(head, new Loop(head, entry.getValue(), exit, entries));
        }
        Set<Block> universe = new HashSet<>(all);
        universe.add(null); // Synthetic method exit.
        for(Block current : blocks) postdominators.put(current, new HashSet<>(universe));
        postdominators.put(null, new HashSet<>(Collections.singleton(null)));
        do {
            changed = false;
            for(int i = blocks.size() - 1; i >= 0; --i) {
                Block current = blocks.get(i);
                Set<Block> next = new HashSet<>(universe);
                if(current.successors().isEmpty()) next.retainAll(postdominators.get(null));
                else
                    for(Block successor : current.successors())
                        next.retainAll(postdominators.get(successor));
                next.add(current);
                if(!next.equals(postdominators.get(current))) {
                    postdominators.put(current, next);
                    changed = true;
                }
            }
        } while(changed);
    }

    private Node region(Block start, Block stop, Context context, Set<Block> visited) {
        var nodes = new ArrayList<Node>();
        Block current = start;
        Loop active = context.loop;
        while(current != null && current != stop) {
            Node escape = controlExit(current, context, visited);
            if(escape != null) {
                nodes.add(escape);
                break;
            }
            if(!context.protections.isEmpty() && !context.protections.getLast().contains(current))
                fail("control flow leaves a protected interval through multiple regions");
            Loop loop = loops.get(current);
            MonitorRegion monitor = monitorEntries.get(current.start);
            if(monitor != null && context.monitors.contains(monitor)) monitor = null;
            Block entry = current;
            Protection protection =
                    splitExceptionRegions
                            ? null
                            : protections.stream()
                            .filter(
                                    p ->
                                            p.entry == entry
                                                    && !context.protections.contains(p))
                            .findFirst()
                            .orElse(null);
            if(protection != null
                    && (loop == null
                    || loop == active
                    || loop.members.stream().allMatch(protection::contains))) {
                ProtectedNode structured = protectedRegion(protection, context, visited);
                nodes.add(new ExitLabelNode(current));
                nodes.add(structured.node);
                current = structured.next;
                continue;
            }
            if(monitor != null
                    && (loop == null
                    || loop == active
                    || loop.members.stream().allMatch(monitor::contains))) {
                visited.add(current);
                Block exit = blockAt.get(monitor.end);
                Step enter =
                        current.steps.stream()
                                .filter(s -> s.kind == Kind.MONITOR_ENTER)
                                .findFirst()
                                .orElseThrow();
                Node acquisition =
                        splitExceptionRegions
                                ? protectedStatements(
                                current,
                                new TextNode(
                                        monitor.name
                                                + ".lock("
                                                + enter.expression.code()
                                                + ");"),
                                context,
                                visited)
                                : null;
                Node body =
                        edgeRegion(current, current.yes, exit, context.inside(monitor), visited);
                nodes.add(new ExitLabelNode(current));
                nodes.add(new MonitorNode(monitor, current, acquisition, body));
                current = exit;
                continue;
            }
            if(loop != null && loop != active) {
                if(visited.contains(current)) fail("control flow re-enters a structured region");
                boolean testAtHead =
                        protection == null
                                && monitor == null
                                && current.endKind == End.IF
                                && (!splitExceptionRegions
                                || protections.stream().noneMatch(p -> p.contains(entry)))
                                && (current.yes == loop.exit || current.no == loop.exit);
                Node body;
                if(testAtHead) {
                    visited.add(current);
                    Block inside = current.yes == loop.exit ? current.no : current.yes;
                    body = edgeRegion(current, inside, current, context.inside(loop), visited);
                }
                else body = region(current, null, context.inside(loop), visited);
                nodes.add(new LoopNode(loop, body, testAtHead));
                current = loop.exit;
                continue;
            }
            if(!visited.add(current))
                fail(
                        "control flow shares a region that cannot be structured safely at"
                                + " instruction "
                                + current.start);
            if(++emittedBlocks > blocks.size() * 8 + 64)
                fail("shared control-flow tails require excessive duplication");
            if(loop == null && !context.protections.stream().anyMatch(p -> p.entry == entry))
                nodes.add(new ExitLabelNode(current));
            Node statements = new StatementsNode(current.steps);
            nodes.add(
                    splitExceptionRegions
                            ? protectedStatements(current, statements, context, visited)
                            : statements);
            if(current.endKind == End.RETURN) break;
            if(current.endKind == End.JUMP) {
                nodes.add(transfer(current, current.yes));
                current = current.yes;
                continue;
            }
            if(current.endKind == End.SWITCH) {
                ProtectedNode structured = switchRegion(current, context, visited);
                nodes.add(structured.node);
                current = structured.next;
                continue;
            }
            Block join = join(current, context);
            if(stop != null
                    && stop.start > current.start
                    && (join == null || join.start >= stop.start)) join = stop;
            // Short-circuit boolean diamonds can share a small tail before the
            // final merge. Emit that tail in each mutually exclusive arm instead
            // of inventing a jump or evaluating the right operand eagerly.
            Set<Block> thenVisited = new HashSet<>(visited), elseVisited = new HashSet<>(visited);
            if(join == current.yes) {
                Node yes = edgeRegion(current, current.no, join, context, thenVisited);
                Node no = transfer(current, current.yes);
                nodes.add(new IfNode(current, true, yes, empty(no) ? null : no));
            }
            else if(join == current.no) {
                Node yes = edgeRegion(current, current.yes, join, context, thenVisited);
                Node no = transfer(current, current.no);
                nodes.add(new IfNode(current, false, yes, empty(no) ? null : no));
            }
            else {
                // javac usually jumps over the source-level then branch.
                Node yes = edgeRegion(current, current.no, join, context, thenVisited);
                Node no = edgeRegion(current, current.yes, join, context, elseVisited);
                nodes.add(new IfNode(current, true, yes, no));
            }
            visited.addAll(thenVisited);
            visited.addAll(elseVisited);
            current = join;
        }
        return new Sequence(nodes);
    }

    private Node edgeRegion(Block from, Block to, Block stop, Context context, Set<Block> visited) {
        return new Sequence(List.of(transfer(from, to), region(to, stop, context, visited)));
    }

    private Node namedExit(Block target, String hint) {
        exitLabels.computeIfAbsent(target, ignored -> CppNames.unique(hint, usedNames));
        return new NamedExitNode(target);
    }

    private Node controlExit(Block target, Context context, Set<Block> visited) {
        return controlExit(target, context, visited, true);
    }

    private Node controlExit(Block target, Context context, Set<Block> visited, boolean register) {
        for(Context scope = context; scope != null; scope = scope.parent) {
            Selection selection = scope.selection;
            if(selection != null && target == selection.exit)
                return selection == context.selection && context.loop == selection.enclosingLoop
                        ? new TextNode("break;")
                        : register ? namedExit(target, "switch_exit") : new TextNode("");
            Loop loop = scope.loop;
            if(loop == null) continue;
            if(target == loop.header && visited.contains(target))
                return loop == context.loop
                        ? new TextNode("continue;")
                        : register ? namedExit(target, "loop_continue") : new TextNode("");
            if(target == loop.exit)
                return loop == context.loop
                        && (context.selection == null
                        || context.selection.enclosingLoop != loop)
                        ? new TextNode("break;")
                        : register ? namedExit(target, "loop_exit") : new TextNode("");
            if(loop != context.loop
                    && context.loop.exit != null
                    && target.start >= context.loop.exit.start
                    && loop.members.contains(target)
                    && !context.loop.members.contains(target)
                    && target.successors().contains(loop.header))
                return register ? namedExit(target, "loop_continue") : new TextNode("");
        }
        if(context.selection != null
                && context.selection.labels.contains(target)
                && target != context.selection.entry)
            return register ? namedExit(target, "next_case") : new TextNode("");
        return null;
    }

    /**
     * Fragmented javac finally tables cannot always surround a whole C++ region. Protect just the
     * throwing statements in that case; the ordinary CFG still supplies loops and switches. Each
     * catch leaves through the same continuation as the Java handler, outside the protected
     * statements.
     */
    private Node protectedStatements(
            Block current, Node statements, Context context, Set<Block> visited) {
        if(current.steps.stream()
                .noneMatch(
                        s ->
                                s.kind == Kind.MONITOR_ENTER
                                        || s.kind != Kind.EDGE
                                        && s.kind != Kind.CONDITION
                                        && s.expression.mayThrow())) return statements;
        var handlers = new ArrayList<Handler>();
        for(TryCatchBlockNode entry : exceptionTable) {
            if(current.start < positions.get(entry.start)
                    || current.start >= positions.get(entry.end)) continue;
            Block target = blockAt.get(positions.get(entry.handler));
            if(target == current) fail("a throwing handler protects itself");
            if(!handlers.isEmpty() && handlers.getLast().entry == target)
                handlers.getLast().types.add(entry.type);
            else
                handlers.add(
                        new Handler(target, new ArrayList<>(Collections.singleton(entry.type))));
            if(entry.type == null) break;
        }
        if(handlers.isEmpty()) return statements;
        // The branch is emitted after this try block. Values it consumes must
        // outlive the statement scope even when the JVM kept them on one stack.
        var escaping = new HashMap<Value, Integer>();
        if(current.condition != null) current.condition.expression.uses(escaping);
        for(var copies : current.transfers.values())
            for(Step copy : copies) copy.expression.uses(escaping);
        for(Step step : current.steps) {
            if(step.kind == Kind.LET && escaping.containsKey(step.value) && !step.value.shared) {
                step.value.shared = true;
                sharedValues.add(step.value);
            }
        }
        var catches = new ArrayList<CatchNode>();
        for(Handler handler : handlers) {
            var entries = new ArrayList<>(current.successors());
            entries.add(handler.entry);
            Block join = current.successors().isEmpty() ? null : commonSuccessor(entries);
            if(join == handler.entry) join = null;
            var handlerVisited = new HashSet<>(visited);
            handlerVisited.remove(handler.entry);
            Node body = region(handler.entry, join, context, handlerVisited);
            if(join != null) {
                Node exit = controlExit(join, context, visited);
                body =
                        new Sequence(
                                List.of(
                                        body,
                                        exit == null ? namedExit(join, "catch_completed") : exit));
            }
            catches.add(new CatchNode(handler, body));
        }
        return new TryNode(
                statements,
                catches,
                new Sequence(List.of()),
                "",
                CppNames.unique("caught", usedNames));
    }

    private static Node transfer(Block from, Block to) {
        return new TransferNode(from.transfers.getOrDefault(to, List.of()));
    }

    private static boolean empty(Node node) {
        return node instanceof Sequence sequence
                && sequence.nodes.stream().allMatch(ReadableMethodEmitter::empty)
                || node instanceof StatementsNode statements
                && statements.steps.stream()
                .allMatch(s -> s.kind == Kind.EDGE || s.kind == Kind.CONDITION)
                || node instanceof TransferNode transfer && transfer.copies.isEmpty();
    }

    private Block join(Block branch, Context context) {
        Loop active = context.loop;
        if(context.selection != null
                && (branch.yes == context.selection.exit || branch.no == context.selection.exit))
            return branch.yes == context.selection.exit ? branch.no : branch.yes;
        if(active != null && (branch.yes == active.exit || branch.no == active.exit))
            return branch.yes == active.exit ? branch.no : branch.yes;
        if(active != null && (branch.yes == active.header || branch.no == active.header))
            return branch.yes == active.header ? branch.no : branch.yes;
        Set<Block> entered = new HashSet<>();
        for(Context scope = context; scope != null; scope = scope.parent)
            if(scope.loop != null) entered.add(scope.loop.header);
        if(controlExit(branch.yes, context, entered, false) != null) return branch.no;
        if(controlExit(branch.no, context, entered, false) != null) return branch.yes;
        if(branch.yes.start > branch.start && endsBefore(branch.no, branch.yes, new HashMap<>()))
            return branch.yes;
        if(branch.no.start > branch.start && endsBefore(branch.yes, branch.no, new HashMap<>()))
            return branch.no;
        Set<Block> common = new HashSet<>(postdominators.get(branch.yes));
        common.retainAll(postdominators.get(branch.no));
        common.remove(branch);
        common.remove(null);
        return common.stream()
                .max(Comparator.comparingInt(b -> postdominators.get(b).size()))
                .orElse(null);
    }

    private Block commonSuccessor(Collection<Block> entries) {
        if(entries.isEmpty()) return null;
        Set<Block> common = new HashSet<>(postdominators.get(entries.iterator().next()));
        for(Block entry : entries) common.retainAll(postdominators.get(entry));
        common.remove(null);
        return common.stream()
                .max(Comparator.comparingInt(b -> postdominators.get(b).size()))
                .orElse(null);
    }

    private record ProtectedNode(Node node, Block next) {
    }

    private record CatchNode(Handler handler, Node body) {
    }

    private ProtectedNode protectedRegion(
            Protection protection, Context context, Set<Block> visited) {
        for(Handler handler : protection.handlers)
            if(protection.contains(handler.entry))
                fail("exception handler is inside its own protected interval");
        Set<Block> exits = new HashSet<>();
        for(Block current : blocks)
            if(protection.contains(current))
                for(Block next : current.successors())
                    if(!protection.contains(next)) exits.add(next);
        if(exits.size() > 1) fail("exception region has multiple normal exit regions");
        Block normalExit = exits.stream().findFirst().orElse(null);
        var entries = new ArrayList<Block>();
        if(normalExit != null) entries.add(normalExit);
        for(Handler handler : protection.handlers) entries.add(handler.entry);
        Block join = normalExit == null ? null : commonSuccessor(entries);
        if(join == null) join = normalExit;
        // With no normal exit, only the matching handler can continue.
        // End the C++ catch after assigning its Java local so later try
        // blocks do not run inside an unrelated exception handler.
        if(normalExit == null && entries.size() == 1) {
            Block handler = entries.getFirst();
            if(handler.start == protection.end && handler.caughtStore != null) join = handler;
        }
        if(protection.contains(join)) fail("exception region re-enters its protected body");
        Node body = region(protection.entry, normalExit, context.inside(protection), visited);
        Node normalTail = region(normalExit, join, context, visited);
        var catches = new ArrayList<CatchNode>();
        // A shared handler can belong to several disjoint intervals (javac finally).
        // Printing its body in each catch is safe; each execution takes only one edge.
        for(Handler handler : protection.handlers) {
            var handlerVisited = new HashSet<>(visited);
            handlerVisited.remove(handler.entry);
            Node handlerBody = region(handler.entry, join, context, handlerVisited);
            catches.add(new CatchNode(handler, handlerBody));
        }
        return new ProtectedNode(
                new TryNode(
                        body,
                        catches,
                        normalTail,
                        CppNames.unique("try_completed", usedNames),
                        CppNames.unique("caught", usedNames)),
                join);
    }

    private ProtectedNode switchRegion(Block branch, Context context, Set<Block> visited) {
        Set<Block> labels = new HashSet<>(branch.successors());
        Block join = commonSuccessor(labels);
        int lastCase = labels.stream().mapToInt(b -> b.start).max().orElse(branch.start);
        for(Block candidate :
                blocks.stream().sorted(Comparator.comparingInt(b -> b.start)).toList()) {
            if(candidate.start <= lastCase
                    || controlExit(candidate, context, visited, false) != null) continue;
            if(labels.stream()
                    .allMatch(b -> endsAt(b, candidate, context, visited, new HashMap<>()))) {
                join = candidate;
                break;
            }
        }
        // A default label can itself be the continuation for an empty default arm.
        Block continuation = join;
        var ordered =
                labels.stream()
                        .filter(b -> b != continuation)
                        .sorted(Comparator.comparingInt(b -> b.start))
                        .toList();
        var cases = new ArrayList<CaseNode>();
        Set<Block> caseVisited = new HashSet<>(visited);
        for(int i = 0; i < ordered.size(); ++i) {
            Block label = ordered.get(i), next = i + 1 < ordered.size() ? ordered.get(i + 1) : null;
            Context inside = context.inside(new Selection(join, labels, label, context.loop));
            Set<Block> armVisited = new HashSet<>(caseVisited);
            Node body = region(label, next, inside, armVisited);
            if(next != null && !branch.transfers.getOrDefault(next, List.of()).isEmpty())
                body = new Sequence(List.of(body, namedExit(next, "next_case")));
            visited.addAll(armVisited);
            cases.add(new CaseNode(label, body));
        }
        if(labels.contains(join)) cases.add(new CaseNode(join, new TextNode("break;")));
        return new ProtectedNode(new SwitchNode(branch, cases), join);
    }

    private boolean endsAt(
            Block current,
            Block end,
            Context context,
            Set<Block> entered,
            Map<Block, Boolean> results) {
        if(current == end || controlExit(current, context, entered, false) != null) return true;
        if(current == null) return false;
        Boolean result = results.get(current);
        if(result != null) return result;
        // An unfinished visit is a cycle, which cannot guarantee reaching the end.
        results.put(current, false);
        for(Block next : current.successors())
            if(!endsAt(next, end, context, entered, results)) return false;
        results.put(current, true);
        return true;
    }

    private boolean endsBefore(Block current, Block end, Map<Block, Boolean> results) {
        if(current == end) return true;
        if(current == null || current.start >= end.start) return false;
        Boolean result = results.get(current);
        if(result != null) return result;
        results.put(current, false);
        for(Block next : current.successors()) if(!endsBefore(next, end, results)) return false;
        results.put(current, true);
        return true;
    }

    private interface Node {
        void write(Writer out, int indent);
    }

    private record Sequence(List<Node> nodes) implements Node {
        public void write(Writer out, int indent) {
            for(Node node : nodes) node.write(out, indent);
        }
    }

    private record TextNode(String text) implements Node {
        public void write(Writer out, int indent) {
            out.line(indent, text);
        }
    }

    private record ExitLabelNode(Block block) implements Node {
        public void write(Writer out, int indent) {
            out.label(block, indent);
        }
    }

    private record NamedExitNode(Block block) implements Node {
        public void write(Writer out, int indent) {
            out.jump(block, indent);
        }
    }

    private record StatementsNode(List<Step> steps) implements Node {
        public void write(Writer out, int indent) {
            out.activateExceptionalRoots(steps, indent);
            out.writeStoreRegions(steps, indent);
        }

        private static void writeChecked(List<Step> steps, Writer out, int indent) {
            for(Step step : steps) {
                if(step.kind == Kind.CONDITION
                        || step.kind == Kind.EDGE
                        || step.kind == Kind.MONITOR_ENTER) continue;
                if(out.checkedByBufferGuard(step) || out.writeLoopUpdate(step, indent)) continue;
                out.location(indent, step.line);
                if(out.writeGuardedCopy(step, indent) || out.writePackedCopy(step, indent)) continue;
                String expression = step.expression.code();
                switch(step.kind) {
                    case LET -> {
                        if(step.value.shared) out.line(indent, assignment(step.value, expression));
                        else if(step.value.rooted()) out.root(indent, step.value.name, expression);
                        else
                            out.line(
                                    indent,
                                    (type(step.value.type) + " ")
                                            + step.value.name
                                            + " = "
                                            + expression
                                            + ";");
                        out.snapshotArrayViews(step.value, indent);
                    }
                    case STORE -> out.writeStore(step, expression, indent);
                    case RETURN -> out.returnValue(indent, expression);
                    case EFFECT -> out.line(indent, expression + ";");
                    default -> throw new AssertionError();
                }
            }
        }
    }

    private record MonitorNode(MonitorRegion monitor, Block entry, Node acquisition, Node body)
            implements Node {
        public void write(Writer out, int indent) {
            Step enter =
                    entry.steps.stream()
                            .filter(s -> s.kind == Kind.MONITOR_ENTER)
                            .findFirst()
                            .orElseThrow();
            out.line(indent, "{");
            new StatementsNode(entry.steps).write(out, indent + 1);
            out.location(indent + 1, enter.line);
            out.line(
                    indent + 1,
                    "::jnative::MonitorGuard "
                            + monitor.name
                            + (acquisition == null ? "(" + enter.expression.code() + ");" : ";"));
            out.enterScope();
            if(acquisition != null) acquisition.write(out, indent + 1);
            body.write(out, indent + 1);
            out.leaveScope();
            out.line(indent, "}");
            out.reset();
        }
    }

    private static String assignment(Value value, String expression) {
        return value.name
                + (value.rooted() ? ".set(" + expression + ");" : " = " + expression + ";");
    }

    private record TransferNode(List<Step> copies) implements Node {
        public void write(Writer out, int indent) {
            if(copies.isEmpty()) return;
            if(copies.size() == 1) {
                Step copy = copies.getFirst();
                out.line(indent, assignment(copy.value, copy.expression.code()));
                return;
            }
            // Edge copies are simultaneous. Snapshot all RHS values before a loop
            // merge can overwrite one of the values used by another assignment.
            int rootCheckpoint = out.nextRootSlot;
            out.line(indent, "{");
            var incoming = new ArrayList<String>();
            for(int i = 0; i < copies.size(); ++i) {
                Step copy = copies.get(i);
                incoming.add(out.name("incoming"));
                if(copy.value.rooted())
                    out.root(indent + 1, incoming.get(i), copy.expression.code());
                else
                    out.line(
                            indent + 1,
                            type(copy.value.type)
                                    + " "
                                    + incoming.get(i)
                                    + " = "
                                    + copy.expression.code()
                                    + ";");
            }
            for(int i = 0; i < copies.size(); ++i) {
                Step copy = copies.get(i);
                out.line(
                        indent + 1,
                        assignment(
                                copy.value,
                                incoming.get(i) + (copy.value.rooted() ? ".get()" : "")));
            }
            out.line(indent, "}");
            out.nextRootSlot = rootCheckpoint;
        }
    }

    private record CaseNode(Block entry, Node body) {
    }

    private record SwitchNode(Block block, List<CaseNode> cases) implements Node {
        public void write(Writer out, int indent) {
            out.location(indent, block.condition.line);
            out.line(indent, "switch (" + block.condition.expression.code() + ") {");
            for(CaseNode arm : cases) {
                for(var entry : block.cases.entrySet())
                    if(entry.getValue() == arm.entry)
                        out.line(indent + 1, "case " + integer(entry.getKey()) + ":");
                if(block.yes == arm.entry) out.line(indent + 1, "default:");
                out.line(indent + 1, "{");
                out.reset();
                transfer(block, arm.entry).write(out, indent + 2);
                arm.body.write(out, indent + 2);
                out.line(indent + 1, "}");
            }
            out.line(indent, "}");
            out.reset();
        }
    }

    private record TryNode(
            Node body, List<CatchNode> catches, Node normalTail, String completed, String caught)
            implements Node {
        public void write(Writer out, int indent) {
            boolean tail = !empty(normalTail);
            boolean scoped = tail && out.hasLabels();
            if(scoped) {
                out.line(indent++, "{");
                out.enterScope();
            }
            if(tail) out.line(indent, "bool " + completed + " = false;");
            out.line(indent, "try {");
            out.enterScope();
            out.reset();
            body.write(out, indent + 1);
            if(tail) out.line(indent + 1, completed + " = true;");
            out.leaveScope();
            out.line(indent, "} catch (const ::jnative::Thrown& " + caught + ") {");
            out.enterScope();
            boolean catchAll = false;
            boolean direct = catches.getFirst().handler.types.contains(null);
            for(int i = 0; i < catches.size(); ++i) {
                CatchNode arm = catches.get(i);
                catchAll = arm.handler.types.contains(null);
                if(!direct) {
                    String condition =
                            String.join(
                                    " || ",
                                    arm.handler.types.stream()
                                            .filter(Objects::nonNull)
                                            .map(
                                                    t ->
                                                            "::jnative::instance_of("
                                                                    + caught
                                                                    + ".object(), "
                                                                    + out.typeCheckArgument(t)
                                                                    + ")")
                                            .toList());
                    out.line(
                            indent + 1,
                            catchAll
                                    ? "} else {"
                                    : (i == 0 ? "if (" : "} else if (") + condition + ") {");
                }
                int depth = direct ? indent + 1 : indent + 2;
                out.reset();
                Step store = arm.handler.entry.caughtStore;
                if(store == null)
                    out.line(
                            depth,
                            assignment(arm.handler.entry.inputs.getFirst(), caught + ".object()"));
                else {
                    out.location(depth, store.line);
                    out.line(
                            depth,
                            store.local.name
                                    + (store.local.rooted()
                                    ? ".set(" + caught + ".object());"
                                    : " = " + caught + ".object();"));
                }
                arm.body.write(out, depth);
                if(catchAll) break;
            }
            if(!catchAll) {
                out.line(indent + 1, "} else {");
                out.line(indent + 2, "throw;");
            }
            if(!direct) out.line(indent + 1, "}");
            out.leaveScope();
            out.line(indent, "}");
            out.reset();
            if(tail) {
                out.line(indent, "if (" + completed + ") {");
                normalTail.write(out, indent + 1);
                out.line(indent, "}");
                out.reset();
            }
            if(scoped) {
                out.leaveScope();
                out.line(--indent, "}");
            }
        }
    }

    private record IfNode(Block block, boolean invert, Node yes, Node no) implements Node {
        public void write(Writer out, int indent) {
            out.location(indent, block.condition.line);
            Step thenValue = singleTransfer(yes), elseValue = singleTransfer(no);
            if(thenValue != null && elseValue != null && thenValue.value == elseValue.value) {
                String first = thenValue.expression.code(), second = elseValue.expression.code();
                String expression =
                        first.equals("1") && second.equals("0")
                                ? "(" + block.condition(invert) + ")"
                                : first.equals("0") && second.equals("1")
                                ? "(" + block.condition(!invert) + ")"
                                : "("
                                + block.condition(invert)
                                + " ? "
                                + first
                                + " : "
                                + second
                                + ")";
                out.line(indent, assignment(thenValue.value, expression));
                return;
            }
            out.line(indent, "if (" + block.condition(invert) + ") {");
            out.reset();
            // Branch-local FrameRoot destructors run before the sibling branch
            // or continuation. Hoisted locals and outer roots keep their slots.
            int rootCheckpoint = out.nextRootSlot;
            boolean coldCheckpoint = out.coldRootsActive;
            out.enterCollectingBranch(yes, indent + 1);
            yes.write(out, indent + 1);
            out.nextRootSlot = rootCheckpoint;
            out.coldRootsActive = coldCheckpoint;
            if(no != null) {
                out.line(indent, "} else {");
                out.reset();
                out.enterCollectingBranch(no, indent + 1);
                no.write(out, indent + 1);
                out.nextRootSlot = rootCheckpoint;
                out.coldRootsActive = coldCheckpoint;
            }
            out.line(indent, "}");
            out.reset();
        }
    }

    private static Step singleTransfer(Node node) {
        if(node instanceof TransferNode transfer && transfer.copies.size() == 1)
            return transfer.copies.getFirst();
        if(node instanceof Sequence sequence) {
            List<Node> nonempty = sequence.nodes.stream().filter(n -> !empty(n)).toList();
            if(nonempty.size() == 1) return singleTransfer(nonempty.getFirst());
        }
        return null;
    }

    private record LoopNode(Loop loop, Node body, boolean testAtHead) implements Node {
        public void write(Writer out, int indent) {
            Map<ArrayViewKey, String> previousViews = out.beginArrayViews(loop, indent);
            boolean scopedViews = previousViews != null;
            if(scopedViews) ++indent;
            Block header = loop.header;
            boolean simple =
                    testAtHead
                            && header.steps.stream().allMatch(s -> s.kind == Kind.CONDITION)
                            && header.transfers.isEmpty();
            boolean invert = testAtHead && header.yes == loop.exit;
            Map<ArrayViewKey, String> previousLengths = simple ? out.beginLoopLength(loop, indent) : null;
            CountedLoop counted = simple ? out.countedLoop(loop) : null;
            boolean lazy = out.lazyLoop(loop);
            int rootCheckpoint = out.nextRootSlot;
            boolean coldCheckpoint = out.coldRootsActive;
            if(lazy) {
                // Consume the first head test exactly once. A zero-iteration loop
                // neither publishes roots nor constructs the polling object.
                out.location(indent, header.condition.line);
                out.line(indent, "if (" + header.condition(invert) + ") {");
                ++indent;
                out.publishedLazyLoops.add(loop);
            }
            LoopGuard guard = simple ? out.rangeGuard(loop, indent) : null;
            IndexedLoop buffer = out.indexedLoop(loop, counted, guard);
            if(buffer != null) guard = buffer.guard;
            boolean publishAtPoll = lazy && out.directTransfer(loop, counted, buffer);
            if(lazy && !publishAtPoll) out.activateLoopRoots(indent);
            if(guard != null) {
                VectorLoop vector = out.vectorLoop(loop, counted, guard);
                boolean needsFallback = guard.condition != null;
                if(needsFallback) out.line(indent, "if (" + guard.condition
                        + (vector == null ? "" : vector.condition) + ") {");
                if(vector != null) vector.write(out, indent + 1, guard.counter, loop);
                else {
                    out.useUnchecked(guard.arrays, true);
                    out.selectBuffer(buffer);
                    writeGuardedLoop(out, needsFallback ? indent + 1 : indent, invert, guard, lazy, counted, publishAtPoll);
                    out.selectBuffer(null);
                    out.useUnchecked(guard.arrays, false);
                }
                if(needsFallback) {
                    out.line(indent, "} else {");
                    if(publishAtPoll) out.activateLoopRoots(indent + 1);
                    writeLoop(out, indent + 1, simple, invert, true, lazy, counted);
                    out.line(indent, "}");
                }
            }
            else {
                writeLoop(out, indent, simple, invert, true, lazy, counted);
            }
            if(lazy) {
                out.nextRootSlot = rootCheckpoint;
                out.coldRootsActive = coldCheckpoint;
                out.line(--indent, "}");
            }
            if(scopedViews) {
                out.endArrayViews(previousViews);
                out.line(--indent, "}");
            }
            if(previousLengths != null) {
                out.restoreArrayLengths(previousLengths);
            }
            out.reset();
        }

        private void writeLoop(
                Writer out, int indent, boolean simple, boolean invert, boolean budgeted,
                boolean initialTestSatisfied, CountedLoop counted) {
            Block header = loop.header;
            boolean shortLoop = budgeted && simple && out.shortCheckedLoop(loop, counted, invert);
            String pollCheck = budgeted && !shortLoop ? out.loopPollCheck(loop, indent) : null;
            if(shortLoop) out.line(indent, "loop_safepoints.poll();");
            if(simple) out.location(indent, header.condition.line);
            boolean headerUpdate = !initialTestSatisfied && out.canMoveUpdate(counted);
            String condition = simple ? header.condition(invert) : "true";
            if (initialTestSatisfied) out.line(indent, "do {");
            else out.beginLoopBody(indent, condition, counted, headerUpdate, null);
            out.reset();
            if(!shortLoop) out.line(
                    indent + 1,
                    pollCheck == null
                            ? "loop_safepoints.poll();"
                            : "if (" + pollCheck + ") loop_safepoints.poll();");
            if(testAtHead && !simple) {
                new StatementsNode(header.steps).write(out, indent + 1);
                out.location(indent + 1, header.condition.line);
                out.line(indent + 1, "if (" + header.condition(!invert) + ") {");
                transfer(header, loop.exit).write(out, indent + 2);
                out.line(indent + 2, "break;");
                out.line(indent + 1, "}");
            }
            Loop previousPoll = out.polledParent;
            out.polledParent = simple && pollCheck == null && !shortLoop ? loop : null;
            out.writeLoopBody(body, indent + 1, counted, headerUpdate, null);
            out.polledParent = previousPoll;
            if(out.canMoveUpdate(counted) && pollCheck == null && !shortLoop)
                out.repeatListAppend(loop, counted, invert, headerUpdate, indent + 1);
            out.label(header, indent + 1);
            out.line(indent, initialTestSatisfied ? "} while (" + header.condition(invert) + ");" : "}");
            out.reset();
        }

        private void writeGuardedLoop(Writer out, int indent, boolean invert, LoopGuard guard,
                                      boolean initialTestSatisfied, CountedLoop counted, boolean publishAtPoll) {
            // The range proof establishes a positive induction step, stable limit,
            // representable final counter and a bounded body on every path.
            // Rows loaded inside the body never survive the poll at a chunk boundary.
            if(!initialTestSatisfied && out.shortCheckedLoop(loop, counted, invert)) {
                out.line(indent, "loop_safepoints.poll();");
                out.beginLoopBody(indent, loop.header.condition(invert), counted, true, null);
                out.reset();
                out.writeLoopBody(body, indent + 1, counted, true, null);
                out.line(indent, "}");
                out.reset();
                return;
            }
            String end = out.name("chunk_end");
            boolean headerUpdate = out.canMoveUpdate(counted);
            String transfer = headerUpdate ? out.floatTransfer(loop, guard, counted, end) : null;
            // A complete direct transfer is bounded, just like the bulk
            // array helpers. Other Java bodies retain their 64-step budget.
            long span = transfer == null ? 64 * guard.step : 1024;
            if(headerUpdate && !initialTestSatisfied && !publishAtPoll)
                out.repeatPointwiseFloats(loop, counted, guard, indent);
            out.line(indent, initialTestSatisfied ? "do {"
                    : "while (" + loop.header.condition(invert) + ") {");
            if(publishAtPoll) out.pollWithRoots(indent + 1);
            else out.line(indent + 1, "loop_safepoints.poll();");
            ArrayCursor cursor = headerUpdate ? out.arrayCursor(guard, counted, indent + 1) : null;
            FloatIntSum reduction = headerUpdate && cursor == null ? out.floatIntSum(loop, guard, counted) : null;
            // Without a second mutator there is no asynchronous request to
            // check halfway through these range-proven loops. A float-to-int
            // sum of at most INT_MAX elements always fits its int64 subtotal.
            // Leave copying and cursor transfers bounded.
            boolean privateInts = guard.step == 1 && !guard.arrays.isEmpty()
                    && guard.arrays.stream().allMatch(a -> a.confined && a.element.equals("std::int32_t"));
            if(!publishAtPoll && transfer == null && (privateInts || reduction != null
                    || guard.arrays.stream().anyMatch(a -> a.element.equals("::jnative::Object*")))) {
                out.line(indent + 1, "const std::int32_t " + end + " = loop_safepoints.chunk_end("
                        + guard.counter.read() + ", " + span + "LL, " + guard.end + ");");
            } else {
                out.line(indent + 1, "const std::int32_t " + end
                        + " = static_cast<std::int32_t>(std::min<std::int64_t>(static_cast<std::int64_t>("
                        + guard.counter.read() + ") + " + span + "LL, " + guard.end + "));");
            }
            Local sum = cursor == null ? null : cursor.prefixAccumulator(loop, counted);
            String gather = cursor == null ? null : out.indexedSum(loop, counted, cursor, end);
            if(transfer != null) {
                out.line(indent + 1, transfer);
                out.line(indent + 1, guard.counter.name + " = " + end + ";");
            } else if(gather != null) {
                out.line(indent + 1, gather);
            } else if(reduction != null) {
                Local accumulator = reduction.accumulator;
                out.line(indent + 1, accumulator.name + " = ::jnative::sum_float_as_int(" + accumulator.read()
                        + ", " + reduction.source + ", " + end + " - " + guard.counter.read() + ");");
                out.line(indent + 1, guard.counter.name + " = " + end + ";");
            } else if(sum != null) {
                out.line(indent + 1, sum.name + " = ::jnative::prefix_sum_i32(" + cursor.pointer + ", "
                        + end + " - " + guard.counter.read() + ", " + sum.read() + ");");
                out.line(indent + 1, guard.counter.name + " = " + end + ";");
            } else {
                if(headerUpdate && cursor == null) {
                    out.writePointwiseFloats(loop, counted, guard, end, indent + 1);
                    out.writeIntegerVectors(loop, counted, guard, end, indent + 1);
                }
                out.beginLoopBody(indent + 1, guard.counter.read() + " < " + end, counted, headerUpdate, cursor);
                out.reset();
                out.writeLoopBody(body, indent + 2, counted, headerUpdate, cursor);
                out.line(indent + 1, "}");
            }
            out.line(indent, initialTestSatisfied ? "} while (" + loop.header.condition(invert) + ");" : "}");
            out.reset();
        }
    }

    private record ArrayViewKey(
            Local local,
            String field,
            String hint,
            String element,
            boolean confined,
            boolean ordinary,
            boolean stableReference,
            Value snapshot) {
        String source() {
            return local != null
                    ? local.read()
                    : snapshot != null
                    ? snapshot.name + (snapshot.rooted() ? ".get()" : "")
                    : field;
        }

        String declaration() {
            return element.equals("::jnative::Object*") ? "const ::jnative::ReferenceArrayView "
                    : (confined ? "const ::jnative::ConfinedArrayView<" : "const ::jnative::PrimitiveArrayView<")
                    + element + (confined ? "" : ordinary ? ", false" : ", true") + "> ";
        }
    }

    private static ArrayViewKey arrayViewKey(Value value, String element) {
        Value canonical = value.canonical();
        if(canonical.expression != null && canonical.expression.invariantArray != null)
            return new ArrayViewKey(
                    null,
                    canonical.expression.invariantArray,
                    canonical.expression.invariantArrayName,
                    element,
                    canonical.expression.confinedArray,
                    canonical.expression.ordinaryArray,
                    canonical.expression.stableArrayReference,
                    null);
        if(!canonical.inline && !canonical.shared && canonical.expression != null)
            return new ArrayViewKey(
                    null,
                    null,
                    canonical.name,
                    element,
                    canonical.expression.confinedArray,
                    canonical.expression.ordinaryArray,
                    false,
                    canonical);
        return canonical.inline
                && canonical.expression != null
                && canonical.expression.directLocal != null
                ? new ArrayViewKey(
                canonical.expression.directLocal,
                null,
                canonical.expression.directLocal.name,
                element,
                canonical.expression.confinedArray,
                canonical.expression.ordinaryArray,
                true,
                null)
                : null;
    }

    private ArrayViewKey cachedArrayView(Value array) {
        for(ArrayViewKey key : arrayViews.keySet())
            if(key.equals(arrayViewKey(array, key.element))) return key;
        return null;
    }

    private static void collectArrayViews(Expr expression, Set<ArrayViewKey> views) {
        if(expression.arrayElement != null) {
            ArrayViewKey key = arrayViewKey(expression.values.getFirst(), expression.arrayElement);
            if(key != null) views.add(key);
        }
        for(Value value : expression.values)
            if(value.inline && value.expression != null)
                collectArrayViews(value.expression, views);
    }

    private static void countArrayViews(Expr expression, Map<ArrayViewKey, Integer> views) {
        if(expression.arrayElement != null) {
            ArrayViewKey key = arrayViewKey(expression.values.getFirst(), expression.arrayElement);
            if(key != null) views.merge(key, 1, Integer::sum);
        }
        for(Value value : expression.values)
            if(value.inline && value.expression != null) countArrayViews(value.expression, views);
    }

    // Affine expressions describe one execution of a loop body, including forward branches.
    // Their deliberately small coefficients keep all generated guard arithmetic in int64 range.
    private record Affine(Map<Local, Long> terms, long constant) {
        static Affine local(Local local) {
            return new Affine(Map.of(local, 1L), 0);
        }

        static Affine constant(long value) {
            return new Affine(Map.of(), value);
        }

        Affine add(Affine other, long scale) {
            if(other == null) return null;
            try {
                Map<Local, Long> next = new LinkedHashMap<>(terms);
                for(var term : other.terms.entrySet()) {
                    long value =
                            Math.addExact(
                                    next.getOrDefault(term.getKey(), 0L),
                                    Math.multiplyExact(term.getValue(), scale));
                    if(value == 0) next.remove(term.getKey());
                    else next.put(term.getKey(), value);
                }
                long value = Math.addExact(constant, Math.multiplyExact(other.constant, scale));
                long weight = 0;
                for(long coefficient : next.values()) {
                    if(coefficient < -(1L << 20) || coefficient > (1L << 20)) return null;
                    weight = Math.addExact(weight, Math.abs(coefficient));
                }
                return value >= -(1L << 40) && value <= (1L << 40) && weight <= (1L << 20)
                        ? new Affine(next, value)
                        : null;
            } catch(ArithmeticException overflow) {
                return null;
            }
        }

        String code() {
            var pieces = new ArrayList<String>();
            for(var term : terms.entrySet()) {
                pieces.add(
                        "static_cast<std::int64_t>("
                                + term.getKey().read()
                                + ")"
                                + (term.getValue() == 1 ? "" : " * " + term.getValue() + "LL"));
            }
            if(constant != 0 || pieces.isEmpty()) pieces.add(constant + "LL");
            return "(" + String.join(" + ", pieces) + ")";
        }
    }

    private record AccessRange(ArrayViewKey array, Affine index, Long mask) {
    }

    private record StridedRange(Affine first, Affine last, long stride) {
    }

    private record ArrayRange(long mask, List<StridedRange> spans, boolean counterOnly) {
    }

    private record LoopRangePlan(Affine counter, Affine limit, Value lengthArray, boolean inclusive, long step,
                                 Map<ArrayViewKey, ArrayRange> arrays) {
    }

    private record LoopGuard(String condition, Set<ArrayViewKey> arrays, Local counter, String end, long step) {
    }

    private record IndexedLoop(MethodInsnNode call, IndexedBufferAccess access, String pointer, LoopGuard guard) {}

    private record FloatIntSum(Local accumulator, String source) {}

    private record VectorLoop(String condition, List<String> lines, Step index) {
        void write(Writer out, int indent, Local counter, Loop loop) {
            if(!out.polledBeforeVector(loop)) out.line(indent, "loop_safepoints.poll();");
            for(String line : lines) out.line(indent, line);
            // The last assignment to an index temporary can be live after the loop.
            if(index != null) {
                out.line(indent, counter.name + " = 3;");
                out.writeStore(index, index.expression.code(), indent);
            }
            out.line(indent, counter.name + " = 4;");
        }
    }

    private static boolean reads(Value value, Local local) {
        Expr expression = inlined(value);
        return expression != null && expression.directLocal == local;
    }

    private static Expr inlined(Value value) {
        Value canonical = value.canonical();
        return canonical.inline ? canonical.expression : null;
    }

    private record ArrayCursor(ArrayViewKey array, Local counter, String pointer) {
        boolean matches(ArrayViewKey key, Value index) {
            Value value = index.canonical();
            return array.equals(key) && value.inline && value.expression != null && value.expression.directLocal == counter;
        }

        // Match the complete lowered body: sum += a[i]; a[i] = sum; ++i.
        // The cursor already proves a confined payload and the whole chunk's bounds.
        Local prefixAccumulator(Loop loop, CountedLoop counted) {
            if(!array.element.equals("std::int32_t") || loop.members.size() != 2
                    || counted.update.expression.incrementAmount != 1) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            if(body.steps.size() != 3 || body.steps.getLast() != counted.update) return null;
            Step accumulate = body.steps.getFirst(), store = body.steps.get(1);
            if(accumulate.kind != Kind.STORE || !accumulate.expression.passThrough
                    || accumulate.local == counter || !accumulate.local.type.equals(Type.INT_TYPE)
                    || store.kind != Kind.EFFECT || !access(store.expression, true)
                    || !reads(store.expression.values.get(2), accumulate.local)) return null;
            Expr add = inlined(accumulate.expression.values.getFirst());
            if(add == null || add.integerOperation != IADD) return null;
            Value left = add.values.getFirst(), right = add.values.getLast();
            return (reads(left, accumulate.local) && access(inlined(right), false))
                    || (reads(right, accumulate.local) && access(inlined(left), false))
                    ? accumulate.local : null;
        }

        private boolean access(Expr expression, boolean store) {
            return expression != null && expression.arrayStore == store && array.element.equals(expression.arrayElement)
                    && matches(arrayViewKey(expression.values.getFirst(), array.element), expression.values.get(1));
        }
    }

    private record StoreIndex(ArrayViewKey array, Local base, int offset) {
    }

    private record StoreRegion(int end, ArrayViewKey array, Local base, int minimum, int maximum,
                               int stores, boolean bounded) {
        String bound(int offset) {
            // Test the mathematical index. A wrapped Java index keeps its checked
            // path unless the mathematical result is itself within the array.
            return base == null ? Integer.toString(offset)
                    : Affine.local(base).add(Affine.constant(offset), 1).code();
        }
    }

    private static final class RangeState {
        final Map<Local, Affine> locals = new HashMap<>();
        final Map<Value, Affine> values = new IdentityHashMap<>();
        final Map<Local, Long> localMasks = new HashMap<>();
        final Map<Value, Long> valueMasks = new IdentityHashMap<>();
        final List<AccessRange> ranges = new ArrayList<>();

        RangeState copy() {
            RangeState result = new RangeState();
            result.locals.putAll(locals);
            result.values.putAll(values);
            result.localMasks.putAll(localMasks);
            result.valueMasks.putAll(valueMasks);
            return result;
        }

        void merge(RangeState other) {
            Set<Local> assigned = new HashSet<>(locals.keySet());
            assigned.addAll(other.locals.keySet());
            for(Local local : assigned)
                if(!Objects.equals(local(local), other.local(local))) locals.put(local, null);
            Set<Value> defined = new HashSet<>(values.keySet());
            defined.addAll(other.values.keySet());
            for(Value value : defined)
                if(!Objects.equals(values.get(value), other.values.get(value)))
                    values.put(value, null);
            localMasks.keySet().removeIf(local -> !Objects.equals(localMasks.get(local), other.localMasks.get(local)));
            valueMasks.keySet().removeIf(value -> !Objects.equals(valueMasks.get(value), other.valueMasks.get(value)));
        }

        Affine local(Local local) {
            return local.type.equals(Type.INT_TYPE)
                    ? locals.getOrDefault(local, Affine.local(local))
                    : null;
        }

        Affine value(Value value) {
            value = value.canonical();
            return value.inline ? expression(value.expression) : values.get(value);
        }

        Affine expression(Expr expression) {
            if(expression == null) return null;
            if(expression.integerConstant != null)
                return Affine.constant(expression.integerConstant);
            if(expression.directLocal != null) return local(expression.directLocal);
            if(expression.incrementLocal != null) {
                Affine previous = local(expression.incrementLocal);
                return previous == null
                        ? null
                        : previous.add(Affine.constant(expression.incrementAmount), 1);
            }
            if(expression.passThrough) return value(expression.values.getFirst());
            if(expression.integerOperation == IADD
                    || expression.integerOperation == ISUB
                    || expression.integerOperation == IMUL) {
                Affine left = value(expression.values.get(0)),
                        right = value(expression.values.get(1));
                if(left == null || right == null) return null;
                if(expression.integerOperation != IMUL)
                    return left.add(right, expression.integerOperation == IADD ? 1 : -1);
                if(left.terms.isEmpty()) return Affine.constant(0).add(right, left.constant);
                if(right.terms.isEmpty()) return Affine.constant(0).add(left, right.constant);
            }
            return null;
        }

        Long mask(Value value) {
            value = value.canonical();
            return value.inline ? mask(value.expression) : valueMasks.get(value);
        }

        Long mask(Expr expression) {
            if(expression == null) return null;
            if(expression.directLocal != null) return localMasks.get(expression.directLocal);
            if(expression.passThrough) return mask(expression.values.getFirst());
            if(expression.integerOperation == IAND) {
                for(Value operand : expression.values) {
                    Affine constant = value(operand);
                    if(constant != null && constant.terms.isEmpty()
                            && constant.constant >= 0 && constant.constant <= Integer.MAX_VALUE)
                        return constant.constant;
                }
            }
            return null;
        }

        void accesses(Expr expression) {
            if(expression.arrayElement != null) {
                ArrayViewKey key =
                        arrayViewKey(expression.values.getFirst(), expression.arrayElement);
                if(key != null) ranges.add(new AccessRange(key, value(expression.values.get(1)),
                        mask(expression.values.get(1))));
            }
            for(Value value : expression.values)
                if(value.inline && value.expression != null) accesses(value.expression);
        }

        void step(Step step) {
            accesses(step.expression);
            Affine result = expression(step.expression);
            if(step.kind == Kind.LET) {
                values.put(step.value.canonical(), result);
                valueMasks.put(step.value.canonical(), mask(step.expression));
            }
            if(step.kind == Kind.STORE) {
                locals.put(step.local, result);
                localMasks.put(step.local, mask(step.expression));
            }
        }

        Long stride(Affine index) {
            if(index == null) return null;
            long stride = 0;
            for(var term : index.terms.entrySet()) {
                Affine end = local(term.getKey());
                Affine delta = end == null ? null : end.add(Affine.local(term.getKey()), -1);
                if(delta == null
                        || !delta.terms.isEmpty()
                        || Math.abs(delta.constant) > (1L << 20)) return null;
                stride += term.getValue() * delta.constant;
            }
            return Math.abs(stride) <= (1L << 20) ? stride : null;
        }
    }

    /**
     * Joins forward paths once, keeping only affine values agreed on by every predecessor.
     */
    private static RangeState loopRanges(Loop loop) {
        Block entry = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
        Map<Block, Integer> pending = new LinkedHashMap<>();
        for(Block member : loop.members) {
            if(member == loop.header) continue;
            if(member.endKind != End.JUMP && member.endKind != End.IF) return null;
            // A ternary can carry a primitive result to a forward join on
            // the operand stack. EDGE uses are already scanned in steps.
            // Their shared destinations have no affine value, so indexes
            // and increments depending on them retain checked execution.
            if(member.transfers.containsKey(loop.header)) return null;
            for(var copies : member.transfers.values())
                for(Step copy : copies)
                    if(reference(copy.value.type)) return null;
            pending.put(member, 0);
        }
        for(Block member : pending.keySet()) {
            for(Block next : new LinkedHashSet<>(member.successors())) {
                if(next == loop.header) continue;
                if(!pending.containsKey(next)) return null;
                pending.put(next, pending.get(next) + 1);
            }
        }
        if(!Integer.valueOf(0).equals(pending.get(entry))) return null;
        Map<Block, RangeState> incoming = new HashMap<>();
        incoming.put(entry, new RangeState());
        ArrayDeque<Block> ready = new ArrayDeque<>();
        ready.add(entry);
        List<AccessRange> accesses = new ArrayList<>();
        RangeState backedge = null;
        int processed = 0;
        while(!ready.isEmpty()) {
            Block member = ready.removeFirst();
            RangeState state = incoming.get(member);
            for(Step step : member.steps) state.step(step);
            if(member.condition != null) state.accesses(member.condition.expression);
            accesses.addAll(state.ranges);
            ++processed;
            for(Block next : new LinkedHashSet<>(member.successors())) {
                if(next == loop.header) {
                    if(backedge == null) backedge = state.copy();
                    else backedge.merge(state);
                }
                else {
                    if(!incoming.containsKey(next)) incoming.put(next, state.copy());
                    else incoming.get(next).merge(state);
                    int remaining = pending.get(next) - 1;
                    pending.put(next, remaining);
                    if(remaining == 0) ready.add(next);
                }
            }
        }
        // Reject inner cycles and early exits. All backedges must agree on the step.
        if(processed != pending.size() || backedge == null) return null;
        backedge.ranges.addAll(accesses);
        return backedge;
    }

    private void planLoopRanges() {
        for (Loop loop : loops.values()) {
            LoopRangePlan plan = loopRangePlan(loop);
            if (plan != null) loopRangePlans.put(loop, plan);
        }
    }

    private LoopRangePlan loopRangePlan(Loop loop) {
        Block header = loop.header;
        if (header.endKind != End.IF || loop.exit == null || (header.yes != loop.exit && header.no != loop.exit)
                || !header.transfers.isEmpty() || header.steps.stream().anyMatch(step -> step.kind != Kind.CONDITION))
            return null;
        Expr condition = header.condition.expression;
        if (condition.comparisonOperator == null) return null;
        String comparison = header.yes == loop.exit
                ? inverseComparison(condition.comparisonOperator) : condition.comparisonOperator;
        if (!comparison.equals("<") && !comparison.equals("<=")) return null;
        boolean restricted = !boundedLoopBody(loop);
        if (restricted && !boundedLoopBody(loop, true)) return null;

        RangeState head = new RangeState();
        Affine counter = head.value(condition.values.get(0)), limit = head.value(condition.values.get(1));
        Value testedLimit = condition.values.get(1).canonical();
        Value lengthArray = testedLimit.inline && testedLimit.expression.arrayLength
                ? testedLimit.expression.values.getFirst() : null;
        if (!unitLocal(counter) || limit == null && lengthArray == null) return null;
        RangeState body = loopRanges(loop);
        Long step = body == null ? null : body.stride(counter);
        if (step == null || step <= 0) return null;
        // A bound such as row + width - 1 is invariant only if the body
        // leaves every contributing local unchanged.
        if (limit != null && limit.terms.keySet().stream().anyMatch(body.locals::containsKey)) return null;

        Map<ArrayViewKey, List<AccessRange>> accesses = new LinkedHashMap<>();
        Set<ArrayViewKey> rejected = new HashSet<>();
        for (AccessRange range : body.ranges) {
            if (restricted && (!range.array.stableReference
                    || range.array.local != null && body.locals.containsKey(range.array.local))) continue;
            if (range.mask == null && body.stride(range.index) == null) rejected.add(range.array);
            else accesses.computeIfAbsent(range.array, ignored -> new ArrayList<>()).add(range);
        }
        accesses.keySet().removeAll(rejected);
        if (accesses.isEmpty()) return null;
        Map<ArrayViewKey, ArrayRange> arrays = new LinkedHashMap<>();
        accesses.forEach((array, ranges) -> arrays.put(array, arrayRange(body, counter, ranges)));
        return new LoopRangePlan(counter, limit, lengthArray, comparison.equals("<="), step, arrays);
    }

    private static boolean unitLocal(Affine affine) {
        return affine != null && affine.constant == 0 && affine.terms.size() == 1
                && affine.terms.values().iterator().next() == 1L;
    }

    private static ArrayRange arrayRange(RangeState state, Affine counter, List<AccessRange> accesses) {
        Map<Map<Local, Long>, long[]> spans = new LinkedHashMap<>();
        long mask = -1;
        boolean counterOnly = true;
        for (AccessRange access : accesses) {
            if (access.mask != null) {
                mask = Math.max(mask, access.mask);
                counterOnly = false;
                continue;
            }
            counterOnly &= access.index.equals(counter);
            long offset = access.index.constant;
            long[] span = spans.computeIfAbsent(access.index.terms, ignored -> new long[]{offset, offset});
            span[0] = Math.min(span[0], offset);
            span[1] = Math.max(span[1], offset);
        }
        var ranges = new ArrayList<StridedRange>();
        spans.forEach((terms, span) -> {
            Affine low = new Affine(terms, span[0]), high = new Affine(terms, span[1]);
            long stride = state.stride(low);
            ranges.add(stride < 0 ? new StridedRange(high, low, stride) : new StridedRange(low, high, stride));
        });
        return new ArrayRange(mask, List.copyOf(ranges), counterOnly);
    }

    private final class Writer {
        String typeCheckArgument(String type) {
            return backend.typeCheckArgument(type);
        }

        final StringBuilder out;
        final Set<Block> labels = new HashSet<>();
        final List<Object> scopes = new ArrayList<>();
        final Map<Block, Set<Object>> destinations = new HashMap<>();
        final Map<Block, List<Set<Object>>> jumps = new HashMap<>();
        int line = -1;
        int nextRootSlot;
        boolean coldRootsActive;
        boolean argumentsPublished = true;
        boolean terminalArgumentsPublished = true;
        boolean initializationPublished;
        CountedLoop activeCounter;
        Loop polledParent;
        boolean counterInHeader;
        final Set<String> entryRoots = new HashSet<>();
        final Set<Node> publishedBranches = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<Loop> publishedLazyLoops = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<MethodInsnNode> protectedCopies = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<String> rootNames = new ArrayList<>();
        final Map<Value, List<ArrayViewKey>> snapshotViews = new HashMap<>();

        Writer(StringBuilder out) {
            this.out = out;
        }

        void writeStore(Step step, String expression, int indent) {
            Local local = step.local;
            ScalarDeclaration declaration = scalarDeclarations.get(local);
            if (declaration != null && declaration.initializer == step) {
                String qualifier = declaration.immutable ? "const " : "";
                line(indent, qualifier + type(local.type) + " " + local.name + " = " + expression + ";");
            } else {
                line(indent, local.name + (local.rooted() ? ".set(" + expression + ");" : " = " + expression + ";"));
            }
        }

        CountedLoop countedLoop(Loop loop) {
            return countedLoops.get(loop);
        }

        boolean canMoveUpdate(CountedLoop counted) {
            return counted != null && !request.javaSourceLocations();
        }

        void selectBuffer(IndexedLoop buffer) {
            activeBuffer = buffer;
        }

        boolean checkedByBufferGuard(Step step) {
            return activeBuffer != null && step.expression.receiverCheck == activeBuffer.call;
        }

        // A single accessor runs exactly once per iteration. A relative access
        // advances a local cursor, an absolute access must use the counter.
        // No other thread, callback or field access may change the view.
        IndexedLoop indexedLoop(Loop loop, CountedLoop counted, LoopGuard range) {
            if(bufferCalls.isEmpty() || !canMoveUpdate(counted) || counted.update.expression.incrementAmount != 1
                    || !backend.singleEntryThread() || loop.members.size() != 2 || !boundedLoopBody(loop, true))
                return null;
            Local counter = counted.update.local;
            String end;
            Set<ArrayViewKey> arrays;
            if(range != null) {
                if(range.condition != null || range.counter != counter || range.step != 1) return null;
                end = range.end;
                arrays = range.arrays;
            } else {
                Value limit = loop.header.condition.expression.values.get(1).canonical();
                if(!limit.inline || limit.expression == null || limit.expression.directLocal == null) return null;
                Local bound = limit.expression.directLocal;
                for(Block member : loop.members)
                    for(Step step : member.steps)
                        if(step.kind == Kind.STORE && step.local == bound) return null;
                end = bound.read();
                arrays = Set.of();
            }
            MethodInsnNode call = null;
            IndexedBufferAccess access = null;
            for(Block member : loop.members) {
                for(int i = member.start; i < member.end; ++i) {
                    AbstractInsnNode instruction = instructions.get(i);
                    if(instruction instanceof FieldInsnNode || instruction.getOpcode() == ASTORE) return null;
                    if(!(instruction instanceof MethodInsnNode candidate)) continue;
                    if(member == loop.header || call != null || !bufferCalls.containsKey(candidate)) return null;
                    access = IndexedBufferAccess.verified(program, candidate);
                    if(access == null || access.write && (i + 1 >= member.end || instructions.get(i + 1).getOpcode() != POP))
                        return null;
                    call = candidate;
                }
            }
            if(call == null) return null;
            Expr expression = bufferCalls.get(call);
            Value buffer = expression.values.getFirst().canonical();
            if(!buffer.inline || buffer.expression == null || buffer.expression.directLocal == null) return null;
            if(!access.relative && !reads(expression.values.get(1), counter)) return null;
            String pointer = name(buffer.expression.directLocal.name + (access.relative ? "_cursor" : "_data"));
            String condition = access.guard(pointer, buffer.code(), counter.read(), end);
            return new IndexedLoop(call, access, pointer, new LoopGuard(condition, arrays, counter, end, 1));
        }

        private String increment(CountedLoop counted) {
            Step update = counted.update;
            return (update.expression.incrementAmount > 0 ? "++" : "--") + update.local.name;
        }

        // Vectorize a complete four-trip straight-line expression. Only
        // range-proven, confined arrays can participate. Read-only inputs
        // may alias one another but never the destination.
        VectorLoop vectorLoop(Loop loop, CountedLoop counted, LoopGuard guard) {
            LoopRangePlan plan = loopRangePlans.get(loop);
            if(!canMoveUpdate(counted) || guard.condition == null || guard.step != 1
                    || plan == null || plan.inclusive || !Affine.constant(4).equals(plan.limit)
                    || loop.members.size() != 2 || counted.update.local != guard.counter) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            List<Step> steps = body.steps;
            if(steps.size() < 2 || steps.size() > 32 || steps.getLast() != counted.update) return null;
            Step store = steps.get(steps.size() - 2);
            if(store.kind != Kind.EFFECT || !store.expression.arrayStore
                    || !"float".equals(store.expression.arrayElement)) return null;
            VectorBody vector = new VectorBody(guard);
            Step index = null;
            for(int i = 0; i < steps.size() - 2; ++i) {
                Step step = steps.get(i);
                if(i == 0 && step.kind == Kind.STORE && step.local.type.equals(Type.INT_TYPE)
                        && step.local != guard.counter && step.expression.effects() == 0) {
                    Affine value = vector.state.expression(step.expression);
                    if(value == null || step.expression.reads().contains(step.local.name)) return null;
                    vector.state.locals.put(step.local, value);
                    index = step;
                } else if(step.kind == Kind.LET && !step.value.shared) {
                    String load = vector.load(step.expression);
                    if(load == null) return null;
                    vector.lines.add("const auto " + step.value.name + " = " + load + ";");
                    vector.loads.put(step.value.canonical(), step.value.name);
                } else return null;
            }
            String target = vector.address(store.expression);
            String value = vector.operand(store.expression.values.get(2));
            if(target == null || value == null || vector.inputs.isEmpty()
                    || vector.inputs.contains(vector.destination)) return null;
            StringBuilder condition = new StringBuilder(" && " + guard.counter.read() + " == 0");
            for(String input : vector.inputs)
                condition.append(" && ").append(vector.destination).append(".object() != ").append(input).append(".object()");
            vector.lines.add("(" + value + ").store(" + target + ");");
            return new VectorLoop(condition.toString(), vector.lines, index);
        }

        // Every access uses the same induction variable. Even if two arrays
        // alias, distinct iterations cannot touch each other's elements.
        // Preserve the original load/store order within each group of lanes.
        private VectorBody pointwiseBody(Loop loop, CountedLoop counted, LoopGuard guard,
                                         Map<String, String> staged) {
            if(guard.condition == null || guard.step != 1 || loop.members.size() != 2
                    || counted.update.local != guard.counter || activeBuffer != null) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            List<Step> steps = body.steps;
            if(steps.size() < 2 || steps.size() > 32 || steps.getLast() != counted.update) return null;
            VectorBody vector = new VectorBody(guard, true);
            vector.staged = staged;
            for(Step step : steps.subList(0, steps.size() - 1)) {
                if(step.kind == Kind.LET && !step.value.shared) {
                    String load = vector.operand(step.expression);
                    if(load == null) return null;
                    vector.lines.add("const auto " + step.value.name + " = " + load + ";");
                    vector.loads.put(step.value.canonical(), step.value.name);
                } else if(step.kind == Kind.EFFECT && step.expression.arrayStore) {
                    String target = vector.address(step.expression);
                    if(target == null) return null;
                    String value = vector.operand(step.expression.values.get(2));
                    if(value == null) return null;
                    if(staged.isEmpty()) vector.lines.add("(" + value + ").store(" + target + ");");
                    else {
                        vector.outputs.add(vector.destination);
                        vector.lines.add(staged.get(vector.destination) + " = " + value + ";");
                    }
                } else return null;
            }
            return vector.destination == null || vector.inputs.isEmpty() ? null : vector;
        }

        private void writePointwiseFloats(Loop loop, CountedLoop counted, LoopGuard guard, String end, int indent) {
            var vector = pointwiseBody(loop, counted, guard, Map.of());
            if(vector == null) return;
            String i = guard.counter.read();
            line(indent, "for (; " + end + " - " + i + " >= 4; " + i + " += 4) {");
            for(String statement : vector.lines) line(indent + 1, statement);
            line(indent, "}");
        }

        // Four consecutive passes over distinct, confined float arrays can
        // keep the same lanes in registers. Each lane executes the original
        // operations in order. Require an outer loop with only the inner
        // counter reset and its own increment besides the traversal.
        private void repeatPointwiseFloats(Loop loop, CountedLoop counted, LoopGuard guard, int indent) {
            if(polledParent == null || !counterInHeader || activeCounter == null
                    || activeCounter.update.expression.incrementAmount != 1
                    || guard.arrays.size() < 2 || guard.arrays.size() > 4
                    || !backend.singleEntryThread() || !polledBeforeVector(loop)) return;
            var plan = loopRangePlans.get(loop);
            if(plan == null || plan.inclusive || plan.lengthArray == null) return;
            Block parent = polledParent.header;
            Block reset = parent.yes == polledParent.exit ? parent.no : parent.yes;
            Local round = activeCounter.update.local;
            Expr condition = parent.condition.expression;
            Expr limit = inlined(condition.values.getLast());
            if(!reads(condition.values.getFirst(), round) || limit == null || limit.directLocal == null
                    || limit.directLocal == round || limit.directLocal == guard.counter || round == guard.counter
                    || reset.endKind != End.JUMP || reset.yes != loop.header || reset.end - reset.start != 2
                    || instructions.get(reset.start).getOpcode() != ICONST_0
                    || !(instructions.get(reset.start + 1) instanceof VarInsnNode index)
                    || index.getOpcode() != ISTORE || local(index) != guard.counter
                    || loop.exit.endKind != End.JUMP || loop.exit.yes != parent
                    || loop.exit.steps.size() != 1 || loop.exit.steps.getFirst() != activeCounter.update) return;
            Map<String, String> staged = new LinkedHashMap<>();
            for(var key : guard.arrays) {
                if(!key.confined || key.local == null || !"float".equals(key.element)) return;
                String view = arrayViews.get(key);
                staged.put(view, name(view + "_lanes"));
            }
            var vector = pointwiseBody(loop, counted, guard, staged);
            if(vector == null) return;
            var checks = new ArrayList<String>();
            checks.add("static_cast<std::int64_t>(" + limit.directLocal.read() + ") - " + round.read() + " >= 4");
            checks.add("(" + guard.end + " & 3) == 0");
            var views = List.copyOf(staged.keySet());
            for(int a = 0; a < views.size(); ++a)
                for(int b = 0; b < a; ++b)
                    checks.add(views.get(a) + ".object() != " + views.get(b) + ".object()");
            line(indent, "if (" + String.join(" &&\n" + "    ".repeat(indent + 1), checks) + ") {");
            String i = guard.counter.read(), pass = name("pass");
            line(indent + 1, "for (; " + i + " < " + guard.end + "; " + i + " += 4) {");
            line(indent + 2, "if ((" + i + " & 15) == 0) loop_safepoints.poll();");
            staged.forEach((view, lanes) -> line(indent + 2, "auto " + lanes
                    + " = ::jnative::Float4::load(" + view + ".address_unchecked(" + i + "));"));
            line(indent + 2, "for (int " + pass + " = 0; " + pass + " < 4; ++" + pass + ") {");
            for(String statement : vector.lines) line(indent + 3, statement);
            line(indent + 2, "}");
            for(String view : vector.outputs)
                line(indent + 2, staged.get(view) + ".store(" + view + ".address_unchecked(" + i + "));");
            line(indent + 1, "}");
            line(indent + 1, round.name + " += 3;");
            line(indent, "}");
        }

        // Process complete groups within the current safepoint budget. A
        // scalar tail handles short spans and leaves live locals up to date.
        private void writeIntegerVectors(Loop loop, CountedLoop counted, LoopGuard guard, String end, int indent) {
            if(guard.condition == null || guard.step != 1 || guard.arrays.size() < 2
                    || loop.members.size() != 2 || counted.update.local != guard.counter) return;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            List<Step> steps = body.steps;
            if(steps.size() < 2 || steps.size() > 32 || steps.getLast() != counted.update) return;
            Step store = steps.get(steps.size() - 2);
            if(store.kind != Kind.EFFECT || !store.expression.arrayStore
                    || !"std::int32_t".equals(store.expression.arrayElement)) return;
            VectorBody vector = new VectorBody(guard);
            List<Step> definitions = steps.subList(0, steps.size() - 2);
            // An index must depend only on the induction variable and
            // loop invariants, never on a per-iteration temporary.
            for(Step step : definitions) {
                if(step.kind == Kind.STORE && step.local != guard.counter && step.local.type.equals(Type.INT_TYPE))
                    vector.state.locals.put(step.local, null);
                else if(step.kind != Kind.LET || step.value.shared) return;
            }
            for(Step step : definitions) {
                String value = vector.integer(step.expression);
                if(value == null) return;
                String variable;
                if(step.kind == Kind.LET) {
                    variable = step.value.name;
                    vector.loads.put(step.value.canonical(), variable);
                } else {
                    variable = name(step.local.name + "_lanes");
                    if(vector.temporaries.put(step.local, variable) != null) return;
                }
                vector.lines.add("const auto " + variable + " = " + value + ";");
            }
            String target = vector.address(store.expression);
            String value = vector.integer(store.expression.values.get(2));
            if(target == null || value == null || vector.inputs.isEmpty()
                    || vector.inputs.contains(vector.destination)) return;
            List<String> checks = new ArrayList<>();
            for(String input : vector.inputs)
                checks.add(vector.destination + ".object() != " + input + ".object()");
            String i = guard.counter.read();
            // Stores have unit stride, confined storage and disjoint inputs.
            // A final vector may repeat lanes from the preceding one without
            // affecting their values. Never read before the first iteration.
            checks.add(end + " - " + i + " >= 4");
            String group = name("store_four");
            line(indent, "if (" + String.join(" && ", checks) + ") {");
            line(indent + 1, "const auto " + group + " = [&]() {");
            for(String declaration : vector.lines) line(indent + 2, declaration);
            line(indent + 2, "(" + value + ").store(" + target + ");");
            for(Step step : definitions) {
                if(step.kind == Kind.STORE)
                    line(indent + 2, step.local.name + " = " + vector.temporaries.get(step.local) + ".last();");
            }
            line(indent + 1, "};");
            line(indent + 1, "for (; " + end + " - " + i + " > 4; " + i + " += 4) " + group + "();");
            line(indent + 1, i + " = " + end + " - 4;");
            line(indent + 1, group + "();");
            line(indent + 1, i + " = " + end + ";");
            line(indent, "}");
        }

        private final class VectorBody {
            final LoopGuard guard;
            final RangeState state = new RangeState();
            final Map<Value, String> loads = new IdentityHashMap<>();
            final Map<Local, String> temporaries = new IdentityHashMap<>();
            final Set<String> inputs = new LinkedHashSet<>();
            final Set<String> outputs = new LinkedHashSet<>();
            Map<String, String> staged = Map.of();
            final List<String> lines = new ArrayList<>();
            String destination;

            final boolean pointwise;

            VectorBody(LoopGuard guard) { this(guard, false); }

            VectorBody(LoopGuard guard, boolean pointwise) {
                this.guard = guard;
                this.pointwise = pointwise;
            }

            String integer(Value value) {
                Expr expr = inlined(value);
                return expr == null ? loads.get(value.canonical()) : integer(expr);
            }

            String integer(Expr expr) {
                if(expr.passThrough) return integer(expr.values.getFirst());
                if(expr.directLocal != null) return temporaries.get(expr.directLocal);
                if(expr.integerConstant != null) return "::jnative::Int4::broadcast(" + expr.code() + ")";
                if("std::int32_t".equals(expr.arrayElement)) return load(expr);
                int op = expr.integerOperation;
                if(op != IADD && op != ISUB && op != IMUL && op != ISHL && op != IUSHR) return null;
                Value a = expr.values.getFirst(), b = expr.values.getLast();
                if(op == IADD || op == ISUB) {
                    String left = integer(a), right = integer(b);
                    if(left == null || right == null) return null;
                    return "(" + left + (op == IADD ? " + " : " - ") + right + ")";
                }
                // Java masks shift counts. Multiplication by a power of two
                // is the same left shift even if the product wraps.
                if(op == IMUL && readIdentity(a) instanceof Integer) {
                    Value swap = a;
                    a = b;
                    b = swap;
                }
                if(!(readIdentity(b) instanceof Integer constant)) return null;
                if(op == IMUL && Integer.bitCount(constant) != 1) return null;
                int shift = op == IMUL ? Integer.numberOfTrailingZeros(constant) : constant & 31;
                String value = integer(a);
                if(value == null || shift == 0) return value;
                return "(" + value + ")." + (op == IUSHR ? "shift_right" : "shift_left") + "<" + shift + ">()";
            }

            String operand(Value value) {
                Expr expr = inlined(value);
                return expr == null ? loads.get(value.canonical()) : operand(expr);
            }

            String operand(Expr expr) {
                if(expr.integerOperation != FMUL && expr.integerOperation != FADD) return load(expr);
                String left = operand(expr.values.getFirst()), right = operand(expr.values.getLast());
                if(left == null || right == null) return null;
                return "(" + left + (expr.integerOperation == FMUL ? " * " : " + ") + right + ")";
            }

            String load(Expr expr) {
                if(expr.arrayStore) return null;
                return address(expr);
            }

            String address(Expr expr) {
                boolean integer = "std::int32_t".equals(expr.arrayElement);
                if(!integer && !"float".equals(expr.arrayElement)) return null;
                if(pointwise && (integer || !reads(expr.values.get(1), guard.counter))) return null;
                ArrayViewKey key = arrayViewKey(expr.values.getFirst(), expr.arrayElement);
                Affine offset = state.value(expr.values.get(1));
                if(key == null || !key.confined || key.local == null || !guard.arrays.contains(key)
                        || offset == null) return null;
                String view = arrayViews.get(key);
                long stride = offset.terms.getOrDefault(guard.counter, 0L);
                String index = integer || pointwise ? expr.values.get(1).code() : firstLane(offset);
                String address = view + ".address_unchecked(" + index + ")";
                if(expr.arrayStore) {
                    destination = view;
                    return stride == 1 ? address : null;
                }
                inputs.add(view);
                if(!staged.isEmpty()) return staged.get(view);
                if(integer) return stride == 1 ? "::jnative::Int4::load(" + address + ")" : null;
                if(stride == 0) return "::jnative::Float4::broadcast(" + view + ".get_unchecked(" + index + "))";
                return stride == 1 ? "::jnative::Float4::load(" + address + ")" : null;
            }

            // The guard proves that lane zero starts at counter zero and
            // the final index fits in int32. Only a single addition can
            // use that fact without risking signed intermediate overflow.
            String firstLane(Affine offset) {
                var terms = new LinkedHashMap<>(offset.terms);
                terms.remove(guard.counter);
                if(offset.constant >= 0 && offset.constant <= Integer.MAX_VALUE
                        && terms.values().stream().allMatch(factor -> factor == 1)) {
                    var parts = new ArrayList<String>();
                    for(Local local : terms.keySet()) parts.add(local.read());
                    if(offset.constant != 0 || parts.isEmpty()) parts.add(Long.toString(offset.constant));
                    if(parts.size() <= 2) return String.join(" + ", parts);
                }
                return "static_cast<std::int32_t>(" + new Affine(terms, offset.constant).code() + ")";
            }
        }

        // Only a complete transfer between a confined array and a disjoint
        // direct view can advance the cursor by the whole chunk at once.
        String floatTransfer(Loop loop, LoopGuard guard, CountedLoop counted, String end) {
            if(activeBuffer == null || activeBuffer.access.element != 'F' || guard.arrays.size() != 1)
                return null;
            ArrayViewKey array = guard.arrays.iterator().next();
            if(!array.confined || !array.element.equals("float")) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            List<Step> steps = body.steps;
            if(steps.size() < 4 || steps.size() > 5 || steps.getLast() != counted.update) return null;
            String index = guard.counter.read();
            String count = end + " - " + index;
            String elements = arrayViews.get(array) + ".address_unchecked(" + index + ")";
            String bytes = activeBuffer.access.relative
                    ? activeBuffer.pointer + ".take_floats(" + count + ")"
                    : activeBuffer.pointer + " + " + index + " * sizeof(float)";
            ArrayCursor cursor = new ArrayCursor(array, guard.counter, elements);
            Step source = steps.getFirst(), store = steps.get(steps.size() - 2);
            if(store.kind != Kind.EFFECT || source.kind == Kind.LET && source.value.shared) return null;
            if(activeBuffer.access.write) {
                // dst.put([i,] array[i]) or dst.put([i,] array[i] + offset)
                if(steps.size() != 4 || !checkedByBufferGuard(steps.get(1)) || source.kind != Kind.LET
                        || store.expression.generatedCall != activeBuffer.call
                        || store.expression.values.getLast().canonical() != source.value) return null;
                if(cursor.access(source.expression, false))
                    return "std::memcpy(" + bytes + ", " + elements + ", (" + count + ") * sizeof(float));";
                Expr add = source.expression;
                if(add.integerOperation != FADD || !cursor.access(inlined(add.values.getFirst()), false)) return null;
                Expr offset = inlined(add.values.getLast());
                if(offset == null || offset.directLocal == null) return null;
                return "::jnative::buffer_detail::store_offset_floats(" + bytes + ", " + elements + ", "
                        + offset.directLocal.read() + ", " + count + ");";
            }
            Step load = steps.get(steps.size() - 3);
            if(load.kind != Kind.LET || load.value.shared || load.expression.generatedCall != activeBuffer.call
                    || !checkedByBufferGuard(steps.get(steps.size() - 4)) || !cursor.access(store.expression, true))
                return null;
            Value stored = store.expression.values.getLast();
            if(steps.size() == 4 && stored.canonical() == load.value)
                return "std::memcpy(" + elements + ", " + bytes + ", (" + count + ") * sizeof(float));";
            // array[i] += src.get([i])
            Expr add = inlined(stored);
            if(steps.size() != 5 || source.kind != Kind.LET || !cursor.access(source.expression, false)
                    || add == null || add.integerOperation != FADD || add.values.getFirst().canonical() != source.value
                    || add.values.getLast().canonical() != load.value) return null;
            return "::jnative::buffer_detail::accumulate_floats(" + elements + ", " + bytes + ", " + count + ");";
        }

        // Only integer accumulation of individual Java (int) conversions is
        // associative. An ordered float sum must keep its original loop.
        FloatIntSum floatIntSum(Loop loop, LoopGuard guard, CountedLoop counted) {
            if(loop.members.size() != 2 || counted.update.local != guard.counter
                    || counted.update.expression.incrementAmount != 1) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            if(body.steps.size() < 2) return null;
            int first = checkedByBufferGuard(body.steps.getFirst()) ? 1 : 0;
            if(body.steps.size() != first + 2 || body.steps.getLast() != counted.update) return null;
            Step store = body.steps.get(first);
            if(store.kind != Kind.STORE || !store.expression.passThrough || store.local == guard.counter) return null;
            boolean wide = store.local.type.equals(Type.LONG_TYPE);
            if(!wide && !store.local.type.equals(Type.INT_TYPE)) return null;
            Expr add = inlined(store.expression.values.getFirst());
            if(add == null || add.integerOperation != (wide ? LADD : IADD)) return null;
            Value left = add.values.getFirst(), right = add.values.getLast();
            Expr cast = reads(left, store.local) ? inlined(right) : reads(right, store.local) ? inlined(left) : null;
            if(wide) {
                if(cast == null || cast.conversionOpcode != I2L) return null;
                cast = inlined(cast.values.getFirst());
            }
            if(cast == null || cast.conversionOpcode != F2I) return null;
            Expr load = inlined(cast.values.getFirst());
            if(load == null) return null;
            String index = guard.counter.read();
            if(activeBuffer != null) {
                if(activeBuffer.access != IndexedBufferAccess.FLOAT_READ || load.generatedCall != activeBuffer.call)
                    return null;
                return new FloatIntSum(store.local, activeBuffer.pointer + " + " + index + " * sizeof(float)");
            }
            if(guard.condition != null || guard.arrays.size() != 1 || !"float".equals(load.arrayElement)
                    || load.arrayStore || !reads(load.values.get(1), guard.counter)) return null;
            ArrayViewKey array = guard.arrays.iterator().next();
            if(!array.confined || !array.equals(arrayViewKey(load.values.getFirst(), "float"))) return null;
            return new FloatIntSum(store.local, arrayViews.get(array) + ".address_unchecked(" + index + ")");
        }

        // Match a complete long reduction over two confined int arrays.
        // No side effects may interleave the index and table reads.
        String indexedSum(Loop loop, CountedLoop counted, ArrayCursor cursor, String end) {
            if(loop.members.size() != 2 || counted.update.expression.incrementAmount != 1
                    || !cursor.array.element.equals("std::int32_t")) return null;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            if(body.steps.size() != 3 || body.steps.getLast() != counted.update) return null;
            Step index = body.steps.getFirst(), store = body.steps.get(1);
            if(index.kind != Kind.LET || index.value.shared || !cursor.access(index.expression, false)
                    || store.kind != Kind.STORE || !store.local.type.equals(Type.LONG_TYPE)
                    || !store.expression.passThrough) return null;
            Expr sum = inlined(store.expression.values.getFirst());
            if(sum == null || sum.integerOperation != LADD || !reads(sum.values.getFirst(), store.local)) return null;
            Expr cast = inlined(sum.values.getLast());
            if(cast == null || cast.conversionOpcode != I2L) return null;
            Expr load = inlined(cast.values.getFirst());
            if(load == null || load.arrayStore || !cursor.array.element.equals(load.arrayElement)
                    || load.values.get(1).canonical() != index.value) return null;
            ArrayViewKey table = arrayViewKey(load.values.getFirst(), load.arrayElement);
            if(table == null || !table.confined || table.local == null || !arrayViews.containsKey(table)) return null;
            return "::jnative::accumulate_indexed(" + store.local.name + ", " + arrayViews.get(table)
                    + ", " + cursor.pointer + ", " + cursor.counter.name + ", " + end + ");";
        }

        ArrayCursor arrayCursor(LoopGuard guard, CountedLoop counted, int indent) {
            // Only the unconditional, same-length proof guarantees that every
            // access uses this counter, with a single final increment.
            if (guard.condition != null || guard.arrays.size() != 1 || counted.update.local != guard.counter)
                return null;
            ArrayViewKey array = guard.arrays.iterator().next();
            if (!array.confined || array.local == null
                    || !(array.element.equals("std::int32_t") || array.element.equals("std::int64_t")))
                return null;
            // Acquire only inside a nonempty, range-proven chunk, after its GC poll.
            String pointer = name(array.hint + "_ptr");
            line(indent, "auto* " + pointer + " = " + arrayViews.get(array)
                    + ".address_unchecked(" + guard.counter.read() + ");");
            return new ArrayCursor(array, guard.counter, pointer);
        }

        void beginLoopBody(int indent, String condition, CountedLoop counted, boolean headerUpdate, ArrayCursor cursor) {
            String advance = cursor == null ? "" : ", ++" + cursor.pointer;
            line(indent, headerUpdate ? "for (; " + condition + "; " + increment(counted) + advance + ") {"
                    : "while (" + condition + ") {");
        }

        // A complete four-lane expression has no back edge or Java calls.
        // Reuse the parent iteration's unconditional poll only if the
        // surrounding loop does nothing beyond scalar counter bookkeeping.
        boolean polledBeforeVector(Loop child) {
            if(polledParent == null || !polledParent.members.containsAll(child.members)
                    || child.exit == null || child.exit.start <= child.header.start) return false;
            int remaining = 16;
            for(Block member : polledParent.members) {
                if(child.members.contains(member)) continue;
                for(int i = member.start; i < member.end; ++i) {
                    if(--remaining < 0) return false;
                    var op = instructions.get(i);
                    int code = op.getOpcode();
                    if(code == ILOAD || code == ISTORE || code == IINC || code >= ICONST_M1 && code <= SIPUSH)
                        continue;
                    if(op instanceof JumpInsnNode jump && (code == GOTO || code >= IFEQ && code <= IF_ICMPLE)) {
                        int target = positions.get(jump.label);
                        if(target == polledParent.header.start || target > i) continue;
                    }
                    return false;
                }
            }
            return true;
        }

        void writeLoopBody(Node body, int indent, CountedLoop counted, boolean headerUpdate, ArrayCursor cursor) {
            CountedLoop previous = activeCounter;
            boolean previousPlacement = counterInHeader;
            ArrayCursor previousCursor = activeArrayCursor;
            activeCounter = counted;
            counterInHeader = headerUpdate;
            activeArrayCursor = cursor;
            body.write(this, indent);
            activeArrayCursor = previousCursor;
            activeCounter = previous;
            counterInHeader = previousPlacement;
        }

        boolean writeLoopUpdate(Step step, int indent) {
            if (activeCounter == null || activeCounter.update != step) return false;
            if (!counterInHeader) {
                location(indent, step.line);
                line(indent, increment(activeCounter) + ";");
            }
            return true;
        }

        boolean lazyLoop(Loop loop) {
            return lazyRoots && lazyLoops.contains(loop);
        }

        void activateLoopRoots(int indent) {
            activateRoots(indent);
            line(indent, "::jnative::LoopSafepoint loop_safepoints;");
        }

        boolean directTransfer(Loop loop, CountedLoop counted, IndexedLoop buffer) {
            if(buffer == null || buffer.access.relative || !scopedColdRoots || coldRootsActive
                    || nextRootSlot == 0 || !canMoveUpdate(counted)) return false;
            // The fast arm only touches a checked span and a confined array.
            // It has no Java calls, exceptions or root changes between polls.
            selectBuffer(buffer);
            boolean transfer = floatTransfer(loop, buffer.guard, counted, "end") != null;
            selectBuffer(null);
            return transfer;
        }

        void pollWithRoots(int indent) {
            String heap = name("branch_heap");
            line(indent, "auto& " + heap + " = ::jnative::managed_heap();");
            line(indent, "if (" + heap + ".collection_pending()) {");
            if(nextRootSlot > 0) {
                String values = String.join(", ", rootNames.subList(0, nextRootSlot).stream()
                        .map(name -> name + ".get()").toList());
                line(indent + 1, "::jnative::poll_with_roots(" + heap + ", " + values + ");");
            }
            else line(indent + 1, heap + ".poll_if_requested();");
            line(indent, "}");
        }

        void enterCollectingBranch(Node node, int indent) {
            if((!scopedRejoiningRoots && !lazyRoots) || !collectingBranches.contains(node)) return;
            if(entryOnlyRoots) {
                // This arm hands its last live references to a protected call.
                // Only the arm-entry poll needs a caller-side root publication.
                pollWithRoots(indent);
                publishedBranches.add(node);
                return;
            }
            activateRoots(indent);
            publishedBranches.add(node);
            // Even a scalar-only arm must cooperate before a recursive call. Its
            // callee may use this same scoped entry policy instead of an entry poll.
            line(indent, "::jnative::safepoint();");
        }

        boolean writePackedCopy(Step step, int indent) {
            Expr expression = step.expression;
            if (step.kind != Kind.EFFECT || expression.packedCopy == null
                    || expression.values.stream().anyMatch(value -> value.inline && value.expression.effects() != 0))
                return false;
            List<String> values = expression.values.stream().map(Value::code).toList();
            line(indent, "if (!" + expression.packedCopy.guard(values) + ") {");
            line(indent + 1, expression.code() + ";");
            line(indent, "}");
            return true;
        }

        boolean writeGuardedCopy(Step step, int indent) {
            Expr expression = step.expression;
            if(!lazyRoots || expression.guardedCopy == null) return false;
            if(step.kind != Kind.EFFECT || expression.values.stream().anyMatch(value ->
                    value.inline && value.expression.effects() != 0))
                fail("guarded primitive copy has unsequenced operands");
            List<String> values = expression.values.stream().map(Value::code).toList();
            CppEmitter.GuardedPrimitiveCopy copy = expression.guardedCopy.apply(values);
            String count = values.getLast();
            int rootCheckpoint = nextRootSlot;
            boolean coldCheckpoint = coldRootsActive;
            String guard = "if (" + count + " >= 0 && " + count + " <= 64) {";
            if(copy.preferredCount() != 0) {
                line(indent, "if (" + count + " == " + copy.preferredCount() + ") {");
                line(indent + 1, copy.fixed() + ";");
                guard = "} else " + guard;
            }
            line(indent, guard);
            line(indent + 1, copy.fast() + ";");
            line(indent, "} else {");
            activateRoots(indent + 1);
            line(indent + 1, "::jnative::safepoint();");
            line(indent + 1, copy.slow() + ";");
            protectedCopies.add(expression.generatedCall);
            nextRootSlot = rootCheckpoint;
            coldRootsActive = coldCheckpoint;
            line(indent, "}");
            reset();
            return true;
        }

        void activateExceptionalRoots(List<Step> steps, int indent) {
            if(deferredRoots && steps.stream().anyMatch(exceptionalSteps::contains))
                activateRoots(indent);
        }

        void activateRoots(int indent) {
            if(scopedColdRoots) {
                argumentsPublished &= parameters.stream().filter(parameter -> reference(parameter.type))
                        .allMatch(parameter -> parameter.rooted()
                                && rootNames.subList(0, nextRootSlot).contains(parameter.name));
                terminalArgumentsPublished &= argumentsPublished
                        && ((method.bytecode().access & ACC_STATIC) != 0
                        || rootNames.subList(0, nextRootSlot).contains("keep_alive"));
                if(coldRootsActive) return;
                if(nextRootSlot > 0) {
                    String addresses =
                            String.join(
                                    ", ",
                                    rootNames.subList(0, nextRootSlot).stream()
                                            .map(name -> name + ".address()")
                                            .toList());
                    line(
                            indent,
                            "::jnative::RootAddressFrame<"
                                    + nextRootSlot
                                    + "> "
                                    + name("branch_roots")
                                    + "({"
                                    + addresses
                                    + "});");
                }
                coldRootsActive = true;
                return;
            }
            line(indent, "gc_roots.activate();");
        }

        void useUnchecked(Set<ArrayViewKey> arrays, boolean enabled) {
            if(enabled) uncheckedArrayViews.addAll(arrays);
            else uncheckedArrayViews.removeAll(arrays);
        }

        // Recognize a single unconditional load in an otherwise pure
        // floating expression, including its last inlined operand.
        private Expr floatRead(Expr expr) {
            if(expr == null || expr.effects() != 1) return null;
            if("float".equals(expr.arrayElement) && !expr.arrayStore) return expr;
            if(!expr.passThrough && expr.integerOperation != FADD && expr.integerOperation != FMUL
                    && expr.integerOperation != FSUB) return null;
            for(Value value : expr.values) {
                Expr child = inlined(value);
                if(child != null && child.effects() != 0) return floatRead(child);
            }
            return null;
        }

        // A run of consecutive reads through the same confined view can
        // fail only for a null or short input. No writes, handlers, calls
        // or observable local assignments can intervene between them.
        private int writeReadSpan(List<Step> steps, int start, int indent) {
            Step first = steps.get(start);
            if(request.javaSourceLocations() || !floatBinding(first)) return start;
            Expr initial = floatRead(first.expression);
            if(initial == null) return start;
            Value index = initial.values.get(1);
            Expr base = inlined(index);
            if(base == null || base.directLocal == null) return start;
            ArrayViewKey key = arrayViewKey(initial.values.getFirst(), "float");
            if(key == null || key.local == null || !key.confined
                    || !arrayViews.containsKey(key) || uncheckedArrayViews.contains(key)) return start;
            RangeState state = new RangeState();
            int end = start + 1;
            while(end < steps.size()) {
                Step next = steps.get(end);
                if(!floatBinding(next)) break;
                Expr read = floatRead(next.expression);
                if(read == null || !key.equals(arrayViewKey(read.values.getFirst(), "float"))) break;
                Affine expected = Affine.local(base.directLocal).add(Affine.constant(end - start), 1);
                if(!expected.equals(state.value(read.values.get(1)))) break;
                ++end;
            }
            if(end - start < 3) return start;
            line(indent, arrayViews.get(key) + ".require_span(" + index.code() + ", " + (end - start) + ");");
            uncheckedArrayViews.add(key);
            StatementsNode.writeChecked(steps.subList(start, end), this, indent);
            uncheckedArrayViews.remove(key);
            return end;
        }

        private boolean floatBinding(Step step) {
            return step.kind == Kind.STORE && step.local.type.equals(Type.FLOAT_TYPE)
                    || step.kind == Kind.LET && !step.value.shared;
        }

        void writeStoreRegions(List<Step> steps, int indent) {
            // Keep handler/root publication, monitor scopes and named exits under
            // their existing emission rules. Regions never cross a basic block.
            if(hasLabels() || !method.bytecode().tryCatchBlocks.isEmpty()
                    || !monitorEntries.isEmpty()) {
                StatementsNode.writeChecked(steps, this, indent);
                return;
            }
            RangeState indices = new RangeState();
            for(int start = 0; start < steps.size();) {
                int afterReads = writeReadSpan(steps, start, indent);
                if(afterReads > start) {
                    start = afterReads;
                    continue;
                }
                StoreRegion region = storeRegion(steps, start, indices);
                if(region == null) {
                    StatementsNode.writeChecked(steps.subList(start, start + 1), this, indent);
                    ++start;
                    continue;
                }
                List<Step> body = steps.subList(start, region.end);
                if(!region.bounded || region.stores < 2
                        || uncheckedArrayViews.contains(region.array)) {
                    StatementsNode.writeChecked(body, this, indent);
                } else {
                    // The array is an already evaluated local or immutable named
                    // value, not a repeated field read. Construct at the first
                    // store without throwing or moving any Java computation.
                    String view = region.base == null ? null : arrayViews.get(region.array);
                    Map<ArrayViewKey, String> previous = new LinkedHashMap<>(arrayViews);
                    line(indent, "{");
                    enterScope();
                    if(view == null) {
                        view = name(region.array.hint + "_store_elements");
                        line(indent + 1, region.array.declaration() + view
                                + "(" + region.array.source() + ");");
                    }
                    line(indent + 1, "if (" + view + ".covers("
                            + region.bound(region.minimum) + ", " + region.bound(region.maximum) + ")) {");
                    reset();
                    arrayViews.put(region.array, view);
                    useUnchecked(Set.of(region.array), true);
                    StatementsNode.writeChecked(body, this, indent + 2);
                    useUnchecked(Set.of(region.array), false);
                    endArrayViews(previous);
                    line(indent + 1, "} else {");
                    reset();
                    // Preserve the original checked sequence and partial writes:
                    // a short/null array still fails at its first invalid access.
                    StatementsNode.writeChecked(body, this, indent + 2);
                    line(indent + 1, "}");
                    leaveScope();
                    line(indent, "}");
                    reset();
                }
                start = region.end;
            }
        }

        private StoreRegion storeRegion(List<Step> steps, int start, RangeState indices) {
            StoreIndex first = storeIndex(steps.get(start), indices);
            if(first == null) return null;
            int minimum = Integer.MAX_VALUE, maximum = Integer.MIN_VALUE;
            int stores = 0, end = start, lastStore = start;
            for(; end < steps.size(); ++end) {
                Step step = steps.get(end);
                StoreIndex stored = storeIndex(step, indices);
                if(stored != null && stored.array.equals(first.array) && stored.base == first.base) {
                    minimum = Math.min(minimum, stored.offset);
                    maximum = Math.max(maximum, stored.offset);
                    ++stores;
                    lastStore = end;
                } else if(step.kind != Kind.STORE || step.local == first.base || reference(step.local.type)
                        || step.expression.effects() != 0) {
                    break;
                }
            }
            // Duplicate at most 32 lowered steps / 16 stores. Scan an oversized
            // run to its boundary and reject it as a whole instead of optimizing
            // a smaller tail. LET declarations are boundaries: their C++ scope
            // or cached snapshot may be needed after the conditional region.
            boolean bounded = end - start <= 32 && stores <= 16;
            return new StoreRegion(lastStore + 1, first.array, first.base, minimum, maximum, stores, bounded);
        }

        private StoreIndex storeIndex(Step step, RangeState indices) {
            Expr expression = step.expression;
            if(step.kind != Kind.EFFECT || !expression.arrayStore
                    || expression.arrayElement == null || expression.values.size() != 3)
                return null;
            Value index = expression.values.get(1).canonical();
            Value stored = expression.values.get(2).canonical();
            if(!index.inline || index.expression.effects() != 0 || reference(stored.type)
                    || stored.inline && stored.expression.effects() != 0)
                return null;
            Affine range = indices.value(index);
            if(range == null || range.constant < Integer.MIN_VALUE || range.constant > Integer.MAX_VALUE)
                return null;
            Local base = null;
            if(!range.terms.isEmpty()) {
                if(range.terms.size() != 1) return null;
                var term = range.terms.entrySet().iterator().next();
                if(term.getValue() != 1) return null;
                base = term.getKey();
            }
            ArrayViewKey array = arrayViewKey(expression.values.getFirst(), expression.arrayElement);
            // Keys carry Local/Value identity, never just their printed names.
            return array != null && (array.local != null || array.snapshot != null)
                    ? new StoreIndex(array, base, (int)range.constant) : null;
        }

        Map<ArrayViewKey, String> beginLoopLength(Loop loop, int indent) {
            // Only a pure counter followed by ARRAYLENGTH in the first head test.
            // Evaluating here preserves zero-iteration outer loops and exception
            // order. The existing view proof excludes reassigned array locals.
            Expr condition = loop.header.condition.expression;
            if(condition.comparisonOperator == null || condition.values.size() != 2) return null;
            Value counter = condition.values.getFirst().canonical();
            Value limit = condition.values.get(1).canonical();
            if(!counter.inline || counter.expression.directLocal == null
                    || !limit.inline || !limit.expression.arrayLength) return null;
            Value array = limit.expression.values.getFirst().canonical();
            if(!array.inline || array.expression.directLocal == null) return null;
            ArrayViewKey key = cachedArrayView(array);
            if(key == null || arrayLengths.containsKey(key)) return null;
            Map<ArrayViewKey, String> previous = new LinkedHashMap<>(arrayLengths);
            String length = name(key.hint + "_length");
            location(indent, loop.header.condition.line);
            line(indent, "const std::int32_t " + length + " = " + arrayViews.get(key) + ".length();");
            arrayLengths.put(key, length);
            return previous;
        }

        void restoreArrayLengths(Map<ArrayViewKey, String> previous) {
            arrayLengths.clear();
            arrayLengths.putAll(previous);
        }

        private boolean startsInRange(Loop loop, Local counter, long end) {
            // Only direct constant assignments on every incoming path qualify.
            // A throw could reach a handler before the last assignment in its block.
            if (!exceptionTable.isEmpty() || loop.header == blocks.getFirst() || loop.entries.isEmpty())
                return false;
            for (Block entry : loop.entries) {
                Step store = null;
                for (Step step : entry.steps)
                    if (step.kind == Kind.STORE && step.local == counter) store = step;
                if (store == null || !store.expression.passThrough
                        || !(readIdentity(store.expression.values.getFirst()) instanceof Integer start)
                        || start < 0 || start >= end) return false;
            }
            return true;
        }

        LoopGuard rangeGuard(Loop loop, int indent) {
            LoopRangePlan plan = loopRangePlans.get(loop);
            if (plan == null) return null;
            ArrayViewKey limitArray = plan.lengthArray == null ? null : cachedArrayView(plan.lengthArray);
            String cachedLength = arrayLengths.get(limitArray);
            if (plan.limit == null && cachedLength == null) return null;
            Map<ArrayViewKey, ArrayRange> arrays = new LinkedHashMap<>(plan.arrays);
            arrays.keySet().removeIf(array -> !arrayViews.containsKey(array) || uncheckedArrayViews.contains(array));
            if (arrays.isEmpty()) return null;

            Local counter = plan.counter.terms.keySet().iterator().next();
            ArrayRange lengthRange = arrays.get(limitArray);
            if (plan.step == 1 && !plan.inclusive && cachedLength != null && arrays.size() == 1
                    && lengthRange != null && lengthRange.counterOnly) {
                // A unit increment below a stable array length cannot wrap.
                String condition = startsInRange(loop, counter, 1L << 31) ? null : counter.read() + " >= 0";
                return new LoopGuard(condition, arrays.keySet(), counter, cachedLength, 1);
            }

            String limit;
            if (plan.limit == null) limit = "static_cast<std::int64_t>(" + cachedLength + ")";
            else if (plan.limit.terms.isEmpty() || unitLocal(plan.limit)) limit = plan.limit.code();
            else {
                // Reuse the original Java int expression, including wraparound.
                limit = name("range_limit");
                line(indent, "const std::int64_t " + limit + " = "
                        + loop.header.condition.expression.values.get(1).code() + ";");
            }
            String end = limit + (plan.inclusive ? " + 1LL" : "");
            String count = name("range_iterations");
            // Round up the trip count for interleaved records. Prove both the
            // final counter (which may overshoot the limit) and every lane.
            String distance = limit + " - " + plan.counter.code() + (plan.inclusive ? " + 1LL" : "");
            String iterations = plan.step == 1 ? distance
                    : "(" + distance + " + " + (plan.step - 1) + "LL) / " + plan.step + "LL";
            line(indent, "const std::int64_t " + count + " = " + iterations + ";");
            var guards = new ArrayList<String>();
            guards.add(count + " > 0 && " + count + " <= INT32_MAX");
            String advance = plan.step == 1 ? count : count + " * " + plan.step + "LL";
            guards.add(plan.counter.code() + " + " + advance + " <= INT32_MAX");
            arrays.forEach((array, range) -> {
                String view = arrayViews.get(array);
                if (range.mask >= 0) guards.add(view + ".covers(0LL, " + range.mask + "LL)");
                for (StridedRange span : range.spans) {
                    String last = "(" + span.last.code() + " + (" + count + " - 1LL) * " + span.stride + "LL)";
                    guards.add(view + ".covers(" + span.first.code() + ", " + last + ")");
                }
            });
            String valid = name("valid_array_ranges");
            line(indent, "const bool " + valid + " =");
            for (int i = 0; i < guards.size(); ++i)
                line(indent + 1, guards.get(i) + (i + 1 == guards.size() ? ";" : " &&"));
            return new LoopGuard(valid, arrays.keySet(), counter, end, plan.step);
        }

        void beginParameterArrayViews(int indent) {
            // Parameters dominate every use. Cache only immutable array metadata;
            // a live parameter root retains storage across calls and polls. A proven
            // unrooted prefix finishes its accesses before handing control to a callee.
            // Keep reassigned slots and exceptional control flow conservative.
            if(hasLabels() || !method.bytecode().tryCatchBlocks.isEmpty()) return;
            Set<Local> written = new HashSet<>();
            Map<ArrayViewKey, Integer> uses = new LinkedHashMap<>();
            for(Block member : blocks) {
                for(Step step : member.steps) {
                    if(step.kind == Kind.STORE) written.add(step.local);
                    countArrayViews(step.expression, uses);
                }
            }
            for(var entry : uses.entrySet()) {
                ArrayViewKey key = entry.getKey();
                if(entry.getValue() >= 2 && key.snapshot != null) {
                    snapshotViews
                            .computeIfAbsent(key.snapshot, ignored -> new ArrayList<>())
                            .add(key);
                    continue;
                }
                if(entry.getValue() < 2
                        || key.local == null
                        || !key.local.parameter
                        || written.contains(key.local)
                        || arrayViews.containsKey(key)) continue;
                String view = name(key.hint + "_elements");
                line(
                        indent,
                        key.declaration() + view
                                + "("
                                + key.source()
                                + ");");
                arrayViews.put(key, view);
            }
        }

        void snapshotArrayViews(Value value, int indent) {
            // Capture metadata after this exact bytecode value is evaluated. In
            // particular, never hoist an instance-field read to method entry:
            // construction, publication or a call may change its reference.
            for(ArrayViewKey key : snapshotViews.getOrDefault(value.canonical(), List.of())) {
                String view =
                        arrayViews.computeIfAbsent(key, ignored -> name(key.hint + "_elements"));
                line(
                        indent,
                        key.declaration() + view
                                + "("
                                + key.source()
                                + ");");
            }
        }

        Map<ArrayViewKey, String> beginArrayViews(Loop loop, int indent) {
            // Handler control flow and named exits need a separate dominance analysis.
            if(hasLabels() || !method.bytecode().tryCatchBlocks.isEmpty()) return null;
            Set<Local> written = new HashSet<>();
            Set<ArrayViewKey> candidates = new LinkedHashSet<>();
            for(Block member : blocks) {
                if(!loop.members.contains(member)) continue;
                for(Step step : member.steps) {
                    if(step.kind == Kind.STORE) written.add(step.local);
                    collectArrayViews(step.expression, candidates);
                }
            }
            candidates.removeIf(
                    key ->
                            key.snapshot != null
                                    || written.contains(key.local)
                                    || arrayViews.containsKey(key));
            if(candidates.isEmpty()) return null;
            Map<ArrayViewKey, String> previous = new LinkedHashMap<>(arrayViews);
            line(indent, "{");
            for(ArrayViewKey key : candidates) {
                String view = name(key.hint + "_elements");
                line(
                        indent + 1,
                        key.declaration() + view
                                + "("
                                + key.source()
                                + ");");
                arrayViews.put(key, view);
            }
            return previous;
        }

        void endArrayViews(Map<ArrayViewKey, String> previous) {
            arrayViews.clear();
            arrayViews.putAll(previous);
        }

        void returnValue(int indent, String expression) {
            if(synchronizedReferenceReturn()) {
                // This root outlives the method's monitor guard and its collection safepoint.
                line(indent, "synchronized_return.set(" + expression + ");");
                line(indent, "return synchronized_return.get();");
            }
            else {
                line(indent, "return " + expression + ";");
            }
        }

        String name(String hint) {
            return CppNames.unique(hint, usedNames);
        }

        boolean hasLabels() {
            return !exitLabels.isEmpty();
        }

        void enterScope() {
            scopes.add(new Object());
        }

        void leaveScope() {
            scopes.removeLast();
        }

        void jump(Block block, int indent) {
            jumps.computeIfAbsent(block, ignored -> new ArrayList<>()).add(new HashSet<>(scopes));
            line(indent, "goto " + exitLabels.get(block) + ";");
        }

        void verifyExits() {
            for(var entry : jumps.entrySet())
                for(Set<Object> source : entry.getValue())
                    if(!source.containsAll(destinations.get(entry.getKey())))
                        fail("a named exit would enter an exception or monitor scope");
        }

        void label(Block block, int indent) {
            String name = exitLabels.get(block);
            if(name == null) return;
            if(!labels.add(block))
                fail(
                        "a named exit would enter a duplicated control-flow tail at instruction "
                                + block.start);
            destinations.put(block, new HashSet<>(scopes));
            line(indent, name + ":;");
            reset();
        }

        void line(int indent, String text) {
            out.append("    ".repeat(indent)).append(text).append('\n');
        }

        void root(int indent, String name, String initial) {
            int slot = nextRootSlot++;
            rootSlots = Math.max(rootSlots, nextRootSlot);
            if(scopedColdRoots) {
                if(rootNames.size() == slot) rootNames.add(name);
                else rootNames.set(slot, name);
                line(
                        indent,
                        "::jnative::"
                                + (coldRootsActive ? "LocalRoot" : "RootValue")
                                + "<> "
                                + name
                                + "("
                                + initial
                                + ");");
                return;
            }
            entryRoots.add(name);
            line(
                    indent,
                    "::jnative::FrameRoot<> "
                            + name
                            + "(gc_roots.slot("
                            + slot
                            + "), "
                            + initial
                            + ");");
        }

        // Repeated add of an invariant local, string literal or null. Require
        // the exact built-in target and no other observable action per trip.
        void repeatListAppend(Loop loop, CountedLoop counted, boolean invert, boolean headerUpdate, int indent) {
            if(!backend.singleEntryThread() || loop.members.size() != 2
                    || counted.update.expression.incrementAmount != 1 || !exceptionTable.isEmpty()) return;
            Expr condition = loop.header.condition.expression;
            if(!"<".equals(invert ? inverseComparison(condition.comparisonOperator) : condition.comparisonOperator)
                    || !reads(condition.values.getFirst(), counted.update.local)) return;
            Value limit = condition.values.getLast();
            Expr bound = inlined(limit);
            if(bound == null || bound.directLocal == null && !(readIdentity(limit) instanceof Integer)) return;
            Block body = loop.header.yes == loop.exit ? loop.header.no : loop.header.yes;
            int start = body.start;
            if(body.end - start != 6 || !(instructions.get(start) instanceof VarInsnNode list)
                    || list.getOpcode() != ALOAD || !(instructions.get(start + 2) instanceof MethodInsnNode call)
                    || !call.name.equals("add") || !call.desc.equals("(Ljava/lang/Object;)Z")
                    || instructions.get(start + 3).getOpcode() != POP
                    || instructions.get(start + 4).getOpcode() != IINC
                    || instructions.get(start + 5).getOpcode() != GOTO) return;
            AbstractInsnNode value = instructions.get(start + 1);
            if(value.getOpcode() != ALOAD && value.getOpcode() != ACONST_NULL
                    && !(value instanceof LdcInsnNode literal && literal.cst instanceof String)) return;
            MethodId target = backend.directTarget(call);
            if(target == null || !target.owner().equals("java/util/ArrayList")) return;
            ClassNode owner = program.classes().get(target.owner());
            if(!"jn_collections.hpp".equals(Annotations.value(
                    Annotations.all(owner.visibleAnnotations, owner.invisibleAnnotations), "NativeInclude"))) return;
            String index = counted.update.local.name;
            String remaining = "static_cast<std::int64_t>(" + limit.code() + ") - " + index
                    + (headerUpdate ? " - 1" : "");
            String receiver = "static_cast<" + names.className(target.owner()) + "*>(" + local(list).read() + ")";
            var grow = new MethodId(target.owner(), "grow", "(I)V");
            if(headerUpdate && program.methods().containsKey(grow) && newDefaultList(loop, list, counted)) {
                // First add has succeeded. Reserve only for a newly constructed
                // default list. The limit is evaluated in the original loop.
                String capacity = name("append_capacity");
                line(indent, "if (" + index + " == 0) {");
                line(indent + 1, "const auto " + capacity + " = ::jnative::repeated_append_capacity(" + limit.code() + ");");
                line(indent + 1, "if (" + capacity + ") " + receiver + "->" + names.method(grow) + "(" + capacity + ");");
                line(indent, "}");
            }
            line(indent, index + " += ::jnative::repeat_list_append(" + receiver + ", " + remaining + ");");
        }

        private boolean newDefaultList(Loop loop, VarInsnNode list, CountedLoop counted) {
            if(loop.entries.size() != 1) return false;
            Block entry = loop.entries.getFirst();
            int start = entry.end - 6;
            return entry.endKind == End.JUMP && entry.yes == loop.header && start >= entry.start
                    && instructions.get(start) instanceof TypeInsnNode allocation
                    && allocation.getOpcode() == NEW && allocation.desc.equals("java/util/ArrayList")
                    && instructions.get(start + 1).getOpcode() == DUP
                    && instructions.get(start + 2) instanceof MethodInsnNode init
                    && init.getOpcode() == INVOKESPECIAL && init.owner.equals(allocation.desc)
                    && init.name.equals("<init>") && init.desc.equals("()V")
                    && instructions.get(start + 3) instanceof VarInsnNode store
                    && store.getOpcode() == ASTORE && store.var == list.var
                    && instructions.get(start + 4).getOpcode() == ICONST_0
                    && instructions.get(start + 5) instanceof VarInsnNode index
                    && index.getOpcode() == ISTORE && local(index) == counted.update.local;
        }

        // A checked loop with a literal bound can poll once before its
        // first trip. Prove a nonempty interval on every incoming edge.
        boolean shortCheckedLoop(Loop loop, CountedLoop counted, boolean invert) {
            if(activeBuffer != null || !canMoveUpdate(counted) || counted.update.expression.incrementAmount != 1)
                return false;
            Expr condition = loop.header.condition.expression;
            if(!"<".equals(invert ? inverseComparison(condition.comparisonOperator) : condition.comparisonOperator)
                    || !reads(condition.values.getFirst(), counted.update.local)
                    || !(readIdentity(condition.values.getLast()) instanceof Integer end)
                    || end < 1 || end > 64 || !boundedLoopBody(loop)) return false;
            return startsInRange(loop, counted.update.local, end);
        }

        String loopPollCheck(Loop loop, int indent) {
            Set<String> checks = new LinkedHashSet<>();
            if(!boundedLoopBody(loop, true, checks)) return null;
            String budget = name("poll_budget");
            line(indent, "// At most 64 bounded iterations between collection checks.");
            line(indent, "std::uint32_t " + budget + " = 0;");
            checks.add("(" + budget + "++ & 63u) == 0");
            return String.join(" || ", checks);
        }

        void location(int indent, int next) {
            if(request.javaSourceLocations() && next >= 0 && line != next) {
                line(indent, "java_frame.line = " + next + ";");
                line = next;
            }
        }

        void reset() {
            line = -1;
        }
    }
}
