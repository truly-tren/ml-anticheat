plugins {
    `java-library`
}

dependencies {
    api("com.microsoft.onnxruntime:onnxruntime:${property("onnxruntime_version")}")
    api("com.google.code.gson:gson:${property("gson_version")}")

    testImplementation("org.junit.jupiter:junit-jupiter:${property("junit_version")}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
