package io.github.firetvremap;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Projector stick only (Fire TV Stick 4K Max, model AFTKM): reconnects the Samsung
 * soundbar over Bluetooth when the stick wakes up, with nothing on screen. Fire OS does not
 * reconnect it by itself and the soundbar never starts the link.
 *
 * BluetoothA2dp.connect() is a hidden API: needs "settings put global hidden_api_policy 1"
 * (set once over ADB). Test by hand:  am broadcast -a io.github.firetvremap.SOUNDBAR
 */
final class Soundbar extends BroadcastReceiver {
  private static final String TAG = "RemoteRemap";
  static final String MODEL = "AFTKM";  // CHANGE ME: your Fire TV model (getprop ro.product.model); AFTKM = Stick 4K Max
  static final String MAC = "00:00:00:00:00:00";  // CHANGE ME: your soundbar Bluetooth address (stick: dumpsys bluetooth_manager)
  static final String ACTION = "io.github.firetvremap.SOUNDBAR";
  /**
   * Lip sync. Bluetooth sound arrives late; Fire OS can hold the picture back to match. Its
   * "AV Sync Tuning" slider just calls AudioManager.setParameters("set_audio_delay=<ms>")
   * (0..440 for Bluetooth) and forgets it at times, so we keep our own number and re-apply it
   * whenever the stick wakes. Set it:  am broadcast -a io.github.firetvremap.AVDELAY --ei ms 200
   */
  static final String ACTION_DELAY = "io.github.firetvremap.AVDELAY";
  private static final long[] DELAY_TRIES_MS = {4000, 20000, 150000};
  private static final long[] TRIES_MS = {1500, 6000, 14000, 30000};

  private final Handler main = new Handler(Looper.getMainLooper());
  private final Context ctx;
  private BluetoothA2dp a2dp;
  private int round;

  private Soundbar(Context ctx) { this.ctx = ctx; }

  static Soundbar start(Context ctx) {
    if (!MODEL.equals(Build.MODEL)) return null;            // only run on this one device model
    Soundbar s = new Soundbar(ctx);
    IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
    f.addAction(ACTION);
    f.addAction(ACTION_DELAY);
    f.addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED");
    f.addAction("android.media.action.HDMI_AUDIO_PLUG");
    ctx.registerReceiver(s, f);
    BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
    if (ad != null) ad.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
      @Override public void onServiceConnected(int p, BluetoothProfile proxy) { s.a2dp = (BluetoothA2dp) proxy; }
      @Override public void onServiceDisconnected(int p) { s.a2dp = null; }
    }, BluetoothProfile.A2DP);
    Log.i(TAG, "soundbar auto-connect armed");
    s.applyDelaySoon();
    s.main.postDelayed(s.keepAlive, KEEP_MS);
    return s;
  }

  @Override public void onReceive(Context c, Intent i) {
    if (ACTION_DELAY.equals(i.getAction())) {
      int ms = Math.max(-200, Math.min(440, i.getIntExtra("ms", 0)));
      ctx.getSharedPreferences("remap", 0).edit().putInt("av_delay_ms", ms).apply();
      applyDelay();
      return;
    }
    String act = i.getAction();
    if (!Intent.ACTION_SCREEN_ON.equals(act) && !ACTION.equals(act)) {   // Bluetooth / HDMI changed
      applyDelaySoon();
      return;
    }
    Log.i(TAG, "soundbar: " + act);
    applyDelaySoon();
    final int mine = ++round;
    for (long t : TRIES_MS) main.postDelayed(() -> { if (mine == round) attempt(); }, t);
  }

  // The audio system forgets the delay (seen 2026-11-16: lined up one evening, off the next), so
  // besides wake / Bluetooth / HDMI changes it is re-sent on every app switch and every 5 minutes.
  private static final long KEEP_MS = 300000;
  private long lastAppApply;
  private final Runnable keepAlive = this::keepAliveTick;
  private void keepAliveTick() { applyDelay(); main.postDelayed(keepAlive, KEEP_MS); }

  void appChanged() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastAppApply < 15000) return;
    lastAppApply = now;
    main.postDelayed(this::applyDelay, 1500);
  }

  private void applyDelaySoon() {
    for (long t : DELAY_TRIES_MS) main.postDelayed(this::applyDelay, t);
  }

  private void applyDelay() {
    try {
      int ms = ctx.getSharedPreferences("remap", 0).getInt("av_delay_ms", 0);
      ((AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE)).setParameters("set_audio_delay=" + ms);
      Log.i(TAG, "lip sync: set_audio_delay=" + ms);
    } catch (Throwable t) {
      Log.e(TAG, "lip sync failed: " + t);
    }
  }

  private void attempt() {
    try {
      BluetoothA2dp p = a2dp;
      if (p == null) { Log.w(TAG, "soundbar: A2DP service not ready"); return; }
      BluetoothDevice d = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(MAC);
      int st = p.getConnectionState(d);
      if (st == BluetoothProfile.STATE_CONNECTED || st == BluetoothProfile.STATE_CONNECTING) {
        Log.i(TAG, "soundbar: already " + (st == 2 ? "connected" : "connecting"));
        round++;                                            // stop the remaining tries
        return;
      }
      Object r = BluetoothA2dp.class.getMethod("connect", BluetoothDevice.class).invoke(p, d);
      Log.i(TAG, "soundbar: connect asked, result=" + r);
    } catch (Throwable t) {
      Log.e(TAG, "soundbar: connect failed: " + (t.getCause() != null ? t.getCause() : t));
    }
  }
}
