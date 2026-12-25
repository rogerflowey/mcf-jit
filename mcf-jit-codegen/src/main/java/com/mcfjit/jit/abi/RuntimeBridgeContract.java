package com.mcfjit.jit.abi;

import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ValueType;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Single source of truth for EVERY static runtime bridge method emitted by ASM codegen
 * and verified reflectively against runtime bridge implementations (ADR-4).
 * <p>
 * Both bytecode emitters ({@code McfBytecodeCompiler}, {@code ExprBytecodeEmitter},
 * {@code PredicateBytecodeCompiler}) and {@link RuntimeAbiSpec#verifyImplementation}
 * derive owner class names and exact JVM method descriptors exclusively from this contract,
 * eliminating emitter-vs-adapter signature drift (including {@link ValueType#NBT} &rarr; {@link RuntimeAbiSpec#nbtDesc()}).
 */
public final class RuntimeBridgeContract {

    /**
     * Specification of one static runtime bridge method belonging to a {@link BridgeDomain}.
     */
    public record MethodSpec(
            BridgeDomain domain,
            String methodName,
            Function<RuntimeAbiSpec, String> descriptorBuilder
    ) {
        public MethodSpec {
            Objects.requireNonNull(domain, "domain");
            Objects.requireNonNull(methodName, "methodName");
            Objects.requireNonNull(descriptorBuilder, "descriptorBuilder");
        }

        public String descriptor(RuntimeAbiSpec abi) {
            return descriptorBuilder.apply(Objects.requireNonNull(abi, "abi"));
        }
    }

    /** Compiler-inlined/specialized intrinsics verified via explicit {@link #CORE_METHODS} specs. */
    public static final Set<String> COMPILER_INLINED_OPS = Set.of(
            "score.get", "score.reset", "score.enable", "score.div", "score.mod", "score.swap",
            "score.ensure_present",
            "pred.residual_condition"
    );

    private static final List<MethodSpec> CORE_METHODS_MUTABLE = new ArrayList<>();

    private static MethodSpec register(BridgeDomain domain, String methodName, Function<RuntimeAbiSpec, String> descriptorBuilder) {
        MethodSpec spec = new MethodSpec(domain, methodName, descriptorBuilder);
        CORE_METHODS_MUTABLE.add(spec);
        return spec;
    }

    // ---- 1. SCORE Domain ----

    public static final MethodSpec HAS_NAMED_SCORE = register(BridgeDomain.SCORE, "hasNamedScore",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z");
    public static final MethodSpec GET_NAMED_SCORE = register(BridgeDomain.SCORE, "getNamedScore",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I");
    public static final MethodSpec GET_NAMED_SCORE_PACKED = register(BridgeDomain.SCORE, "getNamedScorePacked",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)J");
    public static final MethodSpec SET_NAMED_SCORE = register(BridgeDomain.SCORE, "setNamedScore",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)V");
    public static final MethodSpec SET_NAMED_SCORE_CHECKED = register(BridgeDomain.SCORE, "setNamedScoreChecked",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)Z");
    public static final MethodSpec ENSURE_NAMED_SCORE_PRESENT = register(BridgeDomain.SCORE, "ensureNamedScorePresent",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)V");
    public static final MethodSpec RESET_NAMED_SCORE = register(BridgeDomain.SCORE, "resetNamedScore",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I");
    public static final MethodSpec ENABLE_NAMED_TRIGGER = register(BridgeDomain.SCORE, "enableNamedTrigger",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I");

    // Direct-linked static NamedScoreRef slot overloads (bypass ScoreSlotTable Murmur3 hash on hot path)
    public static final MethodSpec HAS_NAMED_SCORE_SLOT = register(BridgeDomain.SCORE, "hasNamedScoreSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)Z");
    public static final MethodSpec GET_NAMED_SCORE_SLOT = register(BridgeDomain.SCORE, "getNamedScoreSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)I");
    public static final MethodSpec GET_NAMED_SCORE_PACKED_SLOT = register(BridgeDomain.SCORE, "getNamedScorePackedSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)J");
    public static final MethodSpec SET_NAMED_SCORE_SLOT = register(BridgeDomain.SCORE, "setNamedScoreSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;I)V");
    public static final MethodSpec SET_NAMED_SCORE_CHECKED_SLOT = register(BridgeDomain.SCORE, "setNamedScoreCheckedSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;I)Z");
    public static final MethodSpec ENSURE_NAMED_SCORE_PRESENT_SLOT = register(BridgeDomain.SCORE, "ensureNamedScorePresentSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)V");
    public static final MethodSpec RESET_NAMED_SCORE_SLOT = register(BridgeDomain.SCORE, "resetNamedScoreSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)I");

    public static final MethodSpec HAS_ENTITY_SCORE = register(BridgeDomain.SCORE, "hasEntityScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)Z");
    public static final MethodSpec GET_ENTITY_SCORE = register(BridgeDomain.SCORE, "getEntityScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I");
    public static final MethodSpec SET_ENTITY_SCORE = register(BridgeDomain.SCORE, "setEntityScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;I)V");
    public static final MethodSpec SET_ENTITY_SCORE_CHECKED = register(BridgeDomain.SCORE, "setEntityScoreChecked",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;I)Z");
    public static final MethodSpec ENSURE_ENTITY_SCORE_PRESENT = register(BridgeDomain.SCORE, "ensureEntityScorePresent",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)V");
    public static final MethodSpec RESET_ENTITY_SCORE = register(BridgeDomain.SCORE, "resetEntityScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I");
    public static final MethodSpec ENABLE_ENTITY_TRIGGER = register(BridgeDomain.SCORE, "enableEntityTrigger",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I");
    public static final MethodSpec HAS_SELECTED_SCORE = register(BridgeDomain.SCORE, "hasSelectedScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/String;)Z");
    public static final MethodSpec GET_SELECTED_SCORE = register(BridgeDomain.SCORE, "getSelectedScore",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/String;)I");
    public static final MethodSpec IS_OBJECTIVE_WRITABLE = register(BridgeDomain.SCORE, "isObjectiveWritable",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/String;)Z");

    // Direct-linked static ObjectiveRef slot overloads (bypass ScoreSlotTable objective hash on hot path)
    public static final MethodSpec HAS_ENTITY_SCORE_SLOT = register(BridgeDomain.SCORE, "hasEntityScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;)Z");
    public static final MethodSpec GET_ENTITY_SCORE_SLOT = register(BridgeDomain.SCORE, "getEntityScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;)I");
    public static final MethodSpec SET_ENTITY_SCORE_SLOT = register(BridgeDomain.SCORE, "setEntityScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;I)V");
    public static final MethodSpec SET_ENTITY_SCORE_CHECKED_SLOT = register(BridgeDomain.SCORE, "setEntityScoreCheckedSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;I)Z");
    public static final MethodSpec ADD_ENTITY_SCORE_SLOT = register(BridgeDomain.SCORE, "addEntityScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;I)V");
    public static final MethodSpec ADD_ENTITY_SCORE_CHECKED_SLOT = register(BridgeDomain.SCORE, "addEntityScoreCheckedSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;I)J");
    public static final MethodSpec ENSURE_ENTITY_SCORE_PRESENT_SLOT = register(BridgeDomain.SCORE, "ensureEntityScorePresentSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;)V");
    public static final MethodSpec RESET_ENTITY_SCORE_SLOT = register(BridgeDomain.SCORE, "resetEntityScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;)I");
    public static final MethodSpec ENABLE_ENTITY_TRIGGER_SLOT = register(BridgeDomain.SCORE, "enableEntityTriggerSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;)I");
    public static final MethodSpec HAS_SELECTED_SCORE_SLOT = register(BridgeDomain.SCORE, "hasSelectedScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec GET_SELECTED_SCORE_SLOT = register(BridgeDomain.SCORE, "getSelectedScoreSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;)I");
    public static final MethodSpec IS_OBJECTIVE_WRITABLE_SLOT = register(BridgeDomain.SCORE, "isObjectiveWritableSlot",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;)Z");
    public static final MethodSpec CHECK_SCORE_MATCHES_SLOT = register(BridgeDomain.SCORE, "checkScoreMatchesSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)I");
    public static final MethodSpec CHECK_SCORE_COMPARE_SLOT = register(BridgeDomain.SCORE, "checkScoreCompareSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)I");

    /**
     * Stage 3B Shadow Spill Frame prologue: pushes a zero-allocation shadow spill frame onto
     * {@code state} and attaches {@code activeSpillState} on the scoreboard.
     * Return-code protocol (formalized in {@link ShadowSpillMeta}):
     * {@code >= 0} (base index in {@code state.spillVals} to populate),
     * {@link ShadowSpillMeta#STATUS_PUSHED_NO_DIRTY} ({@code -1}, frame pushed with 0 dirty slots, reload guard active),
     * {@link ShadowSpillMeta#STATUS_FALLBACK_NO_FLUSH} ({@code -2}, fallback with no flush needed/possible),
     * {@link ShadowSpillMeta#STATUS_NOOP} ({@code -3}, fast no-op: 0 dirty &amp; 0 reloads), or
     * {@link ShadowSpillMeta#STATUS_EAGER_FLUSH} ({@code -4}, depth overflow or non-mixin scoreboard eager flush via {@code spill$eager}).
     */
    public static final MethodSpec BEGIN_SHADOW_SPILL = register(BridgeDomain.SCORE, "beginShadowSpill",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;JJ)I");

    /**
     * Stage 3B Shadow Spill Frame epilogue: checks {@code state.callbackSeq == seqBefore};
     * on the fast path pops the shadow frame and returns {@code false} (skipping {@code dirtyMask}
     * clearing and all {@code SlotLoad}s); on callback/drain returns {@code true}.
     */
    public static final MethodSpec END_SHADOW_SPILL = register(BridgeDomain.SCORE, "endShadowSpill",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "II)Z");

    // ---- 2. SELECTOR Domain ----

    public static final MethodSpec SELECT_ENTITIES = register(BridgeDomain.SELECTOR, "selectEntities",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Z)Ljava/util/List;");
    public static final MethodSpec RESOLVE_ENTITY_RELATION = register(BridgeDomain.SELECTOR, "resolveEntityRelation",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;Z)Ljava/util/List;");
    public static final MethodSpec HAS_ANY_ENTITY = register(BridgeDomain.SELECTOR, "hasAnyEntity",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z");

    // ---- 3. ENTITY Domain ----

    public static final MethodSpec GET_ENTITY_X = register(BridgeDomain.ENTITY, "getEntityX",
            abi -> "(" + abi.entityDesc() + ")D");
    public static final MethodSpec GET_ENTITY_Y = register(BridgeDomain.ENTITY, "getEntityY",
            abi -> "(" + abi.entityDesc() + ")D");
    public static final MethodSpec GET_ENTITY_Z = register(BridgeDomain.ENTITY, "getEntityZ",
            abi -> "(" + abi.entityDesc() + ")D");
    public static final MethodSpec GET_ENTITY_YAW = register(BridgeDomain.ENTITY, "getEntityYaw",
            abi -> "(" + abi.entityDesc() + ")F");
    public static final MethodSpec GET_ENTITY_PITCH = register(BridgeDomain.ENTITY, "getEntityPitch",
            abi -> "(" + abi.entityDesc() + ")F");

    public static final MethodSpec WRITE_ENTITY_LOCAL_FIELD_DOUBLE = register(
            BridgeDomain.ENTITY, "writeEntityLocalFieldDouble",
            abi -> "(" + abi.entityDesc() + "ID)Z");
    public static final MethodSpec WRITE_ENTITY_LOCAL_FIELD_FLOAT = register(
            BridgeDomain.ENTITY, "writeEntityLocalFieldFloat",
            abi -> "(" + abi.entityDesc() + "IF)Z");
    public static final MethodSpec WRITE_ENTITY_LOCAL_FIELD_INT = register(
            BridgeDomain.ENTITY, "writeEntityLocalFieldInt",
            abi -> "(" + abi.entityDesc() + "II)Z");
    public static final MethodSpec WRITE_ENTITY_LOCAL_FIELD_BOOL = register(
            BridgeDomain.ENTITY, "writeEntityLocalFieldBool",
            abi -> "(" + abi.entityDesc() + "IZ)Z");
    public static final MethodSpec WRITE_ENTITY_LOCAL_FIELD_OBJ = register(
            BridgeDomain.ENTITY, "writeEntityLocalFieldObj",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "ILjava/lang/Object;)Z");

    public static final MethodSpec WRITE_ENTITY_FIELD_DOUBLE = register(
            BridgeDomain.ENTITY, "writeEntityFieldDouble",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;ID[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec WRITE_ENTITY_FIELD_FLOAT = register(
            BridgeDomain.ENTITY, "writeEntityFieldFloat",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;IF[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec WRITE_ENTITY_FIELD_INT = register(
            BridgeDomain.ENTITY, "writeEntityFieldInt",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;II[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec WRITE_ENTITY_FIELD_BOOL = register(
            BridgeDomain.ENTITY, "writeEntityFieldBool",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;IZ[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec WRITE_ENTITY_FIELD_OBJ = register(
            BridgeDomain.ENTITY, "writeEntityFieldObj",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;ILjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec SYNC_ENTITY_LOCAL = register(BridgeDomain.ENTITY, "syncEntityLocal",
            abi -> "(" + abi.entityDesc() + ")V");
    public static final MethodSpec MODIFY_TAG = register(BridgeDomain.ENTITY, "modifyTag",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;Ljava/lang/String;Z)V");
    public static final MethodSpec ENTITY_DATA_EXISTS = register(BridgeDomain.ENTITY, "entityDataExists",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec CHECK_ENTITY_ITEMS_SLOT = register(BridgeDomain.ENTITY, "checkEntityItemsSlot",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)I");

    // ---- 3b. BLOCK Domain (linked slot overloads) ----

    public static final MethodSpec CHECK_BLOCK_ITEMS_SLOT = register(BridgeDomain.BLOCK, "checkBlockItemsSlot",
            abi -> "(" + abi.levelDesc() + "DDDLjava/lang/Object;)I");

    // ---- 4. NBT Domain ----

    public static final MethodSpec STORAGE_EXISTS = register(BridgeDomain.NBT, "storageExists",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)Z");
    public static final MethodSpec READ_STORAGE_OBJECT = register(BridgeDomain.NBT, "readStorageObject",
            abi -> "(" + abi.levelDesc() + "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    public static final MethodSpec EVAL_NBT_TEMPLATE = register(BridgeDomain.NBT, "evalNbtTemplate",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    public static final MethodSpec COMMIT_STORE_SINK = register(BridgeDomain.NBT, "commitStoreSink",
            abi -> "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;DI[Ljava/lang/Object;Ljava/lang/Object;)V");

    // ---- 5. COMMAND Domain ----

    public static final MethodSpec EXTRACT_MACRO_ARGS = register(BridgeDomain.COMMAND, "extractMacroArgs",
            abi -> "(" + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)[Ljava/lang/Object;");
    public static final MethodSpec MACRO_ARG_AS_INT = register(BridgeDomain.COMMAND, "macroArgAsInt",
            abi -> "([Ljava/lang/Object;I)I");
    public static final MethodSpec MACRO_ARG_AS_DOUBLE = register(BridgeDomain.COMMAND, "macroArgAsDouble",
            abi -> "([Ljava/lang/Object;I)D");
    public static final MethodSpec MACRO_ARG_AS_FLOAT = register(BridgeDomain.COMMAND, "macroArgAsFloat",
            abi -> "([Ljava/lang/Object;I)F");
    public static final MethodSpec MACRO_ARG_AS_STRING = register(BridgeDomain.COMMAND, "macroArgAsString",
            abi -> "([Ljava/lang/Object;I)Ljava/lang/String;");

    public static final MethodSpec INVOKE_DYNAMIC_MACRO = register(BridgeDomain.COMMAND, "invokeDynamicMacro",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc()
                    + "Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
    public static final MethodSpec INVOKE_TAG_MACRO = register(BridgeDomain.COMMAND, "invokeTagMacro",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc()
                    + "Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
    /**
     * Layer-2 native indirect dynamic function/tag dispatch ({@code Callee.DynamicTarget}):
     * {@code (JitExecState state, Level level, Object dynamicTargetDesc, Object[] callerArgs, Object callerParamNames) -> void}.
     */
    public static final MethodSpec INVOKE_DYNAMIC_FUNCTION_CALL = register(BridgeDomain.COMMAND, "invokeDynamicFunctionCall",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc()
                    + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
    public static final MethodSpec INVOKE_ANNOTATED_COMMAND_SLOT = register(BridgeDomain.COMMAND, "invokeAnnotatedCommand",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;Z)V");
    public static final MethodSpec INVOKE_OPAQUE = register(BridgeDomain.COMMAND, "invokeOpaque",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;)V");
    public static final MethodSpec INVOKE_VISUAL_AUDIO = register(BridgeDomain.COMMAND, "invokeVisualAudio",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "ILjava/lang/Object;)V");
    public static final MethodSpec INVOKE_MACRO_TEMPLATE_LINE = register(BridgeDomain.COMMAND, "invokeMacroTemplateLine",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc()
                    + "Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");

    /**
     * ADR-3 stack-depth trampoline fallback invoked when {@code state.callDepth >= state.safeStackDepth}:
     * {@code (JitExecState state, Object targetId, Level level, Entity executor, double x, double y, double z,
     * float yaw, float pitch, int ctxFlags, Object[] macroArgs) -> void}.
     */
    public static final MethodSpec INVOKE_HEAP_QUEUE_FALLBACK = register(BridgeDomain.COMMAND, "invokeHeapQueueFallback",
            abi -> "(" + abi.execStateDesc() + "Ljava/lang/Object;" + abi.levelDesc() + abi.entityDesc()
                    + "DDDFFI[Ljava/lang/Object;)V");

    /**
     * ADR-2 pre-parsed Vanilla {@code UnboundEntryAction} / {@code ContextChain} execution hook:
     * {@code (JitExecState state, Level level, Object actionObj, boolean invalidatesBlockCache) -> void}.
     */
    public static final MethodSpec INVOKE_VANILLA_ACTION = register(BridgeDomain.COMMAND, "invokeVanillaAction",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;Z)V");

    /**
     * ADR-2 pre-parsed parameterized Packrat {@code ParameterizedChainBlueprint} execution hook:
     * {@code (JitExecState state, Level level, Object templateObj, boolean invalidatesBlockCache, Object[] macroArgs, Object fnParamNames) -> void}.
     */
    public static final MethodSpec INVOKE_TEMPLATE_ACTION = register(BridgeDomain.COMMAND, "invokeTemplateAction",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc()
                    + "Ljava/lang/Object;Z[Ljava/lang/Object;Ljava/lang/Object;)V");

    // ---- 6. PREDICATE Domain ----

    public static final MethodSpec EVAL_PREDICATE_BY_ID_SLOT = register(BridgeDomain.PREDICATE, "evalPredicateById",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z");
    public static final MethodSpec EVAL_PREDICATE_INLINE_SLOT = register(BridgeDomain.PREDICATE, "evalPredicateInline",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z");

    /**
     * ADR-8 compile-time decoded residual {@code LootItemCondition} evaluation hook (zero re-parsing at runtime):
     * {@code (JitExecState state, Level level, Entity executor, double x, double y, double z, Object compiledCondition) -> boolean}.
     */
    public static final MethodSpec EVAL_DECODED_PREDICATE = register(BridgeDomain.PREDICATE, "evalDecodedPredicate",
            abi -> "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                    + "DDDLjava/lang/Object;)Z");

    private static final List<MethodSpec> CORE_METHODS = Collections.unmodifiableList(CORE_METHODS_MUTABLE);

    /** Authoritative mapping of every built-in {@link OpRegistry} op name to its {@link BridgeDomain}. */
    private static final Map<String, BridgeDomain> BUILTIN_OP_DOMAINS;

    static {
        Map<String, BridgeDomain> m = new HashMap<>();
        // SCORE
        m.put("score.get", BridgeDomain.SCORE);
        m.put("score.reset", BridgeDomain.SCORE);
        m.put("score.enable", BridgeDomain.SCORE);
        m.put("score.div", BridgeDomain.SCORE);
        m.put("score.mod", BridgeDomain.SCORE);
        m.put("score.swap", BridgeDomain.SCORE);
        m.put("score.ensure_present", BridgeDomain.SCORE);
        m.put("score.op_complex", BridgeDomain.SCORE);
        m.put("score.reset_all", BridgeDomain.SCORE);
        m.put("query.score_matches_check", BridgeDomain.SCORE);
        m.put("query.score_compare_check", BridgeDomain.SCORE);
        m.put("score.resolve_objective", BridgeDomain.SCORE);
        m.put("score.resolve_holder", BridgeDomain.SCORE);
        m.put("score.get_dyn", BridgeDomain.SCORE);
        m.put("score.mutate_dyn", BridgeDomain.SCORE);
        m.put("score.op_dyn", BridgeDomain.SCORE);
        m.put("query.score_matches_dyn", BridgeDomain.SCORE);
        m.put("query.score_compare_dyn", BridgeDomain.SCORE);
        m.put("range.make_int", BridgeDomain.SCORE);
        m.put("range.make_double", BridgeDomain.SCORE);
        m.put("id.compose", BridgeDomain.SCORE);

        // SELECTOR
        m.put("entity.resolve", BridgeDomain.SELECTOR);
        m.put("entity.resolve_name", BridgeDomain.SELECTOR);
        m.put("query.entity_count", BridgeDomain.SELECTOR);

        // ENTITY
        m.put("entity.sync", BridgeDomain.ENTITY);
        m.put("entity.local_sync", BridgeDomain.ENTITY);
        m.put("entity.teleport", BridgeDomain.ENTITY);
        m.put("entity.summon", BridgeDomain.ENTITY);
        m.put("entity.rotate", BridgeDomain.ENTITY);
        m.put("entity.kill", BridgeDomain.ENTITY);
        m.put("entity.field_read", BridgeDomain.ENTITY);
        m.put("query.items_match_entity", BridgeDomain.ENTITY);
        m.put("query.facing_pos_yaw", BridgeDomain.ENTITY);
        m.put("query.facing_pos_pitch", BridgeDomain.ENTITY);
        m.put("query.facing_entity_yaw", BridgeDomain.ENTITY);
        m.put("query.facing_entity_pitch", BridgeDomain.ENTITY);
        m.put("entity.teleport_entity", BridgeDomain.ENTITY);
        m.put("entity.teleport_facing", BridgeDomain.ENTITY);
        m.put("entity.rotate_facing", BridgeDomain.ENTITY);
        m.put("item.entity_op", BridgeDomain.ENTITY);
        m.put("entity.data_count", BridgeDomain.ENTITY);
        m.put("query.entity_level", BridgeDomain.ENTITY);
        m.put("query.anchor_eye_offset", BridgeDomain.ENTITY);
        m.put("entity.tag_modify_dyn", BridgeDomain.ENTITY);

        // BLOCK
        m.put("query.block_matches", BridgeDomain.BLOCK);
        m.put("query.block_matches_dynamic", BridgeDomain.BLOCK);
        m.put("query.block_predicate_eval", BridgeDomain.BLOCK);
        m.put("query.items_match_block", BridgeDomain.BLOCK);
        m.put("query.chunk_loaded", BridgeDomain.BLOCK);
        m.put("query.level_chunk_loaded", BridgeDomain.BLOCK);
        m.put("query.pos_loaded", BridgeDomain.BLOCK);
        m.put("query.stopwatch_check", BridgeDomain.BLOCK);
        m.put("query.has_chunk", BridgeDomain.BLOCK);
        m.put("query.heightmap_y", BridgeDomain.BLOCK);
        m.put("query.biome_matches", BridgeDomain.BLOCK);
        m.put("query.blocks_match", BridgeDomain.BLOCK);
        m.put("query.block_data_exists", BridgeDomain.BLOCK);
        m.put("query.resolve_level", BridgeDomain.BLOCK);
        m.put("query.resolve_level_dyn", BridgeDomain.BLOCK);
        m.put("query.dim_coord_scale", BridgeDomain.BLOCK);
        m.put("query.level_matches_dim", BridgeDomain.BLOCK);
        m.put("query.level_matches_dim_dyn", BridgeDomain.BLOCK);
        m.put("world.random", BridgeDomain.BLOCK);
        m.put("world.time_query", BridgeDomain.BLOCK);

        // NBT
        m.put("storage.access", BridgeDomain.NBT);
        m.put("storage.data_count", BridgeDomain.NBT);
        m.put("entity.data_get_path", BridgeDomain.NBT);
        m.put("entity.data_modify_path", BridgeDomain.NBT);
        m.put("entity.data_remove_path", BridgeDomain.NBT);
        m.put("block.data_get", BridgeDomain.NBT);
        m.put("block.data_modify", BridgeDomain.NBT);
        m.put("block.data_remove", BridgeDomain.NBT);
        m.put("nbt.storage_root", BridgeDomain.NBT);
        m.put("nbt.entity_root", BridgeDomain.NBT);
        m.put("nbt.get_key", BridgeDomain.NBT);
        m.put("nbt.get_index", BridgeDomain.NBT);
        m.put("nbt.tag_to_scaled_int", BridgeDomain.NBT);
        m.put("nbt.tag_exists", BridgeDomain.NBT);

        // COMMAND
        m.put("query.call_function", BridgeDomain.COMMAND);
        m.put("fn.resolve", BridgeDomain.COMMAND);
        m.put("fn.invoke_resolved", BridgeDomain.COMMAND);
        m.put("fn.invoke_resolved_with_data", BridgeDomain.COMMAND);
        m.put("query.call_function_dyn", BridgeDomain.COMMAND);
        m.put("visual.particle", BridgeDomain.COMMAND);
        m.put("visual.playsound", BridgeDomain.COMMAND);
        m.put("visual.tellraw", BridgeDomain.COMMAND);
        m.put("visual.title", BridgeDomain.COMMAND);
        m.put("visual.stopsound", BridgeDomain.COMMAND);
        m.put("visual.say", BridgeDomain.COMMAND);
        m.put("visual.me", BridgeDomain.COMMAND);
        m.put("visual.msg", BridgeDomain.COMMAND);
        m.put("visual.teammsg", BridgeDomain.COMMAND);
        m.put("macro.template_line", BridgeDomain.COMMAND);
        m.put("world.opaque", BridgeDomain.COMMAND);
        m.put("vanilla.annotated_cmd", BridgeDomain.COMMAND);
        m.put("vanilla.action_cmd", BridgeDomain.COMMAND);
        m.put("vanilla.template_action_cmd", BridgeDomain.COMMAND);
        m.put("ctx.eval_parsed_pos", BridgeDomain.COMMAND);
        m.put("ctx.vec3_x", BridgeDomain.COMMAND);
        m.put("ctx.vec3_y", BridgeDomain.COMMAND);
        m.put("ctx.vec3_z", BridgeDomain.COMMAND);
        m.put("ctx.eval_parsed_rot", BridgeDomain.COMMAND);
        m.put("ctx.rot_yaw", BridgeDomain.COMMAND);
        m.put("ctx.rot_pitch", BridgeDomain.COMMAND);

        // PREDICATE
        m.put("query.predicate_eval", BridgeDomain.PREDICATE);
        m.put("query.predicate_eval_inline", BridgeDomain.PREDICATE);
        m.put("pred.residual_condition", BridgeDomain.PREDICATE);
        m.put("pred.day_time", BridgeDomain.PREDICATE);
        m.put("pred.weather_raining", BridgeDomain.PREDICATE);
        m.put("pred.weather_thundering", BridgeDomain.PREDICATE);
        m.put("pred.random_chance", BridgeDomain.PREDICATE);
        m.put("pred.round_scaled", BridgeDomain.PREDICATE);
        m.put("pred.biome_matches", BridgeDomain.PREDICATE);
        m.put("pred.block_matches", BridgeDomain.PREDICATE);
        m.put("pred.light_level", BridgeDomain.PREDICATE);
        m.put("pred.can_see_sky", BridgeDomain.PREDICATE);
        m.put("pred.is_smokey", BridgeDomain.PREDICATE);
        m.put("pred.entity_type", BridgeDomain.PREDICATE);
        m.put("pred.entity_flags", BridgeDomain.PREDICATE);
        m.put("pred.entity_nbt", BridgeDomain.PREDICATE);
        m.put("pred.entity_distance", BridgeDomain.PREDICATE);
        m.put("pred.player_gamemode", BridgeDomain.PREDICATE);
        m.put("pred.player_input", BridgeDomain.PREDICATE);
        m.put("pred.entity_effects", BridgeDomain.PREDICATE);
        m.put("pred.fluid_matches", BridgeDomain.PREDICATE);
        m.put("pred.entity_team", BridgeDomain.PREDICATE);
        m.put("pred.stepping_on_ready", BridgeDomain.PREDICATE);
        m.put("pred.entity_on_pos_x", BridgeDomain.PREDICATE);
        m.put("pred.entity_on_pos_y", BridgeDomain.PREDICATE);
        m.put("pred.entity_on_pos_z", BridgeDomain.PREDICATE);
        m.put("pred.entity_periodic_tick", BridgeDomain.PREDICATE);
        m.put("pred.entity_has_vehicle", BridgeDomain.PREDICATE);
        m.put("pred.entity_has_passenger", BridgeDomain.PREDICATE);
        m.put("pred.entity_has_target", BridgeDomain.PREDICATE);

        BUILTIN_OP_DOMAINS = Collections.unmodifiableMap(m);
    }

    private RuntimeBridgeContract() {}

    /** All core static runtime bridge methods emitted directly by the bytecode compilers. */
    public static List<MethodSpec> coreMethods() {
        return CORE_METHODS;
    }

    /**
     * Returns the {@link BridgeDomain} for a built-in {@link OpDesc}, or {@code null} for
     * custom/dynamically registered {@link OpDesc}s (which route to {@link RuntimeAbiSpec#runtimeOpsOwner()}).
     */
    public static BridgeDomain domainForOp(OpDesc desc) {
        Objects.requireNonNull(desc, "desc");
        return BUILTIN_OP_DOMAINS.get(desc.name());
    }

    /**
     * Single source of truth for mapping IR {@link ValueType} to its JVM return type descriptor.
     * Fixes the {@link ValueType#NBT} &rarr; {@link RuntimeAbiSpec#nbtDesc()} drift between emitters and adapters!
     */
    public static String returnTypeDescriptor(ValueType type, RuntimeAbiSpec abi) {
        return switch (type) {
            case VOID -> "V";
            case INT -> "I";
            case DOUBLE -> "D";
            case FLOAT -> "F";
            case BOOL -> "Z";
            case STRING -> "Ljava/lang/String;";
            case ENTITY -> abi.entityDesc();
            case LEVEL -> abi.levelDesc();
            case NBT -> abi.nbtDesc();
            case VEC3, VEC2, OBJECT -> "Ljava/lang/Object;";
        };
    }

    /**
     * Single source of truth for building the exact JVM method descriptor of ANY {@link OpDesc}.
     */
    public static String descriptorForOp(OpDesc desc, RuntimeAbiSpec abi) {
        StringBuilder sig = new StringBuilder("(");
        if (desc.needsState()) sig.append(abi.execStateDesc());
        if (desc.needsLevel()) sig.append(abi.levelDesc());
        if (desc.needsExecutor()) sig.append(abi.entityDesc());
        if (desc.needsPos()) sig.append("DDD");
        for (OpDesc.ArgKind ak : desc.argKinds()) {
            sig.append(switch (ak) {
                case INT -> "I";
                case DOUBLE -> "D";
                case FLOAT -> "F";
                case BOOL -> "Z";
                case STRING -> "Ljava/lang/String;";
                case ENTITY -> abi.entityDesc();
                case LEVEL -> abi.levelDesc();
                case CONST_OBJ, OBJECT -> "Ljava/lang/Object;";
            });
        }
        if (desc.needsMacroContext()) {
            sig.append("[Ljava/lang/Object;Ljava/lang/Object;");
        }
        sig.append(')').append(returnTypeDescriptor(desc.returnType(), abi));
        return sig.toString();
    }

    /**
     * Emits an {@code INVOKESTATIC} instruction directly from a {@link MethodSpec} using the
     * domain owner and descriptor defined by this contract.
     */
    public static void emitCall(MethodVisitor mv, RuntimeAbiSpec abi, MethodSpec spec) {
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                abi.ownerFor(spec.domain()),
                spec.methodName(),
                spec.descriptor(abi),
                false
        );
    }

    /**
     * Emits an {@code INVOKESTATIC} instruction directly for an {@link OpDesc} using its domain owner
     * and canonical descriptor defined by this contract.
     */
    public static void emitOpCall(MethodVisitor mv, RuntimeAbiSpec abi, OpDesc desc) {
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                abi.ownerFor(desc),
                desc.abiMethodName(),
                descriptorForOp(desc, abi),
                false
        );
    }

    /**
     * Reflectively verifies that EVERY method in {@link #coreMethods()} AND every applicable {@link OpDesc}
     * in {@link OpRegistry} exists as a {@code public static} method on the exact owner class configured
     * in {@code abi} with the EXACT JVM descriptor.
     *
     * @throws IllegalStateException listing all missing/mismatched bridge methods if verification fails.
     */
    public static void verifyImplementation(RuntimeAbiSpec abi, Map<BridgeDomain, Class<?>> domainClasses) {
        verifyImplementation(abi, domainClasses, List.of());
    }

    /**
     * Reflectively verifies {@link #coreMethods()}, {@link OpRegistry}, plus any {@code extraOps}
     * (useful for testing custom {@link OpDesc} contracts such as {@link ValueType#NBT} returns).
     */
    public static void verifyImplementation(
            RuntimeAbiSpec abi,
            Map<BridgeDomain, Class<?>> domainClasses,
            Collection<OpDesc> extraOps
    ) {
        List<String> errors = findVerificationErrors(abi, domainClasses, extraOps);
        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("RuntimeBridgeContract verification failed with ")
                    .append(errors.size()).append(" error(s):");
            for (String err : errors) {
                sb.append("\n  - ").append(err);
            }
            throw new IllegalStateException(sb.toString());
        }
    }

    /**
     * Returns all ABI verification errors (empty list iff the implementation satisfies the contract 100%).
     */
    public static List<String> findVerificationErrors(
            RuntimeAbiSpec abi,
            Map<BridgeDomain, Class<?>> domainClasses,
            Collection<OpDesc> extraOps
    ) {
        Objects.requireNonNull(abi, "abi");
        Objects.requireNonNull(domainClasses, "domainClasses");
        List<String> errors = new ArrayList<>();

        Map<BridgeDomain, Map<String, Set<String>>> domainMethodIndex = new EnumMap<>(BridgeDomain.class);
        Class<?> defaultOwnerClass = null;
        Map<String, Set<String>> defaultOwnerMethods = null;

        for (BridgeDomain domain : BridgeDomain.values()) {
            Class<?> cls = domainClasses.get(domain);
            String expectedOwner = abi.ownerFor(domain);
            if (cls == null) {
                errors.add("Missing implementation class for BridgeDomain." + domain
                        + " (expected internal name: " + expectedOwner + ")");
                continue;
            }
            String actualOwner = Type.getInternalName(cls);
            if (!actualOwner.equals(expectedOwner)) {
                errors.add("Owner mismatch for BridgeDomain." + domain
                        + ": RuntimeAbiSpec expects " + expectedOwner + " but got " + actualOwner);
            }
            Map<String, Set<String>> methods = collectPublicStaticDescriptors(cls);
            domainMethodIndex.put(domain, methods);
            if (actualOwner.equals(abi.runtimeOpsOwner())) {
                defaultOwnerClass = cls;
                defaultOwnerMethods = methods;
            }
        }

        // 1. Verify all core bridge methods
        for (MethodSpec spec : CORE_METHODS) {
            Map<String, Set<String>> methods = domainMethodIndex.get(spec.domain());
            if (methods == null) continue;
            Class<?> cls = domainClasses.get(spec.domain());
            String expectedDesc = spec.descriptor(abi);
            Set<String> actual = methods.get(spec.methodName());
            if (actual == null) {
                errors.add("[" + spec.domain() + "] Missing public static method "
                        + cls.getName() + "." + spec.methodName() + expectedDesc);
            } else if (!actual.contains(expectedDesc)) {
                errors.add("[" + spec.domain() + "] Descriptor mismatch on "
                        + cls.getName() + "." + spec.methodName()
                        + ": expected " + expectedDesc + " but found " + actual);
            }
        }

        // 2. Verify all built-in OpRegistry ops (+ any non-test custom ops when default owner is present)
        for (OpDesc desc : OpRegistry.all().values()) {
            if (COMPILER_INLINED_OPS.contains(desc.name())) continue;
            BridgeDomain domain = domainForOp(desc);
            if (domain != null) {
                verifyOpAgainst(desc, abi, domain.name(), domainClasses.get(domain), domainMethodIndex.get(domain), errors);
            } else if (!desc.name().startsWith("test.") && defaultOwnerMethods != null) {
                verifyOpAgainst(desc, abi, "DEFAULT", defaultOwnerClass, defaultOwnerMethods, errors);
            }
        }

        // 3. Verify any explicitly supplied extraOps
        if (extraOps != null) {
            for (OpDesc desc : extraOps) {
                if (COMPILER_INLINED_OPS.contains(desc.name())) continue;
                BridgeDomain domain = domainForOp(desc);
                if (domain != null) {
                    verifyOpAgainst(desc, abi, domain.name(), domainClasses.get(domain), domainMethodIndex.get(domain), errors);
                } else if (defaultOwnerMethods != null) {
                    verifyOpAgainst(desc, abi, "DEFAULT", defaultOwnerClass, defaultOwnerMethods, errors);
                } else {
                    errors.add("[DEFAULT] Cannot verify custom OpDesc " + desc.name()
                            + ": no class matching runtimeOpsOwner=" + abi.runtimeOpsOwner());
                }
            }
        }

        return errors;
    }

    private static void verifyOpAgainst(
            OpDesc desc,
            RuntimeAbiSpec abi,
            String domainLabel,
            Class<?> cls,
            Map<String, Set<String>> methods,
            List<String> errors
    ) {
        if (cls == null || methods == null) return;
        String expectedDesc = descriptorForOp(desc, abi);
        Set<String> actual = methods.get(desc.abiMethodName());
        if (actual == null) {
            errors.add("[" + domainLabel + "] Missing public static method for OpDesc " + desc.name()
                    + ": " + cls.getName() + "." + desc.abiMethodName() + expectedDesc);
        } else if (!actual.contains(expectedDesc)) {
            errors.add("[" + domainLabel + "] Descriptor mismatch for OpDesc " + desc.name()
                    + " on " + cls.getName() + "." + desc.abiMethodName()
                    + ": expected " + expectedDesc + " but found " + actual);
        }
    }

    private static Map<String, Set<String>> collectPublicStaticDescriptors(Class<?> cls) {
        Map<String, Set<String>> map = new HashMap<>();
        for (Method m : cls.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isStatic(mods) || !Modifier.isPublic(mods)) continue;
            map.computeIfAbsent(m.getName(), k -> new HashSet<>()).add(Type.getMethodDescriptor(m));
        }
        return map;
    }
}
