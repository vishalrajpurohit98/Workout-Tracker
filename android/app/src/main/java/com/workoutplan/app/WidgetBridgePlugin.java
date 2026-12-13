package com.workoutplan.app;

import android.content.Intent;
import android.net.Uri;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Lets the web app ask Android to redraw the home screen widget, and open exercise videos in the YouTube app. */
@CapacitorPlugin(name = "WidgetBridge")
public class WidgetBridgePlugin extends Plugin {
    @PluginMethod
    public void refresh(PluginCall call) {
        WorkoutWidget.refreshAll(getContext());
        call.resolve();
    }

    /** Opens a YouTube link in the YouTube app (or the browser). Only YouTube links are accepted. */
    @PluginMethod
    public void openUrl(PluginCall call) {
        String u = call.getString("url");
        if (u == null || !(u.startsWith("https://www.youtube.com/") || u.startsWith("https://youtube.com/") || u.startsWith("https://m.youtube.com/"))) {
            call.reject("Only YouTube links can be opened");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Couldn't open the link", e);
        }
    }
}
