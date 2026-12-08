package com.wavemedia.player;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * The weekly display schedule, saved on the device so it keeps working even when
 * the web page isn't running. Same shape as Wave Retail's powerSchedule:
 * { enabled, timeZone, days: [7 x { mode: "hours"|"allDay"|"off", onTime, offTime }] }, Monday first.
 */
final class PowerSchedule {

    static final String PREFS = "player";
    static final String PREF_SCHEDULE = "power_schedule";
    private static final int ALARM_REQUEST = 7001;

    final boolean enabled;
    final TimeZone timeZone;
    private final String[] modes = new String[7];
    private final int[] onMinute = new int[7];
    private final int[] offMinute = new int[7];

    private PowerSchedule(boolean enabled, TimeZone timeZone) {
        this.enabled = enabled;
        this.timeZone = timeZone;
    }

    /** Throws with a readable message if the schedule is not valid. */
    static PowerSchedule parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        String zoneId = o.getString("timeZone");
        TimeZone tz = TimeZone.getTimeZone(zoneId);
        // Unknown ids silently become GMT; reject them instead
        if (!tz.getID().equals(zoneId)) throw new JSONException("Unknown time zone " + zoneId);
        PowerSchedule s = new PowerSchedule(o.getBoolean("enabled"), tz);
        JSONArray days = o.getJSONArray("days");
        if (days.length() != 7) throw new JSONException("Schedule needs 7 days");
        for (int i = 0; i < 7; i++) {
            JSONObject d = days.getJSONObject(i);
            String mode = d.getString("mode");
            if (!mode.equals("hours") && !mode.equals("allDay") && !mode.equals("off")) {
                throw new JSONException("Unknown day mode " + mode);
            }
            s.modes[i] = mode;
            s.onMinute[i] = minutes(d.optString("onTime", "00:00"));
            s.offMinute[i] = minutes(d.optString("offTime", "00:00"));
            if (mode.equals("hours") && s.offMinute[i] <= s.onMinute[i]) {
                throw new JSONException("Off time must be after on time");
            }
        }
        return s;
    }

    private static int minutes(String hhmm) throws JSONException {
        try {
            String[] p = hhmm.split(":");
            if (p.length != 2) throw new NumberFormatException();
            int h = Integer.parseInt(p[0]);
            int m = Integer.parseInt(p[1]);
            int total = h * 60 + m;
            if (h < 0 || m < 0 || m > 59 || total > 24 * 60) throw new NumberFormatException();
            return total;
        } catch (RuntimeException e) {
            throw new JSONException("Bad time " + hhmm);
        }
    }

    /** Null when nothing is saved or the saved copy can't be read (fail-safe: screen stays on). */
    static PowerSchedule load(SharedPreferences prefs) {
        String json = prefs.getString(PREF_SCHEDULE, null);
        if (json == null) return null;
        try {
            return parse(json);
        } catch (Exception e) {
            return null;
        }
    }

    static PowerSchedule load(Context c) {
        return load(c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    /** Whether the display should be on at this moment. A missing or disabled schedule means on. */
    static boolean shouldBeOn(PowerSchedule s, long time) {
        return s == null || !s.enabled || s.isOnAt(time);
    }

    boolean isOnAt(long time) {
        Calendar c = Calendar.getInstance(timeZone);
        c.setTimeInMillis(time);
        int day = mondayFirst(c);
        int minute = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        switch (modes[day]) {
            case "allDay": return true;
            case "off": return false;
            default: return minute >= onMinute[day] && minute < offMinute[day];
        }
    }

    /** Next moment the on/off state may change (midnight or an on/off time), or -1 if disabled. */
    long nextChangeAfter(long time) {
        if (!enabled) return -1;
        for (int d = 0; d <= 7; d++) {
            Calendar day = Calendar.getInstance(timeZone);
            day.setTimeInMillis(time);
            day.add(Calendar.DAY_OF_YEAR, d);
            int i = mondayFirst(day);
            int[] points = modes[i].equals("hours")
                    ? new int[]{0, onMinute[i], offMinute[i]}
                    : new int[]{0};
            long best = -1;
            for (int m : points) {
                Calendar c = (Calendar) day.clone();
                c.set(Calendar.HOUR_OF_DAY, 0);
                c.set(Calendar.MINUTE, 0);
                c.set(Calendar.SECOND, 0);
                c.set(Calendar.MILLISECOND, 0);
                c.add(Calendar.MINUTE, m);
                long t = c.getTimeInMillis();
                if (t > time && (best < 0 || t < best)) best = t;
            }
            if (best > 0) return best;
        }
        return -1;
    }

    private static int mondayFirst(Calendar c) {
        // Calendar.SUNDAY is 1 and MONDAY is 2, so Monday becomes 0 and Sunday 6
        return (c.get(Calendar.DAY_OF_WEEK) + 5) % 7;
    }

    // ------------------------------------------------------------------ alarms

    /** Sets (or clears) the alarm for the next scheduled change. Never throws. */
    static void armNext(Context context) {
        try {
            Context app = context.getApplicationContext();
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = alarmIntent(app);
            am.cancel(pi);
            PowerSchedule s = load(app);
            if (s == null) return;
            long next = s.nextChangeAfter(System.currentTimeMillis());
            if (next < 0) return;
            long at = next + 1_000; // just after the boundary, so the new state is already due
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable ignored) { }
    }

    static boolean canExactAlarm(Context context) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    private static PendingIntent alarmIntent(Context app) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(app, ALARM_REQUEST, new Intent(app, PowerAlarmReceiver.class), flags);
    }

    /** Turns the physical screen back on for a moment; the activity then keeps it on. Never throws. */
    @SuppressWarnings("deprecation")
    static void wakeScreen(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "WaveRetailer:wake");
            wl.acquire(10_000);
        } catch (Throwable ignored) { }
    }
}
