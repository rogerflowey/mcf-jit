plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.21.11" /* [SC] DO NOT EDIT */

stonecutter parameters {
    val pre12111 = eval(current.version, "<1.21.11")

    // Exact bijective MC-package replacements (zero global word-boundary regexes that mangle prose/comments)
    replacements.string(pre12111) {
        replace("net.minecraft.resources.Identifier", "net.minecraft.resources.ResourceLocation")
    }
    replacements.string(pre12111) {
        replace("Lnet/minecraft/resources/Identifier;", "Lnet/minecraft/resources/ResourceLocation;")
    }
    replacements.string(pre12111) {
        replace(".dimension().identifier()", ".dimension().location()")
    }
    replacements.string(pre12111) {
        replace("net.minecraft.world.level.gamerules.GameRules", "net.minecraft.world.level.GameRules")
    }
    replacements.string(pre12111) {
        replace("net.minecraft.advancements.criterion.", "net.minecraft.advancements.critereon.")
    }
    replacements.string(pre12111) {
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
