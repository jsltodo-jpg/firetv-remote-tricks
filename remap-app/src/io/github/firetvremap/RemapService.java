package io.github.firetvremap;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fire TV Edition TV (Hisense, Fire OS 8.1.8.0): sends the remote's four app buttons
 * to your apps.
 *
 * Amazon's key policy eats the app buttons (KEYCODE_APP_1..4) before any accessibility service
 * sees them, so the clean Chromecast-style intercept is impossible here. Instead:
 *  1. Amazon's own metrics app logs every press ("KeyPressReceiver: Remote button pressed ...
 *     keyCode=KEYCODE_APP_2"). With READ_LOGS (granted once over ADB) we follow that log and
 *     open your app the moment a button is pressed.
 *  2. Amazon still opens its app (Netflix, Prime Video, ...) at the same time, sometimes a
 *     second later. For a few seconds after a press, if Amazon's app comes to the front, we
 *     put your app back on top.
 *  3. If Amazon ever lets the key through, onKeyEvent catches it directly.
 */
public class RemapService extends AccessibilityService {
  private static final String TAG = "RemoteRemap";
  private static final long FIGHT_MS = 6000;   // how long we keep your app on top
  private static final long STALE_MS = 3000;   // ignore log lines older than this

  /** One remote button: Amazon key, the app Amazon opens for it, the app you want. */
  private static final class Button {
    final String key; final int code; final String[] amazonPkgs; final String target;
    Button(String key, int code, String target, String... amazonPkgs) {
      this.key = key; this.code = code; this.target = target; this.amazonPkgs = amazonPkgs;
    }
  }

  // Remote labels (Fire TV remotes, 2026-11): top left Prime Video, top right Netflix,
  // bottom left Disney+, bottom right Amazon Music. Codes probed 2026-11-15.
  // CHANGE ME: which app each button opens.
  private static final Button[] BUTTONS = {
    new Button("KEYCODE_APP_2", 294, "com.amazon.firetv.youtube.tv",     // Prime Video -> YouTube TV
        "com.amazon.firebat", "com.amazon.venezia"),
    new Button("KEYCODE_APP_1", 293, "com.plexapp.android",              // Netflix -> Plex
        "com.netflix.ninja", "com.amazon.venezia"),
    new Button("KEYCODE_APP_3", 295, "com.hbo.hbonow",                   // Disney+ -> HBO Max
        "com.disney.disneyplus", "com.amazon.venezia"),
    new Button("KEYCODE_APP_4", 299, "com.apple.atve.amazon.appletv",    // Amazon Music -> Apple TV
        "com.amazon.bueller.music", "com.amazon.venezia"),
  };

  /**
   * Projector stick (Fire TV Stick 4K Max, Bluetooth remote: Prime Video, Netflix, Disney+,
   * Peacock): it never logs "Remote button pressed". A press shows up in the SYSTEM log as
   * system_server asking the Appstore to open the button's app:
   *   ActivityTaskManager: START u0 {... dat=amzns://apps/android?asin=B07Y8SJGCV&clickStreamReftag=r_btn_app_12 ...
   * Marker in that line -> which of the four buttons (same slots as the older remote).
   */
  private static final String[][] STICK_MARKERS = {
    {"deeplink_prime_video", "KEYCODE_APP_2"},   // Prime Video  -> YouTube TV
    {"asin=B00OGRMULA",      "KEYCODE_APP_1"},   // Netflix      -> Plex
    {"asin=B07Y8SJGCV",      "KEYCODE_APP_3"},   // Disney+      -> HBO Max
    {"asin=B08BG9MPT9",      "KEYCODE_APP_4"},   // Peacock      -> Apple TV
  };

  private static final String KM = "\u0001km ";   // marks a KeyMapService log line for RemoteGuard
  private static final Pattern PRESS =
      Pattern.compile("Remote button pressed.*action=ACTION_DOWN, keyCode=(KEYCODE_APP_\\d)");

  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile boolean running;
  private Soundbar soundbar;      // projector stick only, else null
  private RemoteGuard guard;      // projector stick only, else null
  private Thread reader;
  private volatile LocalSocket sock;
  private Button active;           // button pressed most recently
  private long activeAt = -FIGHT_MS;
  private long lastLaunch;
  private int relaunches;

  @Override protected void onServiceConnected() {
    running = true;
    reader = new Thread(this::followLog, "RemoteRemapLog");
    reader.setDaemon(true);
    reader.start();
    Log.i(TAG, "connected");
    soundbar = Soundbar.start(getApplicationContext());
    guard = RemoteGuard.start(getApplicationContext());
  }

  @Override public void onDestroy() {
    running = false;
    LocalSocket s = sock;
    try { if (s != null) s.close(); } catch (Exception ignored) {}
    super.onDestroy();
  }

  /**
   * Streams the "main" log straight from Android's log service (the socket logcat itself
   * uses). Piping the logcat tool instead delayed lines by seconds: it buffers when its output
   * is not a terminal. Reconnects if the stream ever drops.
   */
  private void followLog() {
    long backoff = 1000;
    byte[] buf = new byte[8192];
    while (running) {
      LocalSocket s = new LocalSocket(LocalSocket.SOCKET_SEQPACKET);
      sock = s;
      try {
        s.connect(new LocalSocketAddress("logdr", LocalSocketAddress.Namespace.RESERVED));
        long now = System.currentTimeMillis();
        String req = "stream lids=0,3 start=" + (now / 1000) + "." + String.format("%09d", (now % 1000) * 1000000L);
        s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
        InputStream in = s.getInputStream();
        Log.i(TAG, "following the button log");
        int n;
        while (running && (n = in.read(buf)) > 0) {
          backoff = 1000;
          String key = parse(buf, n);
          if (key == null) continue;
          if (key.startsWith(KM)) main.post(() -> { if (guard != null) guard.onServicing(key); });
          else main.post(() -> pressed(byKey(key), "log"));
        }
      } catch (Exception ex) {
        if (running) Log.e(TAG, "log reader failed", ex);
      } finally {
        try { s.close(); } catch (Exception ignored) {}
      }
      if (!running) break;
      Log.w(TAG, "log stream ended, retrying in " + backoff + " ms");
      SystemClock.sleep(backoff);
      backoff = Math.min(backoff * 2, 60000);
    }
  }

  /**
   * One log entry: a header (len u16, hdr_size u16, pid, tid, sec, nsec, lid, uid) then
   * priority byte, tag, NUL, message, NUL. Returns the app key name for a fresh button press.
   */
  private static String parse(byte[] b, int n) {
    if (n < 4) return null;
    ByteBuffer bb = ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN);
    int hdr = bb.getShort(2) & 0xffff;
    if (hdr < 20 || hdr >= n) return null;
    long sec = bb.getInt(12) & 0xffffffffL;
    int t = hdr + 1, tEnd = t;
    while (tEnd < n && b[tEnd] != 0) tEnd++;
    String tag = new String(b, t, tEnd - t, StandardCharsets.UTF_8);
    boolean stick = tag.equals("ActivityTaskManager");
    boolean keymap = tag.equals("KeyMapService");
    if (!stick && !keymap && !tag.endsWith("KeyPressReceiver")) return null;
    if (Math.abs(System.currentTimeMillis() / 1000 - sec) > STALE_MS / 1000) return null;
    int mEnd = tEnd + 1;
    while (mEnd < n && b[mEnd] != 0) mEnd++;
    String msg = new String(b, tEnd + 1, Math.max(0, mEnd - tEnd - 1), StandardCharsets.UTF_8);
    if (keymap) return msg.startsWith("Servicing ") ? KM + msg : null;
    if (stick) {
      if (!msg.startsWith("START") || !msg.contains("amzns://apps/android?")
          || !msg.contains("from uid 1000")) return null;   // only system_server's own launch
      for (String[] mk : STICK_MARKERS) if (msg.contains(mk[0])) return mk[1];
      return null;
    }
    Matcher m = PRESS.matcher(msg);
    return m.find() ? m.group(1) : null;
  }

  private static Button byKey(String key) {
    for (Button b : BUTTONS) if (b.key.equals(key)) return b;
    return null;
  }

  private void pressed(Button b, String how) {
    if (b == null) return;
    long now = SystemClock.elapsedRealtime();
    if (b == active && now - activeAt < 800) return; // same press seen twice
    active = b; activeAt = now; relaunches = 0;
    Log.i(TAG, b.key + " (" + how + ") -> " + b.target);
    open(b.target);
  }

  @Override protected boolean onKeyEvent(KeyEvent e) {
    if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "key " + KeyEvent.keyCodeToString(e.getKeyCode()) + " scan=" + e.getScanCode() + " action=" + e.getAction());
    for (Button b : BUTTONS) {
      if (b.code != e.getKeyCode()) continue;
      if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) pressed(b, "key");
      return true;
    }
    return false;
  }

  /** Amazon opens its own app too; keep your on top for a few seconds after a press. */
  @Override public void onAccessibilityEvent(AccessibilityEvent ev) {
    if (ev.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
    if (soundbar != null) soundbar.appChanged();
    CharSequence pkg = ev.getPackageName();
    if (pkg == null || active == null) return;
    long now = SystemClock.elapsedRealtime();
    if (now - activeAt > FIGHT_MS || relaunches >= 4 || now - lastLaunch < 400) return;
    for (String a : active.amazonPkgs) {
      if (a.contentEquals(pkg)) {
        relaunches++;
        Log.i(TAG, pkg + " came up after the press, reopening " + active.target);
        open(active.target);
        return;
      }
    }
  }

  private void open(String pkg) {
    try {
      Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
      if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
      if (i == null) { Log.w(TAG, pkg + " is not installed"); return; }
      i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
      startActivity(i);
      lastLaunch = SystemClock.elapsedRealtime();
    } catch (Exception ex) {
      Log.e(TAG, "launch failed " + pkg, ex);
    }
  }

  @Override public void onInterrupt() {}
}
