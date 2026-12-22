package com.mcfjit.fabric12111;

//? if <26.4 {
//import com.google.common.collect.Lists;
//import com.mojang.brigadier.context.CommandContext;
//import com.mojang.brigadier.suggestion.Suggestions;
//import com.mojang.brigadier.suggestion.SuggestionsBuilder;
//import net.minecraft.commands.SharedSuggestionProvider;
//import net.minecraft.core.Registry;
//import net.minecraft.core.RegistryAccess;
//import java.util.Collection;
//import java.util.Collections;
//import java.util.concurrent.CompletableFuture;
//import java.util.function.Predicate;
//? } else {
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
//? }
import com.mcfjit.fabric12111.mixin.AccessorCommandSourceStack;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.network.chat.ChatType;
//? if >=26.3 {
import net.minecraft.network.chat.CommonComponents;
//? }
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.TaskChainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;

/**
 * Zero-allocation mutable execution view over {@link CommandSourceStack} across MC 26.1.2,
 * 26.3, and 26.4.1 (Stage 3A.3).
 * <p>
 * Overrides EVERY {@link CommandSourceStack} method that directly reads a superclass
 * {@code private final} field (verified via {@code javap -p -c} across MC 26.1.2, 26.3, 26.4.1),
 * plus Fabric API's {@link PermissionContext} owner getter.
 * All {@code with*()} and {@code facing(...)} methods perform Copy-on-Escape via
 * {@link #materializeImmutableSnapshot()} and NEVER return {@code this}.
 */
final class MutableCssView extends CommandSourceStack
        implements JitExecState.ResettableCallback, JitExecState.NameInvalidatableCss {

    private ServerLevel viewLevel;
    @Nullable private Entity viewEntity;
    private double viewX;
    private double viewY;
    private double viewZ;
    private float viewYaw;
    private float viewPitch;
    private EntityAnchorArgument.Anchor viewAnchor = EntityAnchorArgument.Anchor.FEET;
    @Nullable private CommandSourceStack ambientBase;
    private CommandResultCallback viewCallback = CommandResultCallback.EMPTY;
    private boolean frozen;

    // Lazy immutable Vec3 cache (never mutates Vec3 fields!)
    private double cachedPosX = Double.NaN;
    private double cachedPosY = Double.NaN;
    private double cachedPosZ = Double.NaN;
    @Nullable private Vec3 cachedPosition;

    // Lazy immutable Vec2 cache (never mutates Vec2 fields!)
    private float cachedRotYaw = Float.NaN;
    private float cachedRotPitch = Float.NaN;
    @Nullable private Vec2 cachedRotation;

    // Lazy display/text name cache
    @Nullable private String cachedTextName;
    @Nullable private Component cachedDisplayName;

    MutableCssView() {
        //? if >=26.3 {
        super(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, PermissionSet.NO_PERMISSIONS, (MinecraftServer) null, (Entity) null);
        //? } else {
        //super(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, PermissionSet.NO_PERMISSIONS,
        //        "", Component.empty(), null, null);
        //? }
    }

    void update(
            @Nullable CommandSourceStack base,
            ServerLevel level,
            @Nullable Entity entity,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable CommandResultCallback callback
    ) {
        if (this.frozen) {
            throw new IllegalStateException("Cannot mutate frozen MutableCssView");
        }
        CommandSourceStack cleanBase = (base instanceof MutableCssView mv) ? mv.ambientBase : base;
        if (this.viewEntity != entity || this.ambientBase != cleanBase) {
            this.cachedTextName = null;
            this.cachedDisplayName = null;
        }
        this.ambientBase = cleanBase;
        this.viewLevel = level;
        this.viewEntity = entity;
        this.viewX = x;
        this.viewY = y;
        this.viewZ = z;
        this.viewYaw = yaw;
        this.viewPitch = pitch;
        this.viewAnchor = (anchorFlags & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES
                : EntityAnchorArgument.Anchor.FEET;
        this.viewCallback = callback != null ? callback : CommandResultCallback.EMPTY;
    }

    void freeze() {
        this.frozen = true;
    }

    void unfreeze() {
        this.frozen = false;
    }

    boolean isFrozen() {
        return this.frozen;
    }

    @Override
    public void invalidateCachedNames() {
        if (!this.frozen) {
            this.cachedTextName = null;
            this.cachedDisplayName = null;
        }
    }

    void scrub() {
        this.viewLevel = null;
        this.viewEntity = null;
        this.ambientBase = null;
        this.viewCallback = CommandResultCallback.EMPTY;
        this.viewX = 0.0;
        this.viewY = 0.0;
        this.viewZ = 0.0;
        this.viewYaw = 0.0f;
        this.viewPitch = 0.0f;
        this.viewAnchor = EntityAnchorArgument.Anchor.FEET;
        this.cachedPosX = Double.NaN;
        this.cachedPosY = Double.NaN;
        this.cachedPosZ = Double.NaN;
        this.cachedPosition = null;
        this.cachedRotYaw = Float.NaN;
        this.cachedRotPitch = Float.NaN;
        this.cachedRotation = null;
        this.cachedTextName = null;
        this.cachedDisplayName = null;
        this.frozen = false;
    }

    @Override
    public void resetForPool() {
        scrub();
    }

    CommandSourceStack materializeImmutableSnapshot() {
        return CommandDispatchRuntimeOps.deriveFromBaseOrMaterialize(
                this.ambientBase,
                this.viewLevel,
                this.viewEntity,
                this.viewX, this.viewY, this.viewZ,
                this.viewYaw, this.viewPitch,
                this.viewAnchor == EntityAnchorArgument.Anchor.EYES ? 1 : 0,
                this.viewCallback
        );
    }

    private CommandSource resolveCommandSource() {
        CommandSourceStack base = this.ambientBase;
        if (base != null) {
            if ((Object) base instanceof AccessorCommandSourceStack acc) {
                return acc.mcfjit$getSource();
            }
            CommandSource reflected = CommandDispatchRuntimeOps.readSourceReflective(base);
            if (reflected != null) {
                return reflected;
            }
        }
        return CommandSource.NULL;
    }

    // =========================================================================
    // Hot Getters (every method reading superclass private final fields!)
    // =========================================================================

    @Override
    public Vec3 getPosition() {
        Vec3 cur = this.cachedPosition;
        if (cur != null
                && Double.doubleToRawLongBits(this.cachedPosX) == Double.doubleToRawLongBits(this.viewX)
                && Double.doubleToRawLongBits(this.cachedPosY) == Double.doubleToRawLongBits(this.viewY)
                && Double.doubleToRawLongBits(this.cachedPosZ) == Double.doubleToRawLongBits(this.viewZ)) {
            return cur;
        }
        Vec3 fresh = new Vec3(this.viewX, this.viewY, this.viewZ);
        this.cachedPosX = this.viewX;
        this.cachedPosY = this.viewY;
        this.cachedPosZ = this.viewZ;
        this.cachedPosition = fresh;
        return fresh;
    }

    @Override
    public Vec2 getRotation() {
        Vec2 cur = this.cachedRotation;
        if (cur != null
                && Float.floatToRawIntBits(this.cachedRotYaw) == Float.floatToRawIntBits(this.viewYaw)
                && Float.floatToRawIntBits(this.cachedRotPitch) == Float.floatToRawIntBits(this.viewPitch)) {
            return cur;
        }
        Vec2 fresh = new Vec2(this.viewPitch, this.viewYaw);
        this.cachedRotYaw = this.viewYaw;
        this.cachedRotPitch = this.viewPitch;
        this.cachedRotation = fresh;
        return fresh;
    }

    @Override
    public ServerLevel getLevel() {
        return this.viewLevel;
    }

    @Override
    @Nullable
    public Entity getEntity() {
        return this.viewEntity;
    }

    @Override
    public Entity getEntityOrException() throws CommandSyntaxException {
        Entity e = this.viewEntity;
        if (e == null) {
            throw ERROR_NOT_ENTITY.create();
        }
        return e;
    }

    @Override
    public ServerPlayer getPlayerOrException() throws CommandSyntaxException {
        Entity e = this.viewEntity;
        if (e instanceof ServerPlayer sp) {
            return sp;
        }
        throw ERROR_NOT_PLAYER.create();
    }

    @Override
    @Nullable
    public ServerPlayer getPlayer() {
        return this.viewEntity instanceof ServerPlayer sp ? sp : null;
    }

    @Override
    public boolean isPlayer() {
        return this.viewEntity instanceof ServerPlayer;
    }

    @Override
    public EntityAnchorArgument.Anchor getAnchor() {
        return this.viewAnchor;
    }

    @Override
    public MinecraftServer getServer() {
        ServerLevel lvl = this.viewLevel;
        if (lvl != null) {
            MinecraftServer s = lvl.getServer();
            if (s != null) return s;
        }
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.getServer() : null;
    }

    @Override
    public String getTextName() {
        String cached = this.cachedTextName;
        if (cached != null) {
            return cached;
        }
        Entity e = this.viewEntity;
        CommandSourceStack base = this.ambientBase;
        String resolved;
        if (e != null) {
            if (base != null && base.getEntity() == e) {
                resolved = base.getTextName();
            } else {
                resolved = e.getPlainTextName();
            }
        } else if (base != null && base.getEntity() == null) {
            resolved = base.getTextName();
        } else {
            //? if >=26.3 {
            resolved = "";
            //? } else {
            //resolved = "Server";
            //? }
        }
        this.cachedTextName = resolved;
        return resolved;
    }

    @Override
    public Component getDisplayName() {
        Component cached = this.cachedDisplayName;
        if (cached != null) {
            return cached;
        }
        Entity e = this.viewEntity;
        CommandSourceStack base = this.ambientBase;
        Component resolved;
        if (e != null) {
            if (base != null && base.getEntity() == e) {
                resolved = base.getDisplayName();
            } else {
                resolved = e.getDisplayName();
            }
        } else if (base != null && base.getEntity() == null) {
            resolved = base.getDisplayName();
        } else {
            //? if >=26.3 {
            resolved = CommonComponents.EMPTY;
            //? } else {
            //resolved = Component.literal("Server");
            //? }
        }
        this.cachedDisplayName = resolved;
        return resolved;
    }

    @Override
    public PermissionSet permissions() {
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.permissions() : LevelBasedPermissionSet.GAMEMASTER;
    }

    @Override
    public PermissionContext getPermissionContext() {
        return materializeImmutableSnapshot().getPermissionContext();
    }

    @Override
    public boolean isSilent() {
        CommandSourceStack base = this.ambientBase;
        return base == null || base.isSilent();
    }

    @Override
    public CommandResultCallback callback() {
        return this.viewCallback;
    }

    @Override
    public CommandSigningContext getSigningContext() {
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.getSigningContext() : CommandSigningContext.ANONYMOUS;
    }

    @Override
    public TaskChainer getChatMessageChainer() {
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.getChatMessageChainer() : TaskChainer.immediate(getServer());
    }

    // =========================================================================
    // Feedback / Messaging (superclass reads private final source & silent)
    // =========================================================================

    @Override
    public void sendChatMessage(OutgoingChatMessage message, boolean filter, ChatType.Bound chatType) {
        if (isSilent()) {
            return;
        }
        materializeImmutableSnapshot().sendChatMessage(message, filter, chatType);
    }

    @Override
    public void sendSystemMessage(Component message) {
        if (isSilent()) {
            return;
        }
        ServerPlayer player = getPlayer();
        if (player != null) {
            player.sendSystemMessage(message);
        } else {
            resolveCommandSource().sendSystemMessage(message);
        }
    }

    @Override
    public void sendSuccess(Supplier<Component> messageSupplier, boolean allowLogging) {
        if (isSilent()) {
            return;
        }
        CommandSource src = resolveCommandSource();
        if (!src.acceptsSuccess() && !(allowLogging && src.shouldInformAdmins())) {
            return;
        }
        materializeImmutableSnapshot().sendSuccess(messageSupplier, allowLogging);
    }

    @Override
    public void sendFailure(Component message) {
        if (isSilent()) {
            return;
        }
        CommandSource src = resolveCommandSource();
        if (!src.acceptsFailure()) {
            return;
        }
        materializeImmutableSnapshot().sendFailure(message);
    }

    // =========================================================================
    // World / Registry / Server Queries (superclass reads private final server/level)
    // =========================================================================

    @Override
    public Set<ResourceKey<Level>> levels() {
        MinecraftServer srv = getServer();
        return srv != null ? srv.levelKeys() : Set.of();
    }

    @Override
    public FeatureFlagSet enabledFeatures() {
        ServerLevel lvl = this.viewLevel;
        if (lvl != null) {
            return lvl.enabledFeatures();
        }
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.enabledFeatures() : FeatureFlagSet.of();
    }

    //? if >=26.4 {
    @Override
    public HolderLookup.Provider holderLookups() {
        MinecraftServer srv = getServer();
        if (srv != null) {
            return srv.reloadableRegistries().lookup();
        }
        CommandSourceStack base = this.ambientBase;
        return base != null ? base.holderLookups() : null;
    }

    @Override
    public HolderGetter.Provider holderGetters() {
        return holderLookups();
    }
    //? } else if >=26.3 {
    //@Override
    //public RegistryAccess registryAccess() {
    //    MinecraftServer srv = getServer();
    //    if (srv != null) {
    //        return srv.registryAccess();
    //    }
    //    CommandSourceStack base = this.ambientBase;
    //    return base != null ? base.registryAccess() : null;
    //}
    //
    //@Override
    //public Collection<String> getOnlinePlayerNames() {
    //    MinecraftServer srv = getServer();
    //    return srv != null ? Lists.newArrayList(srv.getPlayerNames()) : Collections.emptyList();
    //}
    //
    //@Override
    //public Collection<String> getAllTeams() {
    //    MinecraftServer srv = getServer();
    //    return srv != null ? srv.getScoreboard().getTeamNames() : Collections.emptyList();
    //}
    //
    //@Override
    //public <E> CompletableFuture<Suggestions> suggestRegistryElements(
    //        ResourceKey<? extends Registry<E>> resourceKey,
    //        SharedSuggestionProvider.ElementSuggestionType type,
    //        SuggestionsBuilder builder,
    //        CommandContext<?> context,
    //        Predicate<E> filter
    //) {
    //    return materializeImmutableSnapshot().suggestRegistryElements(resourceKey, type, builder, context, filter);
    //}
    //? } else {
    //@Override
    //public RegistryAccess registryAccess() {
    //    MinecraftServer srv = getServer();
    //    if (srv != null) {
    //        return srv.registryAccess();
    //    }
    //    CommandSourceStack base = this.ambientBase;
    //    return base != null ? base.registryAccess() : null;
    //}
    //
    //@Override
    //public Collection<String> getOnlinePlayerNames() {
    //    MinecraftServer srv = getServer();
    //    return srv != null ? Lists.newArrayList(srv.getPlayerNames()) : Collections.emptyList();
    //}
    //
    //@Override
    //public Collection<String> getAllTeams() {
    //    MinecraftServer srv = getServer();
    //    return srv != null ? srv.getScoreboard().getTeamNames() : Collections.emptyList();
    //}
    //
    //@Override
    //public CompletableFuture<Suggestions> suggestRegistryElements(
    //        ResourceKey<? extends Registry<?>> resourceKey,
    //        SharedSuggestionProvider.ElementSuggestionType type,
    //        SuggestionsBuilder builder,
    //        CommandContext<?> context
    //) {
    //    return materializeImmutableSnapshot().suggestRegistryElements(resourceKey, type, builder, context);
    //}
    //? }

    // =========================================================================
    // Copy-on-Escape Mutators (ALL delegate to immutable Vanilla snapshot!)
    // =========================================================================

    @Override
    public CommandSourceStack withSource(CommandSource source) {
        return materializeImmutableSnapshot().withSource(source);
    }

    @Override
    public CommandSourceStack withEntity(Entity entity) {
        return materializeImmutableSnapshot().withEntity(entity);
    }

    @Override
    public CommandSourceStack withPosition(Vec3 pos) {
        return materializeImmutableSnapshot().withPosition(pos);
    }

    @Override
    public CommandSourceStack withRotation(Vec2 rotation) {
        return materializeImmutableSnapshot().withRotation(rotation);
    }

    @Override
    public CommandSourceStack withCallback(CommandResultCallback callback) {
        return materializeImmutableSnapshot().withCallback(callback);
    }

    @Override
    public CommandSourceStack withCallback(
            CommandResultCallback callback, BinaryOperator<CommandResultCallback> combiner
    ) {
        return materializeImmutableSnapshot().withCallback(callback, combiner);
    }

    @Override
    public CommandSourceStack withSuppressedOutput() {
        return materializeImmutableSnapshot().withSuppressedOutput();
    }

    @Override
    public CommandSourceStack withPermission(PermissionSet permissions) {
        return materializeImmutableSnapshot().withPermission(permissions);
    }

    @Override
    public CommandSourceStack withMaximumPermission(PermissionSet permissions) {
        return materializeImmutableSnapshot().withMaximumPermission(permissions);
    }

    @Override
    public CommandSourceStack withAnchor(EntityAnchorArgument.Anchor anchor) {
        return materializeImmutableSnapshot().withAnchor(anchor);
    }

    @Override
    public CommandSourceStack withLevel(ServerLevel level) {
        return materializeImmutableSnapshot().withLevel(level);
    }

    @Override
    public CommandSourceStack facing(Entity entity, EntityAnchorArgument.Anchor anchor) {
        return materializeImmutableSnapshot().facing(entity, anchor);
    }

    @Override
    public CommandSourceStack facing(Vec3 target) {
        return materializeImmutableSnapshot().facing(target);
    }

    @Override
    public CommandSourceStack withSigningContext(CommandSigningContext signingContext, TaskChainer chatMessageChainer) {
        return materializeImmutableSnapshot().withSigningContext(signingContext, chatMessageChainer);
    }
}
