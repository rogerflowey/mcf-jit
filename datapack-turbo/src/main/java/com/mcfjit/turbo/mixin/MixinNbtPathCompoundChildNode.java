package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.nbt.NbtPathKeyNodeAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.commands.arguments.NbtPathArgument$CompoundChildNode")
public abstract class MixinNbtPathCompoundChildNode implements NbtPathKeyNodeAccess {

    @Shadow
    @Final
    private String name;

    @Override
    public String dpturbo$nodeKey() {
        return this.name;
    }
}
