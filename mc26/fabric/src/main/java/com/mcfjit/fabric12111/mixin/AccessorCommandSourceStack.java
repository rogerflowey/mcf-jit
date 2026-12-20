package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
//? if <26.3 {
//import net.minecraft.network.chat.Component;
//? }
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.TaskChainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Single-allocation {@link CommandSourceStack} factory &amp; private field accessors across
 * MC 26.1.2 (14-arg constructor with {@code String textName, Component displayName}) and
 * MC 26.3 / 26.4.1 (13-arg constructor with {@code CommandSourceStack.NamesProvider}) (Battle C2).
 */
@Mixin(CommandSourceStack.class)
public interface AccessorCommandSourceStack {

    @Accessor("source")
    CommandSource mcfjit$getSource();

    //? if >=26.3 {
    @Accessor("namesProvider")
    CommandSourceStack.NamesProvider mcfjit$getNamesProvider();

    @Invoker("<init>")
    static CommandSourceStack mcfjit$create(
            CommandSource source,
            Vec3 worldPosition,
            Vec2 rotation,
            ServerLevel level,
            PermissionSet permissions,
            CommandSourceStack.NamesProvider namesProvider,
            MinecraftServer server,
            @Nullable Entity entity,
            boolean silent,
            CommandResultCallback resultCallback,
            EntityAnchorArgument.Anchor anchor,
            CommandSigningContext signingContext,
            TaskChainer chatMessageChainer
    ) {
        throw new AssertionError();
    }
    //? } else {
    //@Invoker("<init>")
    //static CommandSourceStack mcfjit$create(
    //        CommandSource source,
    //        Vec3 worldPosition,
    //        Vec2 rotation,
    //        ServerLevel level,
    //        PermissionSet permissions,
    //        String textName,
    //        Component displayName,
    //        MinecraftServer server,
    //        @Nullable Entity entity,
    //        boolean silent,
    //        CommandResultCallback resultCallback,
    //        EntityAnchorArgument.Anchor anchor,
    //        CommandSigningContext signingContext,
    //        TaskChainer chatMessageChainer
    //) {
    //    throw new AssertionError();
    //}
    //? }
}
