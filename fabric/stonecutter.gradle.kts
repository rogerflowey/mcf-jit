plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.21.11" /* [SC] DO NOT EDIT */

stonecutter parameters {
    // Scoped, exact type/package/descriptor replacements (NO global \bIdentifier\b regex that mangles prose/strings!)
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("net.minecraft.resources.Identifier", "net.minecraft.resources.ResourceLocation")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("Lnet/minecraft/resources/Identifier;", "Lnet/minecraft/resources/ResourceLocation;")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("net.minecraft.commands.arguments.IdentifierArgument", "net.minecraft.commands.arguments.ResourceLocationArgument")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace(".dimension().identifier()", ".dimension().location()")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("net.minecraft.world.level.gamerules.GameRules", "net.minecraft.world.level.GameRules")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("net.minecraft.advancements.criterion.", "net.minecraft.advancements.critereon.")
    }
    replacements.string(eval(current.version, "<1.21.11")) {
        replace("Lnet/minecraft/advancements/criterion/", "Lnet/minecraft/advancements/critereon/")
    }
}

tasks.register("chiseledTest") {
    group = "verification"
    dependsOn(stonecutter.tasks.named("test").map { it.values })
}

tasks.register("chiseledRemapJar") {
    group = "build"
    dependsOn(stonecutter.tasks.named("remapJar").map { it.values })
}
