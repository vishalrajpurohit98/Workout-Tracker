package com.workoutplan.app;

import android.os.Bundle;
import android.webkit.WebSettings;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WidgetBridgePlugin.class);
        registerPlugin(VoiceCommandsPlugin.class);
        super.onCreate(savedInstanceState);
        // Follow the phone's font size, but cap the enlargement at 115% so
        // buttons and grids keep their layout on "Large"/"Huge" font settings.
        try {
            float scale = getResources().getConfiguration().fontScale;
            WebSettings ws = getBridge().getWebView().getSettings();
            ws.setTextZoom(Math.round(Math.min(scale, 1.15f) * 100));
        } catch (Exception ignored) { }
    }

    @Override
    public void onPause() {
        super.onPause();
        // Refresh the home screen widget whenever the user leaves the app.
        WorkoutWidget.refreshAll(this);
    }
}
