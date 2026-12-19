# Camera Importer Android

[camera_importer](https://github.com/wynsmart/camera_importer) 的 Android 版。

当前处于 **setup 验证阶段**：先跑通本地构建、GitHub Release 发布、应用内自动更新和实机安装，再开发相机导入功能。

## 当前范围

- 最小 Kotlin Android 应用骨架
- 启动时自动检查 GitHub 最新 Release
- 发现新版本后自动下载 APK 与 `.sha256`
- 校验 SHA256 后，通过 `PackageInstaller` 调起系统安装确认完成自更新
- 本地构建、签名、发布脚本

## 环境

本机已配置：

- macOS (Apple Silicon)
- JDK 17：`/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`
- Android SDK：`/opt/homebrew/share/android-commandlinetools`
  - `platforms;android-35`
  - `build-tools;35.0.0`
  - `platform-tools`
- Gradle Wrapper 8.11.1、Android Gradle Plugin 8.7.3、Kotlin 2.0.21

脚本会通过 `scripts/env.sh` 自动定位 JDK 与 Android SDK。

## 构建

```bash
source scripts/env.sh
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Release 构建需要先配置签名：

```bash
./scripts/setup-signing.sh     # 只需执行一次
./scripts/build-release.sh     # 产物在 dist/，同时生成 .sha256
```

## 发布 GitHub Release

```bash
./scripts/publish.sh 0.2.0
```

发布脚本会：

1. 校验 `gh` 登录状态、仓库访问权限、tag 与 Release 冲突
2. 更新 `version.properties`（`VERSION_NAME` / `VERSION_CODE`）
3. 生成 `docs/RELEASE_NOTES_v<version>.md`（已存在则不覆盖）
4. 提交并推送
5. 执行 `scripts/build-release.sh`
6. 创建并推送 `v<version>` tag
7. 调用 `gh release create` 上传 APK 与 `.sha256`，并标记为 latest

非交互模式：

```bash
ASSUME_YES=1 ./scripts/publish.sh 0.2.0
```

首次发布当前版本 `0.1.0` 时可以执行 `./scripts/publish.sh 0.1.0`（仅当该 tag 尚不存在）。

自动更新要求 GitHub 仓库为 **Public**，因为 App 不内置任何 GitHub 凭据。

## 版本号

唯一来源是 `version.properties`：

```properties
VERSION_NAME=0.1.0
VERSION_CODE=1
```

`versionName` 用于界面显示和自动更新比较；`versionCode` 用于 Android 覆盖安装，发布新版本时脚本会自动递增。

## 签名

- Keystore：`~/.android/keystores/camera_importer_android_release.jks`
- 凭据：仓库根目录的 `keystore.properties`（已加入 `.gitignore`）
- **请立刻离线备份这两个文件。丢失 keystore 后，已安装用户将无法通过应用内更新升级，只能卸载重装。**

## 自动更新机制

1. 启动时请求 `https://api.github.com/repos/wynsmart/camera_importer_android/releases/latest`
2. 比较 Release tag 与当前 `versionName`
3. 找到 `.apk` 与 `<apk>.sha256` 资产
4. 下载到应用私有目录并校验 SHA256
5. 用户点击「安装更新」后，通过 `PackageInstaller` 提交安装请求
6. 系统弹出确认框，用户确认后覆盖安装

注意：

- Android 不允许应用静默安装更新，最后一律需要用户在系统弹窗中确认。
- 首次安装或首次自更新前，需要在系统设置里允许本应用“安装未知应用”。
- 新旧 APK 必须使用同一把签名密钥，否则系统会拒绝覆盖安装。

## 实机验证步骤

1. 手机开启 USB 调试并连接电脑，执行 `adb devices` 确认设备在线
2. 安装 Release APK：

   ```bash
   "$ANDROID_HOME/platform-tools/adb" install -r dist/CameraImporterAndroid_0.1.0.apk
   ```

   也可以直接在手机上打开 GitHub Release 页面下载安装。
3. 打开应用，确认版本号与界面正常
4. 发布一个更高的版本（例如 `0.2.0`）
5. 重新打开或点击「检查更新」，确认应用能发现新版本、自动下载、校验并提示安装
6. 确认系统安装弹窗后完成覆盖安装，重新打开确认版本号已更新

## 项目结构

```
app/                               Android 应用
  src/main/java/.../MainActivity.kt            主界面与更新逻辑
  src/main/java/.../InstallResultReceiver.kt   安装结果接收
  src/main/res/...                            图标、主题、颜色
scripts/
  env.sh                            JDK / Android SDK 环境定位
  setup-signing.sh                  生成发布签名
  build-release.sh                  构建签名 APK + SHA256
  publish.sh                        版本号、tag、GitHub Release 发布
docs/RELEASE_NOTES_TEMPLATE.md      Release Notes 模板
version.properties                 版本号唯一来源
```

## 包信息

- Application ID：`com.wynsmart.camera_importer`
- minSdk：26
- compileSdk / targetSdk：35
