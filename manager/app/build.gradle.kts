@file:Suppress("UnstableApiUsage")

import com.google.protobuf.gradle.id

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.lsplugin.apksign)
    alias(libs.plugins.protobuf)
    id("kotlin-parcelize")
}

val androidCompileSdkVersion = rootProject.extra["androidCompileSdkVersion"] as Int
val androidCompileSdkVersionMinor = rootProject.extra["androidCompileSdkVersionMinor"] as Int
val androidCompileNdkVersion = rootProject.extra["androidCompileNdkVersion"] as String
val androidBuildToolsVersion = rootProject.extra["androidBuildToolsVersion"] as String
val androidMinSdkVersion = rootProject.extra["androidMinSdkVersion"] as Int
val androidTargetSdkVersion = rootProject.extra["androidTargetSdkVersion"] as Int
val androidSourceCompatibility = rootProject.extra["androidSourceCompatibility"] as JavaVersion
val androidTargetCompatibility = rootProject.extra["androidTargetCompatibility"] as JavaVersion
val managerVersionCode = rootProject.extra["managerVersionCode"] as Int
// 与内核 KERNEL_SU_VERSION 同口径的基准码，只用于"内置 LKM 是否落后"的比较。
val managerBaseVersionCode = rootProject.extra["managerBaseVersionCode"] as Int
val managerVersionName = rootProject.extra["managerVersionName"] as String

val isPrBuild = project.findProperty("IS_PR_BUILD")?.toString()?.toBoolean() ?: false
// UI 预览包：绕过 isFullFeatured / 无 root 的页面可见性判断，方便一次看到所有页面；
// 不伪造 Root 探测结果，只解除导航与页面门禁。正式构建默认 false。
val previewUnlockAll = project.findProperty("KSU_PREVIEW_UNLOCK_ALL")?.toString()?.toBoolean() ?: false
// 上传账号/口令绝不进 BuildConfig/APK：它们由用户在管理器「设置 → 上传账号」里运行时
// 填写，并用 Android Keystore AES-GCM 加密后保存在本机（见 UploadCredentials.kt）。
// 这里只注入端点基址，且鉴权端点只允许 HTTPS：XEC_HUB_BASE / XEC_UPLOAD_BASE 默认
// 留空（不回落明文 HTTP）；缺失时 App 仍可构建，但登录/短码/上传入口会明确失败
// （客户端 fail closed）。CI 需在服务端支持 HTTPS 后注入 https:// 的基址。
fun injectedProperty(name: String): String =
    (project.findProperty(name)?.toString() ?: System.getenv(name) ?: "").trim()
fun quotedBuildConfig(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val hubBase = injectedProperty("XEC_HUB_BASE")
val uploadBase = injectedProperty("XEC_UPLOAD_BASE")
// 真的注入非 HTTPS 基址时在构建期就拒绝，避免产出会把口令/token 发往明文的 APK。
listOf("XEC_HUB_BASE" to hubBase, "XEC_UPLOAD_BASE" to uploadBase).forEach { (name, value) ->
    if (value.isNotEmpty() && !value.startsWith("https://", ignoreCase = true)) {
        throw GradleException("$name must be an https:// URL; refusing to build with a cleartext credential endpoint")
    }
}
val defaultManagerPackageName = if (isPrBuild) "com.xecpro.kernel.pr" else "com.xecpro.kernel"
val defaultManagerName = if (isPrBuild) "XECKernel Ultra PR" else "XECKernel Ultra"
val managerPackageName = project.findProperty("KSU_PACKAGE_NAME")?.toString() ?: defaultManagerPackageName
val managerName = project.findProperty("KSU_NAME")?.toString() ?: defaultManagerName

apksign {
    storeFileProperty = "KEYSTORE_FILE"
    storePasswordProperty = "KEYSTORE_PASSWORD"
    keyAliasProperty = "KEY_ALIAS"
    keyPasswordProperty = "KEY_PASSWORD"
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }
    generateProtoTasks {
        ofNonTest().forEach { task ->
            task.builtins {
                id("java") {
                    option("lite")
                }
                id("kotlin") {
                    option("lite")
                }
            }
        }
    }
}

val baseCFlags = listOf(
    "-Wall", "-Qunused-arguments", "-fvisibility=hidden", "-fvisibility-inlines-hidden",
    "-fno-exceptions", "-fno-stack-protector", "-fomit-frame-pointer",
    "-Wno-builtin-macro-redefined", "-Wno-unused-value", "-D__FILE__=__FILE_NAME__"
)
val baseCppFlags = baseCFlags + "-fno-rtti"

android {
    namespace = "me.weishu.kernelsu"

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DCMAKE_CXX_FLAGS_DEBUG=-Og", "-DCMAKE_C_FLAGS_DEBUG=-Og")
                }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            externalNativeBuild {
                cmake {
                    arguments += "-DDEBUG_SYMBOLS_PATH=${layout.buildDirectory.get().asFile.absolutePath}/symbols"
                    arguments += "-DCMAKE_BUILD_TYPE=Release"

                    val releaseFlags = listOf(
                        "-flto", "-ffunction-sections", "-fdata-sections", "-Wl,--gc-sections",
                        "-fno-unwind-tables", "-fno-asynchronous-unwind-tables", "-Wl,--exclude-libs,ALL"
                    )
                    val configFlags = listOf("-Oz", "-DNDEBUG").joinToString(" ")

                    cppFlags += releaseFlags
                    cFlags += releaseFlags

                    arguments += listOf(
                        "-DCMAKE_CXX_FLAGS_RELEASE=$configFlags",
                        "-DCMAKE_C_FLAGS_RELEASE=$configFlags",
                        "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--icf=all -s -Wl,--hash-style=sysv -Wl,-z,norelro"
                    )
                }
            }
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        resValues = true
        compose = true
        prefab = true
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
            excludes += "lib/*/libandroidx.graphics.path.so"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        generateLocaleConfig = true
    }
    compileSdk {
        version =
            release(androidCompileSdkVersion) {
                minorApiLevel = androidCompileSdkVersionMinor
            }
    }
    buildToolsVersion = androidBuildToolsVersion
    ndkVersion = androidCompileNdkVersion

    defaultConfig {
        minSdk = androidMinSdkVersion
        targetSdk = androidTargetSdkVersion
        versionCode = managerVersionCode
        versionName = managerVersionName
        applicationId = managerPackageName

        buildConfigField("boolean", "IS_PR_BUILD", isPrBuild.toString())
        buildConfigField("boolean", "PREVIEW_UNLOCK_ALL", previewUnlockAll.toString())
        buildConfigField("String", "XEC_HUB_BASE", quotedBuildConfig(hubBase))
        buildConfigField("String", "XEC_UPLOAD_BASE", quotedBuildConfig(uploadBase))
        // 内核 KERNEL_SU_VERSION 同口径的基准码：首页用它判断内置 LKM 是否落后。
        // 不能用 versionCode 代替——那是十倍后的产物号，跟内核永远对不上。
        buildConfigField("int", "BASE_VERSION_CODE", managerBaseVersionCode.toString())
        resValue("string", "app_name", managerName)

        // 应用本身只有 en / zh-rCN 两套文案；依赖库自带的四十多种语言表纯占体积，
        // 裁到实际用得到的语言（arsc 900KB 里大半是它们）。
        resourceConfigurations += listOf("en", "in", "ms", "es", "pt-rBR", "ru", "vi", "ja", "zh-rCN")

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
                cFlags += baseCFlags + "-std=c2x"
                cppFlags += baseCppFlags + "-std=c++2b"
            }
        }

        ndk {
            // 手机端只有 arm64；x86_64 只为模拟器服务，去掉后安装包直接少 ~6MB。
            abiFilters += listOf("arm64-v8a")
        }
    }

    lint {
        abortOnError = true
        // 发布门禁开启（L-07）：既有历史告警/错误固化在 baseline（当前 376 条 issue：
        // 113 errors / 255 warnings / 2 hints，以 lint-baseline.xml 实际计数为准；第三版
        // 审计 M-8 指出旧注释的“114 条”与实际不符），新增问题会让 assembleRelease 直接
        // 失败；改了基线文件后必须重新跑 updateLintBaseline。
        checkReleaseBuilds = true
        baseline = file("lint-baseline.xml")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric 引导时要按需下载 android-all jar，源默认就是 Maven Central。
            // 2026-12-07 实测它对本仓库持续返回 429（Too Many Requests），三个
            // Robolectric 测试因此在 MavenArtifactFetcher 里抛 IOException 变红，
            // 而它们和被测代码毫无关系。这里换到镜像；可用 -ProbolectricRepoUrl 覆盖。
            val repo = providers.gradleProperty("robolectricRepoUrl").getOrElse(
                "https://maven.aliyun.com/repository/public",
            )
            it.systemProperty("robolectric.dependency.repo.url", repo)
        }
    }

    compileOptions {
        sourceCompatibility = androidSourceCompatibility
        targetCompatibility = androidTargetCompatibility
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) {
        it.packaging.resources.excludes.addAll(listOf("META-INF/**", "kotlin/**", "**.bin"))
    }
    // debug 与 release 用同一个 versionCode（就是 defaultConfig 里那个），不再加偏移。
    //
    // 之前为了让 debug 能直接覆盖正式版、又让正式版能盖回来，把正式版码乘十、debug 占 +1；
    // 结果是公开发版号变成 312770 这种六位数，用户看到就是"版本号乱跳"，已被要求改回。
    // 现在的取舍：debug 包与正式版同码，若要互相覆盖，同码同签名的重装由安装器决定
    // （adb install -r 可以，部分 ROM 会要求先卸载）——测试包接受这个代价，公开发版号
    // 的连贯性优先。
}

base {
    archivesName.set(
        "${managerName.replace(" ", "_")}_${managerVersionName}_${managerVersionCode}"
    )
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)

    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigationevent.compose)

    implementation(libs.com.github.topjohnwu.libsu.core)
    implementation(libs.com.github.topjohnwu.libsu.service)
    implementation(libs.com.github.topjohnwu.libsu.io)

    implementation(libs.dev.rikka.rikkax.parcelablelist)

    implementation(libs.kotlinx.coroutines.core)

    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.commonmark.ext.autolink)
    implementation(libs.commonmark.ext.task.list.items)

    implementation(libs.androidx.webkit)

    implementation(libs.lsposed.cxx)

    implementation(libs.hiddenapibypass)

    implementation(libs.miuix.ui)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.navigation3.ui)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.blur)

    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)

    implementation(libs.material.kolor)

    implementation(libs.appiconloader)

    implementation(libs.commons.compress)
    implementation(libs.xz)
    // proto 代码是 generateReleaseProto 现生成的（APEX/OTA 元数据解析），不能删。
    implementation(libs.protobuf.kotlin.lite)

    // GhostLock profile pipeline (vendored under com.ghostlock.app.*): HOCON
    // parsing for the bundled kernel_profiles assets.
    implementation("com.typesafe:config:1.4.3")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
        )
    }
}
