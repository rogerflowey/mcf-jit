package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fuses consecutive same-entity {@link IrOp.EntityFieldWrite} operations into a single
 * {@link IrOp.EntityFieldBatchWrite} when there is no intervening field read or opaque barrier.
 * At runtime, this eliminates redundant entity dirty-sync broadcasts (e.g., 4 mutations &rarr; 1 batch + 1 sync).
 */
public final class EntityFieldBatchPass implements IrPass {

    @Override
    public String name() {
        return "EntityFieldBatch";
    }

    @Override
    public IrPack run(IrPack pack) {
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), fn.withBody(batchRegion(fn.body())));
        }
        return pack.withFunctions(out);
    }

    private static Region batchRegion(Region region) {
        List<IrOp> ops = region.ops();
        List<IrOp> out = new ArrayList<>(ops.size());
        int i = 0;
        while (i < ops.size()) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.EntityFieldWrite || op instanceof IrOp.EntityFieldBatchWrite) {
                EntityRef target = op instanceof IrOp.EntityFieldWrite w ? w.target() : ((IrOp.EntityFieldBatchWrite) op).target();
                int firstLine = op.sourceLine();
                List<FieldWriteEntry> entries = new ArrayList<>();
                List<IrOp> deferredVisualAudio = new ArrayList<>();
                long writtenFieldMask = appendEntries(op, entries);

                int j = i + 1;
                while (j < ops.size()) {
                    IrOp next = ops.get(j);
                    if (next instanceof IrOp.EntityFieldWrite nw && nw.target().equals(target)) {
                        // Do not cross deferred visual/audio ops if this write mutates POS/ROT (read by particle/playsound)
                        if (!deferredVisualAudio.isEmpty() && ((nw.field().bitMask() & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0)) {
                            break;
                        }
                        entries.add(new FieldWriteEntry(nw.field(), nw.value()));
                        writtenFieldMask |= nw.field().bitMask();
                        j++;
                    } else if (next instanceof IrOp.EntityFieldBatchWrite nbw && nbw.target().equals(target)) {
                        long m = 0L;
                        for (FieldWriteEntry e : nbw.writes()) m |= e.field().bitMask();
                        if (!deferredVisualAudio.isEmpty() && ((m & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0)) {
                            break;
                        }
                        entries.addAll(nbw.writes());
                        writtenFieldMask |= m;
                        j++;
                    } else if (isNonMutatingAudioVisual(next)
                            && (writtenFieldMask & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) == 0) {
                        // Non-mutating particle/playsound/tellraw/title does NOT block same-entity field batching!
                        deferredVisualAudio.add(next);
                        j++;
                    } else {
                        break;
                    }
                }

                if (entries.size() >= 2) {
                    out.add(new IrOp.EntityFieldBatchWrite(target, deduplicateOverwrites(entries), firstLine));
                } else {
                    out.add(op);
                }
                out.addAll(deferredVisualAudio);
                i = j;
                continue;
            }

            out.add(recurseChild(op));
            i++;
        }
        return new Region(out);
    }

    private static long appendEntries(IrOp op, List<FieldWriteEntry> entries) {
        long mask = 0L;
        if (op instanceof IrOp.EntityFieldWrite w) {
            entries.add(new FieldWriteEntry(w.field(), w.value()));
            mask |= w.field().bitMask();
        } else if (op instanceof IrOp.EntityFieldBatchWrite bw) {
            entries.addAll(bw.writes());
            for (FieldWriteEntry e : bw.writes()) mask |= e.field().bitMask();
        }
        return mask;
    }

    private static boolean isNonMutatingAudioVisual(IrOp op) {
        if (op instanceof IrOp.VisualAudioCmd) return true;
        return op instanceof IrOp.MacroOpaqueLine m && !m.conservativeEffects().opaqueWorldBarrier() && m.conservativeEffects().isSideEffectFree();
    }

    /**
     * Keeps the last write for any duplicated {@link EntityFieldId} within the same batch
     * (preserving relative order of distinct fields).
     */
    private static List<FieldWriteEntry> deduplicateOverwrites(List<FieldWriteEntry> entries) {
        Map<EntityFieldId, FieldWriteEntry> latest = new LinkedHashMap<>();
        for (FieldWriteEntry e : entries) {
            latest.remove(e.field());
            latest.put(e.field(), e);
        }
        return new ArrayList<>(latest.values());
    }

    private static IrOp recurseChild(IrOp op) {
        return switch (op) {
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), batchRegion(c.body()), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), batchRegion(f.body()), f.sourceLine());
            case IrOp.GuardScope g -> new IrOp.GuardScope(g.cond(), g.negated(), batchRegion(g.thenBody()), batchRegion(g.elseBody()), g.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), batchRegion(s.body()), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), batchRegion(t.body()), t.propagateReturn(), t.sourceLine());
            case IrOp.ScoreSwitch sw -> new IrOp.ScoreSwitch(
                    sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), batchRegion(c.body()))).toList(),
                    batchRegion(sw.defaultBody()),
                    sw.sourceLine());
            case IrOp.ReturnOp r -> r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, batchRegion(r.runBody()), r.sourceLine())
                    : r;
            default -> op;
        };
    }
}
