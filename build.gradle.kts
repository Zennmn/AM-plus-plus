plugins {
    id("com.android.application") version "9.3.2" apply false
    id("com.android.library") version "9.3.2" apply false
    id("com.android.kotlin.multiplatform.library") version "9.3.2" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
}

subprojects {
    // Match the @Config SDKs used by each Robolectric suite.
    val robolectricSdkVersion = when (name) {
        "app", "host-applemusic", "player" -> "13-robolectric-9030017-i7"
        "lyrics" -> "15-robolectric-13954326-i7"
        else -> null
    }
    if (robolectricSdkVersion != null) {
        val robolectricSdk = configurations.detachedConfiguration(
            dependencies.create("org.robolectric:android-all-instrumented:$robolectricSdkVersion"),
        ).apply { isTransitive = false }
        val sdkDirectory = layout.buildDirectory.dir("robolectric-sdk")
        val prepareRobolectricSdk = tasks.register<Sync>("prepareRobolectricSdk") {
            from(robolectricSdk)
            into(sdkDirectory)
        }
        tasks.withType<Test>().configureEach {
            dependsOn(prepareRobolectricSdk)
            inputs.dir(sdkDirectory).withPropertyName("robolectricSdk").withPathSensitivity(PathSensitivity.RELATIVE)
            systemProperty("robolectric.dependency.dir", sdkDirectory.get().asFile.absolutePath)
        }
    }

    tasks.withType<Test>().configureEach {
        if (project.name == "app" || project.name == "host-applemusic") {
            // Structural regressions read source text directly, including other modules.
            inputs.files(rootProject.fileTree(rootDir) {
                include(rootProject.subprojects.map { "${it.name}/src/**" })
                include("settings.gradle.kts", "build.gradle.kts", "gradle.properties", "*/build.gradle.kts")
            }).withPropertyName("sourceContracts").withPathSensitivity(PathSensitivity.RELATIVE)
        }
    }
}
