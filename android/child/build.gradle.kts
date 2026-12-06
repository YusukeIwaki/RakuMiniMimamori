plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// 本番ビルドで Firebase プロジェクトの google-services.json を置いた場合だけ有効化する。
// ローカル開発 (local flavor) は FCM なしで動くため不要。
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "jp.example.mimamori"
    compileSdk = 35
    defaultConfig {
        applicationId = "jp.example.mimamori"
        minSdk = 28
        // 設計書の推奨どおり 28。ストア配布せず adb で入れる前提。
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"
    }
    flavorDimensions += "env"
    productFlavors {
        create("local") {
            dimension = "env"
            // エミュレータから見た開発ホスト。実機で使う場合は PC の LAN IP に変える。
            buildConfigField("String", "SERVER_BASE", "\"http://10.0.2.2:8787\"")
            buildConfigField("boolean", "LOCAL_DEV", "true")
        }
        create("prod") {
            dimension = "env"
            // TODO: デプロイした Worker の URL に差し替える。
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
    lint {
        // 子ども端末はストア配布せず targetSdk=28 を設計書どおり維持するため、
        // Google Play 向けの targetSdk 要件チェックだけを外す。
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.work.runtime)
    implementation(libs.zxing.core)
    "prodImplementation"(libs.firebase.messaging)
}
