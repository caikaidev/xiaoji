import java.security.MessageDigest
import java.security.KeyStore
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
 * 例：`./gradlew assembleRelease -Pxiaoji.http.url=https://example.com`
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

// Prod 始终使用交付地址，CI 和本地联调地址仅供其它构建类型使用。
val productionHomeUrl = "http://116.148.230.176:9100"
val productionHttpUrl = "http://116.148.230.176:9000/gateway"
val productionWsUrl = "ws://116.148.230.176:9000/gateway/app-api/app/ws"

val productionDriverWsUrl = "ws://116.148.230.176:9000/gateway/app-api/app/phone"

// 将密码校验值写入 APK。构建可以通过本机配置或 CI 替换默认密码。
val debugSettingsPasswordHash = buildValue("xiaoji.debugSettings.password")
    .takeIf { it.isNotBlank() }
    ?.let { password ->
        MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    ?: "4292415972bad06d14daa23061eeebf858f609f28f8538d5decb1247da15dbda"

android {
    namespace = "com.fuji.xiaoji"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.fuji.xiaoji"
        minSdk = 26
        targetSdk = 34
        versionCode = 22
        versionName = "0.1.12"

        buildConfigField("String", "BUILD_TIME", "\"$buildTimeLabel\"")
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        buildConfigField("String", "BUILD_COMMIT", "\"$buildCommit\"")

        buildConfigField("boolean", "PRODUCTION", "false")
        buildConfigField("String", "DEBUG_SETTINGS_PASSWORD_HASH", "\"$debugSettingsPasswordHash\"")

        // 默认使用线上首页；设置中可切换到本地 Mock。远程页面不注入本地 Bridge。
        buildConfigField("String", "HOME_URL", quotedBuildValue("xiaoji.home.url", productionHomeUrl))
        buildConfigField("String", "HOME_ALLOWED_HOSTS", quotedBuildValue("xiaoji.home.allowedHosts"))

        // 业务服务器默认地址；WebSocket 地址可在设置页覆盖。
        // HTTP 使用明文 JSON，WS 可在连接设置中切换 SM4；密钥由本机或 CI 注入。
        buildConfigField("String", "SM4_KEY", quotedBuildValue("xiaoji.sm4.key"))
        buildConfigField("boolean", "WS_REQUEST_CORRELATION", buildValue("xiaoji.ws.requestCorrelation", "false"))
        buildConfigField("boolean", "WS_COMMAND_ACK", buildValue("xiaoji.ws.commandAck", "false"))
        buildConfigField("String", "CAMERA_LEFT", quotedBuildValue("xiaoji.camera.left"))
        buildConfigField("String", "CAMERA_RIGHT", quotedBuildValue("xiaoji.camera.right"))
        buildConfigField("String", "CAMERA_BEHIND", quotedBuildValue("xiaoji.camera.behind"))
        buildConfigField("String", "HTTP_URL", quotedBuildValue("xiaoji.http.url", productionHttpUrl))
        buildConfigField("String", "INCOMING_CALL_PATH", quotedBuildValue("xiaoji.http.incomingCallPath", "/app-api/app/phone-call/incoming"))
        buildConfigField("String", "WS_URL", quotedBuildValue("xiaoji.ws.url", productionWsUrl))
        buildConfigField("String", "DRIVER_WS_URL", quotedBuildValue("xiaoji.driver.ws.url", productionDriverWsUrl))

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
        buildConfigField("int", "VOICE_WAKE_THRESHOLD", buildValue("xiaoji.voice.wakeThreshold", "960"))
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

    // app 维度区分同一套代码产出的不同 App；各 flavor 包名不同，可在同一台设备共存。
    // 专属代码与资源放在 src/<flavor>/，运行时用 BuildConfig.FLAVOR 区分。
    flavorDimensions += "app"
    productFlavors {
        create("xiaoji") {
            dimension = "app"
            // 保持原包名与产物，未指定 flavor 的 IDE 同步与调试默认选它。
            isDefault = true
            // 车机端不传 client_type（服务端默认 terminal），保持定位上传、原 ANDROID_ID、本机来电策略与启动音量最大化。
            buildConfigField("String", "CLIENT_TYPE", "\"\"")
            buildConfigField("boolean", "LOCATION_UPLOAD_ENABLED", "true")
            buildConfigField("boolean", "USE_GENERATED_EQUIP_CODE", "false")
            buildConfigField("boolean", "INCOMING_CALL_SERVER_GATE", "false")
            buildConfigField("boolean", "MAX_SYSTEM_VOLUME_ON_STARTUP", "true")
        }
        create("driver") {
            dimension = "app"
            applicationIdSuffix = ".driver"
            // 司机端：client_type=phone、关闭定位上传、使用自生成 UUID equipCode、来电须经后端确认、不调整系统音量。
            buildConfigField("String", "CLIENT_TYPE", "\"phone\"")
            buildConfigField("boolean", "LOCATION_UPLOAD_ENABLED", "false")
            buildConfigField("boolean", "USE_GENERATED_EQUIP_CODE", "true")
            buildConfigField("boolean", "INCOMING_CALL_SERVER_GATE", "true")
            buildConfigField("boolean", "MAX_SYSTEM_VOLUME_ON_STARTUP", "false")
        }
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
        }
        create("prod") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            // 交付包使用车机平台签名，首次迁移由现场卸载旧包后安装。
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("boolean", "PRODUCTION", "true")
            buildConfigField("String", "HOME_URL", "\"$productionHomeUrl\"")
            buildConfigField("String", "HTTP_URL", "\"$productionHttpUrl\"")
            buildConfigField("String", "WS_URL", "\"$productionWsUrl\"")
            buildConfigField("String", "DRIVER_WS_URL", "\"$productionDriverWsUrl\"")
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
    // APK 命名：xiaoji-v{版本号}-{打包时间}.apk，如 xiaoji-v0.0.1-20261018-1630.apk；非 release 追加构建类型后缀。
    // 司机端以 xiaoji-driver- 开头，避免与小集产物混淆。
    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val suffix = if (variant.buildType.name == "release") "" else "-${variant.buildType.name}"
            val app = if (variant.flavorName == "xiaoji") "xiaoji" else "xiaoji-${variant.flavorName}"
            output.outputFileName = "$app-v${variant.versionName}-$buildTimestamp$suffix.apk"
        }
    }
}

// 车机签名是实际系统能力的前提；Prod 构建必须确认使用本次交付证书。
// 这里只记录公开证书指纹，私钥和口令仍由环境变量注入。
val verifyProdPlatformSigning = tasks.register("verifyProdPlatformSigning") {
    val fingerprintFile = rootProject.file("config/platform-signing.sha256")
    inputs.file(fingerprintFile)
    doLast {
        val signing = android.signingConfigs.getByName("release")
        val keystoreFile = signing.storeFile
        check(keystoreFile?.isFile == true) { "Prod 构建缺少车机平台签名文件，请配置 SIGNING_KEYSTORE_PATH" }
        val password = checkNotNull(signing.storePassword) { "缺少 SIGNING_KEYSTORE_PASSWORD" }.toCharArray()
        try {
            val store = KeyStore.getInstance(signing.storeType ?: "JKS")
            keystoreFile!!.inputStream().use { store.load(it, password) }
            val alias = checkNotNull(signing.keyAlias) { "缺少 SIGNING_KEY_ALIAS" }
            check(store.isKeyEntry(alias)) { "平台签名别名不是私钥条目" }
            val certificate = checkNotNull(store.getCertificate(alias)) { "平台签名证书不存在" }
            val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02X".format(it.toInt() and 0xff) }
            val expected = fingerprintFile.readText().trim().replace(":", "").uppercase(Locale.ROOT)
            check(actual == expected) { "Prod 签名证书与车机平台证书不一致，请检查 CI 平台签名配置" }
            logger.lifecycle("Prod 平台签名证书 SHA-256: $actual")
        } finally {
            password.fill('\u0000')
        }
    }
}
// 所有 flavor 的 Prod 都使用车机平台签名，签名与打包任务统一挂上门禁。
val prodSigningGatedTasks: Set<String> = buildSet {
    add("assembleProd")
    add("bundleProd")
    android.productFlavors.forEach { flavor ->
        val variant = flavor.name.replaceFirstChar { it.uppercase() } + "Prod"
        addAll(listOf("validateSigning$variant", "package$variant", "sign${variant}Bundle", "assemble$variant", "bundle$variant"))
    }
}
tasks.configureEach {
    if (name in prodSigningGatedTasks) {
        dependsOn(verifyProdPlatformSigning)
    }
}

androidComponents {
    onVariants(selector().withBuildType("prod")) { variant ->
        // 车机预装包和从 AAB 生成的 APK 都直接加载未压缩的原生库。
        variant.packaging.jniLibs.useLegacyPackaging.set(false)
        variant.packaging.jniLibs.useLegacyPackagingFromBundle.set(false)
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
    implementation(libs.androidx.recyclerview)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(files("libs/AIKit.aar"))
    // 海康车载终端 SDK（com.hikauto.sdk），摄像头取流走平板本机的 HDS 服务
    implementation(files("libs/hiksdk.aar"))
    // 新版删掉了 HDS 测试页使用的 HikCameraManager，仅保留旧包中的该类及其回调。
    implementation(files("libs/hik-hds-camera-compat.jar"))
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Android 单测里的 org.json 是空实现，换成真实实现
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
