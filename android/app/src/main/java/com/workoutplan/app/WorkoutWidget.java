package com.workoutplan.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Home screen widget: today's session, its progress and the workout streak.
 * The app writes a small JSON payload (key "widget") to Capacitor Preferences
 * (SharedPreferences "CapacitorStorage") with entries for the next days, so the
 * widget stays correct for a week even if the app is not opened.
 */
public class WorkoutWidget extends AppWidgetProvider {

    static void refreshAll(Context ctx) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, WorkoutWidget.class));
        for (int id : ids) update(ctx, mgr, id);
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) update(ctx, mgr, id);
    }

    static void update(Context ctx, AppWidgetManager mgr, int id) {
        String title = "Open the app";
        String sub = "Set up your workout plan";
        String prog = "";
        int streak = 0;
        try {
            SharedPreferences sp = ctx.getSharedPreferences("CapacitorStorage", Context.MODE_PRIVATE);
            String raw = sp.getString("widget", null);
            if (raw != null) {
                JSONObject o = new JSONObject(raw);
                streak = o.optInt("streak", 0);
                JSONObject days = o.optJSONObject("days");
                String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
                JSONObject d = days != null ? days.optJSONObject(today) : null;
                if (d == null && days != null) d = days.optJSONObject("_pre");
                if (d != null) {
                    title = d.optString("t", title);
                    sub = d.optString("s", "");
                    prog = d.optString("p", "");
                } else {
                    title = "Open the app";
                    sub = "Tap to see today's plan";
                }
            }
        } catch (Exception ignored) { }

        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_today);
        v.setTextViewText(R.id.w_title, title);
        v.setTextViewText(R.id.w_sub, sub);
        v.setTextViewText(R.id.w_prog, prog);
        v.setTextViewText(R.id.w_streak, String.valueOf(streak));

        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.w_root, pi);
        mgr.updateAppWidget(id, v);
    }
}
