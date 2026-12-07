plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val googleWebClientId = providers.gradleProperty("googleWebClientId").orElse("")

android {
    namespace = "io.github.yusukeiwaki.rakuminimimamori.parent"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.yusukeiwaki.rakuminimimamori.parent"
        minSdk = 29
        targetSdk = 35
        versionCode = providers.gradleProperty("releaseVersionCode").map(String::toInt).orElse(1).get()
        versionName = providers.gradleProperty("releaseVersionName").orElse("0.1.0").get()
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${googleWebClientId.get()}\"")
    }
    flavorDimensions += "env"
    productFlavors {
        create("local") {
            dimension = "env"
            manifestPlaceholders["otaChannel"] = "local"
            buildConfigField("String", "SERVER_BASE", "\"http://10.0.2.2:8787\"")
            buildConfigField("boolean", "LOCAL_DEV", "true")
        }
        create("prod") {
            dimension = "env"
            manifestPlaceholders["otaChannel"] = "prod"
            buildConfigField("String", "SERVER_BASE", "\"https://rakuminimimamori.yusukeiwaki.workers.dev\"")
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
    implementation(project(":ota"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.credentials.core)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.google.id)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.embedded)
    implementation(libs.osmdroid)
    "prodImplementation"(libs.firebase.messaging)
    testImplementation(libs.junit)
}
