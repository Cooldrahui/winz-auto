plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
}

// Windows sync clients can lock Gradle outputs. Allow builds on a separate local volume.
subprojects {
    providers.gradleProperty("autoBuildDir").orNull?.let { path ->
        layout.buildDirectory.set(rootProject.file(path).resolve(name))
    }
}
