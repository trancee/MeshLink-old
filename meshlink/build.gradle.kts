import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

val isMacOs = System.getProperty("os.name").lowercase().contains("mac")
val isLinux = System.getProperty("os.name").lowercase().contains("linux")

plugins {
    kotlin("multiplatform")
    kotlin("plugin.power-assert")
    id("com.android.kotlin.multiplatform.library")
    jacoco
    `maven-publish`
    signing
}

group = "io.meshlink"
version = findProperty("meshlink.version") as String? ?: "0.1.0"

powerAssert {
    functions = listOf(
        "kotlin.assert",
        "kotlin.test.assertTrue",
        "kotlin.test.assertFalse",
        "kotlin.test.assertEquals",
        "kotlin.test.assertNotEquals",
        "kotlin.test.assertNull",
        "kotlin.test.assertNotNull",
        "kotlin.test.assertIs",
        "kotlin.test.assertContentEquals",
    )
}

kotlin {
    jvm()
    android {
        namespace = "io.meshlink"
        compileSdk = 36
        minSdk = 26

        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }
    }

    // ── Apple targets (iOS + macOS) — only registered on macOS ─────
    if (isMacOs) {
        val xcf = XCFramework("MeshLink")
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            target.binaries.framework {
                baseName = "MeshLink"
                isStatic = true
                xcf.add(this)
            }
        }
        listOf(macosArm64()).forEach { target ->
            target.binaries.framework {
                baseName = "MeshLink"
                isStatic = true
                xcf.add(this)
            }
        }

        // ── CryptoKit Swift bridge for Apple targets ────────────────
        // Compile MeshLinkCrypto.swift into a per-target static library,
        // then link it into every Apple binary via cinterop.
        val swiftSourceFile = file("src/nativeInterop/swift/MeshLinkCrypto.swift")
        val swiftBuildDir = layout.buildDirectory.dir("swift").get().asFile

        fun appleTargetTriple(target: KotlinNativeTarget): String = when (target.name) {
            "iosArm64" -> "arm64-apple-ios14.0"
            "iosSimulatorArm64" -> "arm64-apple-ios14.0-simulator"
            "macosArm64" -> "arm64-apple-macos11.0"
            else -> error("Unknown Apple target: ${target.name}")
        }

        fun appleSdk(target: KotlinNativeTarget): String = when (target.name) {
            "iosArm64" -> "iphoneos"
            "iosSimulatorArm64" -> "iphonesimulator"
            "macosArm64" -> "macosx"
            else -> error("Unknown Apple target: ${target.name}")
        }

        fun appleSwiftPlatform(target: KotlinNativeTarget): String = when (target.name) {
            "iosArm64" -> "iphoneos"
            "iosSimulatorArm64" -> "iphonesimulator"
            "macosArm64" -> "macosx"
            else -> error("Unknown Apple target: ${target.name}")
        }

        val appleTargets = listOf(
            kotlin.targets.getByName("iosArm64") as KotlinNativeTarget,
            kotlin.targets.getByName("iosSimulatorArm64") as KotlinNativeTarget,
            kotlin.targets.getByName("macosArm64") as KotlinNativeTarget,
        )

        for (target in appleTargets) {
            val targetDir = File(swiftBuildDir, target.name)
            val staticLib = File(targetDir, "libMeshLinkCrypto.a")

            // Task: compile Swift → static library
            val compileTask = tasks.register<Exec>("compileSwiftCrypto_${target.name}") {
                group = "build"
                description = "Compile CryptoKit Swift bridge for ${target.name}"
                inputs.file(swiftSourceFile)
                outputs.file(staticLib)
                doFirst { targetDir.mkdirs() }
                val sdkName = appleSdk(target)
                val triple = appleTargetTriple(target)
                val swiftSrc = swiftSourceFile.absolutePath
                val libOut = staticLib.absolutePath
                // Use shell command substitution so xcrun runs at execution
                // time, not configuration time (configuration-cache safe).
                commandLine(
                    "/bin/sh", "-c",
                    "xcrun --sdk $sdkName swiftc" +
                        " -emit-library -static" +
                        " -target $triple" +
                        " -sdk \$(xcrun --sdk $sdkName --show-sdk-path)" +
                        " -O" +
                        " -module-name MeshLinkCrypto" +
                        " -o $libOut" +
                        " $swiftSrc",
                )
            }

            // Add cinterop + linker configuration
            target.compilations.getByName("main") {
                cinterops {
                    val apple_crypto by creating {
                        defFile("src/nativeInterop/cinterop/apple_crypto.def")
                        // Ensure Swift library is compiled before cinterop runs
                        tasks.named(interopProcessingTaskName) {
                            dependsOn(compileTask)
                        }
                    }
                }
            }

            // Link the static library and Swift runtime into all binaries for this target
            val swiftPlatform = appleSwiftPlatform(target)
            target.binaries.all {
                linkerOpts(
                    "-L${targetDir.absolutePath}",
                    "-lMeshLinkCrypto",
                    // Swift toolchain compatibility libraries (required when
                    // linking a Swift static lib into a non-Swift binary).
                    "-L/usr/lib/swift",
                    "-L${System.getenv("DEVELOPER_DIR") ?: "/Applications/Xcode.app/Contents/Developer"}/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/$swiftPlatform",
                )
            }

            // Merge libMeshLinkCrypto.a INTO the static framework archive so
            // consuming Xcode projects don't need to link it separately.
            target.binaries.withType<org.jetbrains.kotlin.gradle.plugin.mpp.Framework>().configureEach {
                val framework = this
                val linkTaskName = framework.linkTaskProvider.name
                val cryptoLib = staticLib
                val cryptoDir = targetDir
                tasks.named(linkTaskName) {
                    doLast {
                        val frameworkBinary = framework.outputFile.resolve(framework.baseName)
                        if (frameworkBinary.exists() && cryptoLib.exists()) {
                            val merged = File(cryptoDir, "merged.a")
                            val cmd = listOf(
                                "libtool", "-static",
                                "-o", merged.absolutePath,
                                frameworkBinary.absolutePath,
                                cryptoLib.absolutePath,
                            )
                            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                            proc.waitFor()
                            if (proc.exitValue() == 0) {
                                merged.copyTo(frameworkBinary, overwrite = true)
                                merged.delete()
                                logger.lifecycle("Merged libMeshLinkCrypto.a into ${frameworkBinary.name}")
                            } else {
                                logger.warn("libtool merge failed: ${proc.inputStream.readBytes().decodeToString()}")
                            }
                        }
                    }
                }
            }
        }
    }

    // ── Linux targets ────────────────────────────────────────────────
    if (isLinux) {
        linuxArm64 {
            compilations.getByName("main") {
                cinterops {
                    val bluetooth by creating {
                        defFile("src/nativeInterop/cinterop/bluetooth.def")
                    }
                    val sdbus by creating {
                        defFile("src/nativeInterop/cinterop/sdbus.def")
                    }
                    val zlib by creating {
                        defFile("src/nativeInterop/cinterop/zlib.def")
                    }
                    val openssl by creating {
                        defFile("src/nativeInterop/cinterop/openssl.def")
                    }
                }
            }
            binaries.all {
                linkerOpts(
                    "-L/usr/lib/aarch64-linux-gnu", "-L/lib/aarch64-linux-gnu",
                    "-lpthread", "-ldl",
                    "-Wl,--allow-shlib-undefined",
                )
            }
        }
        linuxX64 {
            compilations.getByName("main") {
                cinterops {
                    val bluetooth by creating {
                        defFile("src/nativeInterop/cinterop/bluetooth.def")
                    }
                    val sdbus by creating {
                        defFile("src/nativeInterop/cinterop/sdbus.def")
                    }
                    val zlib by creating {
                        defFile("src/nativeInterop/cinterop/zlib.def")
                    }
                    val openssl by creating {
                        defFile("src/nativeInterop/cinterop/openssl.def")
                    }
                }
            }
            binaries.all {
                linkerOpts(
                    "-L/lib64", "-L/usr/lib64", "-L/usr/lib/x86_64-linux-gnu",
                    "-lpthread", "-ldl",
                    "-Wl,--allow-shlib-undefined",
                )
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
        getByName("androidDeviceTest").dependencies {
            implementation("androidx.test:runner:1.7.0")
            implementation("androidx.test.ext:junit:1.3.0")
        }
    }
}

tasks.withType<AbstractTestTask> {
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
    // Forward iteration-count property to test JVMs for property/differential tests.
    // Usage: ./gradlew :meshlink:jvmTest -Pmeshlink.test.iterations=10
    if (this is Test) {
        val iters = project.findProperty("meshlink.test.iterations")?.toString()
        if (iters != null) {
            systemProperty("meshlink.test.iterations", iters)
        }
    }
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null) {
                println("\n${result.resultType}: ${result.successfulTestCount} passed, " +
                    "${result.failedTestCount} failed, ${result.skippedTestCount} skipped " +
                    "(${result.testCount} total) in ${(result.endTime - result.startTime)}ms")
            }
        }
        override fun beforeTest(testDescriptor: TestDescriptor) {}
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
    })
}

publishing {
    publications.withType<MavenPublication> {
        pom {
            name.set("MeshLink Core")
            description.set("Secure BLE mesh messaging library for Android, iOS, macOS, and Linux")
            url.set("https://github.com/trancee/MeshLink")

            licenses {
                license {
                    name.set("The Unlicense")
                    url.set("https://unlicense.org")
                }
            }

            developers {
                developer {
                    id.set("trancee")
                    name.set("trancee")
                    url.set("https://github.com/trancee")
                }
            }

            scm {
                connection.set("scm:git:git://github.com/trancee/MeshLink.git")
                developerConnection.set("scm:git:ssh://github.com/trancee/MeshLink.git")
                url.set("https://github.com/trancee/MeshLink")
            }
        }
    }

    repositories {
        maven {
            name = "sonatype"
            val releasesUrl = uri("https://s01.oss.sonatype.org/service/local/staging/deploy/maven2/")
            val snapshotsUrl = uri("https://s01.oss.sonatype.org/content/repositories/snapshots/")
            url = if (version.toString().endsWith("SNAPSHOT")) snapshotsUrl else releasesUrl
            credentials {
                username = findProperty("ossrh.username") as String? ?: System.getenv("OSSRH_USERNAME")
                password = findProperty("ossrh.password") as String? ?: System.getenv("OSSRH_PASSWORD")
            }
        }
    }
}

signing {
    val signingKey = findProperty("signing.key") as String? ?: System.getenv("GPG_SIGNING_KEY")
    val signingPassword = findProperty("signing.password") as String? ?: System.getenv("GPG_SIGNING_PASSWORD")
    if (signingKey != null && signingPassword != null) {
        useInMemoryPgpKeys(signingKey, signingPassword)
    }
    sign(publishing.publications)
}

// ── Code coverage ──────────────────────────────────────────────────
// Kover provides JVM coverage for KMP projects. Run:
//   ./gradlew :meshlink:koverHtmlReport   — HTML report
//   ./gradlew :meshlink:koverXmlReport    — XML report (CI artifact)
//   ./gradlew :meshlink:koverVerify       — Enforce coverage thresholds
//
// Thresholds aligned with quality/QUALITY.md subsystem targets.
// JaCoCo coverage for JVM tests — run:
//   ./gradlew :meshlink:jvmTest jacocoTestReport   — HTML + XML reports
//   ./gradlew :meshlink:jvmTest jacocoTestCoverageVerification — Enforce thresholds
//
// Note: Kover (JetBrains' KMP coverage tool) is incompatible with the
// com.android.kotlin.multiplatform.library plugin as of 2026-04. JaCoCo
// covers JVM test execution which runs all commonMain + commonTest code.
tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.named("jvmTest"))
    reports {
        xml.required.set(true)
        html.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/report.xml"))
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/html"))
    }
    classDirectories.setFrom(
        fileTree(layout.buildDirectory.dir("classes/kotlin/jvm/main")) {
            exclude(
                "**/transport/**",
                "**/platform/**",
                "**/storage/**"
            )
        }
    )
    sourceDirectories.setFrom(files("src/commonMain/kotlin"))
    executionData.setFrom(
        fileTree(layout.buildDirectory) { include("jacoco/jvmTest.exec") }
    )
}

tasks.register<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn(tasks.named("jvmTest"))
    classDirectories.setFrom(
        fileTree(layout.buildDirectory.dir("classes/kotlin/jvm/main")) {
            exclude(
                "**/transport/**",
                "**/platform/**",
                "**/storage/**"
            )
        }
    )
    executionData.setFrom(
        fileTree(layout.buildDirectory) { include("jacoco/jvmTest.exec") }
    )
    violationRules {
        rule {
            element = "BUNDLE"
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.75".toBigDecimal() // Overall: 75% floor
            }
        }
    }
}
