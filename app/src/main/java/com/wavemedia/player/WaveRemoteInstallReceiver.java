package com.wavemedia.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** Receives Android's answer to a Wave Remote install and shows it in the player. */
public class WaveRemoteInstallReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Android wants the person at the screen to confirm: show its Install prompt
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                    return;
                } catch (Exception e) {
                    detail = "Couldn't open Android's install prompt: " + e;
                    status = PackageInstaller.STATUS_FAILURE;
                }
            }
        }

        String[] msg = WaveRemoteInstaller.describe(status, detail);
        MainActivity player = MainActivity.running();
        if (player != null) {
            player.onWaveRemoteInstallResult(msg[0], msg[1], status == PackageInstaller.STATUS_SUCCESS);
        }
    }
}
