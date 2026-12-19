# Camera Importer Android

[camera_importer](https://github.com/wynsmart/camera_importer) 的 Android 版。

当前处于 **setup 验证阶段**：先跑通本地构建、GitHub Release 发布、应用内自动更新和实机安装，再开发相机导入功能。

## 验证目标

1. 本地可构建可安装的 APK。
2. 可通过 GitHub Release 发布带版本号的 APK 与 SHA256 校验文件。
3. 已安装的 App 能检查到新 Release、下载并校验 APK，然后调起系统安装确认完成自更新。
4. APK 可在 Android 实机上安装并正常运行。

## 环境

- macOS (Apple Silicon)
- JDK 17
- Android SDK（platform-tools、platforms;android-35、build-tools;35.0.0）
- 使用仓库内的 Gradle Wrapper，无需单独安装 Gradle

## 待补充

构建、发布、签名和实机验证步骤会在 setup 跑通后补充到本文档。
