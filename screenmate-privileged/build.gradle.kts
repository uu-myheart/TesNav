plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "co.screenmate.can.privileged"
    compileSdk {
        version = release(37)
    }
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":screenmate-common"))
    implementation(libs.kotlinx.coroutines.android)
}
