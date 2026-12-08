plugins { `java-library` }

dependencies {
    compileOnly("org.jetbrains:annotations:26.0.1")
    implementation("com.aether:aether-economy:1.0.0")
    implementation("com.aether:aether-math:1.0.0")
    runtimeOnly("com.github.ben-manes.caffeine:caffeine:3.2.3")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
