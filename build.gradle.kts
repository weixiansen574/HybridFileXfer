plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.shadow) apply false
}

allprojects {
    group = "top.weixiansen574.hybridfilexfer"
    version = "4.0.0-SNAPSHOT"
}
