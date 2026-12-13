plugins {
    id("com.aether.plugin")
}

dependencies {
    annotationProcessor(libs.aether.database.apt)

    implementation(project(":api"))
    implementation(project(":engine"))

    compileOnly(platform(libs.aether.bom))
    compileOnly(libs.aether.kernel)
    compileOnly(libs.aether.economy)
    compileOnly(libs.aether.math)
    compileOnly(libs.aether.runtime)
    compileOnly(libs.aether.text)
    compileOnly(libs.aether.item)
    compileOnly(libs.aether.action)
    compileOnly(libs.aether.dialog)
    compileOnly(libs.aether.gui)
    compileOnly(libs.aether.packet)
    compileOnly(libs.aether.protection)
    compileOnly(libs.aether.database)
    compileOnly(libs.aether.config)
    compileOnly(libs.aether.command)

    compileOnly(libs.paper.api)
    compileOnly(libs.packetevents.spigot)
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.jetbrains.annotations)

    // Optional Aether ecosystem integrations (loaded only when respective plugins are enabled)
    compileOnly(libs.aether.sky.api)
    compileOnly(libs.aether.chests.api)

    testImplementation(platform(libs.aether.bom))
    testImplementation(libs.aether.kernel)
    testImplementation(libs.aether.economy)
    testImplementation(libs.packetevents.spigot)
    testImplementation(libs.aether.math)
    testImplementation(libs.aether.runtime)
    testImplementation(libs.aether.text)
    testImplementation(libs.aether.item)
    testImplementation(libs.aether.action)
    testImplementation(libs.aether.dialog)
    testImplementation(libs.aether.gui)
    testImplementation(libs.aether.packet)
    testImplementation(libs.aether.protection)
    testImplementation(libs.aether.database)
    testImplementation(libs.aether.config)
    testImplementation(libs.aether.command)
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.mockito.core)
}

aetherPlugin {
    pluginName.set("AetherShop")
    bundleProjects.set(listOf(":api", ":engine"))
}
