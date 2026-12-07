plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// 本番ビルドで Firebase プロジェクトの google-services.json を置いた場合だけ有効化する。
// ローカル開発 (local flavor) は FCM なしで動くため不要。
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val keepAdbInKiosk = providers.gradleProperty("keepAdbInKiosk").map(String::toBooleanStrict).orElse(false)
val quietTest = providers.gradleProperty("quietTest").map(String::toBooleanStrict).orElse(false)

android {
    namespace = "io.github.yusukeiwaki.rakuminimimamori"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.yusukeiwaki.rakuminimimamori"
        minSdk = 28
        // 設計書の推奨どおり 28。ストア配布せず adb で入れる前提。
        targetSdk = 28
        versionCode = providers.gradleProperty("releaseVersionCode").map(String::toInt).orElse(1).get()
        versionName = providers.gradleProperty("releaseVersionName").orElse("0.1.0").get()
        buildConfigField("boolean", "KEEP_ADB_IN_KIOSK", keepAdbInKiosk.get().toString())
        buildConfigField("boolean", "QUIET_TEST", "false")
    }
    flavorDimensions += "env"
    productFlavors {
        create("local") {
            dimension = "env"
            manifestPlaceholders["otaChannel"] = "local"
            // エミュレータから見た開発ホスト。実機で使う場合は PC の LAN IP に変える。
            buildConfigField("String", "SERVER_BASE", "\"http://10.0.2.2:8787\"")
            buildConfigField("boolean", "LOCAL_DEV", "true")
            buildConfigField("boolean", "QUIET_TEST", quietTest.get().toString())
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
    lint {
        // 子ども端末はストア配布せず targetSdk=28 を設計書どおり維持するため、
        // Google Play 向けの targetSdk 要件チェックだけを外す。
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":ota"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.work.runtime)
    implementation(libs.zxing.core)
    "prodImplementation"(libs.firebase.messaging)
    testImplementation(libs.junit)
}
