plugins {
    id("java")
    id("application")
}

group = "com.brandontoner"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(27))
    }
}

application {
    mainClass.set("com.brandontoner.hbjava.Main")
}

dependencies {
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")
    // lz4-java moved to at.yawk.lz4 coordinates; org.lz4:lz4-java:1.8.1 publishes a POM
    // but no jar, and both declare the same Gradle capability, which fails resolution.
    implementation("at.yawk.lz4:lz4-java:1.16.0")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // lz4-java uses JNI; JDK 27 warns about restricted native access without this flag.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// The delta-restore tool: gradlew restore --args="--out DIR --live PREFIX=LIVE <archive.hbk>"
tasks.register<JavaExec>("restore") {
    group = "application"
    description = "Run RestoreDeltas: extract per-version deltas, deduped against live copies"
    mainClass.set("com.brandontoner.hbjava.RestoreDeltas")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}