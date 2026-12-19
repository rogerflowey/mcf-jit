plugins {
    java
    id("net.fabricmc.fabric-loom") version "1.20.2" apply false
}

allprojects {
    group = "com.mcfjit"
    version = findProperty("projectVersion")?.toString() ?: "0.3.0-alpha.1"

    repositories {
        mavenCentral()
    }
}

subprojects {
    if (project.path == ":datapack-turbo" || project.path == ":fabric") {
        return@subprojects
    }

    apply(plugin = "java-library")

    val isSharedCore = project.path == ":mcf-ir" || project.path == ":mcf-jit-codegen"

    java {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        if (!isSharedCore) {
            options.release.set(25)
        }
    }

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
