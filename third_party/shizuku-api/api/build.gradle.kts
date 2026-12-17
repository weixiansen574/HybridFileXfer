plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "rikka.shizuku.api"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    buildFeatures {
        buildConfig = false
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    api(project(":shizuku-aidl"))
    api(project(":shizuku-shared"))
    api(libs.androidx.annotation)
}
