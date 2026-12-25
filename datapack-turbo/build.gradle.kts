plugins {
    id("fabric-loom")
    id("dev.kikugie.stonecutter")
}

val mcVersion = stonecutter.current.version
val isPre1205 = stonecutter.eval(mcVersion, "<1.20.5")
val isPre1216 = stonecutter.eval(mcVersion, "<1.21.6")
group = "com.mcfjit.turbo"

val fabricApiVersion = when (mcVersion) {
    "1.20.4" -> "0.97.3+1.20.4"
    "1.21.1" -> "0.116.19+1.21.1"
    "1.21.4" -> "0.119.4+1.21.4"
    "1.21.8" -> "0.136.1+1.21.8"
    "1.21.11" -> "0.141.7+1.21.11"
    else -> error("Unsupported MC version for datapack-turbo: $mcVersion")
}

val minecraftDependency = when (mcVersion) {
    "1.20.4" -> "1.20.4"
    "1.21.1" -> ">=1.21 <=1.21.1"
    "1.21.4" -> "1.21.4"
    "1.21.8" -> "1.21.8"
    "1.21.11" -> "1.21.11"
    else -> mcVersion
}

base {
    archivesName.set("datapack-turbo-$mcVersion")
}

if (isPre1205) {
    sourceSets.named("main") {
        java.srcDir(rootProject.file("datapack-turbo/src/mc1204/java"))
    }
} else {
    val mc121plus = sourceSets.create("mc121plus")
    sourceSets.named("main") {
        java.srcDir(mc121plus.java.sourceDirectories)
    }
    if (!stonecutter.current.isActive) {
        tasks.named("compileJava") {
            dependsOn(stonecutter.tasks.generateTaskName(mc121plus))
        }
    }
    tasks.named("compileMc121plusJava") { enabled = false }
    tasks.named("processMc121plusResources") { enabled = false }
    tasks.named("mc121plusClasses") { enabled = false }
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
        exclude("com/mcfjit/turbo/nbt/ExcludingValueOutput.java")
        exclude("com/mcfjit/turbo/nbt/PatchingValueInput.java")
        exclude("com/mcfjit/turbo/nbt/NoOpValueOutput.java")
        if (isPre1205) {
            exclude("com/mcfjit/turbo/mixin/AccessorEnchantmentsPredicate.java")
        }
    }
    tasks.named<JavaCompile>("compileTestJava") {
        exclude("com/mcfjit/turbo/nbt/FilteringValueOutputTest.java")
    }
} else {
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/turbo/mixin/MixinPlayerFilterGuard.java")
    }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    implementation(project(":datapack-turbo-common"))
    add("namedElements", project(":datapack-turbo-common"))
    include(project(":datapack-turbo-common"))
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("minecraft_dependency", minecraftDependency)
    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_dependency" to minecraftDependency
        )
    }
}

val harnessJar = tasks.register<Jar>("harnessJar") {
    archiveClassifier.set("harness")
    destinationDirectory.set(layout.buildDirectory.dir("harness-libs"))
    from(sourceSets["test"].output)
    include(
        "com/mcfjit/turbo/AdvancementBenchmarkRunner*.class",
        "com/mcfjit/turbo/DatapackTurboHarnessMod*.class",
        "com/mcfjit/turbo/mixin/AccessorPlayerList*.class",
        "com/mcfjit/turbo/mixin/MixinPlayerAdvancementsBench*.class",
        "fabric.mod.json",
        "datapack_turbo_harness.mixins.json"
    )
}

configurations.create("harnessElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
}

artifacts {
    add("harnessElements", harnessJar)
}
