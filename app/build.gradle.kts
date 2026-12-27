plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinxSerialization)
    kotlin("android")
}

tasks.withType<Test>().configureEach {
    // Bound the Robolectric state retained by a single JVM during the full App suite.
    forkEvery = 35
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    namespace = "com.dailysatori"
    compileSdk = 37
    val xOAuthClientId = System.getenv("X_OAUTH_CLIENT_ID")
        .orEmpty()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
    defaultConfig {
        applicationId = "com.dailysatori"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "com.dailysatori.encryption.DatabaseTestRunner"
        versionCode = 50169
        versionName = "5.1.69"
        providers.gradleProperty("ciVersionCode").orNull?.let { value ->
            require(value.all { it.isDigit() && it != '4' })
            versionCode = value.toInt().also { require(it in 1..2100000000) }
        }
        providers.gradleProperty("ciVersionName").orNull?.let { value ->
            require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(-commit\\.[0-9]+)?").matches(value) && '4' !in value)
            versionName = value
        }
        val updateChannel = providers.gradleProperty("ciUpdateChannel").getOrElse("stable")
        require(updateChannel in listOf("stable", "commit"))
        buildConfigField("String", "UPDATE_CHANNEL", "\"$updateChannel\"")
        buildConfigField("String", "X_OAUTH_CLIENT_ID", "\"$xOAuthClientId\"")
        manifestPlaceholders["appAuthRedirectScheme"] = "dailysatoriappauth"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1,INDEX.LIST,*.SF,*.DSA,*.RSA}"
            excludes += "META-INF/io.netty.versions.properties"
            pickFirsts += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
    val releaseStoreFile = System.getenv("KEYSTORE_FILE")
    val releaseStorePassword = System.getenv("STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("KEY_ALIAS")
    val releaseKeyPassword = System.getenv("KEY_PASSWORD")
    signingConfigs {
        create("release") {
            storeFile = releaseStoreFile?.let { file(it) }
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (!releaseStoreFile.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.appauth)
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)
    implementation(libs.koin.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.haze)
    implementation(libs.markdown.renderer)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.jsoup)
    implementation(libs.ktor.server.core)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.serialization.json)
    implementation(libs.kermit)
    implementation(libs.kotlinx.datetime)
    implementation(libs.compose.material3)
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(kotlin("test"))
    androidTestImplementation(libs.sqldelight.android.driver)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqldelight.sqlite.driver)
    // 标准 Compose 测试规则：Activity、帧、语义点击与滚动都由规则驱动。
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.sqldelight.android.driver)
    testImplementation(libs.ktor.client.mock)
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(libs.androidx.work.testing)
}
