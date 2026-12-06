package com.xiaoyu.catgirldesk;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity implements SensorEventListener, FacePresenceWatcher.PresenceCallback {
    private static final String TAG = "CatgirlDesk";
    private static final int HUB_PORT = 8080;
    private static final String HUB_URL = "http://127.0.0.1:" + HUB_PORT + "/";

    private LocalHubServer hubServer;
    private FacePresenceWatcher faceWatcher;
    private FrameLayout rootContainer;
    private WebView webView;
    private View sleepOverlay;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean screenSleeping = false;
    private volatile boolean silentCheckInProgress = false;
    private PowerManager.WakeLock silentCheckWakeLock = null;
    private volatile boolean listening = false;
    private Thread micThread;

    // Hardware Sensors (Ambient Light, Proximity Air-Wave, Accelerometer Tap/Shake/Face-Down, BMP380 Barometer, Gyro 3D Parallax)
    private SensorManager sensorManager;
    private Sensor lightSensor, proxSensor, accelSensor, pressureSensor, rotSensor;
    private float smoothPressureHpa = -1f;
    private long lastPressureDispatchMs = 0;
    private long faceDownStartMs = 0;
    private volatile boolean faceDownSleeping = false;

    // Dynamic Sensor Settings (live-updated from /admin)
    private volatile boolean doubleTapEnabled = true;
    private volatile float doubleTapThreshold = 1.65f; // low=2.5, medium=1.65, high=1.10
    private volatile boolean airWaveEnabled = true;
    private volatile boolean faceDownSleepEnabled = true;
    private volatile boolean gyroParallaxEnabled = true;

    // Game Rotation Vector -> zero-drift 3D parallax (relative to slowly adapting resting baseline)
    private final float[] rotMat = new float[9];
    private final float[] rotOri = new float[3];
    private boolean rotBaseInit = false;
    private float basePitch = 0f, baseRoll = 0f;
    private float lastParX = 0f, lastParY = 0f;
    private long lastParallaxDispatchMs = 0;

    // Ambient Light EMA + auto-brightness state
    private float smoothLux = -1f;
    private long lastLuxDispatchMs = 0;
    private float currentBrightness = -1f;
    private volatile boolean manualBrightness = false;

    // Proximity Air-Wave state machine (single wave / double wave)
    private boolean proxNear = false;
    private long proxNearStartMs = 0;
    private long lastWaveMs = 0;
    private int pendingWaves = 0;

    // Accelerometer high-pass filter for Desk Double-Tap & Shake
    private final float[] grav = new float[]{0f, 0f, 9.8f};
    private boolean gravInit = false;
    private long lastTapPeakMs = 0;
    private long firstTapMs = 0;
    private long lastDoubleTapMs = 0;
    private long lastShakeMs = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Display directly over lockscreen & allow instant screen wake (like music apps)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        // Start built-in standalone HTTP/WS + VoiceDaemon hub before loading WebView
        faceWatcher = new FacePresenceWatcher(this, this);
        hubServer = new LocalHubServer(this, HUB_PORT);
        hubServer.setFaceWatcher(faceWatcher, this::onRequestScreenWake, this::onRequestScreenSleep);
        hubServer.setScreenshotProvider(this::captureScreenJpeg);
        hubServer.setSensorConfigListener(this::applySensorConfig);
        try {
            hubServer.start();
        } catch (Exception e) {
            Log.e(TAG, "LocalHubServer start failed (port in use?)", e);
        }

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(0xFF000000);

        // Pure #000000 OLED screen-off overlay (tap anywhere, say "小鱼小鱼", or show face to wake!)
        sleepOverlay = new View(this);
        sleepOverlay.setBackgroundColor(0xFF000000);
        sleepOverlay.setVisibility(View.GONE);
        sleepOverlay.setClickable(true);
        sleepOverlay.setOnClickListener(v -> {
            Log.i(TAG, "User tapped OLED sleep screen -> waking up!");
            if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
            onRequestScreenWake();
        });
        rootContainer.addView(sleepOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        createAndAttachWebView();
        setContentView(rootContainer);

        initSensors();
        initNetworkWatcher();
        requestNeededPermissions();
        faceWatcher.start();
    }

    private void applySensorConfig(JSONObject sc) {
        if (sc == null) return;
        doubleTapEnabled = sc.optBoolean("double_tap_enabled", true);
        String sens = sc.optString("double_tap_sensitivity", "medium");
        if ("high".equals(sens)) doubleTapThreshold = 1.10f;
        else if ("low".equals(sens)) doubleTapThreshold = 2.60f;
        else doubleTapThreshold = 1.65f;
        airWaveEnabled = sc.optBoolean("air_wave_enabled", true);
        faceDownSleepEnabled = sc.optBoolean("face_down_sleep_enabled", true);
        gyroParallaxEnabled = sc.optBoolean("gyro_parallax_enabled", true);
        if (!gyroParallaxEnabled) {
            dispatchToWeb("{\"type\":\"parallax\",\"x\":0,\"y\":0}");
        }
    }

    private void createAndAttachWebView() {
        if (webView != null) {
            try {
                rootContainer.removeView(webView);
                webView.destroy();
            } catch (Exception ignored) {}
            webView = null;
        }
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF060814);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.e(TAG, "WebView render process gone (didCrash=" + (detail != null && detail.didCrash()) + ") -> auto-rebuilding!");
                if (hubServer != null) hubServer.addEventLog("system", "WebView 渲染进程异常，已自动重建自愈");
                runOnUiThread(() -> createAndAttachWebView());
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });
        webView.addJavascriptInterface(new AndroidCtrlBridge(), "AndroidCtrl");
        // Insert below sleepOverlay (index 0)
        rootContainer.addView(webView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.loadUrl(HUB_URL);
    }

    private void initNetworkWatcher() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            Network active = connectivityManager.getActiveNetwork();
            NetworkCapabilities caps = active != null ? connectivityManager.getNetworkCapabilities(active) : null;
            boolean isOnline = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            if (hubServer != null) hubServer.setNetworkOnline(isOnline);

            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (hubServer != null) hubServer.setNetworkOnline(true);
                }

                @Override
                public void onLost(Network network) {
                    Network cur = connectivityManager.getActiveNetwork();
                    NetworkCapabilities c = cur != null ? connectivityManager.getNetworkCapabilities(cur) : null;
                    boolean stillOnline = c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    if (hubServer != null) hubServer.setNetworkOnline(stillOnline);
                }
            };
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            connectivityManager.registerNetworkCallback(req, networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "initNetworkWatcher failed: " + e.getMessage());
        }
    }

    @Override
    public boolean isScreenSleeping() {
        return screenSleeping;
    }

    @Override
    public void onBeginSilentCheck() {
        silentCheckInProgress = true;
        // Keep pitch-black #000000 OLED overlay at 0.001 brightness so display emits 0 light
        runOnUiThread(() -> {
            if (sleepOverlay != null) sleepOverlay.setVisibility(View.VISIBLE);
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = 0.001f;
            getWindow().setAttributes(lp);
        });
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "CatgirlDesk:SilentFaceCheck");
                wl.acquire(4500);
                silentCheckWakeLock = wl;
            }
        } catch (Exception e) {
            Log.w(TAG, "onBeginSilentCheck wakelock err: " + e.getMessage());
        }
    }

    @Override
    public void onEndSilentCheck(boolean faceFound) {
        silentCheckInProgress = false;
        PowerManager.WakeLock wl = silentCheckWakeLock;
        silentCheckWakeLock = null;
        if (wl != null && wl.isHeld()) {
            try { wl.release(); } catch (Exception ignored) {}
        }
        if (!faceFound && screenSleeping) {
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (sleepOverlay != null) sleepOverlay.setVisibility(View.VISIBLE);
            });
        }
    }

    @Override
    public void onRequestScreenSleep() {
        if (screenSleeping) return;
        screenSleeping = true;
        runOnUiThread(() -> {
            Log.i(TAG, "Entering TRUE hardware screen sleep (clearing FLAG_KEEP_SCREEN_ON -> display powers off)");
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (sleepOverlay != null) sleepOverlay.setVisibility(View.VISIBLE);
            if (webView != null) webView.onPause();
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = 0.001f;
            getWindow().setAttributes(lp);
            hideSystemUI();
        });
    }

    @Override
    public void onRequestScreenWake() {
        boolean wasSleeping = screenSleeping;
        screenSleeping = false;
        // Wake hardware display directly without root (works over lockscreen via showWhenLocked + turnScreenOn)
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
                        "CatgirlDesk:ScreenWake");
                wl.acquire(4000);
            }
        } catch (Exception ignored) {}

        runOnUiThread(() -> {
            if (wasSleeping) {
                Log.i(TAG, "Waking hardware display -> restoring CatgirlDesk & FLAG_KEEP_SCREEN_ON!");
            }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (sleepOverlay != null) sleepOverlay.setVisibility(View.GONE);
            if (webView != null) webView.onResume();
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = (currentBrightness > 0.05f) ? currentBrightness : 0.45f;
            getWindow().setAttributes(lp);
            hideSystemUI();
        });
    }

    private void initSensors() {
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sensorManager == null) return;
        lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT);
        proxSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE);
        rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        Log.i(TAG, "Sensors: light=" + (lightSensor != null)
                + " prox=" + (proxSensor != null)
                + " accel=" + (accelSensor != null)
                + " pressure=" + (pressureSensor != null)
                + " rot3d=" + (rotSensor != null));
    }

    @Override
    protected void onResume() {
        super.onResume();
        rotBaseInit = false;
        lastParX = 0f;
        lastParY = 0f;
        if (sensorManager != null) {
            if (lightSensor != null) sensorManager.registerListener(this, lightSensor, SensorManager.SENSOR_DELAY_NORMAL);
            if (proxSensor != null) sensorManager.registerListener(this, proxSensor, SensorManager.SENSOR_DELAY_NORMAL);
            if (accelSensor != null) sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI);
            if (pressureSensor != null) sensorManager.registerListener(this, pressureSensor, SensorManager.SENSOR_DELAY_NORMAL);
            if (rotSensor != null) sensorManager.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_UI);
        }
        // If user manually woke the phone (not our silent background face check), immediately dismiss black overlay!
        if (screenSleeping && !silentCheckInProgress) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isInteractive()) {
                Log.i(TAG, "User woke screen manually -> immediately restoring UI (single-tap wake)!");
                if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
                onRequestScreenWake();
            }
        }
    }

    @Override
    protected void onPause() {
        if (sensorManager != null) sensorManager.unregisterListener(this);
        super.onPause();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override
    public void onSensorChanged(SensorEvent event) {
        long now = System.currentTimeMillis();
        int type = event.sensor.getType();

        // 1. Ambient Light Sensor -> smooth eye-care auto-brightness + day/night theme state
        if (type == Sensor.TYPE_LIGHT) {
            float lux = event.values[0];
            smoothLux = (smoothLux < 0) ? lux : (smoothLux * 0.80f + lux * 0.20f);
            if (now - lastLuxDispatchMs > 1800) {
                lastLuxDispatchMs = now;
                if (!manualBrightness && !screenSleeping) {
                    float targetB = (float) Math.min(0.88, Math.max(0.08, 0.08 + 0.26 * Math.log10(1.0 + smoothLux)));
                    if (currentBrightness < 0 || Math.abs(targetB - currentBrightness) > 0.04f) {
                        currentBrightness = targetB;
                        final float b = targetB;
                        runOnUiThread(() -> {
                            WindowManager.LayoutParams lp = getWindow().getAttributes();
                            lp.screenBrightness = b;
                            getWindow().setAttributes(lp);
                        });
                    }
                }
                final int luxInt = Math.round(smoothLux);
                dispatchToWeb("{\"type\":\"lux\",\"lux\":" + luxInt + "}");
                sendSensorDirect("lux", luxInt);
            }
            return;
        }

        // 1b. Bosch BMP380 Barometric Pressure Sensor -> real atmospheric pressure (hPa) & weather trend
        if (type == Sensor.TYPE_PRESSURE) {
            float hpa = event.values[0];
            if (hpa > 500f && hpa < 1200f) {
                smoothPressureHpa = (smoothPressureHpa < 0) ? hpa : (smoothPressureHpa * 0.85f + hpa * 0.15f);
                if (now - lastPressureDispatchMs > 15000) {
                    lastPressureDispatchMs = now;
                    sendSensorDirect("pressure", Math.round(smoothPressureHpa * 10f));
                }
            }
            return;
        }

        // 1c. Game Rotation Vector -> zero-drift Gyroscope 3D Parallax
        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            if (!gyroParallaxEnabled || screenSleeping) return;
            if (now - lastParallaxDispatchMs < 50) return;
            SensorManager.getRotationMatrixFromVector(rotMat, event.values);
            SensorManager.getOrientation(rotMat, rotOri);
            // Landscape phone: rotOri[1] = pitch (left/right tilt), rotOri[2] = roll (up/down tilt)
            float pitch = rotOri[1];
            float roll = rotOri[2];
            if (!rotBaseInit) {
                basePitch = pitch;
                baseRoll = roll;
                rotBaseInit = true;
                return;
            }
            // Slowly adapt resting baseline so phone on stand naturally centers at (0,0)
            basePitch = basePitch * 0.96f + pitch * 0.04f;
            baseRoll = baseRoll * 0.96f + roll * 0.04f;
            float dx = Math.max(-1f, Math.min(1f, (pitch - basePitch) * 3.8f));
            float dy = Math.max(-1f, Math.min(1f, (roll - baseRoll) * 3.8f));
            if (Math.abs(dx - lastParX) > 0.015f || Math.abs(dy - lastParY) > 0.015f) {
                lastParX = dx;
                lastParY = dy;
                lastParallaxDispatchMs = now;
                dispatchToWeb(String.format(java.util.Locale.US, "{\"type\":\"parallax\",\"x\":%.3f,\"y\":%.3f}", dx, dy));
            }
            return;
        }

        // 2. Proximity Sensor -> Air-Wave Gesture
        if (type == Sensor.TYPE_PROXIMITY) {
            if (!airWaveEnabled) return;
            float dist = event.values[0];
            float maxRange = event.sensor.getMaximumRange();
            boolean isNear = dist < Math.min(4.0f, maxRange * 0.8f);
            if (isNear && !proxNear) {
                proxNear = true;
                proxNearStartMs = now;
            } else if (!isNear && proxNear) {
                proxNear = false;
                long dur = now - proxNearStartMs;
                if (dur >= 40 && dur <= 950 && (now - lastWaveMs > 250)) {
                    lastWaveMs = now;
                    pendingWaves++;
                    final int waveSnap = pendingWaves;
                    webView.postDelayed(() -> {
                        if (pendingWaves == waveSnap) {
                            int count = pendingWaves;
                            pendingWaves = 0;
                            if (count >= 2) {
                                Log.i(TAG, "Air-Wave DOUBLE -> toggle layout mode");
                                dispatchToWeb("{\"type\":\"air_wave_double\"}");
                            } else {
                                Log.i(TAG, "Air-Wave SINGLE -> stop/wave");
                                dispatchToWeb("{\"type\":\"air_wave_single\"}");
                            }
                        }
                    }, 520);
                }
            }
            return;
        }

        // 3. Accelerometer -> Desk Double-Tap silent wake & Pick-up Shake reaction
        if (type == Sensor.TYPE_ACCELEROMETER) {
            float x = event.values[0], y = event.values[1], z = event.values[2];
            if (!gravInit) {
                grav[0] = x; grav[1] = y; grav[2] = z;
                gravInit = true;
                return;
            }
            final float alpha = 0.86f;
            grav[0] = alpha * grav[0] + (1 - alpha) * x;
            grav[1] = alpha * grav[1] + (1 - alpha) * y;
            grav[2] = alpha * grav[2] + (1 - alpha) * z;

            // Face-Down Zen Sleep: laying phone flat face-down for 1.5s stops audio & sleeps display
            if (faceDownSleepEnabled && grav[2] < -8.6f) {
                if (faceDownStartMs == 0) faceDownStartMs = now;
                if (!faceDownSleeping && !screenSleeping && (now - faceDownStartMs) > 1500) {
                    faceDownSleeping = true;
                    Log.i(TAG, "Face-Down Zen Sleep triggered -> stopping audio & sleeping display");
                    if (hubServer != null) hubServer.addEventLog("sensor", "屏幕朝下扣放 -> 禅意息屏");
                    sendSensorDirect("air_stop", -1);
                    triggerHaptic("tick");
                    onRequestScreenSleep();
                }
                return;
            } else {
                faceDownStartMs = 0;
                if (faceDownSleeping && grav[2] > -4.0f) {
                    faceDownSleeping = false;
                    Log.i(TAG, "Picked up from Face-Down -> waking display!");
                    if (hubServer != null) hubServer.addEventLog("sensor", "拿起翻正 -> 自动唤醒");
                    if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
                    onRequestScreenWake();
                }
            }

            float lx = x - grav[0], ly = y - grav[1], lz = z - grav[2];
            float linMag = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);

            if (linMag > 12.5f && (now - lastShakeMs > 8000)) {
                lastShakeMs = now;
                firstTapMs = 0;
                Log.i(TAG, "Shake detected! mag=" + linMag);
                dispatchToWeb("{\"type\":\"shake\"}");
                sendSensorDirect("shake", -1);
                return;
            }

            if (doubleTapEnabled && linMag >= doubleTapThreshold && linMag <= 6.0f && (now - lastTapPeakMs > 130) && (now - lastDoubleTapMs > 3000)) {
                lastTapPeakMs = now;
                if (firstTapMs > 0 && (now - firstTapMs) >= 160 && (now - firstTapMs) <= 680) {
                    firstTapMs = 0;
                    lastDoubleTapMs = now;
                    Log.i(TAG, "Desk Double-Tap detected! mag=" + linMag);
                    if (hubServer != null) hubServer.addEventLog("sensor", String.format(java.util.Locale.US, "敲桌双击唤醒 (力度 %.2f)", linMag));
                    triggerHaptic("click");
                    dispatchToWeb("{\"type\":\"double_tap\"}");
                    sendSensorDirect("double_tap", -1);
                } else {
                    firstTapMs = now;
                }
            }
        }
    }

    private void dispatchToWeb(final String jsonPayload) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window.onNativeSensor&&window.onNativeSensor(" + jsonPayload + ");", null);
            }
        });
    }

    private void sendSensorDirect(final String ev, final int luxVal) {
        if (hubServer == null) return;
        new Thread(() -> {
            try {
                JSONObject j = new JSONObject().put("event", ev);
                if (luxVal >= 0) j.put("lux", luxVal);
                hubServer.handleSensorEventDirect(j);
            } catch (Exception ignored) {}
        }).start();
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    private void requestNeededPermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CAMERA,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, 101);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startAlwaysOnMic();
        }
        if (hubServer != null) {
            hubServer.startGpsTracking();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startAlwaysOnMic();
        }
        if (hubServer != null) {
            hubServer.startGpsTracking();
        }
    }

    private void startAlwaysOnMic() {
        if (listening) return;
        listening = true;
        micThread = new Thread(this::pcmDirectLoop, "AlwaysOnMicDirect");
        micThread.start();
    }

    /** Direct zero-overhead 16kHz PCM pipe from AudioRecord into in-APK VoiceDaemonManager. */
    private void pcmDirectLoop() {
        final int sampleRate = 16000;
        final int minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final int bufSize = Math.max(minBuf * 2, 4096);

        AudioRecord recorder;
        AcousticEchoCanceler aec = null;
        NoiseSuppressor ns = null;
        try {
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
            );
            int sessionId = recorder.getAudioSessionId();
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) aec.setEnabled(true);
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) ns.setEnabled(true);
            }
            recorder.startRecording();
            Log.i(TAG, "Direct PCM mic stream started (AEC=" + (aec != null) + ", NS=" + (ns != null) + ")");
        } catch (Exception e) {
            Log.e(TAG, "AudioRecord init failed", e);
            listening = false;
            return;
        }

        byte[] pcmBuf = new byte[1024];
        while (listening) {
            int off = 0;
            while (off < pcmBuf.length && listening) {
                int n = recorder.read(pcmBuf, off, pcmBuf.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off > 0 && hubServer != null) {
                hubServer.onMicPcm(pcmBuf, off);
            }
        }

        try {
            if (aec != null) aec.release();
            if (ns != null) ns.release();
            recorder.stop();
            recorder.release();
        } catch (Exception ignored) {}
    }

    public class AndroidCtrlBridge {
        @JavascriptInterface
        public void setBrightness(final int percent) {
            runOnUiThread(() -> {
                if (percent < 0) {
                    manualBrightness = false;
                    currentBrightness = -1f;
                    Log.i(TAG, "Voice ctrl: brightness -> AUTO");
                    return;
                }
                manualBrightness = true;
                int clamped = Math.max(2, Math.min(100, percent));
                float b = clamped / 100.0f;
                currentBrightness = b;
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = b;
                getWindow().setAttributes(lp);
                Log.i(TAG, "Voice ctrl: brightness -> " + clamped + "%");
            });
        }

        @JavascriptInterface
        public void setVolume(final int percent) {
            runOnUiThread(() -> {
                try {
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    if (am == null) return;
                    int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int clamped = Math.max(0, Math.min(100, percent));
                    int target = (int) Math.round(maxVol * (clamped / 100.0));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
                    Log.i(TAG, "Voice ctrl: volume -> " + clamped + "% (" + target + "/" + maxVol + ")");
                } catch (Exception e) {
                    Log.w(TAG, "setVolume error: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void haptic(final String style) {
            triggerHaptic(style);
        }
    }

    private void triggerHaptic(String style) {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int eff = "click".equals(style) ? VibrationEffect.EFFECT_CLICK
                        : ("heavy".equals(style) ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_TICK);
                v.vibrate(VibrationEffect.createPredefined(eff));
            } else {
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) {}
    }

    /** Capture current window GPU surface directly into RAM JPEG (zero disk storage). */
    public byte[] captureScreenJpeg() {
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) return null;
        final int w = decor.getWidth();
        final int h = decor.getHeight();
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final CountDownLatch latch = new CountDownLatch(1);
        final int[] copyRes = {-1};
        try {
            PixelCopy.request(getWindow(), bmp, result -> {
                copyRes[0] = result;
                latch.countDown();
            }, new Handler(Looper.getMainLooper()));
            latch.await(2500, TimeUnit.MILLISECONDS);
            if (copyRes[0] != PixelCopy.SUCCESS) {
                bmp.recycle();
                return null;
            }
            // Downscale gently if > 1280px wide for fast LAN transfer
            Bitmap outBmp = bmp;
            if (w > 1280) {
                int nh = Math.max(1, (int) (h * (1280.0 / w)));
                outBmp = Bitmap.createScaledBitmap(bmp, 1280, nh, true);
                bmp.recycle();
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(131072);
            outBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos);
            outBmp.recycle();
            return baos.toByteArray();
        } catch (Exception e) {
            try { bmp.recycle(); } catch (Exception ignored) {}
            Log.w(TAG, "captureScreenJpeg error: " + e.getMessage());
            return null;
        }
    }

    @Override
    protected void onDestroy() {
        listening = false;
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
        }
        if (faceWatcher != null) faceWatcher.stop();
        if (hubServer != null) hubServer.stop();
        super.onDestroy();
    }
}
