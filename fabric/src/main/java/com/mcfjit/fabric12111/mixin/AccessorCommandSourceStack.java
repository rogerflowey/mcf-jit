package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.PermissionSet;
//? }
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
 * MC 1.21.1 / 1.21.4 / 1.21.8 ({@code int permissionLevel}) and MC 1.21.11
 * ({@code PermissionSet permissions}) (Battle C2).
 */
@Mixin(CommandSourceStack.class)
public interface AccessorCommandSourceStack {

    @Accessor("source")
    CommandSource mcfjit$getSource();

    //? if >=1.21.11 {
    @Invoker("<init>")
    static CommandSourceStack mcfjit$create(
            CommandSource source,
            Vec3 worldPosition,
            Vec2 rotation,
            ServerLevel level,
            PermissionSet permissions,
            String textName,
            Component displayName,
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
    //@Accessor("permissionLevel")
    //int mcfjit$getPermissionLevel();
    //
    //@Invoker("<init>")
    //static CommandSourceStack mcfjit$create(
    //        CommandSource source,
    //        Vec3 worldPosition,
    //        Vec2 rotation,
    //        ServerLevel level,
    //        int permissionLevel,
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
