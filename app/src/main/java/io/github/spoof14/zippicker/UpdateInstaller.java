package io.github.spoof14.zippicker;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Installs a new version over this one. Android asks the user first, and refuses an APK that isn't
 * signed with the same key.
 */
public class UpdateInstaller extends BroadcastReceiver {
    static class Starter implements Api.Installer {
        private final Context context;

        Starter(Context context) {
            this.context = context.getApplicationContext();
        }

        @Override
        public String assetName() {
            return "zip-picker.apk";
        }

        @Override
        public void install(byte[] apk) throws IOException {
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(context.getPackageName());
            int id = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(id)) {
                try (OutputStream out = session.openWrite("zip-picker.apk", 0, apk.length)) {
                    out.write(apk);
                    session.fsync(out);
                }
                // Mutable, because Android adds the result to it.
                int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                session.commit(PendingIntent.getBroadcast(context, id,
                        new Intent(context, UpdateInstaller.class), flags).getIntentSender());
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation") // The replacement needs Android 13.
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } else if (status != PackageInstaller.STATUS_SUCCESS
                && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            Toast.makeText(context, "The update couldn't be installed: "
                    + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                    Toast.LENGTH_LONG).show();
        }
    }
}
