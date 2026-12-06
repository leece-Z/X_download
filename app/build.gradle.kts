import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// 本地签名配置（keystore.properties 不入库，见 .gitignore）
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "net.twitterdownload.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "net.twitterdownload.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 30
        versionName = "1.10.7"
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // 规范 6：release 必须开启 R8 + 资源压缩
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // 本地无网络时 lint 依赖无法解析；CI 环境可改回 true 作为发布门禁
        checkReleaseBuilds = false
        abortOnError = true
    }

    buildFeatures {
        // 设置页版本号直接读 BuildConfig，避免与 versionName 不一致
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlin.stdlib)
    // 纯 Java H.264 解码：设备无系统解码器 / MediaExtractor 不认容器时用于把 GIF 源转成 .gif
    implementation("org.jcodec:jcodec:0.2.5")
}
