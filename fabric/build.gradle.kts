plugins {
    java
    id("net.fabricmc.fabric-loom") version "1.19-SNAPSHOT"
}

base {
    archivesName.set("ml-anticheat-fabric")
}

loom {
    mods {
        create("mlac") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    // Minecraft 26.4.1 is unobfuscated: no mappings() and no remapping
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")

    implementation("net.fabricmc:fabric-loader:${property("fabric_loader_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")

    implementation(project(":core"))
    include(project(":core"))

    // Bundle ONNX Runtime jar cleanly inside Fabric jar-in-jar (keep native resolution intact)
    include("com.microsoft.onnxruntime:onnxruntime:${property("onnxruntime_version")}")
}

tasks.processResources {
    val mcVer = project.property("minecraft_version").toString()
    val modVer = project.version.toString()
    inputs.property("version", modVer)
    inputs.property("minecraft_version", mcVer)
    filesMatching("fabric.mod.json") {
        expand(
            "version" to modVer,
            "minecraft_version" to mcVer
        )
    }
}

tasks.jar {
    from(rootProject.file("core/src/main/resources")) {
        include("mlac/**")
    }
}

val slimJar = tasks.register<Jar>("slimJar") {
    group = "build"
    description = "Assembles a slim Fabric mod jar without the nested ONNX Runtime jar (uses pure-Java fallback)."
    dependsOn(tasks.jar)
    archiveBaseName.set("ml-anticheat-fabric")
    archiveClassifier.set("slim")
    from(zipTree(tasks.jar.get().archiveFile)) {
        exclude("META-INF/jars/onnxruntime-*.jar")
        exclude("fabric.mod.json")
    }
    val modJsonSrc = tasks.jar.get().archiveFile
    from(zipTree(modJsonSrc).matching { include("fabric.mod.json") }) {
        filter { line ->
            // Strip nested onnxruntime entry from Fabric jar-in-jar metadata
            line.replace(Regex(",\\s*\\{\"file\":\"META-INF/jars/onnxruntime-[^\"]+\\.jar\"}"), "")
                .replace(Regex("\\{\"file\":\"META-INF/jars/onnxruntime-[^\"]+\\.jar\"},\\s*"), "")
                .replace(Regex("\"jars\":\\[\\{\"file\":\"META-INF/jars/onnxruntime-[^\"]+\\.jar\"}],?"), "")
        }
    }
}

tasks.build {
    dependsOn(slimJar)
}
