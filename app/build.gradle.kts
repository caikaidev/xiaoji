import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val buildDate: String = LocalDate.now().toString()
// release APK 命名用的时间戳（yyyy-MM-dd-HH-mm），时区取构建机的系统时区
val buildTimestamp: String = SimpleDateFormat("yyyy-MM-dd-HH-mm").format(Date())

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
        versionName = "0.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // 正式签名从环境变量读取（CI 中由 1Password 注入），不要把密码提交进仓库
        create("release") {
            val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            if (!keystorePath.isNullOrEmpty() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("SIGNING_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 检查更新地址由构建时注入（key: xiaoji.updateUrl.debug），留空则需在 App 内「更新地址」中配置
            buildConfigField("String", "UPDATE_URL", "\"${buildValue("xiaoji.updateUrl.debug")}\"")
        }
        release {
            val releaseSigning = signingConfigs.getByName("release")
            // 环境变量具备有效签名时使用 release 签名，否则回退到 debug 签名，保证本地构建不报错
            signingConfig = if (releaseSigning.storeFile?.exists() == true) {
                releaseSigning
            } else {
                signingConfigs.getByName("debug")
            }

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("String", "UPDATE_URL", "\"${buildValue("xiaoji.updateUrl.release")}\"")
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
    // release APK 命名：yyyy-MM-dd-HH-mm-${versionName}.apk；其他构建类型沿用 xiaoji-日期-版本号.apk
    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output.outputFileName = if (variant.buildType.name == "release") {
                "$buildTimestamp-${variant.versionName}.apk"
            } else {
                "xiaoji-$buildDate-${variant.versionName}.apk"
            }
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
