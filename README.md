<img src="assets/icon.svg" width="64" height="64" alt="">

# suear-replacement

Created in [T3 Code](https://t3.codes).

## Endope (Android app)

Endope is the Android viewer for the scope, planned in `docs/android-app-plan.md`. It lives in the Gradle modules `:app` (Compose UI) and `:protocol` (Kotlin/JVM wire protocol, no Android imports, tests on JUnit 6).

### Build

Prerequisites:

- The Android SDK with platform `android-37.0`, found through `ANDROID_HOME` or a gitignored `local.properties` containing `sdk.dir=...`.
- Any JDK 17 or newer to launch the Gradle wrapper (the default `java` is fine, including JDK 27). The build compiles with a JDK 21 toolchain, which Gradle downloads on first use through the foojay resolver.

The gate, which CI runs as well:

```
./gradlew assembleDebug :protocol:test :app:lintDebug
```

The debug APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

The Compose BOM is held at 2026.09.00 because Compose 1.13 requires compileSdk 37.1 and the SDK here has 37.0. Bump both together.
