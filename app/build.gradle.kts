plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.jpkeyboard"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.jpkeyboard"
        // 測る端末（Galaxy S25 Edge / Xiaomi Pad 7）に合わせて Android 15 以上
        minSdk = 35
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        manifestPlaceholders["imeLabel"] = "@string/ime_name"

        ndk {
            // 実機（arm64）のみ。エミュレータで試すときは -PwithX86=true を付ける
            abiFilters += "arm64-v8a"
            if (project.findProperty("withX86") == "true") abiFilters += "x86_64"
        }
        externalNativeBuild {
            cmake {
                // デバッグビルドでも推論は最適化する（最適化なしだと極端に遅く、速さを測れない）
                // -PwithVulkan=true で Vulkan（GPU 推論）も組み込む。ヘッダの用意は app/src/main/cpp/CMakeLists.txt を参照
                if (project.findProperty("withVulkan") == "true") arguments += "-DJPCONV_VULKAN=ON"
                project.findProperty("glslc")?.let { arguments += "-DJPCONV_GLSLC=$it" }
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    // Android 15 以降の 16 KB ページの端末でも読み込めるようにする（NDK r27 では既定でないので明示する）
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    // 両端末（Snapdragon 8 Elite / 7+ Gen 3）とも対応している i8mm まで使う
                    // （Q4_K/Q5_K/Q6_K で 8x8 行列積カーネルを有効化。Oryon は SVE 非対応のため +sve は付けない）
                    "-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16+i8mm",
                )
            }
        }
    }

    ndkVersion = "27.0.12077973"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets["main"].assets.srcDirs(rootProject.file("models"))
    androidResources {
        // モデルと辞書は圧縮せずに入れる（書き出しを速くする）
        noCompress += "gguf"
        noCompress += "jpdict"
        noCompress += "kkcl"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            // -PdevSuffix=true を付けると、別のアプリ（dev.jpkeyboard.dev）として入る。
            // 別の PC でビルドしたものは署名が違って上書きできないので、消さずに並べて入れたいときに使う
            if (project.findProperty("devSuffix") == "true") {
                applicationIdSuffix = ".dev"
                manifestPlaceholders["appLabel"] = "LiConve dev"
                manifestPlaceholders["imeLabel"] = "LiConve dev"
            }
        }
    }

    packaging {
        // JavaMail の 2 つの jar に同じ名前の説明ファイルが入っている
        resources.excludes += setOf("META-INF/NOTICE.md", "META-INF/LICENSE.md")
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    // 設定画面
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.preference:preference-ktx:1.2.1")
    // 絵文字・記号の一覧
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.13.0")
    // 認証コードを Gmail から読む（IMAP）
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    testImplementation("junit:junit:4.13.2")
    // 単体テストでも Android と同じ org.json を使えるようにする
    testImplementation("org.json:json:20240303")
}
