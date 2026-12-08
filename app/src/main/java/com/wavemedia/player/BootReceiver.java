package com.wavemedia.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Opens the player after the device boots or after the app is updated. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            // A reboot or update clears alarms: set the next scheduled power change again
            PowerSchedule.armNext(context);
            Intent launch = new Intent(context, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(launch);
            } catch (Exception ignored) {
                // Android 10+ blocks this unless the player is the home app
                // or has "display over other apps" permission.
            }
        }
    }
}
