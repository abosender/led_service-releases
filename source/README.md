# source — 完整 Gradle 專案

`:aidl`、`:transport`、`:service`、`:sample` 四個模組，內容與本包 `apk/`、`aar/` 的產物相同。

- 整合說明：上一層 [`README.md`](../README.md)
- 各路徑指南：[`docs/`](../docs/README.md)（`web-api.md`、`ble-api.md`、`aidl-service.md`、`architecture.md`）
- Linux 端：[`docs/ubuntu/`](../docs/ubuntu/ubuntu.md)

## 建置

需要 JDK 17 與 Android SDK 36。

```bash
export ANDROID_HOME=$HOME/Android/Sdk
./gradlew :service:assembleDebug :sample:assembleDebug   # APK
./gradlew :aidl:assembleDebug :transport:assembleDebug   # AAR
```

產物在 `<module>/build/outputs/`。`minSdk 26`、`compileSdk 36`，Java（與 XlightboxApp 一致）。
