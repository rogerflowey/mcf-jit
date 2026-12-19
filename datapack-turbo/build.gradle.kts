plugins {
    id("fabric-loom")
    id("dev.kikugie.stonecutter")
}

val mcVersion = stonecutter.current.version
val isPre1216 = stonecutter.eval(mcVersion, "<1.21.6")
group = "com.mcfjit.turbo"

val fabricApiVersion = when (mcVersion) {
    "1.21.1" -> "0.116.19+1.21.1"
    "1.21.4" -> "0.119.4+1.21.4"
    "1.21.8" -> "0.136.1+1.21.8"
    "1.21.11" -> "0.141.7+1.21.11"
    else -> error("Unsupported MC version for datapack-turbo: $mcVersion")
}

val minecraftDependency = when (mcVersion) {
    "1.21.1" -> ">=1.21 <=1.21.1"
    "1.21.4" -> "1.21.4"
    "1.21.8" -> "1.21.8"
    "1.21.11" -> "1.21.11"
    else -> mcVersion
}

base {
    archivesName.set("datapack-turbo-$mcVersion")
}

if (isPre1216) {
    sourceSets.named("main") {
        java.srcDir(rootProject.file("datapack-turbo/src/pre1216/java"))
    }
    sourceSets.named("test") {
        java.srcDir(rootProject.file("datapack-turbo/src/pre1216Test/java"))
    }
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/turbo/nbt/FilteringValueOutput.java")
        exclude("com/mcfjit/turbo/nbt/NoOpValueOutput.java")
    }
    tasks.named<JavaCompile>("compileTestJava") {
        exclude("com/mcfjit/turbo/nbt/FilteringValueOutputTest.java")
    }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("minecraft_dependency", minecraftDependency)
    inputs.property("is_pre_1_21_6", isPre1216)
    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_dependency" to minecraftDependency
        )
    }
    if (isPre1216) {
        filesMatching("datapack_turbo.mixins.json") {
            filter { line ->
                if (line.contains("\"MixinLivingEntityFilterGuard\",")) {
                    "$line\n    \"MixinPlayerFilterGuard\","
                } else {
                    line
                }
            }
        }
    }
}
