package com.github.directdownload;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Looper;
import android.util.Log;
import android.webkit.URLUtil;

import androidx.annotation.NonNull;

import java.io.UnsupportedEncodingException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * GitHub 直接下载模块。将 release 资产交给系统 DownloadManager 下载，
 * 在无法安全启动下载时保留 GitHub App 的原始处理行为。
 */
public final class ModuleEntry extends XposedModule {

    private static final String TAG = "GithubDirectDL";
    private static final String TARGET_PACKAGE = "com.github.android";
    private static final String TARGET_PROCESS = "com.github.android";
    private static final String RELEASE_FRAGMENT = "com.github.android.releases.ReleaseFragment";

    private volatile String loadedProcess;
    private volatile ClassLoader installedClassLoader;
    private boolean dnsInstalled;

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
        installDns();
        installHook(param.getClassLoader());
    }

    // GitHub 1.254.0: OkHttp's route planner eb1.p.b() invokes getAllByName(String).
    // This hook is process-wide, so install it only once and only in the main GitHub process.
    private synchronized void installDns() {
        if (dnsInstalled) return;
        try {
            Method lookup = InetAddress.class.getDeclaredMethod("getAllByName", String.class);
            GitHubDns dns = new GitHubDns();
            hook(lookup).setId("github_dns").setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (chain.getArg(0) instanceof String host
                                && Looper.myLooper() != Looper.getMainLooper()) {
                            InetAddress[] answer = dns.lookup(host);
                            if (answer != null) return answer;
                        }
                        return chain.proceed();
                    });
            dnsInstalled = true;
            log(Log.INFO, TAG, "event=dns_registered");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "event=dns_install_failed error=" + t.getClass().getSimpleName());
        }
    }

    private synchronized void installHook(ClassLoader classLoader) {
        if (installedClassLoader == classLoader) {
            return;
        }
        try {
            Class<?> releaseFragment = classLoader.loadClass(RELEASE_FRAGMENT);
            Method downloadMethod = releaseFragment.getDeclaredMethod("K", String.class);
            if (Modifier.isStatic(downloadMethod.getModifiers())
                    || downloadMethod.getReturnType() != Void.TYPE) {
                log(Log.WARN, TAG, "event=method_signature_unsupported method=ReleaseFragment.K(String)");
                return;
            }
            Method contextGetter = findContextGetter(releaseFragment);
            if (contextGetter == null) {
                log(Log.WARN, TAG, "event=context_method_not_found");
                return;
            }
            hook(downloadMethod)
                    .setId("release_download_hook")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object argument = chain.getArg(0);
                        if (!(argument instanceof String)) {
                            return chain.proceed();
                        }
                        String url = (String) argument;
                        Context context = getContextFromFragment(chain.getThisObject(), contextGetter);
                        if (context == null || !startDirectDownload(context, url)) {
                            return chain.proceed();
                        }
                        log(Log.INFO, TAG, "event=download_intercepted");
                        return null;
                    });
            installedClassLoader = classLoader;
            log(Log.INFO, TAG, "event=hook_registered method=ReleaseFragment.K(String)"
                    + " context=" + contextGetter.getName());
        } catch (ClassNotFoundException e) {
            log(Log.WARN, TAG, "event=class_not_found class=" + RELEASE_FRAGMENT, e);
        } catch (NoSuchMethodException e) {
            log(Log.WARN, TAG, "event=method_not_found method=ReleaseFragment.K(String)", e);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "event=install_failed error="
                    + t.getClass().getSimpleName());
        }
    }

    private static Method findContextGetter(Class<?> fragmentClass) {
        // GitHub 1.254.0 (920): 继承的 a0.L1() 调用 i4() → y3()。注册时只解析一次。
        for (String name : new String[]{"L1", "getContext", "getActivity"}) {
            try {
                Method method = fragmentClass.getMethod(name);
                if (!Modifier.isStatic(method.getModifiers())
                        && Context.class.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // 当前版本没有这个名称。
            }
        }
        return null;
    }

    private Context getContextFromFragment(Object fragment, Method getter) {
        try {
            Context context = fragment == null ? null : (Context) getter.invoke(fragment);
            if (context == null) {
                log(Log.WARN, TAG, "event=context_unavailable");
            }
            return context;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log(Log.WARN, TAG, "event=context_lookup_failed method=" + getter.getName()
                    + " error=" + e.getClass().getSimpleName());
            return null;
        }
    }

    private boolean startDirectDownload(Context context, String url) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (!uri.isHierarchical() || scheme == null
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                || uri.getHost() == null) {
            log(Log.WARN, TAG, "event=download_rejected reason=invalid_url");
            return false;
        }

        String fileName = extractFileName(url);
        try {
            DownloadManager manager = (DownloadManager)
                    context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) {
                log(Log.WARN, TAG, "event=download_unavailable reason=service_missing");
                return false;
            }
            DownloadManager.Request request = new DownloadManager.Request(uri);
            request.setTitle(fileName);
            request.setDescription("GitHub 直接下载");
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setMimeType("application/octet-stream");
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(true);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            long id = manager.enqueue(request);
            if (id <= 0) return false;
            // Already enqueued: failure to attach recovery must never also open the browser.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    ReleaseRecovery.watch(context.getApplicationContext(), manager, id, url, fileName);
                } catch (RuntimeException | LinkageError e) {
                    log(Log.WARN, TAG, "event=retry_setup_failed error=" + e.getClass().getSimpleName());
                }
            }
            log(Log.INFO, TAG, "event=download_started id=" + id);
            return true;
        } catch (RuntimeException e) {
            log(Log.ERROR, TAG, "event=download_failed error="
                    + e.getClass().getSimpleName());
            return false;
        }
    }

    private String extractFileName(String url) {
        Uri uri = Uri.parse(url);
        String disposition = uri.getQueryParameter("response-content-disposition");
        String fromDisposition = DownloadFileName.fromContentDisposition(disposition);
        if (fromDisposition == null) {
            disposition = uri.getQueryParameter("content-disposition");
            fromDisposition = DownloadFileName.fromContentDisposition(disposition);
        }
        if (fromDisposition != null) {
            return fromDisposition;
        }

        String name = githubReleaseFileName(uri);
        if (name != null) {
            return name;
        }

        String guessed = DownloadFileName.safeName(URLUtil.guessFileName(url, null, null));
        if (guessed != null) {
            return guessed;
        }

        String lastSegment = uri.getLastPathSegment();
        String safe = DownloadFileName.safeName(lastSegment);
        if (safe != null) {
            return safe;
        }
        return "github_download_" + System.currentTimeMillis();
    }

    private String githubReleaseFileName(Uri uri) {
        String host = uri.getHost();
        String path = uri.getEncodedPath();
        if (host == null || path == null || !"github.com".equalsIgnoreCase(host)) {
            return null;
        }
        String[] segments = path.split("/");
        if (segments.length < 7
                || !"releases".equals(segments[segments.length - 4])
                || !"download".equals(segments[segments.length - 3])) {
            return null;
        }
        try {
            String decoded = URLDecoder.decode(segments[segments.length - 1],
                    StandardCharsets.UTF_8.name());
            return DownloadFileName.safeName(decoded);
        } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
            return null;
        }
    }
}
