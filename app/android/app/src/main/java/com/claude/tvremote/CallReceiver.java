package com.claude.tvremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Pauses and mutes the TV when a call rings, is answered or is dialed, and puts it back the way
 * it was when the call ends: a TV that was paused or muted before the call stays that way.
 * The decisions are in CallPause; this only feeds it the phone's call states.
 */
public class CallReceiver extends BroadcastReceiver {
    // One at a time and in order, so the end of a call never overtakes its start
    // (a missed call can end while the TV is still being paused).
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    static boolean enabled(Context ctx) {
        return prefs(ctx).getBoolean("callPause", false);
    }

    static void setEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean("callPause", on).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(TvClient.PREFS, Context.MODE_PRIVATE);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) return;
        String phone = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (phone == null) return;
        boolean inCall = !TelephonyManager.EXTRA_STATE_IDLE.equals(phone);
        // Turned off in Setup: start nothing new, but still put back a TV paused before that.
        if (inCall && !enabled(ctx)) return;

        Context app = ctx.getApplicationContext();
        PendingResult result = goAsync();
        worker.execute(() -> {
            try {
                CallPause pause = create(app);
                if (inCall) pause.callStarted();
                else pause.callEnded();
            } catch (Exception e) {
                Log.w("TvCall", "Call pause failed", e);
            } finally {
                result.finish();
            }
        });
    }

    private static CallPause create(Context ctx) {
        TvClient tv = TvClient.get(ctx);
        SharedPreferences prefs = prefs(ctx);
        return new CallPause(
            new CallPause.Tv() {
                @Override
                public String powerState() {
                    return tv.powerState();
                }

                @Override
                public JSONObject request(String uri, JSONObject payload) throws Exception {
                    return tv.request(uri, payload);
                }
            },
            new CallPause.Store() {
                @Override
                public String load(String key) {
                    return prefs.getString(key, null);
                }

                @Override
                public void save(String key, String value) {
                    SharedPreferences.Editor e = prefs.edit();
                    if (value == null) e.remove(key);
                    else e.putString(key, value);
                    e.commit(); // on the worker thread: on disk before the TV is touched
                }
            },
            System::currentTimeMillis,
            () -> System.currentTimeMillis() - SystemClock.elapsedRealtime(),
            (msg) -> Log.i("TvCall", msg));
    }
}
