plugins {
    id("com.aether.java25")
}

dependencies {
    compileOnly(libs.jetbrains.annotations)
    implementation(libs.aether.economy)
    implementation(libs.aether.math)
    runtimeOnly(libs.caffeine)
}
