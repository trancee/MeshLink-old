plugins {
    kotlin("multiplatform")
}

kotlin {
    linuxX64 {
        binaries {
            executable {
                entryPoint = "io.meshlink.sample.main"
                linkerOpts("-L/lib64", "-L/usr/lib64", "-L/usr/lib/x86_64-linux-gnu")
            }
        }
    }
    linuxArm64 {
        binaries {
            executable {
                entryPoint = "io.meshlink.sample.main"
                linkerOpts("-L/usr/lib/aarch64-linux-gnu", "-L/lib/aarch64-linux-gnu")
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":meshlink"))
            implementation(project(":meshlink-sample:shared"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        }
    }
}
