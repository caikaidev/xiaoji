import java.time.LocalDate
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val buildDate: String = LocalDate.now().toString()

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

/**
 * 读取构建配置，优先级：-P 命令行参数 / gradle.properties > local.properties > 环境变量 > 默认值。
 * 例：`./gradlew assembleRelease -Pxiaoji.updateUrl.release=https://.../update.json`
 */
fun buildValue(key: String, default: String = ""): String =
    providers.gradleProperty(key).orNull
        ?: localProperties.getProperty(key)
        ?: System.getenv(key.uppercase().replace('.', '_'))
        ?: default

android {
    namespace = "com.fuji.xiaoji"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.fuji.xiaoji"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // 检查更新地址由构建时注入（key: xiaoji.updateUrl.debug），留空则需在 App 内「更新地址」中配置
            buildConfigField("String", "UPDATE_URL", "\"${buildValue("xiaoji.updateUrl.debug")}\"")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("String", "UPDATE_URL", "\"${buildValue("xiaoji.updateUrl.release")}\"")
            // TODO: 配置正式签名（建议从 local.properties / 环境变量读取，不要把密码提交进仓库）
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    applicationVariants.all {
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output.outputFileName = "xiaoji-$buildDate-${versionName}.apk"
        }
    }
}

dependencies {
    implementation(project(":foundation"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
