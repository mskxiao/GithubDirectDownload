# GitHub 直接下载（LSPosed Modern API 102）

在 GitHub Android App 的 Release 资产下载操作中，尝试由系统 `DownloadManager` 直接保存到系统“下载”目录。只有下载任务被成功接受时才拦截原应用行为；无法创建任务时让原应用继续处理。

## 工作原理

模块作用域限定为 `com.github.android` 主进程，尝试 Hook `com.github.android.releases.ReleaseFragment.K(String)`。此宿主类名和混淆方法名依赖 GitHub App 版本；若目标类或方法不存在，模块记录脱敏诊断并跳过 Hook，不会猜测其他签名。

文件名按 `Content-Disposition` 的 `filename*` / `filename`、GitHub Release URL 路径、Android `URLUtil` 顺序提取。路径分隔符和控制字符会被拒绝。下载 URL 和凭据不会写入模块日志。

## 国内网络访问与下载（1.1.0）

更新模块并重启 GitHub 后自动生效，作用域仍为 `com.github.android`。仅在主进程的后台线程处理 `InetAddress.getAllByName`，只对 `GitHubDns.java` 中列出的公开服务域名使用阿里公共 DNS 的 HTTPS 解析接口。解析服务能看到域名，不需要仓库路径、账号、Token 或下载链接。结果按 TTL 缓存至多 5 分钟，解析失败则使用系统 DNS。请求保留 GitHub 原域名和 HTTPS 证书校验。

Release 附件仍先交给系统下载管理器。系统下载不使用应用进程的 DNS。Android 10 及以上，在 GitHub 进程存活且监听有效（最多 1 小时）时，若系统任务最终因 HTTP 数据错误、无法续传或 408/502/503/504 失败，模块会尝试在应用进程从原站重新下载一次，完整写入后才发布到系统下载目录。重试从头传输，可能额外消耗流量；系统已成功、用户取消或无权限的任务不重试。Android 8–9 保留原系统下载方式。

该方案用于改善域名解析异常，不是代理。到原站的网络不可达、外部浏览器登录、授权或签名已过期等问题不能靠更换解析解决。

## 构建

项目未附 Gradle Wrapper。构建环境需安装 Gradle 9.6、JDK 17 或更新版本，以及 Android SDK Platform 37（libxposed API 102 AAR 要求 compileSdk 37）。执行：

```bash
gradle :app:assembleDebug
```

APK 资源检查：

```bash
python3 /operitapp/data/extensions/device/skills/lsposed-dev/scripts/check.py app
```

Debug APK 通常输出到 `app/build/outputs/apk/debug/app-debug.apk`。下载入口基于 GitHub Android 1.254.0（920）核对。

## 启用

1. 安装构建出的 APK，并在 LSPosed 中启用模块。
2. 确认作用域包含 `com.github.android`。
3. 强制停止并重新启动 GitHub App。
4. 检查 `GithubDirectDL` 日志中的 `dns_registered`、`hook_registered` 和 `download_started` 事件；重试结果为 `release_retry_saved` 或 `release_retry_failed`。

```bash
adb logcat -s GithubDirectDL
```
