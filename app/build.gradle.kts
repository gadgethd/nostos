plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseStore = providers.environmentVariable("NOSTOS_KEYSTORE").orNull
val storeSecret = providers.environmentVariable("NOSTOS_STORE_PASSWORD").orNull

android {
    namespace = "dev.nostos"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.nostos"
        minSdk = 31
        targetSdk = 37
        versionCode = 8
        versionName = "0.2.0-dev"
        testInstrumentationRunner = "dev.nostos.FixtureRunner"
    }
    if (releaseStore != null) {
        signingConfigs.create("distribution") {
            storeFile = file(releaseStore)
            keyAlias = "nostos"
            storePassword = requireNotNull(storeSecret)
            keyPassword = storeSecret
            storeType = "PKCS12"
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            vcsInfo { include = false }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("distribution")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        animationsDisabled = true
    }
    packaging.resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(compose)
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.moshi:moshi:1.15.2")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.33.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
    androidTestImplementation(compose)
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
}

// Assembling an instrumentation APK doesn't resolve AGP's host runner.
// Populate the shared Gradle cache before spinning up the CI emulators.
tasks.register("prepareDeviceTestRuntime") {
    group = "verification"
    description = "Resolve the Android device test runner without starting a device."
    val runtime = objects.fileCollection().from(configurations.matching {
        it.isCanBeResolved && it.name.startsWith("unified-test-platform-")
    }.toList())
    inputs.files(runtime)
    doLast {
        val count = runtime.files.size
        check(count > 0) { "No Android test runtime found. Check the Android Gradle plugin configurations." }
        logger.lifecycle("Android device test runtime prepared ({} files)", count)
    }
}
