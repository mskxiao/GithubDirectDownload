# GitHub 直接下载（LSPosed Modern API 102）

在 GitHub Android App 的 Release 资产下载操作中，尝试由系统 `DownloadManager` 直接保存到系统“下载”目录。只有下载任务被成功接受时才拦截原应用行为；无法创建任务时让原应用继续处理。

## 下载与启用

**[下载 v1.1.0 APK](https://github.com/mskxiao/GithubDirectDownload/releases/download/v1.1.0/GithubDirectDownload-v1.1.0.apk)** · [查看发布说明](https://github.com/mskxiao/GithubDirectDownload/releases/tag/v1.1.0)

v1.1.0 提供的是已签名的 Debug 安装包，无需自行编译。需要 Android 8.0 及以上系统和支持 Modern Xposed API 102 的 LSPosed。

1. 安装上方 APK，在 LSPosed 中启用「GitHub 直接下载」。
2. 确认模块作用域已勾选 GitHub（`com.github.android`）。
3. 强制停止 GitHub App，再重新打开。
4. 在任一公开仓库的 Release 页面点一个附件。系统接收任务后会直接下载，不再弹出浏览器选择器。下载完成后可在系统「下载」目录查看文件。

## 工作原理

下载入口按 GitHub Android 1.254.0（920）核对。模块作用域限定为 `com.github.android` 主进程，尝试 Hook `com.github.android.releases.ReleaseFragment.K(String)`。此宿主类名和混淆方法名依赖 GitHub App 版本；若目标类或方法不存在，模块记录脱敏诊断并跳过 Hook，不会猜测其他签名。

文件名按 `Content-Disposition` 的 `filename*` / `filename`、GitHub Release URL 路径、Android `URLUtil` 顺序提取。路径分隔符和控制字符会被拒绝。下载 URL 和凭据不会写入模块日志。

## 国内网络访问与下载（1.1.0）

更新模块并重启 GitHub 后自动生效，作用域仍为 `com.github.android`。仅在主进程的后台线程处理 `InetAddress.getAllByName`，只对 `GitHubDns.java` 中列出的公开服务域名使用阿里公共 DNS 的 HTTPS 解析接口。解析服务能看到域名，不需要仓库路径、账号、Token 或下载链接。结果按 TTL 缓存至多 5 分钟，解析失败则使用系统 DNS。请求保留 GitHub 原域名和 HTTPS 证书校验。

Release 附件仍先交给系统下载管理器。系统下载不使用应用进程的 DNS。Android 10 及以上，在 GitHub 进程存活且监听有效（最多 1 小时）时，若系统任务最终因 HTTP 数据错误、无法续传或 408/502/503/504 失败，模块会尝试在应用进程从原站重新下载一次，完整写入后才发布到系统下载目录。重试从头传输，可能额外消耗流量；系统已成功、用户取消或无权限的任务不重试。Android 8–9 保留原系统下载方式。

该方案用于改善域名解析异常，不是代理。到原站的网络不可达、外部浏览器登录、授权或签名已过期等问题不能靠更换解析解决。

## 排查问题（可选）

如果点击附件仍跳转到浏览器，先检查作用域并重启 GitHub，再查看 LSPosed 模块日志中的 `GithubDirectDL` 事件：

- `hook_registered` 表示已找到并挂接下载入口，`dns_registered` 表示已挂接域名解析。两者独立注册。
- `download_started` 表示系统已接收下载任务，不代表文件已下载完成。

只有触发原站重试时才会出现 `release_retry_saved`（已保存）或 `release_retry_failed`（重试失败）。如已配置 ADB，可用以下命令查看重试日志：

```bash
adb logcat -s GithubDirectDL
```

## 从源码构建（仅开发者）

仓库未附 Gradle Wrapper。v1.1.0 使用 Gradle 9.6.0、JDK 21、Android SDK Platform 37 和 Build Tools 37.0.0 构建。项目使用 Android Gradle Plugin 9.5.3，Java 源码和目标字节码级别均为 17。

安装上述工具并配置好 Android SDK 路径后，在仓库根目录执行：

```bash
gradle :app:assembleDebug
```

本地构建产物：`app/build/outputs/apk/debug/app-debug.apk`。
