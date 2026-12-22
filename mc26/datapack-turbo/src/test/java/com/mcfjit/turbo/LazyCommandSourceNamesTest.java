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
//? if >=26.3 {
import net.minecraft.network.chat.CommonComponents;
//? }
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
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
 * Tests for Stage 3A.1 {@link MixinCommandSourceStack} &amp; {@link LazyCommandSourceNames} across
 * MC 26.1.2, 26.3, and 26.4.1.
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

        @Override
        public String getPlainTextName() {
            nameCalls.incrementAndGet();
            return plain;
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
        //? if >=26.3 {
        if (entity != null) {
            return new CommandSourceStack(
                    CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
                    LevelBasedPermissionSet.GAMEMASTER, null, entity);
        }
        return new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
                LevelBasedPermissionSet.GAMEMASTER, Component.literal("Server"), null);
        //? } else {
        //return new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
        //        LevelBasedPermissionSet.GAMEMASTER, "Server", Component.literal("Server"), null, entity);
        //? }
    }

    @Test
    void mixinRegisteredZeroOverwriteRedirectAndTargetsExistInCssBytecode() throws Exception {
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

        for (Method m : MixinCommandSourceStack.class.getDeclaredMethods()) {
            assertNull(m.getAnnotation(Overwrite.class), "MixinCommandSourceStack must NOT use @Overwrite");
            assertNull(m.getAnnotation(Redirect.class), "MixinCommandSourceStack must NOT use @Redirect");
        }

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
                            "@WrapOperation target missing in CommandSourceStack.withEntity: " + at.target());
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
        //? if >=26.3 {
        assertEquals(0, wrapCount, "MC >=26.3 already uses lazy NamesProvider.FOR_ENTITY in withEntity");
        assertEquals(4, injectCount, "MC >=26.3 uses HEAD+RETURN @Inject caching on getTextName & getDisplayName");
        //? } else {
        //assertEquals(2, wrapCount, "MC 26.1.2 wraps getPlainTextName & getDisplayName in withEntity");
        //assertEquals(2, injectCount, "MC 26.1.2 uses HEAD @Inject sentinel resolution on getTextName & getDisplayName");
        //? }
    }

    @Test
    void lazyNamesDeferComputeCacheChainAndPreserveNullSemantics() throws Exception {
        Component expectedDisplay = Component.literal("HeroDisplay");
        CountingEntity ent = newCountingEntity("HeroPlain", expectedDisplay);
        CommandSourceStack base = makeBaseSource(null);

        //? if >=26.3 {
        // On MC >=26.3, Vanilla CommandSourceStack.withEntity(e) natively uses lazy NamesProvider.FOR_ENTITY!
        CommandSourceStack withEnt = base.withEntity(ent);
        assertEquals(0, ent.displayNameCalls.get(), "withEntity(e) must NOT eagerly call getDisplayName()");
        assertEquals(0, ent.nameCalls.get(), "withEntity(e) must NOT eagerly call getPlainTextName()");
        assertSame(ent, withEnt.getEntity());

        assertEquals(expectedDisplay, withEnt.getDisplayName());
        assertEquals("HeroPlain", withEnt.getTextName());
        assertEquals(1, ent.displayNameCalls.get());
        assertEquals(1, ent.nameCalls.get());

        // Chained withEntity(e).withPosition(...).withRotation(...) remains lazy until read
        CountingEntity ent2 = newCountingEntity("ChainedPlain", Component.literal("ChainedDisplay"));
        CommandSourceStack chained = base.withEntity(ent2)
                .withPosition(new Vec3(10, 64, -5))
                .withRotation(new Vec2(15f, 90f));
        assertEquals(0, ent2.displayNameCalls.get());
        assertEquals(0, ent2.nameCalls.get());
        assertEquals(Component.literal("ChainedDisplay"), chained.getDisplayName());
        assertEquals("ChainedPlain", chained.getTextName());
        assertEquals(1, ent2.displayNameCalls.get());
        assertEquals(1, ent2.nameCalls.get());

        // withEntity(null) preserves exact Vanilla >=26.3 semantics
        assertSame(base, base.withEntity(null));
        CommandSourceStack cleared = withEnt.withEntity(null);
        assertNull(cleared.getEntity());
        assertEquals(CommonComponents.EMPTY, cleared.getDisplayName());
        assertEquals("", cleared.getTextName());
        assertEquals(CommonComponents.EMPTY, LazyCommandSourceNames.computeDisplayName(null));
        assertEquals("", LazyCommandSourceNames.computeTextName(null));
        //? } else {
        //// On MC 26.1.2, simulate exact MixinCommandSourceStack sentinel mechanics in headless JUnit
        //var ctor = CommandSourceStack.class.getDeclaredConstructor(
        //        CommandSource.class, Vec3.class, Vec2.class, net.minecraft.server.level.ServerLevel.class,
        //        net.minecraft.server.permissions.PermissionSet.class, String.class, Component.class,
        //        net.minecraft.server.MinecraftServer.class, Entity.class, boolean.class,
        //        net.minecraft.commands.CommandResultCallback.class,
        //        net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.class,
        //        net.minecraft.commands.CommandSigningContext.class, net.minecraft.util.TaskChainer.class);
        //ctor.setAccessible(true);
        //Field srcField = CommandSourceStack.class.getDeclaredField("source");
        //srcField.setAccessible(true);
        //Field textField = CommandSourceStack.class.getDeclaredField("textName");
        //textField.setAccessible(true);
        //Field dispField = CommandSourceStack.class.getDeclaredField("displayName");
        //dispField.setAccessible(true);
        //
        //CommandSourceStack withEnt = ctor.newInstance(
        //        srcField.get(base), base.getPosition(), base.getRotation(), base.getLevel(),
        //        base.permissions(), LazyCommandSourceNames.LAZY_TEXT_SENTINEL,
        //        LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL, base.getServer(), ent, base.isSilent(),
        //        base.callback(), base.getAnchor(), base.getSigningContext(), base.getChatMessageChainer());
        //assertEquals(0, ent.displayNameCalls.get());
        //assertEquals(0, ent.nameCalls.get());
        //
        //// Resolve & cache in-place
        //Component resolvedDisp = dispField.get(withEnt) == LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL
        //        ? LazyCommandSourceNames.computeDisplayName(withEnt.getEntity()) : (Component) dispField.get(withEnt);
        //dispField.set(withEnt, resolvedDisp);
        //assertEquals(expectedDisplay, resolvedDisp);
        //assertEquals(1, ent.displayNameCalls.get());
        //assertSame(resolvedDisp, dispField.get(withEnt));
        //
        //String resolvedText = textField.get(withEnt) == LazyCommandSourceNames.LAZY_TEXT_SENTINEL
        //        ? LazyCommandSourceNames.computeTextName(withEnt.getEntity()) : (String) textField.get(withEnt);
        //textField.set(withEnt, resolvedText);
        //assertEquals("HeroPlain", resolvedText);
        //assertEquals(1, ent.nameCalls.get());
        //assertSame(resolvedText, textField.get(withEnt));
        //
        //// Chained withPosition preserves sentinels and resolves cleanly
        //CountingEntity ent2 = newCountingEntity("ChainedPlain", Component.literal("ChainedDisplay"));
        //CommandSourceStack lazy2 = ctor.newInstance(
        //        srcField.get(base), base.getPosition(), base.getRotation(), base.getLevel(),
        //        base.permissions(), LazyCommandSourceNames.LAZY_TEXT_SENTINEL,
        //        LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL, base.getServer(), ent2, base.isSilent(),
        //        base.callback(), base.getAnchor(), base.getSigningContext(), base.getChatMessageChainer());
        //CommandSourceStack chained = lazy2.withPosition(new Vec3(10, 64, -5));
        //assertEquals(0, ent2.displayNameCalls.get());
        //assertSame(LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL, dispField.get(chained));
        //assertEquals(Component.literal("ChainedDisplay"), LazyCommandSourceNames.computeDisplayName(chained.getEntity()));
        //assertEquals("ChainedPlain", LazyCommandSourceNames.computeTextName(chained.getEntity()));
        //
        //// withEntity(null) semantics
        //assertSame(base, base.withEntity(null));
        //assertThrows(NullPointerException.class, () -> withEnt.withEntity(null));
        //? }
    }
}
