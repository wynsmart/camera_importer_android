# Camera Importer Android

[camera_importer](https://github.com/wynsmart/camera_importer) 的 Android 版。把相机 SD 卡 / USB 存储中的照片先导入手机应用缓存，按规则处理后通过 rsync 同步到 NAS，并在同步后做文件大小校验。

当前版本已经具备完整导入、快照直传、预演、NAS 校验、自动更新等核心能力。

## 功能

- **相机档案**：支持添加多个相机，每个相机单独配置显示名、唯一 Key、来源文件夹、重命名规则和跳过目录规则
- **只读来源**：通过系统 Storage Access Framework（SAF）文件夹选择器授权 USB-C 读卡器或任意目录，只申请读取权限
- **完整导入（5 阶段）**
  1. 验证环境
  2. 相机来源 → 应用本地缓存
  3. 缓存后处理：后缀追加重命名、跳过目录规则
  4. 本地缓存 → NAS（rsync）
  5. NAS 数据比对校验（`rsync -n -i --size-only`）
- **快照直传（3 阶段）**：选择已有缓存快照继续上传 / 校验，用于断点续传
- **预演模式**：完整走扫描、规划、日志流程，但不写入缓存、不访问 NAS
- **内置 rsync**：APK 内置 arm64-v8a rsync 3.5.2，支持 `rsync://` daemon 地址、密码文件、超时和按文件重试
- **NAS 连接检测**：TCP 连通性 + rsync daemon 认证测试
- **缓存快照管理**：查看文件数量 / 大小，删除指定快照（删除前二次确认）
- **实时日志 + 运行日志**：界面日志、主日志轮转、最近 10 次运行目录、rsync 原始 stdout/stderr
- **应用内自动更新**：启动时检查 GitHub Release，下载 APK、校验 SHA256、调起系统安装确认
- **进度与取消**：显示阶段、整体 / 当前文件进度、当前文件；导入可取消

## 安装与首次使用

1. 从 GitHub Release 下载 APK 安装；HyperOS 需要允许浏览器或文件管理器「安装未知应用」
2. 打开应用，进入「相机」页
3. 选择一个相机档案（或点击「新建相机」）
4. 点击「选择来源文件夹」，在系统文件选择器中授权读卡器 / SD 卡 / 目标目录
   - 只需要读取权限
   - 如果系统文件选择器里看不到 USB 存储，先在系统文件管理器中确认该存储已识别
5. 按需填写重命名规则，例如 `.LRF=.MP4` 会把 `IMG_0001.LRF` 变成 `IMG_0001.LRF.MP4`
6. 点击「保存相机」
7. 进入「设置」页，填写 NAS 地址和密码，点击「保存并测试 NAS 连接」
8. 回到「导入」页，建议先勾选「预演模式」跑一遍，再关闭预演执行正式导入

NAS 地址格式：

```text
rsync://user@host:873/module/path
```

例如：

```text
rsync://wynsmart@FanNasMax.local/home/Photos
```

> 如果 `.local` 主机名在手机网络里无法解析，请改用 NAS 的 IP 地址。

### 第一次导入时

- 完整导入会在应用专属外部存储中创建 `<缓存根>/<相机 Key>/<YYYY-MM-DD_HHMMSS>/` 快照
- 处理完的后处理结果和 NAS 目录结构都使用该时间戳快照名
- NAS 同步使用 `--mkpath`，目标上缺失的 `相机Key/时间戳` 目录会自动创建
- 同步会排除 `.DS_Store` 和 `._*`
- Android 外部存储的 UID/GID/权限不适合 NAS，因此同步使用 `--no-owner --no-group --no-perms`，只保留文件内容和时间等数据

## Android 版与原 macOS 版的差异

- 来源目录通过 SAF 授权，不做挂载卷自动探测
- 缓存固定在应用专属外部存储（`Android/data/com.wynsmart.camera_importer/files/camera_importer_cached`），不单独选择缓存磁盘
- 来源只申请读取权限，因此**不提供**清空 SD 卡、弹出 SD 卡功能
- 没有 SD 卡可写权限的情况下，导入失败时的本地快照会保留，但未完成的复制临时目录会清理；只支持对完整快照做快照直传
- 导入任务目前在 Activity 内执行，并会在导入期间保持屏幕常亮；**请保持应用在前台**。后台保活（Foreground Service）会在后续版本加入
- 暂未提供界面语言切换（当前为中文界面）
- 暂未提供“快速清理来源 / 推出 SD 卡”
- 原版 macOS 的系统级路径检查、rsync 二进制签名检查不再适用；Android 版内置固定版本 rsync，并由构建脚本校验 SHA256

## 环境

本机已配置：

- macOS (Apple Silicon)
- JDK 17：`/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`
- Android SDK：`/opt/homebrew/share/android-commandlinetools`
  - `platforms;android-35`
  - `build-tools;35.0.0`
  - `platform-tools`
- Gradle Wrapper 8.11.1、Android Gradle Plugin 8.7.3、Kotlin 2.0.21
- AndroidX `documentfile` 依赖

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

`build-release.sh` 会先校验内置 rsync 二进制的 SHA256，再构建、校验签名并生成发布文件。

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

自动更新要求 GitHub 仓库为 **Public**，因为 App 不内置任何 GitHub 凭据。

## 版本号

唯一来源是 `version.properties`：

```properties
VERSION_NAME=0.2.0
VERSION_CODE=4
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

- Android 不允许应用静默安装更新，最后仍需用户在系统弹窗中确认。
- 首次安装或首次自更新前，需要在系统设置里允许本应用“安装未知应用”。
- 新旧 APK 必须使用同一把签名密钥，否则系统会拒绝覆盖安装。
- 导入任务进行中会禁用「安装更新」按钮。

## 数据与日志位置

- 配置：应用私有目录 `files/settings.json`
- 主日志：应用私有目录 `files/logs/app.log`（5 MB 轮转）
- 运行日志：`files/logs/runs/<时间戳>-<相机Key>/`
  - `run.log`
  - `rsync.stdout.log`
  - `rsync.stderr.log`
- 运行日志目录自动保留最近 10 次
- 同步密码：运行前写入 `files/secrets/rsync.pass`，权限 `0600`
- 缓存快照：`Android/data/com.wynsmart.camera_importer/files/camera_importer_cached/`
- 缓存和配置在卸载应用时会被清除

## 项目结构

```
app/
  src/main/java/com/wynsmart/camera_importer/
    MainActivity.kt                    四页界面
    InstallResultReceiver.kt           安装结果接收
    data/Config.kt                     配置模型、JSON 持久化、默认值
    core/AppLog.kt                     日志
    core/Storage.kt                    SAF 扫描、缓存快照
    core/Rsync.kt                      rsync 执行、进度解析、NAS 检查
    core/ImportEngine.kt               导入编排、重试、校验
    core/UpdateManager.kt              GitHub 自动更新
  src/main/jniLibs/arm64-v8a/librsync.so
  src/main/res/layout/                 四个页面布局
scripts/
  env.sh                               JDK / Android SDK 定位
  setup-signing.sh                    生成发布签名
  build-release.sh                    校验 rsync、构建签名 APK + SHA256
  publish.sh                          版本号、tag、GitHub Release 发布
third_party/rsync/                    rsync 来源、版本、许可证说明
docs/RELEASE_NOTES_v*.md              Release Notes
version.properties                    版本号唯一来源
```

## 包信息

- Application ID：`com.wynsmart.camera_importer`
- minSdk：26（Android 8.0+）
- compileSdk / targetSdk：35
- 内置 rsync：3.5.2-g41bbd895，arm64-v8a，GPLv3

## 已知限制

- 后台保活尚未实现，导入时请保持应用在前台
- 暂不支持清理 / 弹出 SD 卡（来源为只读授权）
- 语言切换、关于页、日志导出等功能尚未移植
- NAS 同步使用 rsync daemon 协议；跨公网使用建议通过 VPN / Tailscale / SSH 隧道，不要直接暴露 873 端口
- `.local` 主机名能否解析取决于手机系统与局域网环境，失败时改用 IP
