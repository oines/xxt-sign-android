import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseSigningFile = rootProject.file("../sign/signing.properties")
val releaseSigningRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
val releaseSigningProperties = Properties()
if (releaseSigningFile.isFile) {
    releaseSigningFile.inputStream().use { releaseSigningProperties.load(it) }
}
if (releaseSigningRequested && !releaseSigningFile.isFile) {
    throw GradleException("Release 签名配置缺失：请将项目根目录 signing.properties.example 复制到 ../sign/signing.properties（${releaseSigningFile.absolutePath}）并填入签名信息")
}

android {
    namespace = "com.xxt.sign"
    compileSdk = 35
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.xxt.sign"
        minSdk = 24
        targetSdk = 34
        versionCode = 76
        versionName = "1.14.1"
    }

    signingConfigs {
        create("release") {
            if (releaseSigningFile.isFile) {
                val keystorePath = releaseSigningProperties.getProperty("storeFile")
                    ?: throw GradleException("${releaseSigningFile.absolutePath} 缺少 storeFile")
                storeFile = file(keystorePath)
                storePassword = releaseSigningProperties.getProperty("storePassword")
                    ?: throw GradleException("${releaseSigningFile.absolutePath} 缺少 storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias")
                    ?: throw GradleException("${releaseSigningFile.absolutePath} 缺少 keyAlias")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
                    ?: throw GradleException("${releaseSigningFile.absolutePath} 缺少 keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("io.hyphenate:hyphenate-chat:4.9.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.json:json:20240303")
}

