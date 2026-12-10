plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose.compiler)
}

android {
    namespace = "com.fersaiyan.cyanbridge.heycyan"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        applicationId = "com.fersaiyan.cyanbridge.heycyan"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures { compose = true }
    sourceSets.named("test") { resources.srcDir("src/main/assets") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// Build the same wire codecs as the original app without bringing its Android graph into this APK.
val syncProtocolSources by tasks.registering(Sync::class) {
    from("../shared/src/commonMain/kotlin") {
        include("**/AqcHotspotProtocol.kt", "**/GlassesWifiNotify.kt", "**/HeyCyanSyncChecks.kt", "**/OggOpusMuxer.kt")
    }
    into(layout.buildDirectory.dir("generated/heycyanProtocol"))
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(syncProtocolSources)
}

dependencies {
    implementation(files("libs/secure-mcp-tunnel.aar"))
    implementation(files("../app/libs/glasses_sdk_20250723_v01.aar"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.material3)
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(libs.kotlinx.serialization.json)
    testImplementation("junit:junit:4.13.2")
}
