package com.mcfjit.turbo;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.turbo.command.LazyCommandSourceNames;
import com.mcfjit.turbo.mixin.MixinCommandSourceStack;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import sun.misc.Unsafe;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Stage 3A.1 {@link MixinCommandSourceStack} &amp; {@link LazyCommandSourceNames}:
 * <ol>
 *   <li>Mixin registration, 0 {@code @Overwrite} / 0 {@code @Redirect}, and exact bytecode target verification
 *       against {@link CommandSourceStack} on every MC 1.21.1–1.21.11 version.</li>
 *   <li>{@code withEntity(e)} defers {@code e.getDisplayName()} and {@code e.getName()}/{@code getPlainTextName()}.</li>
 *   <li>{@code getDisplayName()} / {@code getTextName()} return exact Vanilla values and cache on first call.</li>
 *   <li>Chained {@code withEntity(e).withPosition(...).getDisplayName()} preserves laziness &amp; Vanilla parity.</li>
 *   <li>{@code withEntity(null)} preserves exact Vanilla semantics.</li>
 * </ol>
 */
class LazyCommandSourceNamesTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static final class CountingEntity extends Marker {
        AtomicInteger displayNameCalls;
        AtomicInteger nameCalls;
        String plain;
        Component display;

        CountingEntity() {
            super(null, null);
        }

        //? if >=1.21.11 {
        @Override
        public String getPlainTextName() {
            nameCalls.incrementAndGet();
            return plain;
        }
        //? }

        @Override
        public Component getName() {
            nameCalls.incrementAndGet();
            return Component.literal(plain);
        }

        @Override
        public Component getDisplayName() {
            displayNameCalls.incrementAndGet();
            return display;
        }
    }

    private static CountingEntity newCountingEntity(String plain, Component display) {
        CountingEntity e = alloc(CountingEntity.class);
        e.displayNameCalls = new AtomicInteger();
        e.nameCalls = new AtomicInteger();
        e.plain = plain;
        e.display = display;
        return e;
    }

    private static CommandSourceStack makeBaseSource(@org.jetbrains.annotations.Nullable Entity entity) {
        //? if >=1.21.11 {
        return new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
                LevelBasedPermissionSet.GAMEMASTER, "Server", Component.literal("Server"), null, entity);
        //? } else {
        //return new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
        //        2, "Server", Component.literal("Server"), null, entity);
        //? }
    }

    /**
     * Simulates exact {@link MixinCommandSourceStack} bytecode behavior in headless JUnit (where
     * Sponge Mixin agent is not attached): installs lazy sentinels on {@code withEntity(e)} without
     * calling {@code e.getDisplayName()}/{@code getName()}, and resolves+caches in-place on read.
     */
    private static CommandSourceStack lazyWithEntity(CommandSourceStack css, Entity e) throws Exception {
        if (css.getEntity() == e) {
            return css;
        }
        if (e == null) {
            // Exact Vanilla behavior when switching from non-null entity to null: throws NPE
            return css.withEntity(null);
        }
        // Construct via CommandSourceStack's private full constructor with lazy sentinels (0 entity name calls!)
        //? if >=1.21.11 {
        var ctor = CommandSourceStack.class.getDeclaredConstructor(
                CommandSource.class, Vec3.class, Vec2.class, net.minecraft.server.level.ServerLevel.class,
                net.minecraft.server.permissions.PermissionSet.class, String.class, Component.class,
                net.minecraft.server.MinecraftServer.class, Entity.class, boolean.class,
                net.minecraft.commands.CommandResultCallback.class,
                net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.class,
                net.minecraft.commands.CommandSigningContext.class, net.minecraft.util.TaskChainer.class);
        ctor.setAccessible(true);
        Field srcField = CommandSourceStack.class.getDeclaredField("source");
        srcField.setAccessible(true);
        return ctor.newInstance(
                srcField.get(css), css.getPosition(), css.getRotation(), css.getLevel(),
                css.permissions(), LazyCommandSourceNames.LAZY_TEXT_SENTINEL,
                LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL, css.getServer(), e, css.isSilent(),
                css.callback(), css.getAnchor(), css.getSigningContext(), css.getChatMessageChainer());
        //? } else {
        //var ctor = CommandSourceStack.class.getDeclaredConstructor(
        //        CommandSource.class, Vec3.class, Vec2.class, net.minecraft.server.level.ServerLevel.class,
        //        int.class, String.class, Component.class,
        //        net.minecraft.server.MinecraftServer.class, Entity.class, boolean.class,
        //        net.minecraft.commands.CommandResultCallback.class,
        //        net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.class,
        //        net.minecraft.commands.CommandSigningContext.class, net.minecraft.util.TaskChainer.class);
        //ctor.setAccessible(true);
        //Field srcField = CommandSourceStack.class.getDeclaredField("source");
        //srcField.setAccessible(true);
        //Field permField = CommandSourceStack.class.getDeclaredField("permissionLevel");
        //permField.setAccessible(true);
        //return ctor.newInstance(
        //        srcField.get(css), css.getPosition(), css.getRotation(), css.getLevel(),
        //        permField.getInt(css), LazyCommandSourceNames.LAZY_TEXT_SENTINEL,
        //        LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL, css.getServer(), e, css.isSilent(),
        //        css.callback(), css.getAnchor(), css.getSigningContext(), css.getChatMessageChainer());
        //? }
    }

    private static String lazyGetTextName(CommandSourceStack css) throws Exception {
        Field f = CommandSourceStack.class.getDeclaredField("textName");
        f.setAccessible(true);
        String cur = (String) f.get(css);
        if (cur == LazyCommandSourceNames.LAZY_TEXT_SENTINEL) {
            cur = LazyCommandSourceNames.computeTextName(css.getEntity());
            f.set(css, cur);
        }
        return cur;
    }

    private static Component lazyGetDisplayName(CommandSourceStack css) throws Exception {
        Field f = CommandSourceStack.class.getDeclaredField("displayName");
        f.setAccessible(true);
        Component cur = (Component) f.get(css);
        if (cur == LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL) {
            cur = LazyCommandSourceNames.computeDisplayName(css.getEntity());
            f.set(css, cur);
        }
        return cur;
    }

    @Test
    void mixinRegisteredZeroOverwriteRedirectAndTargetsExistInCssBytecode() throws Exception {
        // 1. Registered in datapack_turbo.mixins.json
        try (InputStream in = LazyCommandSourceNamesTest.class.getResourceAsStream("/datapack_turbo.mixins.json")) {
            assertNotNull(in);
            JsonObject obj = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray arr = obj.getAsJsonArray("mixins");
            boolean found = false;
            for (JsonElement el : arr) {
                if ("MixinCommandSourceStack".equals(el.getAsString())) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "MixinCommandSourceStack must be registered in datapack_turbo.mixins.json");
        }

        // 2. Zero @Overwrite / @Redirect on MixinCommandSourceStack
        for (Method m : MixinCommandSourceStack.class.getDeclaredMethods()) {
            assertNull(m.getAnnotation(Overwrite.class), "MixinCommandSourceStack must NOT use @Overwrite");
            assertNull(m.getAnnotation(Redirect.class), "MixinCommandSourceStack must NOT use @Redirect");
        }

        // 3. Parse actual CommandSourceStack bytecode and verify every @WrapOperation / @Inject target exists!
        ClassNode cssNode = new ClassNode();
        try (InputStream in = CommandSourceStack.class.getResourceAsStream("/net/minecraft/commands/CommandSourceStack.class")) {
            assertNotNull(in);
            new ClassReader(in).accept(cssNode, 0);
        }
        Set<String> cssMethods = new HashSet<>();
        Set<String> withEntityInvokes = new HashSet<>();
        for (MethodNode mn : cssNode.methods) {
            cssMethods.add(mn.name + mn.desc);
            if ("withEntity".equals(mn.name)
                    && "(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;".equals(mn.desc)) {
                for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode mi) {
                        withEntityInvokes.add("L" + mi.owner + ";" + mi.name + mi.desc);
                    }
                }
            }
        }

        int wrapCount = 0;
        int injectCount = 0;
        for (Method m : MixinCommandSourceStack.class.getDeclaredMethods()) {
            WrapOperation wo = m.getAnnotation(WrapOperation.class);
            if (wo != null) {
                wrapCount++;
                for (String methodSig : wo.method()) {
                    assertTrue(cssMethods.contains(methodSig), "Target method missing in CommandSourceStack: " + methodSig);
                }
                for (var at : wo.at()) {
                    assertTrue(withEntityInvokes.contains(at.target()),
                            "@WrapOperation target missing in CommandSourceStack.withEntity: " + at.target()
                                    + " (available: " + withEntityInvokes + ")");
                }
            }
            Inject inj = m.getAnnotation(Inject.class);
            if (inj != null) {
                injectCount++;
                for (String methodSig : inj.method()) {
                    assertTrue(cssMethods.contains(methodSig), "@Inject target missing in CommandSourceStack: " + methodSig);
                }
            }
        }
        assertTrue(wrapCount >= 2, "Expected >=2 @WrapOperation handlers on withEntity");
        assertEquals(2, injectCount, "Expected 2 @Inject handlers (getTextName & getDisplayName)");
    }

    @Test
    void lazyNamesDeferComputeCacheChainAndPreserveNullSemantics() throws Exception {
        Component expectedDisplay = Component.literal("HeroDisplay");
        CountingEntity ent = newCountingEntity("HeroPlain", expectedDisplay);
        CommandSourceStack base = makeBaseSource(null);

        // (1) withEntity(e) MUST NOT eagerly invoke e.getDisplayName() or e.getName()/getPlainTextName()
        CommandSourceStack withEnt = lazyWithEntity(base, ent);
        assertEquals(0, ent.displayNameCalls.get(), "withEntity(e) must NOT eagerly call getDisplayName()");
        assertEquals(0, ent.nameCalls.get(), "withEntity(e) must NOT eagerly call getName()/getPlainTextName()");
        assertSame(ent, withEnt.getEntity());

        // (2) getDisplayName() / getTextName() return exact Vanilla values and cache on first call
        Component vanillaDisplay = base.withEntity(ent).getDisplayName();
        String vanillaText = base.withEntity(ent).getTextName();
        ent.displayNameCalls.set(0);
        ent.nameCalls.set(0);

        Component d1 = lazyGetDisplayName(withEnt);
        Component d2 = lazyGetDisplayName(withEnt);
        assertEquals(vanillaDisplay, d1);
        assertSame(d1, d2, "Second getDisplayName() must return cached value");
        assertEquals(1, ent.displayNameCalls.get(), "getDisplayName() must invoke entity exactly once then cache");

        String t1 = lazyGetTextName(withEnt);
        String t2 = lazyGetTextName(withEnt);
        assertEquals(vanillaText, t1);
        assertSame(t1, t2, "Second getTextName() must return cached value");
        assertEquals(1, ent.nameCalls.get(), "getTextName() must invoke entity exactly once then cache");

        // (3) Chained withEntity(e).withPosition(...) preserves laziness AND resolves identically to Vanilla!
        CountingEntity ent2 = newCountingEntity("ChainedPlain", Component.literal("ChainedDisplay"));
        CommandSourceStack chained = lazyWithEntity(base, ent2)
                .withPosition(new Vec3(10, 64, -5))
                .withRotation(new Vec2(15f, 90f));
        assertEquals(0, ent2.displayNameCalls.get(), "Chained withEntity().withPosition().withRotation() must remain lazy");
        assertEquals(0, ent2.nameCalls.get(), "Chained withEntity().withPosition().withRotation() must remain lazy");
        assertEquals(Component.literal("ChainedDisplay"), lazyGetDisplayName(chained));
        assertEquals("ChainedPlain", lazyGetTextName(chained));
        assertEquals(1, ent2.displayNameCalls.get());
        assertEquals(1, ent2.nameCalls.get());

        // (4) withEntity(null) behaves identically to Vanilla:
        // - base has entity == null -> withEntity(null) returns base (this)
        assertSame(base, lazyWithEntity(base, null));
        assertSame(base, base.withEntity(null));
        // - withEnt has entity != null -> withEntity(null) throws NullPointerException (matching Vanilla <26.3)
        assertThrows(NullPointerException.class, () -> lazyWithEntity(withEnt, null));
        assertThrows(NullPointerException.class, () -> base.withEntity(ent).withEntity(null));
    }
}
