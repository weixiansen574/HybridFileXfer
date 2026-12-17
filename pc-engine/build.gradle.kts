import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    `java-library`
    alias(libs.plugins.shadow)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

dependencies {
    api(project(":core"))
    implementation(libs.zxing.core)
    implementation(libs.jmdns)
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.simple)
    constraints {
        implementation(libs.slf4j.api) {
            because("Enforce single SLF4J 2.0.7 API/Provider alignment without 1.7.x StaticLoggerBinder conflicts")
        }
        implementation(libs.slf4j.simple) {
            because("Route SLF4J 2.0.7 logging to stderr without polluting stdout NDJSON IPC")
        }
    }
    testImplementation(libs.junit)
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("hfx-engine")
    archiveClassifier.set("")
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    manifest {
        attributes("Main-Class" to "top.weixiansen574.hybridfilexfer.pc.engine.PcEngineMain")
    }
}

tasks.test {
    dependsOn(tasks.named("shadowJar"))
    useJUnit()
    testLogging {
        events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
    }
}
