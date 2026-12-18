package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.IrPack;

/**
 * Layer-1 {@code SemanticIR} optimization pass transforming an {@link IrPack}.
 */
public interface IrPass {
    String name();
    IrPack run(IrPack pack);
}
