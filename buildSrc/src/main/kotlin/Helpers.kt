import com.android.build.api.dsl.ApplicationExtension
import com.android.build.gradle.AbstractAppExtension
import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import crown.telemetry.TelemetryBuildValues
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.kotlin.dsl.getByName
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension
import java.util.Base64
import java.util.Properties

private val Project.android get() = extensions.getByName<ApplicationExtension>("android")

/** Read on every call: buildSrc statics live as long as the Gradle daemon, so a cache would keep old versions. */
fun Project.requireMetadata(): Properties = Properties().apply {
    rootProject.file("nb4a.properties").inputStream().use { load(it) }
}

/** A `-P<property>` Gradle property, else the [env] variable (CI), else null. */
private fun Project.buildOption(property: String, env: String): String? =
    (findProperty(property) as String?)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }

/** `stable` (default) or `preview`: `-Pthrone.channel` / `THRONE_CHANNEL`. */
fun Project.buildChannel(): String {
    val channel = buildOption("throne.channel", "THRONE_CHANNEL") ?: "stable"
    if (channel != "stable" && channel != "preview") throw GradleException("throne.channel must be stable or preview, got $channel")
    return channel
}

/**
 * The last three digits of versionCode: 999 for a stable tag build, the commit count since the last stable tag for a
 * preview, 0 for a local build (`-Pthrone.build` / `THRONE_BUILD`).
 */
fun Project.buildNumber(): Int {
    val raw = buildOption("throne.build", "THRONE_BUILD") ?: return 0
    return raw.toIntOrNull()?.takeIf { it in 0..999 } ?: throw GradleException("throne.build must be 0..999, got $raw")
}

/** SHA-256 of the release signing certificate pinned by the in-app updater, "" = no pin (`UPDATE_SIGNER_SHA256`). */
fun Project.updateSignerPin(): String {
    val raw = buildOption("throne.updateSignerSha256", "UPDATE_SIGNER_SHA256") ?: return ""
    val hex = raw.replace(":", "").lowercase()
    if (!hex.matches(Regex("[0-9a-f]{64}"))) throw GradleException("UPDATE_SIGNER_SHA256 is not a SHA-256 hex digest")
    return hex
}

/**
 * Crown telemetry (openspec add-proactive-telemetry, design D2): the backend address `-Pcrown.telemetry.url` /
 * `CROWN_TELEMETRY_URL`, the own subscription hosts `crown.telemetry.domains` / `CROWN_TELEMETRY_DOMAINS` (hashes, or
 * plain hosts the build hashes: BuildConfig only ever gets hashes) and up to two public keys `crown.telemetry.keys` /
 * `CROWN_TELEMETRY_KEYS`. No address = no telemetry; an address other than
 * `https://host[:port]`, an address without domains, or a bad key fails the build ([TelemetryBuildValues]).
 */
fun Project.telemetryBuildValues(): TelemetryBuildValues {
    val url = buildOption("crown.telemetry.url", "CROWN_TELEMETRY_URL")
    val domains = buildOption("crown.telemetry.domains", "CROWN_TELEMETRY_DOMAINS")
    val keys = buildOption("crown.telemetry.keys", "CROWN_TELEMETRY_KEYS")
    val values = try {
        TelemetryBuildValues.parse(url, domains, keys)
    } catch (e: IllegalArgumentException) {
        throw GradleException(e.message ?: "bad telemetry build values", e)
    }
    if (!values.enabled && (domains != null || keys != null)) {
        logger.warn("Crown telemetry: no ${TelemetryBuildValues.URL_NAME}, the domains and keys are ignored")
    }
    return values
}

fun Project.setupCommon() {
    android.apply {
        buildToolsVersion = "35.0.1"
        compileSdk = 36
        defaultConfig {
            minSdk = 24
            targetSdk = 35
        }
        buildTypes {
            getByName("release") {
                isMinifyEnabled = true
            }
        }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        lint {
            showAll = true
            checkAllWarnings = true
            checkReleaseBuilds = true
            warningsAsErrors = true
            textOutput = project.file("build/lint.txt")
            htmlOutput = project.file("build/lint.html")
        }
        packaging {
            resources.excludes.addAll(
                listOf(
                    "**/*.kotlin_*",
                    "/META-INF/*.version",
                    "/META-INF/native/**",
                    "/META-INF/native-image/**",
                    "/META-INF/INDEX.LIST",
                    "DebugProbesKt.bin",
                    "com/**",
                    "org/**",
                    "**/*.java",
                    "**/*.proto",
                    "okhttp3/**"
                )
            )
        }
        (this as? AbstractAppExtension)?.apply {
            buildTypes {
                getByName("release") {
                    isShrinkResources = true
                    if (System.getenv("nkmr_minify") == "0") {
                        isShrinkResources = false
                        isMinifyEnabled = false
                    }
                }
                getByName("debug") {
                    applicationIdSuffix = "debug"
                    debuggable(true)
                    jniDebuggable(true)
                }
            }
        }
    }
    extensions.getByType<KotlinAndroidProjectExtension>().compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

/**
 * Release signing from the environment (CI secrets): SIGNING_KEYSTORE_B64 (base64 keystore), SIGNING_STORE_PASSWORD,
 * SIGNING_KEY_ALIAS, SIGNING_KEY_PASSWORD (defaults to the store password). Without them release builds stay unsigned;
 * debug builds always use the SDK debug key.
 */
fun Project.setupAppCommon() {
    setupCommon()

    val keystoreB64 = System.getenv("SIGNING_KEYSTORE_B64")?.trim()
    if (keystoreB64.isNullOrEmpty()) return
    fun requireEnv(name: String) = System.getenv(name)?.takeIf { it.isNotEmpty() }
        ?: throw GradleException("SIGNING_KEYSTORE_B64 is set but $name is missing")
    val storePass = requireEnv("SIGNING_STORE_PASSWORD")
    val alias = requireEnv("SIGNING_KEY_ALIAS")
    val keyPass = System.getenv("SIGNING_KEY_PASSWORD")?.takeIf { it.isNotEmpty() } ?: storePass
    val keystore = layout.buildDirectory.file("signing/release.keystore").get().asFile
    keystore.parentFile.mkdirs()
    keystore.writeBytes(Base64.getMimeDecoder().decode(keystoreB64))

    android.apply {
        val release = signingConfigs.create("release").apply {
            storeFile = keystore
            storePassword = storePass
            keyAlias = alias
            keyPassword = keyPass
        }
        buildTypes.getByName("release").signingConfig = release
    }
}

fun Project.setupApp() {
    val metadata = requireMetadata()
    // Crown: package name and version come from fork.properties (Fork.kt); nb4a.properties is the upstream base.
    val fork = forkIdentity()
    val pkgName = fork.packageName
    val baseVersion = fork.versionName
    // Crown: the core is built from fork.properties CROWN_CORE_REF; the BuildConfig field keeps upstream's name
    val coreRef = fork.coreRef
    val preview = buildChannel() == "preview"
    val build = buildNumber()
    android.apply {
        defaultConfig {
            applicationId = pkgName
            versionCode = fork.versionCode(build)
            versionName = if (preview) "$baseVersion-pre.$build" else baseVersion
            buildConfigField("String", "THRONE_CORE_REF", "\"$coreRef\"")
            buildConfigField("boolean", "PREVIEW", preview.toString())
            buildConfigField("String", "UPDATE_SIGNER_SHA256", "\"${updateSignerPin()}\"")
            buildConfigField("String", "UPSTREAM_VERSION_NAME", "\"${metadata.getProperty("VERSION_NAME")}\"")
            buildConfigField("String", "UPDATE_REPOSITORY", "\"${fork.updateRepository}\"")
            buildConfigField("String", "CHANGELOG_FILE", "\"${fork.changelog}\"")
            val telemetry = telemetryBuildValues()
            buildConfigField("String", "TELEMETRY_URL", "\"${telemetry.url}\"")
            buildConfigField("String", "TELEMETRY_DOMAINS", "\"${telemetry.domains}\"")
            buildConfigField("String", "TELEMETRY_KEYS", "\"${telemetry.keys}\"")
        }
    }
    setupAppCommon()

    android.apply {
        this as AbstractAppExtension

        buildTypes {
            getByName("release") {
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    file("proguard-rules.pro")
                )
            }
        }

        // ThroneCore is built for android/arm64, android/arm and android/amd64 only.
        splits.abi {
            reset()
            isEnable = true
            isUniversalApk = false
            include("armeabi-v7a")
            include("arm64-v8a")
            include("x86_64")
        }

        flavorDimensions += "vendor"
        productFlavors {
            create("oss") {
                buildConfigField("boolean", "IN_APP_UPDATER", "true")
            }
            create("fdroid") {
                buildConfigField("boolean", "IN_APP_UPDATER", "false")
            }
        }

        // <ARTIFACT_NAME>-<versionName>[-<flavor>]-<abi>[-<buildType>][-unsigned].apk; oss release = Crown-<versionName>-<abi>.apk
        applicationVariants.all {
            val variant = this
            outputs.all {
                this as BaseVariantOutputImpl
                outputFileName = "${fork.artifactName}-${variant.versionName}" + outputFileName.removePrefix(project.name)
                    .replace("-release", "")
                    .replace("-oss", "")
            }
        }

        for (abi in listOf("Arm64", "Arm", "X64")) {
            tasks.register("assemble" + abi + "FdroidRelease") {
                dependsOn("assembleFdroidRelease")
            }
        }
    }
}