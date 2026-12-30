plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.autoauto.lobby"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    flavorDimensions += "venue"
    productFlavors {
        create("atlas") {
            dimension = "venue"
            applicationId = "dev.autoauto.atlas"
            resValue("string", "app_name", "Atlas Demo")
        }
        create("reef") {
            dimension = "venue"
            applicationId = "dev.autoauto.reef"
            resValue("string", "app_name", "Reef Demo")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
