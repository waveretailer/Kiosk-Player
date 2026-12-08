package com.wavemedia.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Runs at each scheduled display change, wakes the screen when it's due on, then sets the next alarm. */
public class PowerAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            boolean on = PowerSchedule.shouldBeOn(PowerSchedule.load(context), System.currentTimeMillis());
            if (on) PowerSchedule.wakeScreen(context);
            MainActivity running = MainActivity.running();
            if (running != null) {
                running.onPowerAlarm();
            } else if (on) {
                Intent launch = new Intent(context, MainActivity.class);
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
            }
        } catch (Throwable ignored) {
            // Fail-safe: never crash the player over the schedule
        } finally {
            PowerSchedule.armNext(context);
        }
    }
}
