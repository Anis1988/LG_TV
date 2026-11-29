package com.claude.tvremote;

import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pause during calls, without the Android parts (CallReceiver passes in the phone's call states).
 *
 * When a call starts it notes what the TV was doing: playing or paused, muted or not, which app
 * was open. Then it mutes the TV, and pauses it if something was playing.
 * When the call ends it puts back only what it changed:
 *  - a TV that was already paused stays paused, a TV that was already muted stays muted;
 *  - nothing is resumed if the TV was turned off, another app was opened or the video was closed;
 *  - if the TV can't say whether it was playing, it is paused but not resumed, because starting
 *    something that was paused is the worse mistake.
 */
final class CallPause {
    /** The TV, as TvClient sees it. */
    interface Tv {
        /** "on", "screen_off", "off" or "unreachable". */
        String powerState();

        JSONObject request(String uri, JSONObject payload) throws Exception;
    }

    /** Keeps the note about the call in progress. It must survive the app being closed. */
    interface Store {
        /** null if nothing is saved under key. */
        String load(String key);

        /** Saves value (null removes it) before returning. */
        void save(String key, String value);
    }

    static final String PLAYING = "playing";
    static final String PAUSED = "paused";
    static final String IDLE = "idle";
    static final String UNKNOWN = "unknown";

    static final String NOTE = "callNote";
    static final String RESUMED = "callResumed";
    /** A note this old belongs to a call whose end never arrived. */
    static final long STALE_MS = 12 * 60 * 60 * 1000L;
    /** Right after we press play the TV can still report "paused" for a moment. */
    static final long RESUME_LAG_MS = 15_000;

    private final Tv tv;
    private final Store store;
    private final LongSupplier clock;
    private final LongSupplier bootTime;
    private final Consumer<String> log;

    CallPause(Tv tv, Store store, LongSupplier clock, LongSupplier bootTime, Consumer<String> log) {
        this.tv = tv;
        this.store = store;
        this.clock = clock;
        this.bootTime = bootTime;
        this.log = log;
    }

    /** A call rang, was answered or was dialed. Runs on a background thread. */
    void callStarted() {
        // Already handled: Android repeats states, and call waiting rings during a call.
        if (note() != null) return;
        String power = tv.powerState();
        if (!isOn(power)) {
            log.accept("Call started, TV is " + power + ": nothing to do");
            return;
        }
        Boolean muted = muted();
        String app = foregroundApp();
        String play = playState(app);
        // Back-to-back calls: we pressed play moments ago and the TV hasn't caught up yet.
        if ((PAUSED.equals(play) || UNKNOWN.equals(play)) && justResumed(app)) play = PLAYING;

        JSONObject note = new JSONObject();
        try {
            note.put("at", clock.getAsLong());
            note.put("play", play);
            note.put("app", app);     // left out when unknown
            note.put("muted", muted); // left out when unknown
        } catch (JSONException e) {
            return;
        }
        // Saved before touching the TV, so the end of the call finds it even if the app is closed in between.
        store.save(NOTE, note.toString());
        log.accept("Call started: TV " + play + ", " + (muted == null ? "sound unknown" : muted ? "muted" : "sound on")
            + (app == null ? "" : ", " + app));

        if (!Boolean.TRUE.equals(muted)) send("ssap://audio/setMute", mute(true));
        // Pause only what might be playing; a paused or empty TV is left alone.
        if (PLAYING.equals(play) || UNKNOWN.equals(play)) send("ssap://media.controls/pause", null);
    }

    /** The call ended (with call waiting, the last one). Runs on a background thread. */
    void callEnded() {
        JSONObject note = note();
        if (note == null) return; // nothing of ours to put back
        store.save(NOTE, null);
        String play = note.optString("play", UNKNOWN);
        String app = note.optString("app", null);
        Boolean muted = note.has("muted") ? note.optBoolean("muted") : null;

        String power = tv.powerState();
        // Turned off (or the phone left the Wi-Fi) during the call: leave it, and never turn it on.
        if (!isOn(power)) {
            log.accept("Call ended, TV is " + power + ": leaving it");
            return;
        }
        if (Boolean.FALSE.equals(muted)) send("ssap://audio/setMute", mute(false));
        if (!PLAYING.equals(play)) {
            log.accept("Call ended: TV was " + play + " before the call, not resuming");
            return;
        }
        String nowApp = foregroundApp();
        if (app != null && nowApp != null && !app.equals(nowApp)) {
            log.accept("Call ended: " + nowApp + " is open instead of " + app + ", not resuming");
            return;
        }
        String now = playState(nowApp);
        // Still paused: resume. Already playing again, or the video was closed: leave it.
        // TV can't say: resume only if the same app is still open.
        boolean resume = PAUSED.equals(now) || (UNKNOWN.equals(now) && app != null && app.equals(nowApp));
        if (!resume) {
            log.accept("Call ended: TV is " + now + " now, not resuming");
            return;
        }
        if (send("ssap://media.controls/play", null)) {
            try {
                store.save(RESUMED, new JSONObject().put("at", clock.getAsLong())
                    .put("app", nowApp != null ? nowApp : app).toString());
            } catch (JSONException ignored) {}
            log.accept("Call ended: resumed");
        }
    }

    /** The note for the call in progress, or null. Notes from before the phone restarted, or too old, are dropped. */
    private JSONObject note() {
        String saved = store.load(NOTE);
        if (saved == null) return null;
        JSONObject note = parse(saved);
        if (note != null) {
            long at = note.optLong("at");
            // 2 s of slack: the boot time is worked out from two clocks.
            if (at > bootTime.getAsLong() - 2000 && clock.getAsLong() - at < STALE_MS) return note;
        }
        log.accept("Dropping the note of an old call");
        store.save(NOTE, null);
        return null;
    }

    private boolean justResumed(String app) {
        JSONObject r = parse(store.load(RESUMED));
        if (r == null) return false;
        long ago = clock.getAsLong() - r.optLong("at");
        String was = r.optString("app", null);
        return ago >= 0 && ago < RESUME_LAG_MS && (app == null || was == null || app.equals(was));
    }

    /** true or false, or null if the TV didn't say. */
    private Boolean muted() {
        try {
            JSONObject v = tv.request("ssap://audio/getVolume", null);
            JSONObject s = v.optJSONObject("volumeStatus"); // webOS 5 and later
            if (s != null && s.has("muteStatus")) return s.optBoolean("muteStatus");
            if (v.has("muted")) return v.optBoolean("muted");
        } catch (Exception e) {
            log.accept("Volume unknown: " + e.getMessage());
        }
        return null;
    }

    private String foregroundApp() {
        try {
            String id = tv.request("ssap://com.webos.applicationManager/getForegroundAppInfo", null).optString("appId");
            return id.isEmpty() ? null : id;
        } catch (Exception e) {
            log.accept("App unknown: " + e.getMessage());
            return null;
        }
    }

    /**
     * PLAYING if something plays (or is starting), PAUSED if paused, IDLE if nothing is loaded
     * (home screen, live TV, HDMI), UNKNOWN if the TV didn't say (webOS before 7 doesn't have it).
     * Media of the app on screen counts; other apps' media only when that app has none.
     */
    private String playState(String app) {
        JSONArray list;
        try {
            list = tv.request("ssap://com.webos.media/getForegroundAppInfo", null).optJSONArray("foregroundAppInfo");
        } catch (Exception e) {
            log.accept("Play state unknown: " + e.getMessage());
            return UNKNOWN;
        }
        if (list == null) return UNKNOWN;
        String onScreen = app == null ? IDLE : summarize(list, app);
        return IDLE.equals(onScreen) ? summarize(list, null) : onScreen;
    }

    /** Media of one app (entries without an app count for every app), or of all apps when app is null. */
    private static String summarize(JSONArray list, String app) {
        boolean paused = false;
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("appId");
            if (app != null && !id.isEmpty() && !id.equals(app)) continue;
            String state = m.optString("playState");
            if ("playing".equals(state) || "starting".equals(state)) return PLAYING;
            if ("paused".equals(state)) paused = true;
        }
        return paused ? PAUSED : IDLE;
    }

    /** One TV command; a refusal doesn't stop the others. */
    private boolean send(String uri, JSONObject payload) {
        try {
            tv.request(uri, payload);
            return true;
        } catch (Exception e) {
            log.accept(uri + " skipped: " + e.getMessage());
            return false;
        }
    }

    private static JSONObject mute(boolean on) {
        JSONObject p = new JSONObject();
        try {
            p.put("mute", on);
        } catch (JSONException ignored) {}
        return p;
    }

    private static JSONObject parse(String s) {
        if (s == null) return null;
        try {
            return new JSONObject(s);
        } catch (JSONException e) {
            return null;
        }
    }

    private static boolean isOn(String power) {
        return "on".equals(power) || "screen_off".equals(power);
    }
}
