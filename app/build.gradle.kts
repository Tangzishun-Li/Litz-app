import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// A one-off upgrade build may read the old defaults from a file outside this project.
// Ordinary builds contain no deployment values. Only a local opt-in can produce version 18.
val migrationFile = providers.gradleProperty("litzMigration").orNull
val migration = Properties().apply {
    if (migrationFile != null) {
        val profile = File(migrationFile).canonicalFile
        require(profile.isAbsolute && !profile.toPath().startsWith(rootDir.canonicalFile.toPath()))
        profile.inputStream().use { load(it) }
    }
}

android {
    namespace = "site.litzs.pulse"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "site.litzs.pulse"
        minSdk = 26
        targetSdk = 36
        versionCode = if (migrationFile == null) 53 else 18
        versionName = if (migrationFile == null) "5.3.14-preview.1" else "4.1"
        for (key in listOf("HUB","EDGE","RELAY","PC_NAME","LINUX","WINDOWS","BLOG")) {
            val value = migration.getProperty(key, "")
            require(value.none { it == '"' || it == '\\' || it.code < 32 })
            buildConfigField("String", "PREVIOUS_$key", "\"$value\"")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    // release 暂不开 R8：Glance 的 ActionCallback 靠反射实例化，
    // 必须先配好 keep 规则（见 app/src/main/keepRules/rules.keep）再打开优化。
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

// Only the hosted upgrade fixture gets a lower debug version code. Use real
// current code on both sides, without bringing an old owner's APK into CI.
if (providers.gradleProperty("litzHostedFixture").orNull == "1") {
    require(providers.environmentVariable("GITHUB_ACTIONS").orNull == "true" && migrationFile == null)
    androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach {
            // Hosted download tests use an intentionally older identity for both channels.
            it.versionCode.set(1)
            it.versionName.set("5.0.0")
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.glance.appwidget)
    implementation("androidx.work:work-runtime-ktx:2.7.1")
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.coil.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation("org.readium.kotlin-toolkit:readium-streamer:3.3.0")
    implementation("org.readium.kotlin-toolkit:readium-shared:3.3.0")
    val media = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:" + media)
    implementation("androidx.media3:media3-session:" + media)
    implementation("androidx.media3:media3-datasource-okhttp:" + media)
    implementation("androidx.webkit:webkit:1.15.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation("androidx.javascriptengine:javascriptengine:1.1.1")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("com.google.re2j:re2j:1.8")
    implementation("com.jayway.jsonpath:json-path:3.0.0")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.33.0")
    testImplementation(libs.androidx.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
