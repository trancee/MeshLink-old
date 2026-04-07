plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// ── Load e2e-local.properties ───────────────────────────────────
// Provides local overrides for device UDIDs, iOS team ID, app paths,
// etc. without committing secrets to the repo.
// CLI -D flags take precedence over file values.

val e2eProps: Map<String, String> = rootProject.file("e2e-local.properties").let { file ->
    if (file.exists()) {
        file.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("=") }
            .associate { line ->
                val key = line.substringBefore("=").trim()
                val value = line.substringAfter("=").trim()
                key to value
            }
    } else {
        emptyMap()
    }
}

/** Resolve a config value: CLI system property > e2e-local.properties > env variable > default. */
fun e2eProperty(key: String, envKey: String = "", default: String = ""): String {
    val sysProp = System.getProperty(key, "")
    if (sysProp.isNotBlank()) return sysProp

    val fileProp = e2eProps[key] ?: ""
    if (fileProp.isNotBlank()) return fileProp

    if (envKey.isNotBlank()) {
        val envVal = System.getenv(envKey) ?: ""
        if (envVal.isNotBlank()) return envVal
    }

    return default
}

// ── Build sample apps before running tests ──────────────────────

val androidApkDir = layout.buildDirectory.dir("apps/android")
val iosAppDir = layout.buildDirectory.dir("apps/ios")

/**
 * Build the Android sample APK.
 * Output: build/apps/android/android-debug.apk
 */
val buildAndroidApp by tasks.registering(Copy::class) {
    dependsOn(":meshlink-sample:android:assembleDebug")

    from(project(":meshlink-sample:android").layout.buildDirectory.file(
        "outputs/apk/debug/android-debug.apk"
    ))
    into(androidApkDir)
}

/**
 * Build the iOS sample .app for physical devices via xcodebuild.
 *
 * Prerequisites:
 *   - Xcode with a valid code-signing identity
 *   - ios.teamId set in e2e-local.properties, -Pios.teamId, or env IOS_TEAM_ID
 *
 * Output: build/apps/ios/Build/Products/Debug-iphoneos/MeshLinkSample.app
 */
val buildIosApp by tasks.registering(Exec::class) {
    dependsOn(":meshlink:assembleMeshLinkXCFramework")

    val teamId = e2eProperty("ios.teamId", envKey = "IOS_TEAM_ID")
    val codeSignIdentity = e2eProperty("ios.codeSignIdentity", envKey = "IOS_CODE_SIGN_IDENTITY", default = "Apple Development")

    val xcodeProject = rootProject.file("meshlink-sample/ios/MeshLinkSample.xcodeproj")
    val derivedDataPath = iosAppDir.get().asFile.absolutePath

    workingDir = rootProject.file("meshlink-sample/ios")
    commandLine(
        "xcodebuild", "build",
        "-project", xcodeProject.absolutePath,
        "-scheme", "MeshLinkSample",
        "-sdk", "iphoneos",
        "-configuration", "Debug",
        "-derivedDataPath", derivedDataPath,
        "CODE_SIGN_IDENTITY=$codeSignIdentity",
        "DEVELOPMENT_TEAM=$teamId"
    )

    onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
}

val buildSampleApps by tasks.registering {
    dependsOn(buildAndroidApp)
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        dependsOn(buildIosApp)
    }
}

// ── Wire config into test system properties ─────────────────────

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1

    val explicitAndroid = e2eProperty("app.android")
    val explicitIos = e2eProperty("app.ios")

    if (explicitAndroid.isBlank()) {
        dependsOn(buildAndroidApp)
    }
    if (explicitIos.isBlank() && System.getProperty("os.name").lowercase().contains("mac")) {
        dependsOn(buildIosApp)
    }

    val androidAppPath = explicitAndroid.ifBlank {
        androidApkDir.get().file("android-debug.apk").asFile.absolutePath
    }
    val iosAppPath = explicitIos.ifBlank {
        iosAppDir.get().dir("Build/Products/Debug-iphoneos").file("MeshLinkSample.app").asFile.absolutePath
    }

    systemProperty("app.android", androidAppPath)
    systemProperty("app.ios", iosAppPath)
    systemProperty("deviceA.udid", e2eProperty("deviceA.udid"))
    systemProperty("deviceA.platform", e2eProperty("deviceA.platform", default = "android"))
    systemProperty("deviceB.udid", e2eProperty("deviceB.udid"))
    systemProperty("deviceB.platform", e2eProperty("deviceB.platform", default = "android"))
    systemProperty("device.seed", e2eProperty("device.seed"))
    systemProperty("device.preferMixed", e2eProperty("device.preferMixed", default = "true"))
    systemProperty("ios.teamId", e2eProperty("ios.teamId", envKey = "IOS_TEAM_ID"))
    systemProperty("ios.wdaBundleId", e2eProperty("ios.wdaBundleId"))
    systemProperty("maestro.runner", e2eProperty("maestro.runner", default = "maestro-runner"))
    systemProperty("maestro.runner.home", e2eProperty("maestro.runner.home", envKey = "MAESTRO_RUNNER_HOME"))
    systemProperty("output.dir", layout.buildDirectory.dir("reports/maestro").get().asFile.absolutePath)
    systemProperty("flows.dir", rootProject.file("meshlink-e2e/flows").absolutePath)

    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
