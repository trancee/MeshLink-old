plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.power.assert) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.detekt)
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }

    configurations.all {
        resolutionStrategy.eachDependency {
            // Netty: fix CVEs up to 4.1.132.Final (HTTP/2 DoS, request smuggling, CRLF injection, etc.)
            if (requested.group == "io.netty") {
                useVersion("4.1.132.Final")
            }
            // jose4j: fix compressed JWE DoS (CVE-2023-51775)
            if (requested.group == "org.bitbucket.b_c" && requested.name == "jose4j") {
                useVersion("0.9.6")
            }
            // JDOM2: fix XXE injection (CVE-2021-33813)
            if (requested.group == "org.jdom" && requested.name == "jdom2") {
                useVersion("2.0.6.1")
            }
            // Commons Lang3: fix uncontrolled recursion (CVE-2024-10397)
            if (requested.group == "org.apache.commons" && requested.name == "commons-lang3") {
                useVersion("3.18.0")
            }
            // HttpClient: fix XSS (CVE-2020-13956)
            if (requested.group == "org.apache.httpcomponents" && requested.name == "httpclient") {
                useVersion("4.5.14")
            }
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/detekt.yml"))
    source.setFrom(
        files(
            "meshlink/src/commonMain/kotlin",
            "meshlink/src/androidMain/kotlin",
            "meshlink/src/jvmMain/kotlin",
            "meshlink/src/iosMain/kotlin",
            "meshlink/src/appleMain/kotlin",
            "meshlink/src/linuxMain/kotlin",
            "meshlink/src/nativeMain/kotlin",
        )
    )
}

dependencies {
    detektPlugins(libs.detekt.formatting)
}
