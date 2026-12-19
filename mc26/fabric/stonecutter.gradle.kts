plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "26.4.1" /* [SC] DO NOT EDIT */

tasks.register("chiseledTest") {
    group = "verification"
    dependsOn(stonecutter.versions.map { "${project.path}:${it.project}:test" })
}

tasks.register("chiseledJar") {
    group = "build"
    dependsOn(stonecutter.versions.map { "${project.path}:${it.project}:jar" })
}
