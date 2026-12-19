package com.mcfjit.fabric1201.mixin;

import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerFunctionManager.class)
public interface AccessorServerFunctionManager {
    @Accessor("library")
    ServerFunctionLibrary mcfjit$getLibrary();
}
