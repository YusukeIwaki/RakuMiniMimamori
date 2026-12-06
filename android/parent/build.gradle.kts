plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "jp.example.mimamori.parent"
    compileSdk = 35
    defaultConfig {
        applicationId = "jp.example.mimamori.parent"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    flavorDimensions += "env"
    productFlavors {
        create("local") {
            dimension = "env"
            buildConfigField("String", "SERVER_BASE", "\"http://10.0.2.2:8787\"")
            buildConfigField("boolean", "LOCAL_DEV", "true")
        }
        create("prod") {
            dimension = "env"
            buildConfigField("String", "SERVER_BASE", "\"https://mimamori.example.workers.dev\"")
            buildConfigField("boolean", "LOCAL_DEV", "false")
        }
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.embedded)
    implementation(libs.osmdroid)
    "prodImplementation"(libs.firebase.messaging)
}
