package com.github.directdownload;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.util.Log;
import android.webkit.URLUtil;

import androidx.annotation.NonNull;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * GitHub 直接下载模块
 *
 * 拦截 GitHub App 中 release 资产下载时跳转浏览器的行为，
 * 改为使用 DownloadManager 直接下载到 /storage/emulated/0/Download/ 目录。
 */
public final class ModuleEntry extends XposedModule {

    private static final String TAG = "GithubDirectDL";
    private static final String TARGET_PACKAGE = "com.github.android";
    private static final String TARGET_PROCESS = "com.github.android";

    private volatile String loadedProcess;
    private volatile boolean installed;

    @Override
    public void onModuleLoaded(@NonNull XposedModuleInterface.ModuleLoadedParam param) {
        loadedProcess = param.getProcessName();
        log(Log.INFO, TAG, "event=module_loaded process=" + loadedProcess
                + " api=" + getApiVersion()
                + " framework=" + getFrameworkName()
                + " version=" + getFrameworkVersion());
    }

    @Override
    public void onPackageReady(@NonNull XposedModuleInterface.PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !TARGET_PROCESS.equals(loadedProcess)) {
            return;
        }
        installHooks(param.getClassLoader());
    }

    private synchronized void installHooks(ClassLoader classLoader) {
        if (installed) {
            log(Log.INFO, TAG, "event=install_skipped reason=already_installed");
            return;
        }
        try {
            // Hook ReleaseFragment.K(String) 方法
            // 该方法接收 release 资产下载 URL，然后使用 ACTION_VIEW 打开浏览器
            Class<?> releaseFragment = classLoader.loadClass(
                    "com.github.android.releases.ReleaseFragment");
            Method downloadMethod = releaseFragment.getDeclaredMethod("K", String.class);
            downloadMethod.setAccessible(true);

            hook(downloadMethod)
                    .setId("release_download_hook")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        Object arg0 = chain.getArg(0);
                        if (!(arg0 instanceof String)) {
                            return chain.proceed();
                        }
                        String url = (String) arg0;
                        if (url == null || url.isEmpty()) {
                            return chain.proceed();
                        }

                        // 拦截下载，使用 DownloadManager 直接下载
                        Object thisObj = chain.getThisObject();
                        try {
                            Context context = getContextFromFragment(thisObj);
                            if (context != null) {
                                startDirectDownload(context, url);
                                log(Log.INFO, TAG, "event=download_intercepted url=" + url);
                                return null; // 阻断原始方法，不跳转浏览器
                            }
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "event=context_lookup_failed", t);
                        }

                        // 无法获取 Context，回退到原始行为
                        return chain.proceed();
                    });

            installed = true;
            log(Log.INFO, TAG, "event=hook_registered method=ReleaseFragment.K(String)");
        } catch (ClassNotFoundException e) {
            log(Log.WARN, TAG, "event=class_not_found", e);
        } catch (NoSuchMethodException e) {
            log(Log.WARN, TAG, "event=method_not_found", e);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "event=install_failed", t);
        }
    }

    /**
     * 从 Fragment 对象中获取 Context
     * ReleaseFragment 继承自 androidx.fragment.app.Fragment (混淆为 a0)
     * getContext() 被混淆为 L1()
     */
    private Context getContextFromFragment(Object fragment) throws Exception {
        if (fragment == null) return null;
        // 尝试通过反射获取 getContext() 方法
        // androidx.fragment.app.Fragment 中 getContext() 被混淆为 L1()
        Class<?> clazz = fragment.getClass();
        // 向上查找 Fragment 基类
        while (clazz != null && clazz != Object.class) {
            // 查找 getContext() 方法（可能被混淆为 L1()）
            try {
                Method m = clazz.getDeclaredMethod("L1");
                m.setAccessible(true);
                Object ctx = m.invoke(fragment);
                if (ctx instanceof Context) {
                    return (Context) ctx;
                }
            } catch (NoSuchMethodException ignored) {
                // continue
            }
            // 查找 getActivity() 方法（可能被混淆）
            try {
                Method m = clazz.getDeclaredMethod("getActivity");
                m.setAccessible(true);
                Object activity = m.invoke(fragment);
                if (activity instanceof Context) {
                    return (Context) activity;
                }
            } catch (NoSuchMethodException ignored) {
                // continue
            }
            // 查找 getContext() 方法（原始名）
            try {
                Method m = clazz.getDeclaredMethod("getContext");
                m.setAccessible(true);
                Object ctx = m.invoke(fragment);
                if (ctx instanceof Context) {
                    return (Context) ctx;
                }
            } catch (NoSuchMethodException ignored) {
                // continue
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    /**
     * 使用 DownloadManager 直接下载文件到 /storage/emulated/0/Download/ 目录
     */
    private void startDirectDownload(Context context, String url) {
        try {
            // 从 URL 中提取文件名
            String fileName = extractFileName(url);

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle(fileName);
            request.setDescription("GitHub 直接下载");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setMimeType("application/octet-stream");
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(true);

            // 下载到标准 Download 目录
            // setDestinationInExternalPublicDir 的第一个参数必须是标准目录名（Environment.DIRECTORY_DOWNLOADS），
            // 不能是自定义相对路径，否则会抛出 IllegalStateException
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);

            DownloadManager dm = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                long downloadId = dm.enqueue(request);
                log(Log.INFO, TAG, "event=download_started id=" + downloadId
                        + " url=" + url
                        + " fileName=" + fileName
                        + " dest=" + Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_DOWNLOADS) + "/" + fileName);
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "event=download_failed", t);
        }
    }

    /**
     * 从下载 URL 中提取文件名
     * 优先从 query 参数 response-content-disposition 提取，然后识别 GitHub release URL，再使用 URLUtil.guessFileName
     */
    private String extractFileName(String url) {
        // 优先从 URL query 参数中提取文件名
        // GitHub 重定向 URL 包含 response-content-disposition=attachment; filename=xxx 参数
        try {
            Uri uri = Uri.parse(url);
            String disposition = uri.getQueryParameter("response-content-disposition");
            if (disposition != null && !disposition.isEmpty()) {
                // 解析 filename 参数
                String lower = disposition.toLowerCase();
                int idx = lower.indexOf("filename=");
                if (idx >= 0) {
                    String name = disposition.substring(idx + 9);
                    // 去除引号
                    name = name.replace("\"", "").replace("'", "");
                    // 处理 URL 编码
                    try {
                        name = java.net.URLDecoder.decode(name, "UTF-8");
                    } catch (Throwable ignored2) {
                    }
                    if (isValidFileName(name)) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 识别 GitHub release 下载 URL 格式
        // https://github.com/{owner}/{repo}/releases/download/{tag}/{filename}
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            String path = uri.getPath();
            if (host != null && path != null
                    && (host.equals("github.com") || host.endsWith(".github.com"))) {
                String[] segments = path.split("/");
                // 期望格式: /{owner}/{repo}/releases/download/{tag}/{filename}
                if (segments.length >= 6
                        && segments[segments.length - 4].equals("releases")
                        && segments[segments.length - 3].equals("download")) {
                    String fileName = segments[segments.length - 1];
                    if (isValidFileName(fileName)) {
                        return fileName;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 使用 URLUtil.guessFileName 提取文件名
        try {
            String guessed = URLUtil.guessFileName(url, null, null);
            if (isValidFileName(guessed)) {
                return guessed;
            }
        } catch (Throwable ignored) {
        }

        // 回退：从 URL 路径中截取最后一段
        try {
            String path = Uri.parse(url).getLastPathSegment();
            if (path != null && !path.isEmpty()) {
                // 清理可能存在的查询参数
                int queryIndex = path.indexOf('?');
                if (queryIndex > 0) {
                    path = path.substring(0, queryIndex);
                }
                if (isValidFileName(path)) {
                    return path;
                }
            }
        } catch (Throwable ignored) {
        }

        // 最终回退：使用时间戳
        return "github_download_" + System.currentTimeMillis();
    }

    /**
     * 检查文件名是否有效（不是随机 UUID 等）
     */
    private boolean isValidFileName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.contains("/") || name.contains("\\")) {
            return false;
        }
        // 检查是否是随机 UUID 文件名（即使有扩展名）
        // 例如: 888683c2-9187-4665-8dc7-e59aaad33fdf.bin
        String baseName = name;
        int dotIndex = name.lastIndexOf('.');
        if (dotIndex > 0) {
            baseName = name.substring(0, dotIndex);
        }
        // UUID 格式: 8-4-4-4-12 十六进制字符
        if (baseName.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            return false;
        }
        // 检查是否包含文件扩展名（如 .apk, .zip, .tar.gz 等）
        if (name.contains(".")) {
            return true;
        }
        return true;
    }
}