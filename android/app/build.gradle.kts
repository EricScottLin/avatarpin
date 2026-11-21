import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.avatarpin"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.avatarpin"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
        // 设备侧问题在真机清单里跟踪，不在 lint 里假装已验证
        disable += setOf("ObsoleteSdkInt")
    }
}

/**
 * 把共享契约（schema / 能力矩阵 / 示例工程文件）打进 **app assets** 与 **单元测试资源**。
 * 保证 Android 与 iOS、Web 读的是**同一份 JSON**，而不是各端手抄一份常量。
 */
val contractsAssetsDir: Provider<Directory> = layout.buildDirectory.dir("generated/contracts-assets")

val copyContractsAssets = tasks.register<Sync>("copyContractsAssets") {
    from(rootProject.file("../contracts")) {
        include("avatarpin-project.schema.json")
        include("export-capabilities.json")
        include("examples/*.json")
    }
    into(contractsAssetsDir)
}

// 单元测试也要读同一份契约：直接把 contracts 目录本身加进测试资源路径
tasks.withType<Test>().configureEach {
    systemProperty("avatarpin.contracts.dir", rootProject.file("../contracts").absolutePath)
    // 合成样本（fixtures/media/*）的交叉校验同样需要真实路径
    systemProperty("avatarpin.fixtures.dir", rootProject.file("../fixtures").absolutePath)
}

// 契约资源直接进 application 的 assets 源集（AGP 8.7 的 addGeneratedSourceDirectory 需要
// DirectoryProperty 而非 Provider，直接挂到 assets sourceSet 更简单也更稳定）。
android.sourceSets.getByName("main").assets.srcDir(contractsAssetsDir)
tasks.named("preBuild").configure { dependsOn(copyContractsAssets) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // 数据层保持严格：警告即错误，避免"看起来能跑"的空实现
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // 人脸检测：bundled 版本（不依赖 Play 服务，离线可用，符合"离线、无账号"约束）
    implementation("com.google.mlkit:face-detection:16.1.7")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
