# Linux Storage Tests

Linux-specific secure storage tests for `LinuxFileSecureStorage`.

These tests validate:
- Master key file is created with `0600` permissions at creation time
- Atomic temp-file + rename strategy prevents TOCTOU window
- Clear/read/write behavior remains unchanged after hardening

To run: `./gradlew :meshlink:linuxX64Test --parallel`
(Requires a Linux x86_64 host with Kotlin/Native toolchain)
