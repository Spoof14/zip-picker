package io.github.spoof14.zippicker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/** Keeps the app awake and shows progress while files download in the background. */
public class DownloadService extends Service {
    private static final String CHANNEL = "downloads";
    private static final int PROGRESS = 1, FINISHED = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private NotificationManager notifications;
    private ConnectivityManager connectivity;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    @SuppressWarnings({"deprecation", "WakelockTimeout"}) // Released in onDestroy.
    public void onCreate() {
        connectivity = getSystemService(ConnectivityManager.class);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW));
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipPicker:download");
        wakeLock.acquire();
        wifiLock = getApplicationContext().getSystemService(WifiManager.class)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ZipPicker:download");
        wifiLock.acquire();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(PROGRESS, progress());
        notifications.cancel(FINISHED);
        handler.removeCallbacksAndMessages(null);
        tick(startId);
        return START_NOT_STICKY;
    }

    private void tick(int startId) {
        Picker.Job j = MainActivity.PICKER.job();
        if (j != null && j.running) {
            // Also true without any network, so losing Wi-Fi pauses instead of failing.
            j.paused = j.wifiOnly && connectivity.isActiveNetworkMetered();
            notifications.notify(PROGRESS, progress());
            handler.postDelayed(() -> tick(startId), 1000);
            return;
        }
        if (j != null && !j.looking && (!j.stop || !j.errors.isEmpty())) {
            String what = j.checking ? "Check" : "Download";
            boolean good = j.errors.isEmpty() && j.missing.isEmpty();
            String text = j.done.get() + " of " + j.files + (j.checking ? " files are fine" : " files saved");
            notifications.notify(FINISHED, base(
                    what + (good ? " finished" : " finished with problems"), text).setAutoCancel(true).build());
        }
        stopSelf(startId);
    }

    private Notification progress() {
        Picker.Job j = MainActivity.PICKER.job();
        int percent = j == null || j.total == 0 ? 0 : (int) (j.bytes.get() * 100 / j.total);
        String text = j == null || j.looking ? "" : j.done.get() + " of " + j.files + " files, " + percent + "%";
        String title = j != null && j.checking ? "Checking files"
                : j != null && j.looking ? "Looking inside a RAR"
                : j != null && j.paused ? "Waiting for Wi-Fi" : "Downloading";
        return base(title, text).setOngoing(true).setOnlyAlertOnce(true)
                .setProgress(100, percent, false).build();
    }

    private Notification.Builder base(String title, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download)
                .setContentTitle(title).setContentText(text).setContentIntent(open);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        wifiLock.release();
        wakeLock.release();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
