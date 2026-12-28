plugins {
    java
    id("com.gradleup.shadow") version "9.4.2"
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
}

dependencies {
    paperweight.paperDevBundle("${property("paper_dev_bundle")}")
    implementation(project(":core"))

    testImplementation("org.junit.jupiter:junit-jupiter:${property("junit_version")}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    val modVer = project.version.toString()
    inputs.property("version", modVer)
    filesMatching("paper-plugin.yml") {
        expand("version" to modVer)
    }
}

tasks.shadowJar {
    archiveBaseName.set("ml-anticheat-paper")
    archiveClassifier.set("")
    // Relocate gson only if needed; Paper already bundles gson, so exclude gson from shadow to avoid conflicts.
    dependencies {
        exclude(dependency("com.google.code.gson:gson"))
    }
    // Keep ai.onnxruntime unrelocated so native JNI library resolution succeeds.
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

val slimJar = tasks.register<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("slimJar") {
    group = "build"
    description = "Assembles a slim Paper plugin jar without the ONNX Runtime dependency (uses pure-Java fallback)."
    archiveBaseName.set("ml-anticheat-paper")
    archiveClassifier.set("slim")
    from(sourceSets.main.get().output)
    configurations = listOf(project.configurations.runtimeClasspath.get())
    dependencies {
        exclude(dependency("com.google.code.gson:gson"))
        exclude(dependency("com.microsoft.onnxruntime:onnxruntime"))
    }
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

tasks.build {
    dependsOn(tasks.shadowJar, slimJar)
}
