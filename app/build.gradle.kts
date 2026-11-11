import java.text.SimpleDateFormat
import java.util.Date
import java.util.Properties
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// 固化到 APK 中，显示的是构建时间而非设备当前时间；统一使用北京时间。
val buildDate = Date()
fun formatBuildDate(pattern: String): String = SimpleDateFormat(pattern, Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("Asia/Shanghai")
}.format(buildDate)
val buildTimestamp: String = formatBuildDate("yyyyMMdd-HHmmss")
val buildTimeLabel: String = formatBuildDate("yyyy-MM-dd HH:mm:ss") + " UTC+08:00"
// CI 重跑用 attempt 区分；本地使用随机标识，避免同一秒构建重号。
val ciRunId = providers.environmentVariable("GITHUB_RUN_ID").orNull?.takeIf { it.matches(Regex("[0-9]+")) }
val ciRunAttempt = providers.environmentVariable("GITHUB_RUN_ATTEMPT").orNull?.takeIf { it.matches(Regex("[0-9]+")) } ?: "1"
val buildId = if (ciRunId != null) "gh-$ciRunId-$ciRunAttempt" else "local-$buildTimestamp-${UUID.randomUUID()}"
val buildCommit = providers.environmentVariable("GITHUB_SHA").orNull
    ?.takeIf { it.matches(Regex("[0-9a-fA-F]{40,64}")) }?.take(12) ?: "local"

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

/**
 * 读取构建配置，优先级：-P 命令行参数 / gradle.properties > local.properties > 环境变量 > 默认值。
 * 例：`./gradlew assembleRelease -Pxiaoji.updateUrl.release=https://example.com/app-api/app/version`
 */
fun buildValue(key: String, default: String = ""): String =
    providers.gradleProperty(key).orNull
        ?: localProperties.getProperty(key)
        // CI 里未配置的变量会以空串传进来，视为未设置
        ?: System.getenv(key.uppercase().replace('.', '_'))?.takeIf { it.isNotBlank() }
        ?: default

// 转义 URL 配置中的字符，避免生成无效的 BuildConfig 字符串。
fun quotedBuildValue(key: String, default: String = ""): String = "\"" + buildValue(key, default)
    .replace("\\", "\\\\").replace("\"", "\\\"")
    .replace("\n", "\\n").replace("\r", "\\r") + "\""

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

        buildConfigField("String", "BUILD_TIME", "\"$buildTimeLabel\"")
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        buildConfigField("String", "BUILD_COMMIT", "\"$buildCommit\"")

        // 首页留空时使用本地 Mock；远程页面必须同时配置 HTTPS 域名白名单，且不注入 Bridge。
        buildConfigField("String", "HOME_URL", quotedBuildValue("xiaoji.home.url"))
        buildConfigField("String", "HOME_ALLOWED_HOSTS", quotedBuildValue("xiaoji.home.allowedHosts"))

        // 业务服务器默认地址；WebSocket 地址可在设置页覆盖。
        // HTTP 使用明文 JSON，WS 业务报文固定 SM4；密钥仅由本机或 CI 注入。
        buildConfigField("String", "SM4_KEY", quotedBuildValue("xiaoji.sm4.key"))
        buildConfigField("boolean", "WS_REQUEST_CORRELATION", buildValue("xiaoji.ws.requestCorrelation", "false"))
        buildConfigField("boolean", "WS_COMMAND_ACK", buildValue("xiaoji.ws.commandAck", "false"))
        buildConfigField("String", "CAMERA_LEFT", quotedBuildValue("xiaoji.camera.left"))
        buildConfigField("String", "CAMERA_RIGHT", quotedBuildValue("xiaoji.camera.right"))
        buildConfigField("String", "CAMERA_BEHIND", quotedBuildValue("xiaoji.camera.behind"))
        buildConfigField("String", "HTTP_URL", quotedBuildValue("xiaoji.http.url", "http://120.26.47.4:9611"))
        buildConfigField("String", "WS_URL", quotedBuildValue("xiaoji.ws.url", "ws://120.26.47.4:9611/app-api/app/ws"))

        // 测试上传独立开关；关闭时不把令牌写入 APK。
        val logUploadEnabled = buildValue("xiaoji.log.upload.enabled", "false") == "true"
        buildConfigField("boolean", "LOG_UPLOAD_ENABLED", logUploadEnabled.toString())
        buildConfigField("String", "LOG_UPLOAD_URL", quotedBuildValue("xiaoji.log.upload.url"))
        buildConfigField("String", "LOG_UPLOAD_TOKEN", if (logUploadEnabled) quotedBuildValue("xiaoji.log.upload.token") else "\"\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 讯飞 AIKit 密钥：本地写在 local.properties，CI 用 Secrets 注入环境变量
        // （XIAOJI_IFLYTEK_APPID / XIAOJI_IFLYTEK_APIKEY / XIAOJI_IFLYTEK_APISECRET），不要提交进仓库。留空则语音功能不启用
        buildConfigField("String", "IFLYTEK_APP_ID", "\"${buildValue("xiaoji.iflytek.appId")}\"")
        buildConfigField("String", "IFLYTEK_API_KEY", "\"${buildValue("xiaoji.iflytek.apiKey")}\"")
        buildConfigField("String", "IFLYTEK_API_SECRET", "\"${buildValue("xiaoji.iflytek.apiSecret")}\"")
        // 唤醒（ivw）能力 ID，与 assets/aikit_resources/ivw 中的资源对应
        buildConfigField("String", "IFLYTEK_WAKE_ABILITY", "\"${buildValue("xiaoji.iflytek.wakeAbility", "e867a88f2")}\"")
        // 多个唤醒词以逗号分隔，仍支持通过原配置 key 指定单个词。
        buildConfigField("String", "VOICE_KEYWORD", quotedBuildValue("xiaoji.voice.keyword", "你好小集,小集小集"))
        buildConfigField("int", "VOICE_WAKE_THRESHOLD", buildValue("xiaoji.voice.wakeThreshold", "900"))
        // 录音前处理：系统降噪 / 回声消除 / 自动增益（设备支持时生效）。自动增益会把底噪一起放大，默认关闭
        buildConfigField("boolean", "VOICE_NOISE_SUPPRESSOR", buildValue("xiaoji.voice.noiseSuppressor", "true"))
        buildConfigField("boolean", "VOICE_ECHO_CANCELER", buildValue("xiaoji.voice.echoCanceler", "true"))
        buildConfigField("boolean", "VOICE_AUTO_GAIN", buildValue("xiaoji.voice.autoGain", "false"))
        // 唤醒后的回应（讯飞在线合成）与听写（讯飞语音听写流式版）
        buildConfigField("String", "VOICE_REPLY_TEXT", "\"${buildValue("xiaoji.voice.replyText", "在的")}\"")
        buildConfigField("String", "VOICE_TTS_VOICE", "\"${buildValue("xiaoji.voice.ttsVoice", "xiaoyan")}\"")
        // 填写已开通的超拟人发音人参数后启用新协议；留空沿用普通合成。
        buildConfigField("String", "VOICE_SMART_TTS_VOICE", quotedBuildValue("xiaoji.voice.smartTtsVoice"))
        buildConfigField("int", "VOICE_IAT_VAD_EOS", buildValue("xiaoji.voice.iatVadEos", "1000"))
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
            // 升级接口地址可由构建时覆盖，留空则使用业务服务器 /app-api/app/version。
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
    // APK 命名：xiaoji-v{版本号}-{打包时间}.apk，如 xiaoji-v0.0.1-20261018-1630.apk；非 release 追加构建类型后缀
    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val suffix = if (variant.buildType.name == "release") "" else "-${variant.buildType.name}"
            output.outputFileName = "xiaoji-v${variant.versionName}-$buildTimestamp$suffix.apk"
        }
    }
}

// CI 将 API 凭据写入 BuildConfig；app 的编译、测试和压缩输出可能包含这些值。
// GitHub 缓存可被 PR 读取，不能只靠 cache-read-only 保护内容。
// 保守地禁止 CI 的 app 任务读写 Build Cache；foundation 与依赖转换仍可复用。
// 不改变本地开发的缓存行为，也不缓存工作区、APK 或签名目录。
if (System.getenv("GITHUB_ACTIONS") == "true") {
    tasks.configureEach {
        outputs.doNotCacheIf("CI app 输出可能包含注入的凭据") { true }
    }
}

dependencies {
    implementation(project(":foundation"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(files("libs/AIKit.aar"))
    // 海康车载终端 SDK（com.hikauto.sdk），摄像头取流走平板本机的 HDS 服务
    implementation(files("libs/hiksdk.aar"))
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Android 单测里的 org.json 是空实现，换成真实实现
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}




