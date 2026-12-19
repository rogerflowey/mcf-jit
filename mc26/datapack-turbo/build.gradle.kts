plugins {
    id("net.fabricmc.fabric-loom")
    id("dev.kikugie.stonecutter")
}

val mcVersion = stonecutter.current.version
val is263Plus = stonecutter.eval(mcVersion, ">=26.3")
group = "com.mcfjit.turbo"

val fabricApiVersion = when (mcVersion) {
    "26.1.2" -> "0.155.5+26.1.2"
    "26.3" -> "0.170.0+26.3"
    "26.4.1" -> "0.170.0+26.4.1"
    else -> error("Unsupported MC 26.x version for datapack-turbo: $mcVersion")
}

val minecraftDependency = when (mcVersion) {
    "26.1.2" -> ">=26.1 <=26.1.2"
    "26.3" -> "26.3"
    "26.4.1" -> ">=26.4 <=26.4.1"
    else -> mcVersion
}

base {
    archivesName.set("datapack-turbo-$mcVersion")
}

if (is263Plus) {
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/turbo/mixin/AccessorContextAwarePredicate.java")
        exclude("com/mcfjit/turbo/mixin/AccessorIntRange.java")
        exclude("com/mcfjit/turbo/mixin/MixinConditionReference.java")
        exclude("com/mcfjit/turbo/mixin/MixinContextAwarePredicate.java")
    }
} else {
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/turbo/mixin/AccessorEntityPredicate.java")
        exclude("com/mcfjit/turbo/mixin/AccessorIntRangeLine.java")
    }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("minecraft_dependency", minecraftDependency)
    inputs.property("is_26_3_plus", is263Plus)
    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_dependency" to minecraftDependency
        )
    }
    filesMatching("datapack_turbo.mixins.json") {
        if (is263Plus) {
            filter { line ->
                if (line.contains("\"AccessorContextAwarePredicate\"")
                    || line.contains("\"AccessorIntRange\"")
                    || line.contains("\"MixinConditionReference\"")
                    || line.contains("\"MixinContextAwarePredicate\"")) {
                    null
                } else {
                    line
                }
            }
        } else {
            filter { line ->
                if (line.contains("\"AccessorEntityPredicate\"")
                    || line.contains("\"AccessorIntRangeLine\"")) {
                    null
                } else {
                    line
                }
            }
        }
    }
}
