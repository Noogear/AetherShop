plugins {
    `java-library`
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/maven-releases/")
    maven("https://repo.momirealms.net/releases/")
    maven("https://repo.momirealms.net/snapshots/")
    maven("https://repo.extendedclip.com/releases/")
}

dependencies {
    annotationProcessor("com.aether:aether-database-apt:1.0.0")

    implementation(project(":api"))
    implementation(project(":engine"))

    compileOnly("com.aether:aether-economy:1.0.0")
    compileOnly("com.aether:aether-math:1.0.0")
    compileOnly("com.aether:aether-common:1.0.0")
    compileOnly("com.aether:aether-text:1.0.0")
    compileOnly("com.aether:aether-item:1.0.0")
    compileOnly("com.aether:aether-action:1.0.0")
    compileOnly("com.aether:aether-prompt:1.0.0")
    compileOnly("com.aether:aether-gui:1.0.0")
    compileOnly("com.aether:aether-hologram:1.0.0")
    compileOnly("com.aether:aether-packet:1.0.0")
    compileOnly("com.aether:aether-protection:1.0.0")
    compileOnly("com.aether:aether-database:1.0.0")
    compileOnly("com.aether:aether-runtime:1.0.0")
    compileOnly("com.aether:aether-loop:1.0.0")
    compileOnly("com.aether:aether-hook:1.0.0")
    compileOnly("com.aether:aether-config-core:1.0.0")
    compileOnly("com.aether:aether-config-yaml:1.0.0")
    compileOnly("com.aether:aether-config-paper:1.0.0")

    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
    compileOnly("com.github.retrooper:packetevents-spigot:2.14.0")
    compileOnly("it.unimi.dsi:fastutil:8.5.18")
    compileOnly("com.github.ben-manes.caffeine:caffeine:3.2.3")
    compileOnly("org.jetbrains:annotations:24.1.0")

    // Optional Aether ecosystem integrations (loaded only when respective plugins are enabled)
    compileOnly("com.aether.sky:api:1.0.0")
    compileOnly("com.aether.chests:api:1.0.0")

    testImplementation("com.aether:aether-economy:1.0.0")
    testImplementation("com.github.retrooper:packetevents-spigot:2.14.0")
    testImplementation("com.aether:aether-math:1.0.0")
    testImplementation("com.aether:aether-common:1.0.0")
    testImplementation("com.aether:aether-text:1.0.0")
    testImplementation("com.aether:aether-item:1.0.0")
    testImplementation("com.aether:aether-action:1.0.0")
    testImplementation("com.aether:aether-prompt:1.0.0")
    testImplementation("com.aether:aether-gui:1.0.0")
    testImplementation("com.aether:aether-hologram:1.0.0")
    testImplementation("com.aether:aether-packet:1.0.0")
    testImplementation("com.aether:aether-protection:1.0.0")
    testImplementation("com.aether:aether-database:1.0.0")
    testImplementation("com.aether:aether-runtime:1.0.0")
    testImplementation("com.aether:aether-loop:1.0.0")
    testImplementation("com.aether:aether-hook:1.0.0")
    testImplementation("com.aether:aether-config-core:1.0.0")
    testImplementation("com.aether:aether-config-yaml:1.0.0")
    testImplementation("com.aether:aether-config-paper:1.0.0")
    testImplementation("io.papermc.paper:paper-api:26.3.build.273-stable")
    testImplementation("it.unimi.dsi:fastutil:8.5.18")
    testImplementation("com.github.ben-manes.caffeine:caffeine:3.2.3")
    testImplementation("com.zaxxer:HikariCP:6.2.1")
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.mockito:mockito-core:5.23.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

extra["aetherPluginName"] = "AetherShop"
extra["aetherPluginProjects"] = listOf(":api", ":engine")
apply(from = "../../AetherLib/gradle/aether-plugin-convention.gradle")
