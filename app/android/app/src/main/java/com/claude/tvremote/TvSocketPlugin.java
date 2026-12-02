package com.claude.tvremote;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.os.Build;
import com.getcapacitor.PermissionState;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.annotation.ActivityCallback;
import androidx.activity.result.ActivityResult;
import android.app.Activity;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** Gives the app's web page sockets to the TV, Wake-on-LAN, a Wi-Fi scan and hardware volume keys. */
@CapacitorPlugin(
    name = "TvSocket",
    permissions = {
        @Permission(alias = "bluetooth", strings = { Manifest.permission.BLUETOOTH_CONNECT }),
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "phone", strings = { Manifest.permission.READ_PHONE_STATE }),
        @Permission(alias = "microphone", strings = { Manifest.permission.RECORD_AUDIO }),
    }
)
public class TvSocketPlugin extends Plugin {
    static volatile TvSocketPlugin instance;

    private final Map<String, WebSocket> sockets = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean volumeKeys = false;

    @Override
    public void load() {
        instance = this;
        SleepTimer.scheduleRefresh(getContext());
        SleepTimer.scheduleAutoOff(getContext());
        SleepTimer.scheduleReminder(getContext());
        SleepTimer.scheduleNightStart(getContext());
        // Hands-free voice was on: start listening again now that the app is open
        // (Android won't let it start by itself after a reboot).
        VoiceService.startIfEnabled(getContext());
    }

    /** Night volume limit: {enabled, max, start, end} (times in minutes after midnight). */
    @PluginMethod
    public void setNightVolume(PluginCall call) {
        NightVolume.save(getContext(), call.getBoolean("enabled", false),
            Math.max(1, Math.min(100, call.getInt("max", 15))),
            Math.max(0, Math.min(1439, call.getInt("start", 1320))),
            Math.max(0, Math.min(1439, call.getInt("end", 420))));
        getNightVolume(call);
    }

    @PluginMethod
    public void getNightVolume(PluginCall call) {
        Context ctx = getContext();
        JSObject out = new JSObject();
        out.put("enabled", NightVolume.enabled(ctx));
        out.put("max", NightVolume.max(ctx));
        out.put("start", NightVolume.start(ctx));
        out.put("end", NightVolume.end(ctx));
        out.put("active", NightVolume.active(ctx));
        call.resolve(out);
    }

    /** Bedtime reminder: {enabled, minutes after midnight}. Needs notification permission. */
    @PluginMethod
    public void setReminder(PluginCall call) {
        boolean on = call.getBoolean("enabled", false);
        if (on && Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "reminderPermissionResult");
            return;
        }
        SleepTimer.setReminder(getContext(), on, Math.max(0, Math.min(1439, call.getInt("minutes", 0))));
        getReminder(call);
    }

    @PermissionCallback
    private void reminderPermissionResult(PluginCall call) {
        if (getPermissionState("notifications") != PermissionState.GRANTED) {
            call.reject("Allow notifications to get the reminder");
            return;
        }
        SleepTimer.setReminder(getContext(), true, Math.max(0, Math.min(1439, call.getInt("minutes", 0))));
        getReminder(call);
    }

    @PluginMethod
    public void getReminder(PluginCall call) {
        JSObject out = new JSObject();
        out.put("enabled", SleepTimer.reminderEnabled(getContext()));
        out.put("minutes", SleepTimer.reminderMinutes(getContext()));
        out.put("next", SleepTimer.nextReminder(getContext()));
        call.resolve(out);
    }

    /** Pause the TV during phone calls. Needs phone-state permission. */
    @PluginMethod
    public void setCallPause(PluginCall call) {
        boolean on = call.getBoolean("enabled", false);
        if (on && getPermissionState("phone") != PermissionState.GRANTED) {
            requestPermissionForAlias("phone", call, "phonePermissionResult");
            return;
        }
        CallReceiver.setEnabled(getContext(), on);
        getCallPause(call);
    }

    @PermissionCallback
    private void phonePermissionResult(PluginCall call) {
        if (getPermissionState("phone") != PermissionState.GRANTED) {
            call.reject("Allow phone access so the app knows when a call starts");
            return;
        }
        CallReceiver.setEnabled(getContext(), true);
        getCallPause(call);
    }

    @PluginMethod
    public void getCallPause(PluginCall call) {
        JSObject out = new JSObject();
        out.put("enabled", CallReceiver.enabled(getContext()));
        call.resolve(out);
    }

    @PluginMethod
    public void setStartApp(PluginCall call) {
        getContext().getSharedPreferences(TvClient.PREFS, android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("startApp", call.getBoolean("enabled", false)).apply();
        getStartApp(call);
    }

    @PluginMethod
    public void getStartApp(PluginCall call) {
        JSObject out = new JSObject();
        out.put("enabled", TvClient.startAppOn(getContext()));
        call.resolve(out);
    }

    /** App-icon shortcuts from the favorites: [{id, title, icon}] */
    @PluginMethod
    public void setShortcuts(PluginCall call) {
        try {
            Shortcuts.update(getContext(), call.getArray("apps", new JSArray()));
            call.resolve();
        } catch (Exception e) {
            call.reject("Shortcuts failed: " + e.getMessage());
        }
    }

    /** Daily auto turn-off: {enabled, minutes} where minutes is time after midnight. */
    @PluginMethod
    public void setAutoOff(PluginCall call) {
        int minutes = Math.max(0, Math.min(1439, call.getInt("minutes", 120)));
        SleepTimer.setAutoOff(getContext(), call.getBoolean("enabled", false), minutes);
        getAutoOff(call);
    }

    @PluginMethod
    public void getAutoOff(PluginCall call) {
        JSObject out = new JSObject();
        out.put("enabled", SleepTimer.autoOffEnabled(getContext()));
        out.put("minutes", SleepTimer.autoOffMinutes(getContext()));
        out.put("next", SleepTimer.nextAutoOff(getContext()));
        call.resolve(out);
    }

    /** Lock-screen controls on/off; asks for notification permission when turning on. */
    @PluginMethod
    public void setLockControls(PluginCall call) {
        boolean on = call.getBoolean("enabled", false);
        if (on && Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "notificationPermissionResult");
            return;
        }
        LockControls.setEnabled(getContext(), on);
        getLockControls(call);
    }

    @PermissionCallback
    private void notificationPermissionResult(PluginCall call) {
        if (getPermissionState("notifications") != PermissionState.GRANTED) {
            call.reject("Allow notifications to show the controls");
            return;
        }
        LockControls.setEnabled(getContext(), true);
        getLockControls(call);
    }

    @PluginMethod
    public void getLockControls(PluginCall call) {
        JSObject out = new JSObject();
        out.put("enabled", LockControls.enabled(getContext()));
        call.resolve(out);
    }

    @PluginMethod
    public void setSleepTimer(PluginCall call) {
        int minutes = Math.max(1, Math.min(240, call.getInt("minutes", 30)));
        JSObject out = new JSObject();
        out.put("endsAt", SleepTimer.set(getContext(), minutes));
        call.resolve(out);
    }

    @PluginMethod
    public void cancelSleepTimer(PluginCall call) {
        SleepTimer.cancel(getContext());
        call.resolve();
    }

    @PluginMethod
    public void getSleepTimer(PluginCall call) {
        JSObject out = new JSObject();
        out.put("endsAt", SleepTimer.endsAt(getContext()));
        call.resolve(out);
    }

    /** Called by MainActivity; returns true if the key press was sent to the TV instead. */
    boolean onVolumeKey(boolean up, boolean pressed) {
        if (!volumeKeys) return false;
        if (pressed) {
            JSObject data = new JSObject();
            data.put("key", up ? "volumeUp" : "volumeDown");
            notifyListeners("hwkey", data);
        }
        return true;
    }

    @PluginMethod
    public void setVolumeKeys(PluginCall call) {
        volumeKeys = call.getBoolean("enabled", false);
        call.resolve();
    }

    @PluginMethod
    public void setSystemBars(PluginCall call) {
        boolean dark = call.getBoolean("dark", true);
        if (getActivity() instanceof MainActivity) {
            MainActivity activity = (MainActivity) getActivity();
            activity.runOnUiThread(() -> activity.setThemeDark(dark));
        }
        call.resolve();
    }

    /**
     * Audio devices paired with this phone (name + address). The TV needs the
     * headphones' address to connect to them, and the phone is where we can read it.
     */
    @PluginMethod
    public void bluetoothDevices(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 31 && getPermissionState("bluetooth") != PermissionState.GRANTED) {
            requestPermissionForAlias("bluetooth", call, "bluetoothPermissionResult");
            return;
        }
        listBluetooth(call);
    }

    @PermissionCallback
    private void bluetoothPermissionResult(PluginCall call) {
        if (getPermissionState("bluetooth") != PermissionState.GRANTED) {
            call.reject("Bluetooth permission is needed to see your headphones");
            return;
        }
        listBluetooth(call);
    }

    @SuppressLint("MissingPermission")
    private void listBluetooth(PluginCall call) {
        BluetoothManager bm = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            call.reject("This phone has no Bluetooth");
            return;
        }
        JSArray list = new JSArray();
        for (BluetoothDevice d : adapter.getBondedDevices()) {
            BluetoothClass cls = d.getBluetoothClass();
            boolean audio = cls != null && cls.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO;
            JSObject o = new JSObject();
            o.put("name", d.getName() == null ? d.getAddress() : d.getName());
            o.put("address", d.getAddress());
            o.put("audio", audio);
            list.put(o);
        }
        JSObject out = new JSObject();
        out.put("devices", list);
        call.resolve(out);
    }

    /** Installed version, e.g. "v1.6.0" for release builds (set from the git tag). */
    @PluginMethod
    public void appInfo(PluginCall call) {
        try {
            Context ctx = getContext();
            JSObject out = new JSObject();
            out.put("version", ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName);
            call.resolve(out);
        } catch (Exception e) {
            call.reject("No version");
        }
    }

    /** Opens a release download in the phone's browser. Only this app's GitHub repo is allowed. */
    @PluginMethod
    public void openUrl(PluginCall call) {
        String url = call.getString("url", "");
        if (!url.startsWith("https://github.com/Anis1988/LG_TV/")) {
            call.reject("Link not allowed");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(intent);
        call.resolve();
    }

    /** Lets the app keep the home-screen widget's on/off status current. */
    @PluginMethod
    public void updateWidget(PluginCall call) {
        String state = call.getString("state", "unknown");
        String text = call.getString("text");
        pool.execute(() -> TvWidgetProvider.showState(getContext(), state, text));
        call.resolve();
    }

    /** Saves TV address, pairing key and MAC so the widget can use them. */
    @PluginMethod
    public void saveConfig(PluginCall call) {
        getContext().getSharedPreferences(TvClient.PREFS, Context.MODE_PRIVATE).edit()
            .putString("ip", call.getString("ip", ""))
            .putString("key", call.getString("key", ""))
            .putString("mac", call.getString("mac", ""))
            .putString("manifest", call.getString("manifest", "{}"))
            .apply();
        call.resolve();
    }

    @PluginMethod
    public void open(PluginCall call) {
        String id = call.getString("id");
        String url = call.getString("url");
        if (id == null || url == null || !TvNet.isLanUrl(url)) {
            call.reject("Only TVs on your home network are allowed");
            return;
        }
        WebSocket old = sockets.remove(id);
        if (old != null) old.cancel();

        TvNet.client().newWebSocket(new Request.Builder().url(url).build(), new WebSocketListener() {
            private boolean opened = false;

            @Override
            public void onOpen(WebSocket ws, Response response) {
                opened = true;
                // Two quick opens for one id: keep the newest, close the other instead of leaking it.
                WebSocket prev = sockets.put(id, ws);
                if (prev != null && prev != ws) prev.cancel();
                call.resolve();
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                if (sockets.get(id) != ws) return;
                JSObject data = new JSObject();
                data.put("id", id);
                data.put("data", text);
                notifyListeners("message", data);
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
                closed(ws);
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                if (!opened) call.reject("Could not reach the TV");
                else closed(ws);
            }

            // Only report sockets that are still current, not ones we replaced.
            private void closed(WebSocket ws) {
                if (!sockets.remove(id, ws)) return;
                JSObject data = new JSObject();
                data.put("id", id);
                notifyListeners("closed", data);
            }
        });
    }

    @PluginMethod
    public void send(PluginCall call) {
        WebSocket ws = sockets.get(call.getString("id", ""));
        if (ws == null || !ws.send(call.getString("data", ""))) {
            call.reject("Not connected");
            return;
        }
        call.resolve();
    }

    @PluginMethod
    public void close(PluginCall call) {
        WebSocket ws = sockets.remove(call.getString("id", ""));
        if (ws != null) ws.close(1000, null);
        call.resolve();
    }

    @PluginMethod
    public void fetchImage(PluginCall call) {
        String url = call.getString("url");
        if (url == null || !TvNet.isLanUrl(url)) {
            call.reject("Only TV images are allowed");
            return;
        }
        pool.execute(() -> {
            try (Response res = TvNet.client().newCall(new Request.Builder().url(url).build()).execute()) {
                if (!res.isSuccessful() || res.body() == null) throw new Exception("HTTP " + res.code());
                String type = res.header("Content-Type", "image/png");
                String b64 = Base64.encodeToString(res.body().bytes(), Base64.NO_WRAP);
                JSObject out = new JSObject();
                out.put("dataUrl", "data:" + type + ";base64," + b64);
                call.resolve(out);
            } catch (Exception e) {
                call.reject("Image failed: " + e.getMessage());
            }
        });
    }

    /** Wake-on-LAN magic packet. */
    @PluginMethod
    public void wake(PluginCall call) {
        String mac = call.getString("mac", "");
        String broadcast = call.getString("broadcast", "255.255.255.255");
        pool.execute(() -> {
            try {
                TvNet.wake(mac, broadcast);
                call.resolve();
            } catch (Exception e) {
                call.reject("Wake failed: " + e.getMessage());
            }
        });
    }

    /** First three parts of this phone's Wi-Fi address, e.g. "192.168.50". */
    @PluginMethod
    public void localPrefix(PluginCall call) {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    String ip = addr.getHostAddress();
                    if (addr instanceof Inet4Address && TvNet.isPrivate(ip)) {
                        JSObject out = new JSObject();
                        out.put("prefix", ip.substring(0, ip.lastIndexOf('.')));
                        call.resolve(out);
                        return;
                    }
                }
            }
            call.reject("Not on Wi-Fi");
        } catch (Exception e) {
            call.reject("Not on Wi-Fi");
        }
    }

    /** Finds devices on the subnet with the webOS port open. */
    @PluginMethod
    public void scan(PluginCall call) {
        String prefix = call.getString("prefix", "");
        int port = call.getInt("port", 3001);
        if (!TvNet.isPrivate(prefix + ".1")) {
            call.reject("Not on a home network");
            return;
        }
        pool.execute(() -> {
            ExecutorService probes = Executors.newFixedThreadPool(64);
            List<String> hosts = Collections.synchronizedList(new ArrayList<>());
            for (int i = 1; i < 255; i++) {
                String host = prefix + "." + i;
                probes.execute(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(host, port), 700);
                        hosts.add(host);
                    } catch (Exception ignored) {}
                });
            }
            probes.shutdown();
            try {
                probes.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            JSObject out = new JSObject();
            out.put("hosts", new JSArray(new ArrayList<>(hosts)));
            call.resolve(out);
        });
    }

    // ---- Voice commands ("Hey LG, turn off") ----

    /** Sent to the page when the hands-free service hears something. */
    void voiceEvent(String heard, String message, boolean ok, boolean done) {
        JSObject data = new JSObject();
        data.put("heard", heard);
        data.put("message", message);
        data.put("ok", ok);
        data.put("done", done);
        notifyListeners("voice", data);
    }

    @PluginMethod
    public void getVoice(PluginCall call) {
        Context ctx = getContext();
        JSObject out = new JSObject();
        out.put("enabled", VoiceService.enabled(ctx));
        out.put("running", VoiceService.running);
        out.put("wake", VoiceService.wake(ctx));
        out.put("available", SpeechRecognizer.isRecognitionAvailable(ctx));
        call.resolve(out);
    }

    /** Hands-free listening on/off: {enabled}. Asks for the microphone when turning on. */
    @PluginMethod
    public void setVoice(PluginCall call) {
        boolean on = call.getBoolean("enabled", false);
        if (on && !SpeechRecognizer.isRecognitionAvailable(getContext())) {
            call.reject("This phone has no speech recognition. Install or update the Google app.");
            return;
        }
        if (on && getPermissionState("microphone") != PermissionState.GRANTED) {
            // Notifications too: without them Android still listens but hides the notification
            // with the Stop button. Declining that one is fine.
            String[] aliases = Build.VERSION.SDK_INT >= 33 ? new String[] { "microphone", "notifications" } : new String[] { "microphone" };
            requestPermissionForAliases(aliases, call, "voicePermissionResult");
            return;
        }
        applyVoice(call, on);
    }

    @PermissionCallback
    private void voicePermissionResult(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            call.reject("Allow the microphone so the app can hear “Hey LG”");
            return;
        }
        applyVoice(call, true);
    }

    private void applyVoice(PluginCall call, boolean on) {
        boolean started = VoiceService.setEnabled(getContext(), on);
        if (on && !started) {
            VoiceService.setEnabled(getContext(), false);
            call.reject("Couldn't start listening");
            return;
        }
        getVoice(call);
    }

    @PluginMethod
    public void setVoiceWake(PluginCall call) {
        VoiceService.setWake(getContext(), call.getString("wake", "Hey LG"));
        getVoice(call);
    }

    /** One-shot: the phone's own speech prompt, for the mic button. Resolves {text}. */
    @PluginMethod
    public void listenOnce(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "listenPermissionResult");
            return;
        }
        startListenOnce(call);
    }

    @PermissionCallback
    private void listenPermissionResult(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            call.reject("Allow the microphone to use voice commands");
            return;
        }
        startListenOnce(call);
    }

    private void startListenOnce(PluginCall call) {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a TV command")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        VoiceService.pause();
        try {
            startActivityForResult(call, i, "listenOnceResult");
        } catch (Exception e) {
            VoiceService.resume();
            call.reject("No speech recognition on this phone. Install or update the Google app.");
        }
    }

    @ActivityCallback
    private void listenOnceResult(PluginCall call, ActivityResult result) {
        VoiceService.resume();
        if (call == null) return;
        Intent data = result.getData();
        ArrayList<String> heard = data == null ? null : data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (result.getResultCode() != Activity.RESULT_OK || heard == null || heard.isEmpty()) {
            call.reject("cancelled");
            return;
        }
        JSObject out = new JSObject();
        out.put("text", heard.get(0));
        call.resolve(out);
    }

    /** Runs a spoken command on the TV: {text} -> {ok, message}. */
    @PluginMethod
    public void runVoice(PluginCall call) {
        String text = call.getString("text", "");
        pool.execute(() -> {
            VoiceRunner.Result r = VoiceRunner.run(getContext(), text);
            JSObject out = new JSObject();
            out.put("ok", r.ok);
            out.put("message", r.message);
            call.resolve(out);
        });
    }
}
