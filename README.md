# GitHub 直接下载 (GithubDirectDownload)

一个 LSPosed 模块，用于拦截 GitHub App 中 release 资产下载时跳转浏览器的行为，改为使用 `DownloadManager` 直接下载到 `/storage/emulated/0/Download/` 目录。

## 功能

- 拦截 `com.github.android.releases.ReleaseFragment.K(String)` 方法
- 该方法在用户点击 release 资产下载按钮时被调用
- 原始行为：使用 `ACTION_VIEW` Intent 打开浏览器/下载链接
- 模块行为：使用 `DownloadManager` 直接下载到 `/storage/emulated/0/Download/` 目录

## 工作原理

GitHub App 在 release 页面点击下载资产时，会调用 `ReleaseFragment.K(String url)` 方法。该方法：
1. 创建 `ACTION_VIEW` Intent
2. 将下载 URL 设置为 Intent 的 data
3. 通过 `createChooser` 创建选择器
4. 调用 `startActivity` 打开浏览器

模块 Hook 了这个方法，拦截下载 URL，使用 `DownloadManager` 直接下载到指定目录，不跳转浏览器。

## 文件名提取

模块从下载 URL 中提取原始文件名，提取优先级：
1. 从 URL query 参数 `response-content-disposition` 中提取 `filename=xxx`
2. 识别 GitHub release URL 格式 `https://github.com/{owner}/{repo}/releases/download/{tag}/{filename}`
3. 使用 `URLUtil.guessFileName(url, null, null)`
4. 回退到 `Uri.parse(url).getLastPathSegment()`

## 构建

```bash
./gradlew assembleRelease
```

APK 输出在 `app/build/outputs/apk/release/app-release.apk`

## 安装

1. 在 LSPosed 中启用模块
2. 勾选作用域 `com.github.android`
3. 重启 GitHub App

## 日志

模块使用 `GithubDirectDL` 作为日志 TAG，可以通过 `logcat` 查看：

```bash
adb logcat -s GithubDirectDL
```

## 项目结构

```
app/src/main/java/com/github/directdownload/ModuleEntry.java  - 模块入口类
app/src/main/resources/META-INF/xposed/java_init.list         - 入口类列表
app/src/main/resources/META-INF/xposed/module.prop            - 模块配置
app/src/main/resources/META-INF/xposed/scope.list             - 作用域
app/src/main/AndroidManifest.xml                              - 清单文件
app/build.gradle.kts                                          - 构建配置
app/proguard-rules.pro                                        - 混淆规则
```