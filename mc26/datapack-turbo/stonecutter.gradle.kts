plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "26.4.1" /* [SC] DO NOT EDIT */

stonecutter parameters {
    val pre263 = eval(current.version, "<26.3")

    replacements.regex(pre263) {
        replace(
            "net\\.minecraft\\.advancements\\.triggers\\.CriterionTrigger\\b",
            "net.minecraft.advancements.CriterionTrigger",
            "net\\.minecraft\\.advancements\\.CriterionTrigger\\b",
            "net.minecraft.advancements.triggers.CriterionTrigger"
        )
    }

    // Exact 1-to-1 bijective replacements between MC 26.3+ and MC 26.1.x advancement packages
    val exactRenames = listOf(
        "net.minecraft.advancements.triggers.CriteriaTriggers" to "net.minecraft.advancements.CriteriaTriggers",
        "net.minecraft.advancements.triggers.SimpleCriterionTrigger" to "net.minecraft.advancements.criterion.SimpleCriterionTrigger",
        "net.minecraft.advancements.triggers.InventoryChangeTrigger" to "net.minecraft.advancements.criterion.InventoryChangeTrigger",
        "net.minecraft.advancements.triggers.PlayerTrigger" to "net.minecraft.advancements.criterion.PlayerTrigger",
        "net.minecraft.advancements.triggers.RecipeCraftedTrigger" to "net.minecraft.advancements.criterion.RecipeCraftedTrigger",
        "net.minecraft.advancements.triggers.KilledTrigger" to "net.minecraft.advancements.criterion.KilledTrigger",
        "net.minecraft.advancements.triggers.ItemUsedOnLocationTrigger" to "net.minecraft.advancements.criterion.ItemUsedOnLocationTrigger",
        "net.minecraft.advancements.triggers.ConsumeItemTrigger" to "net.minecraft.advancements.criterion.ConsumeItemTrigger",
        "net.minecraft.advancements.triggers.EntityHurtPlayerTrigger" to "net.minecraft.advancements.criterion.EntityHurtPlayerTrigger",
        "net.minecraft.advancements.triggers.PlayerHurtEntityTrigger" to "net.minecraft.advancements.criterion.PlayerHurtEntityTrigger",
        "net.minecraft.advancements.triggers.PlayerInteractTrigger" to "net.minecraft.advancements.criterion.PlayerInteractTrigger",
        "net.minecraft.advancements.predicates.entity.EntityPredicate" to "net.minecraft.advancements.criterion.EntityPredicate",
        "net.minecraft.advancements.predicates.entity.PlayerPredicate" to "net.minecraft.advancements.criterion.PlayerPredicate",
        "net.minecraft.advancements.predicates.entity.EntityTypePredicate" to "net.minecraft.advancements.criterion.EntityTypePredicate",
        "net.minecraft.advancements.predicates.entity.EntityEquipmentPredicate" to "net.minecraft.advancements.criterion.EntityEquipmentPredicate",
        "net.minecraft.advancements.predicates.entity.EntityFlagsPredicate" to "net.minecraft.advancements.criterion.EntityFlagsPredicate",
        "net.minecraft.advancements.predicates.entity.EntitySubPredicate" to "net.minecraft.advancements.criterion.EntitySubPredicate",
        "net.minecraft.advancements.predicates.LocationPredicate" to "net.minecraft.advancements.criterion.LocationPredicate",
        "net.minecraft.advancements.predicates.NbtPredicate" to "net.minecraft.advancements.criterion.NbtPredicate",
        "net.minecraft.advancements.predicates.MinMaxBounds" to "net.minecraft.advancements.criterion.MinMaxBounds",
        "net.minecraft.advancements.predicates.ItemPredicate" to "net.minecraft.advancements.criterion.ItemPredicate",
        "net.minecraft.advancements.predicates.BlockPredicate" to "net.minecraft.advancements.criterion.BlockPredicate",
        "net.minecraft.advancements.predicates.DamagePredicate" to "net.minecraft.advancements.criterion.DamagePredicate",
        "net.minecraft.advancements.predicates.GameTypePredicate" to "net.minecraft.advancements.criterion.GameTypePredicate",
        "net.minecraft.advancements.predicates.DataComponentMatchers" to "net.minecraft.advancements.criterion.DataComponentMatchers"
    )
    for ((modern, legacy) in exactRenames) {
        replacements.string(pre263) {
            replace(modern, legacy)
        }
    }
}

tasks.register("chiseledTest") {
    group = "verification"
    dependsOn(stonecutter.versions.map { "${project.path}:${it.project}:test" })
}

tasks.register("chiseledJar") {
    group = "build"
    dependsOn(stonecutter.versions.map { "${project.path}:${it.project}:jar" })
}
