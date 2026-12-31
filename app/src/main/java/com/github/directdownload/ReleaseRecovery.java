package com.github.directdownload;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** DownloadManager resolves DNS outside the app. Retry a terminal network error in the app once. */
@RequiresApi(29)
final class ReleaseRecovery extends BroadcastReceiver {
    private static final String TAG = "GithubDirectDL";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "GithubDirectDL-recovery"));

    private final Context app;
    private final DownloadManager manager;
    private final long id;
    private final URI source;
    private final String fileName;
    // Registration, status checks and cleanup are serialized on WORKER, never the UI thread.
    private boolean registered;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expire = () -> WORKER.execute(this::close);

    private ReleaseRecovery(Context app, DownloadManager manager, long id, URI source, String name) {
        this.app = app;
        this.manager = manager;
        this.id = id;
        this.source = source;
        this.fileName = name;
    }

    static void watch(Context app, DownloadManager manager, long id, String url, String name) {
        URI source = URI.create(url);
        if (app == null || !allowed(source)) return;
        ReleaseRecovery recovery = new ReleaseRecovery(app, manager, id, source, name);
        WORKER.execute(recovery::register);
    }

    private void register() {
        try {
            IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
            if (Build.VERSION.SDK_INT >= 33) {
                // DownloadProvider runs under a different UID. Never trust a status from the intent.
                app.registerReceiver(this, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(this, filter);
            }
            registered = true;
            main.postDelayed(expire, TimeUnit.HOURS.toMillis(1));
            checkStatus(); // Covers a completion between enqueue and registerReceiver.
        } catch (RuntimeException e) {
            close();
            Log.w(TAG, "event=retry_setup_failed error=" + e.getClass().getSimpleName());
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())
                && intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) == id) {
            WORKER.execute(this::checkStatus);
        }
    }

    private void close() {
        if (!registered) return;
        registered = false;
        main.removeCallbacks(expire);
        try {
            app.unregisterReceiver(this);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered by the host.
        }
    }

    private void checkStatus() {
        if (!registered) return;
        boolean retry = false;
        try (Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(id))) {
            if (cursor != null && cursor.moveToFirst()) {
                int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                if (status != DownloadManager.STATUS_SUCCESSFUL && status != DownloadManager.STATUS_FAILED) return;
                int reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                retry = shouldRetry(status, reason);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "event=retry_status_failed error=" + e.getClass().getSimpleName());
            close();
            return;
        }
        close(); // A duplicate completion cannot start another transfer.
        if (!retry) return;
        try {
            save(app.getContentResolver());
            Log.i(TAG, "event=release_retry_saved");
            main.post(() -> Toast.makeText(app, "GitHub 已重试成功，文件已保存到下载目录", Toast.LENGTH_LONG).show());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "event=release_retry_failed error=" + e.getClass().getSimpleName());
        }
    }

    static boolean shouldRetry(int status, int reason) {
        return status == DownloadManager.STATUS_FAILED && (reason == DownloadManager.ERROR_HTTP_DATA_ERROR
                || reason == DownloadManager.ERROR_CANNOT_RESUME || reason == 408
                || reason == 502 || reason == 503 || reason == 504);
    }

    static boolean allowed(URI uri) {
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                || !host.equalsIgnoreCase(uri.getRawAuthority())) return false;
        return switch (host.toLowerCase(Locale.ROOT)) {
            case "release-assets.githubusercontent.com", "objects.githubusercontent.com" -> true;
            case "github.com" -> uri.getRawPath().matches(
                    "/[^/]+/[^/]+/releases/(download/[^/]+|latest/download)/[^/]+");
            default -> false;
        };
    }

    private void save(ContentResolver resolver) throws IOException {
        URI current = source;
        for (int hop = 0; hop <= 5 && allowed(current); hop++) {
            HttpsURLConnection conn = (HttpsURLConnection) current.toURL().openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Accept-Encoding", "identity");
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String next = conn.getHeaderField("Location");
                    if (next == null) throw new IOException("Missing redirect");
                    current = current.resolve(next);
                    continue;
                }
                if (status != 200) throw new IOException("Asset unavailable");
                String type = conn.getContentType();
                if (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/html")) {
                    throw new IOException("Unexpected HTML page");
                }
                try (InputStream in = conn.getInputStream()) {
                    publish(resolver, in, conn.getContentLengthLong());
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Unsupported redirect");
    }

    private void publish(ContentResolver resolver, InputStream in, long length) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (target == null) throw new IOException("No destination");
        boolean done = false;
        try {
            try (OutputStream out = resolver.openOutputStream(target)) {
                if (out == null) throw new IOException("No output stream");
                byte[] buffer = new byte[64 * 1024];
                long size = 0;
                for (int n; (n = in.read(buffer)) != -1; ) {
                    out.write(buffer, 0, n);
                    size += n;
                }
                if (length >= 0 && size != length) throw new IOException("Incomplete asset");
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(target, values, null, null) != 1) throw new IOException("Publish failed");
            done = true;
        } finally {
            if (!done) resolver.delete(target, null, null);
        }
    }
}
