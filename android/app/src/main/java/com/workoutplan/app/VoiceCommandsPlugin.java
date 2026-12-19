package com.workoutplan.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * Hands-free commands for guided mode ("done", "skip", "back", "start", "stop").
 *
 * Android's speech recogniser stops after each phrase or a few seconds of silence, so this plugin
 * keeps restarting it for as long as guided mode is open. It keeps listening while the voice coach
 * talks too: the web app tells us with talk() so the restart beep isn't muted over the coach, and it
 * filters the coach's own words out of what was heard (each "heard" event carries the session's age,
 * so the app knows whether the session overlapped the coach). hold() still pauses listening completely.
 * restart() starts a fresh session at once, so the next command after one that was acted on isn't missed.
 *
 * Events: "heard" {session, final, age, matches[]}, "state" {listening}, "error" {code, message}.
 * "state" {listening:true} is sent only once the recogniser is ready for speech, so the app's listening dot
 * shows when a command will actually be heard.
 */
@CapacitorPlugin(
    name = "VoiceCommands",
    permissions = { @Permission(strings = { Manifest.permission.RECORD_AUDIO }, alias = VoiceCommandsPlugin.MIC) }
)
public class VoiceCommandsPlugin extends Plugin {

    static final String MIC = "mic";

    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer rec;
    private boolean wanted = false; // the web app asked us to listen
    private boolean held = false; // paused while the voice coach talks
    private boolean paused = false; // app is in the background
    private boolean running = false; // a recognition session is in progress
    private boolean muted = false; // media volume muted to hide the start beep
    private boolean talking = false; // the voice coach is speaking: never mute media volume then
    private boolean muteBeep = true;
    private String lang = "en-IN";
    private int session = 0;
    private int fails = 0;
    private long startedAt = 0;

    /** command words, given to recognisers that support biasing (Android 13+), so short commands are recognised more reliably */
    private static final ArrayList<String> BIAS = new ArrayList<>(
        Arrays.asList("done", "skip", "back", "start", "stop", "next", "done 10", "done 12", "done 15")
    );

    private final Runnable restartTask = this::listen;
    private final Runnable unmuteTask = this::unmute;
    private final Runnable talkEndTask = () -> talking = false;

    @PluginMethod
    public void available(PluginCall call) {
        JSObject r = new JSObject();
        r.put("available", SpeechRecognizer.isRecognitionAvailable(getContext()));
        call.resolve(r);
    }

    @PluginMethod
    public void checkMic(PluginCall call) {
        resolveGranted(call);
    }

    @PluginMethod
    public void requestMic(PluginCall call) {
        if (getPermissionState(MIC) == PermissionState.GRANTED) {
            resolveGranted(call);
            return;
        }
        requestPermissionForAlias(MIC, call, "micCallback");
    }

    @PermissionCallback
    private void micCallback(PluginCall call) {
        resolveGranted(call);
    }

    private void resolveGranted(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", getPermissionState(MIC) == PermissionState.GRANTED);
        call.resolve(r);
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (getPermissionState(MIC) != PermissionState.GRANTED) {
            call.reject("Microphone permission not granted", "PERMISSION");
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(getContext())) {
            call.reject("Speech recognition isn't available on this phone", "UNAVAILABLE");
            return;
        }
        String l = call.getString("language");
        if (l != null && !l.isEmpty()) lang = l;
        muteBeep = call.getBoolean("muteBeep", true);
        main.post(() -> {
            wanted = true; // if the coach is already talking (held), listening begins when hold ends
            fails = 0;
            if (!running) listen();
        });
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        main.post(() -> {
            wanted = false;
            held = false;
            shutdown();
        });
        call.resolve();
    }

    /** hold({on:true}) pauses listening (the voice coach is talking); hold({on:false}) resumes it. */
    @PluginMethod
    public void hold(PluginCall call) {
        final boolean on = call.getBoolean("on", false);
        main.post(() -> {
            held = on;
            if (on) {
                main.removeCallbacks(restartTask);
                cancelSession();
            } else if (wanted && !running) {
                schedule(150);
            }
        });
        call.resolve();
    }

    /** talk({on}): the voice coach starts or stops speaking. Listening carries on; only the beep muting is skipped. */
    @PluginMethod
    public void talk(PluginCall call) {
        final boolean on = call.getBoolean("on", false);
        main.post(() -> {
            talking = on;
            main.removeCallbacks(talkEndTask);
            if (on) {
                unmute(); // never leave the coach muted
                main.postDelayed(talkEndTask, 20000); // safety net if the "off" call never comes
            }
        });
        call.resolve();
    }

    /** restart(): end the current session and start listening again straight away. */
    @PluginMethod
    public void restart(PluginCall call) {
        main.post(() -> {
            if (!wanted) return;
            main.removeCallbacks(restartTask);
            cancelSession();
            if (!held && !paused) schedule(120);
        });
        call.resolve();
    }

    @Override
    protected void handleOnPause() {
        paused = true;
        main.removeCallbacks(restartTask);
        cancelSession();
    }

    @Override
    protected void handleOnResume() {
        paused = false;
        if (wanted && !held && !running) schedule(400);
    }

    @Override
    protected void handleOnDestroy() {
        wanted = false;
        shutdown();
    }

    // ---- recognition loop (main thread only) ----

    private void schedule(long ms) {
        main.removeCallbacks(restartTask);
        main.postDelayed(restartTask, ms);
    }

    private void listen() {
        main.removeCallbacks(restartTask);
        if (!wanted || held || paused || running) return;
        try {
            if (rec == null) rec = SpeechRecognizer.createSpeechRecognizer(getContext());
            final int sid = ++session;
            rec.setRecognitionListener(new Listener(sid));
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getContext().getPackageName());
            if (Build.VERSION.SDK_INT >= 33) i.putStringArrayListExtra("android.speech.extra.BIASING_STRINGS", BIAS);
            muteForBeep();
            running = true;
            startedAt = SystemClock.elapsedRealtime();
            rec.startListening(i);
        } catch (Exception e) {
            running = false;
            destroyRec();
            unmute();
            fails++;
            schedule(Math.min(5000, 500L * fails));
        }
    }

    private void cancelSession() {
        if (rec != null && running) {
            try {
                rec.cancel();
            } catch (Exception ignored) {}
        }
        if (running) {
            running = false;
            emitState(false);
        }
        unmute();
    }

    private void shutdown() {
        main.removeCallbacks(restartTask);
        cancelSession();
        destroyRec();
        unmute();
    }

    private void destroyRec() {
        if (rec != null) {
            try {
                rec.destroy();
            } catch (Exception ignored) {}
            rec = null;
        }
    }

    /**
     * The recogniser plays a short beep each time it starts. Because it restarts every few seconds,
     * we mute media volume for a moment around the start. We skip this while other audio (music) is
     * playing, so the user's music never cuts out.
     */
    private void muteForBeep() {
        if (!muteBeep || muted || talking) return;
        try {
            AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null || am.isMusicActive()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            } else {
                am.setStreamMute(AudioManager.STREAM_MUSIC, true);
            }
            muted = true;
            main.postDelayed(unmuteTask, 1200); // safety net if onReadyForSpeech never comes
        } catch (Exception ignored) {}
    }

    private void unmute() {
        main.removeCallbacks(unmuteTask);
        if (!muted) return;
        muted = false;
        try {
            AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            } else {
                am.setStreamMute(AudioManager.STREAM_MUSIC, false);
            }
        } catch (Exception ignored) {}
    }

    private void emitState(boolean listening) {
        JSObject r = new JSObject();
        r.put("listening", listening);
        notifyListeners("state", r);
    }

    private void emitHeard(int sid, boolean fin, Bundle b) {
        if (b == null) return;
        ArrayList<String> m = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (m == null || m.isEmpty()) return;
        JSObject r = new JSObject();
        r.put("session", sid);
        r.put("final", fin);
        r.put("age", SystemClock.elapsedRealtime() - startedAt);
        r.put("matches", new JSArray(m));
        notifyListeners("heard", r);
    }

    private class Listener implements RecognitionListener {

        private final int sid;

        Listener(int sid) {
            this.sid = sid;
        }

        private boolean stale() {
            return sid != session;
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            if (stale()) return;
            // let the start beep finish before turning media volume back on
            main.removeCallbacks(unmuteTask);
            main.postDelayed(unmuteTask, 300);
            emitState(true);
        }

        @Override
        public void onBeginningOfSpeech() {
            if (stale()) return;
            fails = 0;
        }

        @Override
        public void onRmsChanged(float rmsdB) {}

        @Override
        public void onBufferReceived(byte[] buffer) {}

        @Override
        public void onEndOfSpeech() {}

        @Override
        public void onPartialResults(Bundle b) {
            if (stale()) return;
            emitHeard(sid, false, b);
        }

        @Override
        public void onResults(Bundle b) {
            if (stale()) return;
            running = false;
            fails = 0;
            unmute();
            emitHeard(sid, true, b);
            emitState(false);
            // a short pause gives the web app time to hold() us if the coach is about to speak
            schedule(250);
        }

        @Override
        public void onError(int error) {
            if (stale()) return;
            running = false;
            unmute();
            emitState(false);
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                wanted = false;
                emitError("PERMISSION", "Microphone permission not granted");
                return;
            }
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                destroyRec();
            }
            boolean quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
            boolean quick = SystemClock.elapsedRealtime() - startedAt < 1500;
            if (quiet && !quick) {
                fails = 0;
                schedule(100);
                return;
            }
            if (quiet) {
                // some recognisers return "no match" straight away now and then; restart soon instead of
                // backing off for seconds, which made the mic deaf right when the user spoke
                fails++;
                schedule(Math.min(1200, 150L * fails));
                return;
            }
            // errors that come straight back (no network, busy service): back off so we don't spin
            fails++;
            if (fails == 6) emitError("TROUBLE", "Speech recognition error " + error);
            schedule(Math.min(5000, 400L * fails));
        }

        @Override
        public void onEvent(int eventType, Bundle params) {}
    }

    private void emitError(String code, String message) {
        JSObject r = new JSObject();
        r.put("code", code);
        r.put("message", message);
        notifyListeners("error", r);
    }
}
