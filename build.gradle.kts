plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.video.myvideo"
    // 和手机版统一用已安装的稳定平台 35
    compileSdk = 35

    defaultConfig {
        applicationId = "com.video.myvideotv"
        minSdk = 18
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        // API 18 没有原生 multidex，方法数超 64K，开多 dex 并用 legacy 方案
        multiDexEnabled = true

        ndk {
            // Crosswalk 只有 armeabi-v7a / x86 两套 so，电视是 32 位 ARM
            abiFilters += "armeabi-v7a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // 保持关闭混淆：TV 盒子对启动速度的瓶颈不在 dex 大小
            isMinifyEnabled = false
            isShrinkResources = false
            // 调试期先用 debug 签名，保证 gradlew 出的包能直接 adb install
            signingConfig = signingConfigs.getByName("debug")
            // 规则先挂着：以后想开 R8 只需把 isMinifyEnabled 改成 true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Kotlin 的 JVM target 必须和 Java 的保持一致
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // CCTV 原生播放改用 ExoPlayer 2（API 16 起支持）：系统 MediaPlayer 的 HLS 起播慢、会跳播，
    // media3 在 4.3 上又依赖不到部分系统 API，所以用最后一代 ExoPlayer 2
    implementation("com.google.android.exoplayer:exoplayer-core:2.19.1")
    implementation("com.google.android.exoplayer:exoplayer-hls:2.19.1")
    // Intel Crosswalk（Chromium 53）：Android 4.3 的系统 WebView 太老（没有 Promise/MSE，
    // TLS 套件也缺），X5 46xxx 内核在 4.3 上被拒载，只能用 Crosswalk 替换内核。
    // 官方源已下线，AAR 放在 app/libs 下，经 settings.gradle.kts 的 flatDir 解析
    implementation(mapOf("name" to "xwalk_core_library-23.53.589.4", "ext" to "aar"))
    // API 18 的 legacy 多 dex 支持
    implementation("androidx.multidex:multidex:2.0.1")
    // 频道列表改用 RecyclerView：只创建屏幕内可见的卡片
    implementation("androidx.recyclerview:recyclerview:1.3.0")
}

// res/drawable/cctv 下的台标图：Android 资源只认 drawable 根目录 + 纯小写文件名，
// 构建前把它们复制成 cctv_logo_xx.png 到 drawable 根目录（原图保持不动）
// 用 PNG 而不是 WebP：Android 4.3 解码带透明通道的 WebP 会把透明区域画成黑色
val syncCctvLogos by tasks.registering(Copy::class) {
    val ren = mapOf(
        "cctv-1.png" to "cctv_logo_1.png",
        "cctv-2.png" to "cctv_logo_2.png",
        "cctv-3.png" to "cctv_logo_3.png",
        "cctv-4-中文国际.png" to "cctv_logo_4.png",
        "cctv-5-体育.png" to "cctv_logo_5.png",
        "cctv-5-体育赛事.png" to "cctv_logo_5plus.png",
        "cctv-6.png" to "cctv_logo_6.png",
        "cctv-7.png" to "cctv_logo_7.png",
        "cctv-8.png" to "cctv_logo_8.png",
        "cctv-9.png" to "cctv_logo_9.png",
        "cctv-10.png" to "cctv_logo_10.png",
        "cctv-11.png" to "cctv_logo_11.png",
        "cctv-12.png" to "cctv_logo_12.png",
        "cctv-13.png" to "cctv_logo_13.png",
        "cctv-14.png" to "cctv_logo_14.png",
        "cctv-15.png" to "cctv_logo_15.png",
        "cctv-16.png" to "cctv_logo_16.png",
        "cctv-17.png" to "cctv_logo_17.png",
        "cctv-4k.png" to "cctv_logo_4k.png",
        "cctv-8k.png" to "cctv_logo_8k.png",
        "CGTN-英语.png" to "cgtn_logo.png",
        "CGTN-记录.png" to "cgtn_logo_doc.png",
        "CGNT-法语.png" to "cgtn_logo_fr.png",
        "CGNT-西语.png" to "cgtn_logo_es.png",
        "CGNT-阿语.png" to "cgtn_logo_ar.png",
        "CGTN-俄语.png" to "cgtn_logo_ru.png",
        "cctv-第一剧场.png" to "cctv_logo_theater_first.png",
        "cctv-怀旧剧场.png" to "cctv_logo_theater_old.png",
        "CCTV-风云剧场.png" to "cctv_logo_theater_fy.png",
    )
    from(layout.projectDirectory.dir("src/main/res/drawable/cctv")) {
        include("*.png")
        eachFile {
            val target = ren[name]
            if (target == null) exclude() else name = target
        }
    }
    into(layout.projectDirectory.dir("src/main/res/drawable"))
}

tasks.named("preBuild") { dependsOn(syncCctvLogos) }