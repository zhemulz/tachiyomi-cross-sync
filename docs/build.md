# 开发者说明

请用 Git 克隆仓库。Android 和 Suwayomi 会读取 Git 提交信息生成构建版本号。源码归档可用于阅读代码。构建产物的版本元数据和签名会随构建环境变化。

仓库包含三个构建工程。每个工程中的原有说明可以帮助排查上游构建依赖。以下命令按 Windows PowerShell 编写，路径均相对于本仓库。

## Android

安装 JDK 21 和 Android SDK，设置 `JAVA_HOME` 和 `ANDROID_HOME`，并安装 Android 构建指定的 SDK 组件。首版使用 SDK 37，Gradle 由 wrapper 获取。FlexibleAdapter 源码随 Android 工程附带。

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

到 `android/app/build/outputs/apk/` 查找 APK。`assembleDebug` 使用本机签名，新签名与发布页 APK 的签名可能不同。使用自己的签名方案前先确定包名、版本号和升级路径。

## Suwayomi 本机引擎

使用 JDK 21 构建引擎的可执行 JAR。

```powershell
cd engine
.\gradlew.bat :server:shadowJar
Get-ChildItem .\server\build -Recurse -Filter '*Suwayomi*.jar'
```

在仓库之外准备一个打包目录，里面放 `Suwayomi-Server.jar`（由上一步的可执行 JAR 改名）和 `java21/`（可再分发的 Windows x64 Java 21 运行时，保留其许可文件）。首版随包的 Java 配置启用了系统代理。运行时可以在 `java21/conf/net.properties` 中设置 `java.net.useSystemProxies=true`。

## Windows

安装 Flutter（项目的 `.fvmrc` 记录了版本）和 Visual Studio 的「使用 C++ 的桌面开发」工作负载，运行 `flutter doctor -v` 检查环境。在仓库根目录执行：

```powershell
cd desktop
$env:TSUMIRU_SUWAYOMI_BUNDLE = 'C:\path\to\suwayomi-bundle'
flutter pub get
dart run build_runner build --delete-conflicting-outputs
flutter gen-l10n
flutter build windows --release --dart-define=TSUMIRU_SELF_UPDATE=false
```

发布时保留 `build/windows/x64/runner/Release/` 整个输出目录。运行时由 Flutter 应用启动内置 Suwayomi，本机引擎管理数据库、图源和下载。GitHub 同步在应用内配置。

## 阅读代码

- Android 同步界面在 `android/app/src/main/java/eu/kanade/presentation/more/settings/screen/data/`，同步实现位于 `android/app/src/main/java/eu/kanade/tachiyomi/data/sync/`。
- Flutter 端的同步界面在 `desktop/lib/`，本机引擎的管理也从 Flutter 应用接入。
- 本机引擎同步实现与 GitHub 传输代码在 `engine/server/src/`。两个平台分别有各自的构建和运行环境。
- 想复现合并问题时，可建立专用私有测试仓库，用临时书签、分类或一条样例阅读进度复现。提交问题前将个人配置和令牌从材料中移除。

