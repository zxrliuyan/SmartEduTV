package com.smartedu.smartedutv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

/**
 * Receives PackageInstaller session results and the package-replaced broadcast.
 * The receiver is intentionally defensive: an install failure only produces a message,
 * while the current app version keeps working.
 */
public class UpdateInstallReceiver extends BroadcastReceiver {
    static final String ACTION_INSTALL_RESULT =
            "com.smartedu.smartedutv.action.INSTALL_RESULT";
    private static final String TAG = "SmartEduTV/Update";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        try {
            String action = intent.getAction();
            if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                launchApp(context);
            } else if (ACTION_INSTALL_RESULT.equals(action)) {
                handleInstallResult(context, intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "update receiver failed", t);
        }
    }

    private static void handleInstallResult(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) {
                Log.w(TAG, "installer returned no confirmation intent");
                return;
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(confirm);
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            launchApp(context);
            return;
        }
        Log.w(TAG, "install status=" + status + " message="
                + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        Toast.makeText(context.getApplicationContext(),
                "更新安装未完成，继续使用当前版本", Toast.LENGTH_LONG).show();
    }

    private static void launchApp(Context context) {
        try {
            if (!UpdateManager.claimAutoLaunch(context)) return;
            Intent launch = context.getPackageManager()
                    .getLaunchIntentForPackage(context.getPackageName());
            if (launch == null) return;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            context.startActivity(launch);
        } catch (Throwable t) {
            Log.w(TAG, "auto launch after update failed", t);
        }
    }
}
