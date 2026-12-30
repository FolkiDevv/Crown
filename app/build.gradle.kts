@file:Suppress("UnstableApiUsage")

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("kotlin-parcelize")
    id("org.jetbrains.kotlin.plugin.compose")
}

setupApp()

val generatedLicenseAssets = layout.buildDirectory.dir("generated/assets/rootLicense")
val generateRootLicenseAsset by tasks.registering(Copy::class) {
    from(rootProject.layout.projectDirectory.file("LICENSE"))
    into(generatedLicenseAssets)
}

android {
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }
    ksp {
        arg("room.incremental", "true")
        arg("room.schemaLocation", "$projectDir/schemas")
        arg("room.generateKotlin", "false")
    }
    bundle {
        language {
            enableSplit = false
        }
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
        aidl = true
        compose = true
    }
    namespace = "io.nekohasekai.sagernet"
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
    androidResources {
        generateLocaleConfig = true
    }
    sourceSets.named("main") {
        assets.directories.add(generatedLicenseAssets.get().asFile.path)
        // simple UI (openspec simple-ui-redesign, design.md D2)
        kotlin.directories.add("src/simple/java")
        res.directories.add("src/simple/res")
        assets.directories.add("src/simple/assets")
    }
    // Crown: the unit tests check the telemetry build values with the code the build itself runs (add-proactive-telemetry D2).
    sourceSets.named("test") {
        kotlin.directories.add("../buildSrc/src/main/kotlin/telemetry")
    }
    // Crown (touch point 25): the telemetry queue probe exists only in debug builds (add-proactive-telemetry C2).
    sourceSets.named("debug") {
        kotlin.directories.add("src/simple/debug/java")
        manifest.srcFile("src/simple/debug/AndroidManifest.xml")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(generateRootLicenseAsset)
}

dependencies {

    implementation(fileTree("libs"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.recyclerview:recyclerview:1.3.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.fragment:fragment-ktx:1.5.7")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.work:work-multiprocess:2.9.1")

    implementation("com.google.android.material:material:1.8.0")
    implementation("com.google.code.gson:gson:2.11.0")

    implementation("com.github.jenly1314:zxing-lite:2.1.1")
    // 0.24.x reworks the editor's rendering
    implementation("io.github.rosemoe:editor:0.23.7")

    implementation("com.squareup.okhttp3:okhttp:5.0.0-alpha.8")
    implementation("org.yaml:snakeyaml:1.30")
    implementation("com.github.daniel-stoneuk:material-about-library:3.2.0-rc01")
    implementation("com.jakewharton:process-phoenix:3.0.0")
    // Crown (touch point 30): Ed25519 of the remote changes (add-proactive-telemetry D7); the platform has it only from API 33.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.80")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    // Crown (touch point 25): the telemetry queue's SQL runs on a real SQLite in the unit tests.
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")

    implementation("com.simplecityapps:recyclerview-fastscroll:2.0.1") {
        exclude(group = "androidx.recyclerview")
        exclude(group = "androidx.appcompat")
    }

    implementation("androidx.room:room-runtime:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // simple UI (openspec simple-ui-redesign, design.md D1)
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3-adaptive-navigation-suite")
    implementation("androidx.compose.material3.adaptive:adaptive-layout")
    implementation("androidx.compose.material3.adaptive:adaptive-navigation")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
}
