package com.xiaoyu.catgirldesk;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-contained pure-Java HTTP/1.1 + WebSocket AI Companion Hub running inside CatgirlDesk APK.
 * Full feature parity with server.py:
 * - Static asset serving with HTTP 206 Range support for smooth WebM video loops
 * - /ws/ui WebSocket for streaming text, 24kHz PCM chunks, wake/vad/rms/action/device_ctrl
 * - DeepSeek-V4.1-Flash streaming chat + 10 tools + DeepSeek Official WS PCM TTS + MiMo-V2.5-TTS
 * - 8 pre-synthesized wake MP3s + adaptive 5s listening window + single-turn auto-pause
 * - Native Android Battery/RAM/Storage telemetry (zero Root, zero Termux!)
 */
public class LocalHubServer implements VoiceDaemonManager.EventListener {
    private static final String TAG = "LocalHubServer";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final TimeZone CST = TimeZone.getTimeZone("Asia/Shanghai");

    private static final Pattern WAKE_PAT_1 = Pattern.compile("小[鱼余雨宇玉语羽郁][小]*[鱼余雨宇玉语羽郁]?");
    private static final Pattern WAKE_PAT_2 = Pattern.compile("xiao\\s*yu", Pattern.CASE_INSENSITIVE);
    private static final Pattern SENTENCE_END_RE = Pattern.compile("[。！？!?；;\\n]");
    private static final Pattern FIRST_CLAUSE_RE = Pattern.compile("[，,、。！？!?；;\\n]");

    private static final String[][] WAKE_RESPONSES = {
            {"我在！", "wake_01.mp3", "0.9"},
            {"嗯？叫我啦！", "wake_02.mp3", "1.5"},
            {"在呢在呢，请说！", "wake_03.mp3", "2.5"},
            {"小鱼收到，怎么啦？", "wake_04.mp3", "1.9"},
            {"来啦来啦！", "wake_05.mp3", "1.4"},
            {"我在听哦，主人！", "wake_06.mp3", "1.8"},
            {"嗯哼，有什么事呀？", "wake_07.mp3", "2.7"},
            {"随时待命，说吧！", "wake_08.mp3", "2.0"},
    };

    private static final String[] WEEKDAYS_CN = {"", "周日", "周一", "周二", "周三", "周四", "周五", "周六"};

    private final Context context;
    private final int port;
    private final File ttsCacheDir;
    private final File memoryDir;
    private final File notesDir;
    private final File configFile;
    private final File sessionFile;
    private final File remindersFile;
    private final File staticOverrideDir;
    private final File speakersFile;
    private final File facesFile;
    private final File gpsCacheFile;
    private static final int CONTEXT_LIMIT_TOKENS = 1_000_000;
    private static final int COMPACT_THRESHOLD_TOKENS = 750_000; // 75% of 1M

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private final ExecutorService httpPool = Executors.newCachedThreadPool();
    private final ExecutorService replyPool = Executors.newCachedThreadPool();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final CopyOnWriteArraySet<UiWsClient> uiClients = new CopyOnWriteArraySet<>();

    public interface ScreenshotProvider {
        byte[] captureJpeg();
    }

    public interface SensorConfigListener {
        void onSensorConfigChanged(JSONObject sensorsCfg);
    }

    private VoiceDaemonManager voiceDaemon;
    private FacePresenceWatcher faceWatcher;
    private Runnable onWakeScreenCallback;
    private Runnable onSleepScreenCallback;
    private ScreenshotProvider screenshotProvider;
    private SensorConfigListener sensorConfigListener;
    private volatile boolean networkOnline = true;
    private final java.util.LinkedList<JSONObject> eventLogs = new java.util.LinkedList<>();

    public void setSensorConfigListener(SensorConfigListener l) {
        this.sensorConfigListener = l;
        if (l != null) l.onSensorConfigChanged(getSensorsConfig());
    }

    public JSONObject getSensorsConfig() {
        JSONObject s = cfg.optJSONObject("sensors");
        JSONObject out = new JSONObject();
        try {
            out.put("double_tap_enabled", s == null || s.optBoolean("double_tap_enabled", true));
            out.put("double_tap_sensitivity", s != null ? s.optString("double_tap_sensitivity", "medium") : "medium");
            out.put("air_wave_enabled", s == null || s.optBoolean("air_wave_enabled", true));
            out.put("face_down_sleep_enabled", s == null || s.optBoolean("face_down_sleep_enabled", true));
            out.put("gyro_parallax_enabled", s == null || s.optBoolean("gyro_parallax_enabled", true));
        } catch (Exception ignored) {}
        return out;
    }

    public void addEventLog(String cat, String msg) {
        try {
            JSONObject row = new JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000L)
                    .put("time", formatCst("HH:mm:ss"))
                    .put("cat", cat)
                    .put("msg", msg);
            synchronized (eventLogs) {
                eventLogs.addFirst(row);
                while (eventLogs.size() > 120) eventLogs.removeLast();
            }
        } catch (Exception ignored) {}
    }

    public void setNetworkOnline(boolean online) {
        boolean prev = this.networkOnline;
        this.networkOnline = online;
        if (prev != online) {
            addEventLog("net", online ? "Wi-Fi 网络已恢复，自动刷新天气与服务" : "检测到网络断开，已切换离线兜底模式");
            try {
                broadcastUi(new JSONObject().put("type", "network").put("online", online));
            } catch (Exception ignored) {}
            if (online) {
                httpPool.execute(this::refreshWeather);
                httpPool.execute(this::refreshBalance);
            }
        }
    }
    private JSONObject cfg;
    private final Random rng = new Random();
    private int lastWakeIdx = -1;

    // Live runtime state
    private volatile String character = "deepseek";
    private volatile String voiceId = "ds_stella";
    private volatile String action = "lean";
    private volatile double awakeUntilSec = 0.0;
    private volatile double lastWakeSec = 0.0;
    private volatile boolean isSpeaking = false;
    private volatile boolean pendingFollowUpListen = false;
    private volatile double muteMicUntilSec = 0.0;
    private volatile double speechMaxEndSec = 0.0;
    private volatile double lastReplyTsSec = 0.0;
    private static final byte[] SILENCE_1024 = new byte[1024];
    private volatile int lux = -1;
    private volatile double pressureHpa = -1.0;
    private volatile int brightnessPct = 55;
    private volatile int volumePct = 65;
    private volatile String lastReply = "晚上好！喊一声“小鱼小鱼”就能直接和我聊天哦~";
    private volatile String extractStatus = null;
    private volatile long lastRmsBroadcastMs = 0;

    private volatile JSONObject balanceObj = new JSONObject();
    private volatile JSONObject weatherObj = new JSONObject();
    private final List<JSONObject> chatHistory = Collections.synchronizedList(new ArrayList<>());
    private volatile String rollingSummary = "";
    private final CopyOnWriteArrayList<Reminder> reminders = new CopyOnWriteArrayList<>();

    // Live Token & Prefix-Cache Usage Telemetry
    private volatile long totalTurns = 0;
    private volatile long totalPromptTokens = 0;
    private volatile long totalCacheHitTokens = 0;
    private volatile long totalCompletionTokens = 0;
    private volatile int lastPromptTokens = 0;
    private volatile int lastCacheHitTokens = 0;
    private volatile int lastCompletionTokens = 0;
    private volatile int lastMemoryHits = 0;

    private final AtomicInteger currentTurnId = new AtomicInteger(0);
    private volatile Future<?> currentReplyFuture = null;
    private volatile DeepSeekWsTtsClient activeTtsWs = null;
    private volatile boolean wasAwake = false;
    private int pollerTick = 0;

    // Presence-Aware Smart Care & Auto Daily Memory Distillation state
    private volatile long continuousSeatedStartSec = 0L;
    private volatile long lastSitCareSec = 0L;
    private volatile long awaySinceSec = 0L;
    private volatile long lastReturnGreetSec = 0L;
    private volatile double prevWeatherTemp = Double.NaN;
    private volatile int prevWeatherCode = -1;
    private volatile long lastWeatherCareSec = 0L;
    private volatile String lastDistillDate = "";
    private volatile int lastDistillMsgCount = 0;
    private volatile boolean distillingMemory = false;

    // Local 3D-Speaker Voiceprint Identification state
    private final Map<String, List<float[]>> speakerProfiles = new HashMap<>();
    private volatile String enrollingSpeaker = null;
    private volatile int enrollingRemaining = 0;
    private volatile int enrollingTotal = 3;
    private volatile String lastSpeakerName = "";
    private volatile double lastSpeakerScore = 0.0;

    // Local SFace 128-dim Face Recognition state
    private final Map<String, List<float[]>> faceProfiles = new HashMap<>();
    private volatile String lastFaceName = "";
    private volatile double lastFaceScore = 0.0;
    private volatile long lastFaceIdentifiedAt = 0L;

    // Real-time Android GPS Location state (replaces preset city)
    private volatile double gpsLat = Double.NaN;
    private volatile double gpsLon = Double.NaN;
    private volatile String gpsCity = "";
    private volatile String gpsProvider = "none";
    private volatile float gpsAccuracy = -1f;
    private volatile long gpsUpdatedAt = 0L;
    private LocationManager locationManager;
    private LocationListener gpsListener;
    private volatile boolean gpsStarted = false;

    private static class Reminder {
        final String id;
        final long dueSec;
        final String message;
        volatile boolean fired = false;

        Reminder(String id, long dueSec, String message) {
            this.id = id;
            this.dueSec = dueSec;
            this.message = message;
        }
    }

    public LocalHubServer(Context context, int port) {
        this.context = context.getApplicationContext();
        this.port = port;
        this.ttsCacheDir = new File(this.context.getCacheDir(), "tts_cache");
        this.memoryDir = new File(this.context.getFilesDir(), "memory");
        this.notesDir = new File(this.context.getFilesDir(), "notes");
        this.configFile = new File(this.context.getFilesDir(), "config.json");
        this.sessionFile = new File(this.context.getFilesDir(), "session_history.json");
        this.remindersFile = new File(this.context.getFilesDir(), "reminders.json");
        this.staticOverrideDir = new File(this.context.getFilesDir(), "static_override");
        this.speakersFile = new File(this.context.getFilesDir(), "speakers.json");
        this.facesFile = new File(this.context.getFilesDir(), "faces.json");
        this.gpsCacheFile = new File(this.context.getFilesDir(), "gps_cache.json");
        if (!ttsCacheDir.exists()) ttsCacheDir.mkdirs();
        if (!memoryDir.exists()) memoryDir.mkdirs();
        if (!notesDir.exists()) notesDir.mkdirs();
        if (!staticOverrideDir.exists()) staticOverrideDir.mkdirs();

        loadConfig();
        loadSessionHistory();
        loadReminders();
        loadSpeakers();
        loadFaces();
        loadGpsCache();
        pruneTtsCache();
        initDefaultState();
        this.voiceDaemon = new VoiceDaemonManager(this.context, this);
    }

    public void setScreenshotProvider(ScreenshotProvider provider) {
        this.screenshotProvider = provider;
    }

    public void setFaceWatcher(FacePresenceWatcher watcher, Runnable onWakeScreen, Runnable onSleepScreen) {
        this.faceWatcher = watcher;
        this.onWakeScreenCallback = onWakeScreen;
        this.onSleepScreenCallback = onSleepScreen;
        if (this.faceWatcher != null) {
            this.faceWatcher.setResultListener(this::onPresenceResult);
            if (cfg != null) {
                this.faceWatcher.updateConfig(
                        cfg.optBoolean("presence_enabled", true),
                        cfg.optInt("presence_interval_min", 1),
                        cfg.optInt("presence_misses_to_sleep", 2)
                );
            }
        }
    }

    private String buildGreetingByHour() {
        int h = Calendar.getInstance(CST).get(Calendar.HOUR_OF_DAY);
        if (h >= 5 && h < 11) return "早上好！喊一声“小鱼小鱼”就能直接和我聊天哦~";
        if (h >= 11 && h < 14) return "中午好！喊一声“小鱼小鱼”就能直接和我聊天哦~";
        if (h >= 14 && h < 18) return "下午好！喊一声“小鱼小鱼”就能直接和我聊天哦~";
        if (h >= 18 && h < 23) return "晚上好！喊一声“小鱼小鱼”就能直接和我聊天哦~";
        return "夜深啦！喊一声“小鱼小鱼”就能直接和我聊天哦~";
    }

    private void initDefaultState() {
        try {
            lastReply = buildGreetingByHour();
            balanceObj = new JSONObject()
                    .put("ok", false).put("currency", "CNY").put("total", "--.--")
                    .put("available", true).put("updated_at", 0);
            String city = !gpsCity.isEmpty() ? gpsCity : "GPS定位中";
            weatherObj = new JSONObject()
                    .put("ok", false).put("city", city).put("temp", "--")
                    .put("humidity", "--").put("code", 0).put("desc", "晴").put("updated_at", 0);
            String defVoice = cfg.optString("default_voice", "ds_stella");
            if (isValidVoice(defVoice)) voiceId = defVoice;
        } catch (Exception ignored) {}
    }

    private void loadConfig() {
        try {
            if (!configFile.exists()) {
                try (InputStream is = context.getAssets().open("config.default.json");
                     FileOutputStream fos = new FileOutputStream(configFile)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
                }
            }
            cfg = new JSONObject(readFileText(configFile));
        } catch (Exception e) {
            Log.w(TAG, "loadConfig fallback: " + e.getMessage());
            cfg = new JSONObject();
        }
    }

    public void start() throws IOException {
        if (running) return;
        running = true;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress("0.0.0.0", port));
        Log.i(TAG, "Standalone CatgirlDesk Hub listening on http://0.0.0.0:" + port);

        Thread acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket s = serverSocket.accept();
                    s.setTcpNoDelay(true);
                    httpPool.execute(() -> handleConnection(s));
                } catch (IOException e) {
                    if (running) Log.w(TAG, "accept error: " + e.getMessage());
                }
            }
        }, "HubAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        voiceDaemon.start();
        scheduler.scheduleWithFixedDelay(this::backgroundTick, 0, 500, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        running = false;
        cancelCurrentReply();
        if (voiceDaemon != null) voiceDaemon.stop();
        if (locationManager != null && gpsListener != null) {
            try { locationManager.removeUpdates(gpsListener); } catch (Exception ignored) {}
        }
        scheduler.shutdownNow();
        for (UiWsClient c : uiClients) c.close();
        uiClients.clear();
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        httpPool.shutdownNow();
        replyPool.shutdownNow();
    }

    /** Called directly by MainActivity's AudioRecord loop (zero TCP/WS overhead!). */
    public void onMicPcm(byte[] pcm, int len) {
        long nowMs = System.currentTimeMillis();
        double nowSec = nowMs / 1000.0;
        // Auto-release speaking flag if WebView playback_done was ever missed
        if (isSpeaking && speechMaxEndSec > 0 && nowSec > speechMaxEndSec) {
            isSpeaking = false;
            muteMicUntilSec = nowSec + 0.4;
        }
        // Anti-echo half-duplex gate: feed pure silence to voice_daemon while speaker is playing + 0.45s reverb tail!
        if (isSpeaking || nowSec < muteMicUntilSec) {
            if (voiceDaemon != null) {
                voiceDaemon.feedPcm(SILENCE_1024, Math.min(len, SILENCE_1024.length));
            }
            return;
        }
        if (voiceDaemon != null) {
            voiceDaemon.feedPcm(pcm, len);
        }
        if (nowMs - lastRmsBroadcastMs > 100 && nowSec < awakeUntilSec && len >= 64) {
            lastRmsBroadcastMs = nowMs;
            int step = Math.max(2, len / 64);
            long acc = 0;
            int cnt = 0;
            for (int i = 0; i + 1 < len; i += step * 2) {
                int lo = pcm[i] & 0xFF;
                int hi = pcm[i + 1];
                short sample = (short) ((hi << 8) | lo);
                acc += Math.abs(sample);
                cnt++;
            }
            double lvl = Math.min(1.0, (acc / (double) Math.max(1, cnt)) / 4000.0);
            try {
                broadcastUi(new JSONObject().put("type", "rms").put("level", Math.round(lvl * 100.0) / 100.0));
            } catch (Exception ignored) {}
        }
    }

    // ==================== VoiceDaemonManager.EventListener ====================
    @Override
    public void onExtractProgress(String status) {
        extractStatus = status;
        try {
            broadcastUi(new JSONObject().put("type", "state").put("awake", false).put("mic_status", status));
        } catch (Exception ignored) {}
    }

    @Override
    public void onReady() {
        extractStatus = null;
        try {
            broadcastUi(new JSONObject().put("type", "state").put("awake", false).put("mic_status", "喊“小鱼小鱼”唤醒"));
        } catch (Exception ignored) {}
    }

    @Override
    public void onWake(float[] embedding) {
        if (enrollingSpeaker != null && !enrollingSpeaker.isEmpty()) {
            Log.i(TAG, "[SpeakerID] Ignoring wake chime while enrolling " + enrollingSpeaker);
            return;
        }
        boolean hasEnrolled;
        synchronized (speakerProfiles) {
            hasEnrolled = !speakerProfiles.isEmpty();
        }
        if (hasEnrolled && cfg.optBoolean("speaker_strict_mode", false) && embedding != null && embedding.length > 0) {
            SpeakerMatchResult mr = matchSpeaker(embedding);
            double threshold = cfg.optDouble("speaker_threshold", 0.56);
            if (mr.score < threshold) {
                lastSpeakerName = "陌生人";
                lastSpeakerScore = mr.score;
                Log.i(TAG, String.format(Locale.US, "[SpeakerID] Strict mode: blocked wake from non-enrolled voice (best=%s score=%.3f < %.2f)",
                        mr.name, mr.score, threshold));
                return;
            }
            lastSpeakerName = mr.name;
            lastSpeakerScore = mr.score;
            Log.i(TAG, String.format(Locale.US, "[SpeakerID] Wake verified: %s (score=%.3f)", mr.name, mr.score));
        }
        triggerWakeResponse();
    }

    @Override
    public void onWakeCmdHint() {
        // User said "小鱼小鱼" and kept speaking continuously in one breath -> light up UI silently without cutting off mic!
        if (onWakeScreenCallback != null) onWakeScreenCallback.run();
        if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
        double nowSec = System.currentTimeMillis() / 1000.0;
        awakeUntilSec = Math.max(awakeUntilSec, nowSec + 8.0);
        Log.i(TAG, "[WakeCmd] Continuous wake+command detected -> listening silently without cutting off!");
        broadcastState(true, "连说指令聆听中…");
    }

    @Override
    public void onVadStart() {
        double nowSec = System.currentTimeMillis() / 1000.0;
        if (nowSec < awakeUntilSec) {
            awakeUntilSec = Math.max(awakeUntilSec, nowSec + 4.5);
            try {
                broadcastUi(new JSONObject().put("type", "vad").put("active", true));
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onAsr(String text, int ms, double rms, float[] embedding) {
        if (text == null || text.trim().isEmpty()) return;
        double nowSec = System.currentTimeMillis() / 1000.0;
        // Layer-2 Anti-echo guard: drop ASR if speaker is active or text heavily overlaps lastReply
        if (isSpeaking || nowSec < muteMicUntilSec) {
            Log.i(TAG, "[AntiEcho] Ignored ASR during playback: " + text);
            return;
        }
        if (isSelfEcho(text, nowSec)) {
            Log.i(TAG, "[AntiEcho] Dropped self-echo matching lastReply: " + text);
            return;
        }

        // Handle active speaker voiceprint enrollment mode (guided multi-sample 1/3 -> 2/3 -> 3/3)
        String enrollTarget = enrollingSpeaker;
        if (enrollTarget != null && !enrollTarget.isEmpty()) {
            if (embedding != null && embedding.length > 0) {
                int count = addSpeakerEmbedding(enrollTarget, embedding);
                int rem = Math.max(0, enrollingRemaining - 1);
                enrollingRemaining = rem;
                int doneIdx = Math.max(1, enrollingTotal - rem);
                String okMsg;
                if (rem > 0) {
                    okMsg = "已录入「" + enrollTarget + "」声纹 (" + doneIdx + "/" + enrollingTotal + ")，请再说一句…";
                    Log.i(TAG, "[SpeakerID] " + okMsg + " (text=" + text + ")");
                    lastReply = okMsg;
                    try {
                        broadcastUi(new JSONObject().put("type", "wake").put("reply", okMsg).put("audio_url", JSONObject.NULL));
                        broadcastState(true, okMsg);
                    } catch (Exception ignored) {}
                } else {
                    enrollingSpeaker = null;
                    okMsg = "「" + enrollTarget + "」声纹录入完成（" + enrollingTotal + "/" + enrollingTotal + "，共 " + count + " 条样本）！";
                    Log.i(TAG, "[SpeakerID] " + okMsg + " (text=" + text + ")");
                    lastReply = okMsg;
                    try {
                        broadcastUi(new JSONObject().put("type", "wake").put("reply", okMsg).put("audio_url", JSONObject.NULL));
                        broadcastState(false, "喊“小鱼小鱼”唤醒");
                    } catch (Exception ignored) {}
                }
                return;
            } else {
                Log.i(TAG, "[SpeakerID] Utterance too short for voiceprint enrollment, waiting for a longer sentence...");
                return;
            }
        }

        // Local 3D-Speaker Verification / Identification
        boolean hasEnrolled;
        synchronized (speakerProfiles) {
            hasEnrolled = !speakerProfiles.isEmpty();
        }
        String matchedSpeaker = "";
        double matchedScore = 0.0;
        if (hasEnrolled && embedding != null && embedding.length > 0) {
            SpeakerMatchResult mr = matchSpeaker(embedding);
            matchedSpeaker = mr.name;
            matchedScore = mr.score;
            double threshold = cfg.optDouble("speaker_threshold", 0.56);
            if (matchedScore < threshold) {
                matchedSpeaker = "";
            }
            lastSpeakerName = matchedSpeaker.isEmpty() ? "陌生人" : matchedSpeaker;
            lastSpeakerScore = matchedScore;
            Log.i(TAG, String.format(Locale.US, "[SpeakerID] speaker=%s score=%.3f (th=%.2f) text=%s",
                    lastSpeakerName, matchedScore, threshold, text));
            addEventLog("speaker", String.format(Locale.US, "声纹=%s (%.3f/%.2f) %s",
                    lastSpeakerName, matchedScore, threshold, text.length() > 28 ? text.substring(0, 28) + "…" : text));
            if (cfg.optBoolean("speaker_strict_mode", false) && matchedSpeaker.isEmpty()) {
                Log.i(TAG, "[SpeakerID] Strict mode: ignored non-enrolled speaker -> " + text);
                return;
            }
        }

        boolean isAwake = nowSec < awakeUntilSec;
        boolean matchedWake = WAKE_PAT_1.matcher(text).find() || WAKE_PAT_2.matcher(text).find();

        if (matchedWake) {
            String rem = WAKE_PAT_1.matcher(text).replaceAll("");
            rem = WAKE_PAT_2.matcher(rem).replaceAll("");
            rem = rem.replaceAll("^[ ，。！？,.!?呀啊呢哦]+|[ ，。！？,.!?呀啊呢哦]+$", "");
            if (rem.length() <= 1) {
                if (nowSec - lastWakeSec < 2.5) return;
                triggerWakeResponse();
            } else {
                Log.i(TAG, "Wake+Cmd (" + ms + "ms, rms=" + rms + ", spk=" + lastSpeakerName + "): " + rem);
                awakeUntilSec = 0.0;
                broadcastState(false, "喊“小鱼小鱼”唤醒");
                startAgentReplyAsync(rem, null);
            }
        } else if (isAwake) {
            String clean = text.replaceAll("[，。！？,.!?\\s嗯啊哦呃哼哈唉]", "");
            if (clean.length() < 2) return;
            Log.i(TAG, "Valid Utterance (" + ms + "ms, rms=" + rms + ", spk=" + lastSpeakerName + "): " + text + " -> pausing ASR");
            awakeUntilSec = 0.0;
            broadcastState(false, "喊“小鱼小鱼”唤醒");
            startAgentReplyAsync(text, null);
        }
    }

    private boolean isSelfEcho(String asrText, double nowSec) {
        if (nowSec - lastReplyTsSec > 18.0 || lastReply == null || lastReply.isEmpty()) return false;
        String a = asrText.replaceAll("[\\s，。！？,.!?~喵呀啊呢哦~]+", "");
        String b = lastReply.replaceAll("[\\s，。！？,.!?~喵呀啊呢哦~]+", "");
        if (a.length() < 3 || b.length() < 3) return false;
        int hits = 0;
        for (int i = 0; i < a.length(); i++) {
            if (b.indexOf(a.charAt(i)) >= 0) hits++;
        }
        return (hits / (double) a.length()) >= 0.55;
    }

    private void triggerWakeResponse() {
        if (onWakeScreenCallback != null) onWakeScreenCallback.run();
        if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
        double nowSec = System.currentTimeMillis() / 1000.0;
        cancelCurrentReply();

        int idx;
        synchronized (rng) {
            List<Integer> cands = new ArrayList<>();
            for (int i = 0; i < WAKE_RESPONSES.length; i++) {
                if (i != lastWakeIdx) cands.add(i);
            }
            idx = cands.get(rng.nextInt(cands.size()));
            lastWakeIdx = idx;
        }
        String replyText = WAKE_RESPONSES[idx][0];
        String fname = WAKE_RESPONSES[idx][1];
        double dur = Double.parseDouble(WAKE_RESPONSES[idx][2]);
        String audioUrl = "/static/assets/sfx/" + fname;

        // Smart mute duration: unmute 0.5s BEFORE the wake MP3 ends so user's first word is never clipped!
        double muteDur = Math.max(0.45, dur - 0.50);
        awakeUntilSec = nowSec + muteDur + 5.0;
        lastWakeSec = nowSec;
        lastReply = replyText;
        lastReplyTsSec = nowSec;
        isSpeaking = false; // Wake clip uses exact muteMicUntilSec timer instead of waiting for late playback_done
        speechMaxEndSec = 0.0;
        muteMicUntilSec = nowSec + muteDur;
        Log.i(TAG, "<50ms KWS WAKE -> " + replyText + " (" + audioUrl + ", dur=" + dur + "s, unmute_at=" + String.format(Locale.US, "%.2fs", muteDur) + ")");
        try {
            broadcastUi(new JSONObject().put("type", "stop_audio"));
            broadcastUi(new JSONObject()
                    .put("type", "wake")
                    .put("reply", replyText)
                    .put("audio_url", audioUrl)
                    .put("rate", 1.05)
                    .put("unmute_ms", Math.round(muteDur * 1000.0)));
            broadcastState(true, "正在听你说话（5秒）…");
        } catch (Exception ignored) {}
    }

    // ==================== Background Poller ====================
    private void backgroundTick() {
        try {
            if (pollerTick % 60 == 0) {
                httpPool.execute(this::refreshBalance);
            }
            if (pollerTick % 480 == 0) {
                httpPool.execute(this::refreshWeather);
            }
            if (pollerTick > 0 && pollerTick % 3600 == 0) {
                httpPool.execute(this::pruneTtsCache);
            }
            long nowSecLong = System.currentTimeMillis() / 1000L;
            boolean remChanged = false;
            for (Reminder rem : reminders) {
                if (!rem.fired && rem.dueSec <= nowSecLong) {
                    rem.fired = true;
                    remChanged = true;
                    httpPool.execute(() -> {
                        String msg = "提醒：" + rem.message;
                        String audio = synthesizeTts("主人，时间到啦！" + rem.message, voiceId);
                        try {
                            broadcastUi(new JSONObject().put("type", "wake").put("reply", msg).put("audio_url", audio));
                        } catch (Exception ignored) {}
                    });
                }
            }
            if (remChanged) saveReminders();

            boolean isAwake = (System.currentTimeMillis() / 1000.0) < awakeUntilSec;
            if (wasAwake && !isAwake) {
                Log.i(TAG, "5s listening timeout -> stopped listening");
                broadcastState(false, "喊“小鱼小鱼”唤醒");
            }
            wasAwake = isAwake;

            Calendar cal = Calendar.getInstance(CST);
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int minute = cal.get(Calendar.MINUTE);
            if (pollerTick % 144 == 0 && (hour >= 23 || hour < 5) && "lean".equals(action)) {
                broadcastUi(new JSONObject().put("type", "action").put("action", "drowsy"));
            }
            // Nightly auto daily memory distillation at 23:30 CST
            if (pollerTick % 120 == 0 && hour == 23 && minute >= 30 && !distillingMemory) {
                String today = formatCst("yyyy-MM-dd");
                if (!today.equals(lastDistillDate) && chatHistory.size() >= lastDistillMsgCount + 4) {
                    lastDistillDate = today;
                    httpPool.execute(() -> distillDailyMemory(false));
                }
            }
            pollerTick++;
        } catch (Exception e) {
            Log.w(TAG, "poller tick err: " + e.getMessage());
        }
    }

    private void refreshBalance() {
        String apiKey = cfg.optString("deepseek_api_key", "");
        if (apiKey.isEmpty()) return;
        String base = cfg.optString("deepseek_base_url", "https://api.deepseek.com").replaceAll("/+$", "");
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/user/balance").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            if (conn.getResponseCode() == 200) {
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                JSONArray infos = data.optJSONArray("balance_infos");
                JSONObject info = (infos != null && infos.length() > 0) ? infos.optJSONObject(0) : new JSONObject();
                balanceObj = new JSONObject()
                        .put("ok", true)
                        .put("currency", info.optString("currency", "CNY"))
                        .put("total", info.optString("total_balance", "0.00"))
                        .put("available", data.optBoolean("is_available", false))
                        .put("updated_at", System.currentTimeMillis() / 1000L);
            }
            conn.disconnect();
        } catch (Exception e) {
            Log.w(TAG, "refreshBalance error: " + e.getMessage());
        }
    }

    private void refreshWeather() {
        try {
            if (Double.isNaN(gpsLat) || Double.isNaN(gpsLon)) {
                startGpsTracking();
                if (Double.isNaN(gpsLat) || Double.isNaN(gpsLon)) {
                    resolveIpLocationFallback();
                }
                if (Double.isNaN(gpsLat) || Double.isNaN(gpsLon)) {
                    Log.i(TAG, "[GPS] Waiting for GPS/IP location fix before fetching weather...");
                    return;
                }
            }
            double lat = gpsLat;
            double lon = gpsLon;
            if (gpsCity.isEmpty()) {
                String resolved = reverseGeocodeCity(lat, lon);
                if (!resolved.isEmpty()) {
                    gpsCity = resolved;
                    saveGpsCache();
                }
            }
            String city = !gpsCity.isEmpty() ? gpsCity : String.format(Locale.US, "%.2f,%.2f", lat, lon);
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                    + "&current=temperature_2m,relative_humidity_2m,weather_code&timezone=Asia%2FShanghai";
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            if (conn.getResponseCode() == 200) {
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                JSONObject cur = data.optJSONObject("current");
                if (cur != null) {
                    int code = cur.optInt("weather_code", 0);
                    double tempVal = cur.optDouble("temperature_2m", 0);
                    String desc = wmoToCn(code);
                    weatherObj = new JSONObject()
                            .put("ok", true)
                            .put("city", city)
                            .put("temp", Math.round(tempVal) + "°C")
                            .put("humidity", Math.round(cur.optDouble("relative_humidity_2m", 0)) + "%")
                            .put("code", code)
                            .put("desc", desc)
                            .put("updated_at", System.currentTimeMillis() / 1000L);
                    checkWeatherShiftCare(city, tempVal, code, desc);
                }
            }
            conn.disconnect();
        } catch (Exception e) {
            Log.w(TAG, "refreshWeather error: " + e.getMessage());
        }
    }

    private static String wmoToCn(int code) {
        if (code == 0) return "晴";
        if (code <= 3) return "多云";
        if (code <= 48) return "有雾";
        if (code <= 67 || (code >= 80 && code <= 82)) return "小雨";
        if (code <= 77 || code >= 85) return "下雪";
        return "雷雨";
    }

    // ==================== Native Android Hardware Telemetry (Zero Root!) ====================
    private JSONObject readBatteryInfo() {
        JSONObject res = new JSONObject();
        try {
            Intent intent = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = intent != null ? intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
            int scale = intent != null ? intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
            int cap = (level >= 0 && scale > 0) ? (level * 100 / scale) : 50;
            int tempRaw = intent != null ? intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) : 300;
            int stCode = intent != null ? intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
            boolean plugged = intent != null && intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            String stStr = "Unknown";
            if (stCode == BatteryManager.BATTERY_STATUS_CHARGING) stStr = "Charging";
            else if (stCode == BatteryManager.BATTERY_STATUS_DISCHARGING) stStr = "Discharging";
            else if (stCode == BatteryManager.BATTERY_STATUS_NOT_CHARGING) stStr = "Not charging";
            else if (stCode == BatteryManager.BATTERY_STATUS_FULL) stStr = "Full";

            double currMa = 0.0;
            BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                int currRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                if (currRaw != Integer.MIN_VALUE && currRaw != Integer.MAX_VALUE) {
                    // Standard AOSP reports microamps (uA); some legacy OEMs report milliamps (mA)
                    boolean likelyMa = ("Charging".equals(stStr) && Math.abs(currRaw) > 0 && Math.abs(currRaw) < 4000);
                    double ma = likelyMa ? currRaw : (currRaw / 1000.0);
                    currMa = Math.round(ma * 10.0) / 10.0;
                }
            }
            boolean bypass = plugged && Math.abs(currMa) <= 60.0 && (
                    "Not charging".equalsIgnoreCase(stStr)
                            || "Full".equalsIgnoreCase(stStr)
                            || "Discharging".equalsIgnoreCase(stStr));
            res.put("supported", true)
                    .put("plugged", plugged)
                    .put("capacity", cap)
                    .put("temp_c", Math.round(tempRaw) / 10.0)
                    .put("current_ma", currMa)
                    .put("current_a", String.format(Locale.US, "%.2f A", Math.abs(currMa) / 1000.0))
                    .put("status", bypass ? "BYPASS" : stStr);
        } catch (Exception e) {
            try {
                res.put("supported", false).put("capacity", 50).put("temp_c", 32.0)
                        .put("current_ma", 0).put("current_a", "0.00 A").put("status", "BYPASS");
            } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONObject readDeviceInfo() {
        JSONObject info = new JSONObject();
        try {
            info.put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + " (Android " + android.os.Build.VERSION.RELEASE + " Standalone)");
            info.put("battery", readBatteryInfo());
            info.put("voice_daemon_ready", voiceDaemon != null && voiceDaemon.isReady());
            info.put("voice", getVoiceName(voiceId));
            info.put("ambient_lux", lux);
            if (pressureHpa > 500.0) {
                double altM = 44330.0 * (1.0 - Math.pow(pressureHpa / 1013.25, 0.1903));
                info.put("pressure_hpa", Math.round(pressureHpa * 10.0) / 10.0);
                info.put("pressure_altitude_m", Math.round(altM));
            }
            File[] noteList = notesDir.listFiles((d, n) -> n.endsWith(".md") || n.endsWith(".txt"));
            info.put("notes_count", noteList != null ? noteList.length : 0);

            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                double totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0);
                double usedGb = (mi.totalMem - mi.availMem) / (1024.0 * 1024.0 * 1024.0);
                int pct = (int) Math.round((usedGb / Math.max(0.1, totalGb)) * 100.0);
                info.put("ram", String.format(Locale.US, "%.2f/%.2f GB (%d%%)", usedGb, totalGb, pct));
            }
            StatFs sf = new StatFs(context.getFilesDir().getPath());
            double totalDisk = (sf.getBlockCountLong() * sf.getBlockSizeLong()) / (1024.0 * 1024.0 * 1024.0);
            double freeDisk = (sf.getAvailableBlocksLong() * sf.getBlockSizeLong()) / (1024.0 * 1024.0 * 1024.0);
            info.put("storage", String.format(Locale.US, "剩余 %.1f GB / 共 %.1f GB", freeDisk, totalDisk));

            long upSec = SystemClock.elapsedRealtime() / 1000L;
            long h = upSec / 3600L;
            long m = (upSec % 3600L) / 60L;
            info.put("uptime", h > 0 ? (h + "小时" + m + "分钟") : (m + "分钟"));

            try (DatagramSocket ds = new DatagramSocket()) {
                ds.connect(InetAddress.getByName("223.5.5.5"), 80);
                info.put("lan_ip", ds.getLocalAddress().getHostAddress());
            } catch (Exception e) {
                info.put("lan_ip", "127.0.0.1");
            }
        } catch (Exception ignored) {}
        return info;
    }

    // ==================== Voices, Countdowns, Memory ====================
    private JSONArray buildVoicesJson() {
        JSONArray arr = new JSONArray();
        try {
            arr.put(new JSONObject().put("id", "ds_stella").put("name", "海星 · DeepSeek官方").put("provider", "deepseek").put("play_rate", 1.05));
            arr.put(new JSONObject().put("id", "mimo_bingtang_energetic").put("name", "冰糖 · 元气少女").put("provider", "mimo").put("play_rate", 1.05));
            arr.put(new JSONObject().put("id", "mimo_bingtang_tsundere").put("name", "冰糖 · 俏皮傲娇").put("provider", "mimo").put("play_rate", 1.05));
        } catch (Exception ignored) {}
        return arr;
    }

    private boolean isValidVoice(String vid) {
        return "ds_stella".equals(vid) || "mimo_bingtang_energetic".equals(vid) || "mimo_bingtang_tsundere".equals(vid);
    }

    private String getVoiceName(String vid) {
        if ("mimo_bingtang_energetic".equals(vid)) return "冰糖 · 元气少女";
        if ("mimo_bingtang_tsundere".equals(vid)) return "冰糖 · 俏皮傲娇";
        return "海星 · DeepSeek官方";
    }

    private String getMimoStyle(String vid) {
        if ("mimo_bingtang_tsundere".equals(vid)) {
            return "语速偏快、灵动俏皮、带一点小傲娇和利落节奏感的少女音色，吐字脆爽绝不拖沓。";
        }
        return "语速明显偏快、节奏轻快利落、元气活泼的少女音色，咬字清脆不拖音，充满活力与笑意。";
    }

    private JSONArray computeCountdowns() {
        JSONArray out = new JSONArray();
        try {
            Calendar today = Calendar.getInstance(CST);
            today.set(Calendar.HOUR_OF_DAY, 0);
            today.set(Calendar.MINUTE, 0);
            today.set(Calendar.SECOND, 0);
            today.set(Calendar.MILLISECOND, 0);

            JSONArray list = cfg.optJSONArray("countdowns");
            if (list == null) return out;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                int m = item.optInt("month", 1);
                int d = item.optInt("day", 1);
                Calendar tgt = (Calendar) today.clone();
                tgt.set(Calendar.MONTH, m - 1);
                tgt.set(Calendar.DAY_OF_MONTH, d);
                if (tgt.before(today)) {
                    tgt.add(Calendar.YEAR, 1);
                }
                long days = Math.round((tgt.getTimeInMillis() - today.getTimeInMillis()) / 86400000.0);
                out.put(new JSONObject()
                        .put("id", item.optString("id", "cd" + i))
                        .put("label", item.optString("label", "倒计时"))
                        .put("date", String.format(Locale.US, "%02d-%02d", m, d))
                        .put("year", tgt.get(Calendar.YEAR))
                        .put("days", days));
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** Purely STATIC system prompt (SOUL.md + USER.md only) to maximize DeepSeek 90% prefix cache hit! */
    private String loadStaticPersona() {
        StringBuilder sb = new StringBuilder();
        for (String name : new String[]{"SOUL.md", "USER.md"}) {
            File f = new File(memoryDir, name);
            if (f.exists()) {
                try {
                    sb.append(readFileText(f).trim()).append("\n\n");
                } catch (Exception ignored) {}
            }
        }
        return sb.toString().trim();
    }

    /** Lightweight local Chinese 2-gram + word retrieval across daily memories (returns Top-K lines). */
    private List<String> retrieveRelevantMemories(String query, int topK) {
        List<String> result = new ArrayList<>();
        try {
            File[] files = memoryDir.listFiles((d, name) -> name.matches("^\\d{4}-\\d{2}-\\d{2}\\.md$"));
            if (files == null || files.length == 0) return result;
            java.util.Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));

            // Build query n-grams (Chinese 2-grams + ASCII words >= 2 chars)
            java.util.Set<String> qTokens = new java.util.HashSet<>();
            String cleanQ = (query == null ? "" : query).toLowerCase(Locale.US);
            StringBuilder cjkRun = new StringBuilder();
            for (int i = 0; i < cleanQ.length(); i++) {
                char c = cleanQ.charAt(i);
                if (c >= 0x4E00 && c <= 0x9FFF) {
                    cjkRun.append(c);
                } else {
                    if (cjkRun.length() >= 2) {
                        for (int j = 0; j < cjkRun.length() - 1; j++) qTokens.add(cjkRun.substring(j, j + 2));
                    } else if (cjkRun.length() == 1) {
                        qTokens.add(cjkRun.toString());
                    }
                    cjkRun.setLength(0);
                }
            }
            if (cjkRun.length() >= 2) {
                for (int j = 0; j < cjkRun.length() - 1; j++) qTokens.add(cjkRun.substring(j, j + 2));
            }
            for (String w : cleanQ.split("[^a-z0-9]+")) {
                if (w.length() >= 2) qTokens.add(w);
            }

            List<String[]> scored = new ArrayList<>(); // [scoreStr, line]
            int maxFiles = Math.min(14, files.length);
            for (int fi = 0; fi < maxFiles; fi++) {
                String dateTag = files[fi].getName().replace(".md", "");
                String txt = readFileText(files[fi]);
                for (String rawLine : txt.split("\\r?\\n")) {
                    String line = rawLine.trim();
                    if (line.length() < 4) continue;
                    String low = line.toLowerCase(Locale.US);
                    int score = 0;
                    for (String tok : qTokens) {
                        if (low.contains(tok)) score += (tok.length() >= 2 ? 3 : 1);
                    }
                    if (score > 0) {
                        // Small recency bonus for today/recent files
                        int finalScore = score * 10 + Math.max(0, 14 - fi);
                        scored.add(new String[]{String.valueOf(finalScore), "[" + dateTag + "] " + line});
                    }
                }
            }
            scored.sort((a, b) -> Integer.compare(Integer.parseInt(b[0]), Integer.parseInt(a[0])));
            for (int i = 0; i < Math.min(topK, scored.size()); i++) {
                result.add(scored.get(i)[1]);
            }
        } catch (Exception ignored) {}
        return result;
    }

    /** Persist append-only conversation history so prefix cache & memory survive restarts. */
    private void loadSessionHistory() {
        try {
            if (!sessionFile.exists()) return;
            JSONObject obj = new JSONObject(readFileText(sessionFile));
            rollingSummary = obj.optString("rolling_summary", "");
            JSONArray arr = obj.optJSONArray("history");
            if (arr != null) {
                synchronized (chatHistory) {
                    chatHistory.clear();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject m = arr.optJSONObject(i);
                        if (m != null) chatHistory.add(m);
                    }
                }
            }
            Log.i(TAG, "[Session] Restored " + chatHistory.size() + " msgs, summaryLen=" + rollingSummary.length());
        } catch (Exception e) {
            Log.w(TAG, "[Session] load error: " + e.getMessage());
        }
    }

    private void saveSessionHistory() {
        try {
            JSONArray arr = new JSONArray();
            synchronized (chatHistory) {
                for (JSONObject m : chatHistory) arr.put(m);
            }
            JSONObject obj = new JSONObject()
                    .put("rolling_summary", rollingSummary)
                    .put("history", arr);
            try (FileOutputStream fos = new FileOutputStream(sessionFile)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "[Session] save error: " + e.getMessage());
        }
    }

    /** Compact full session & start a fresh session ONLY when prompt_tokens >= 75% of 1M (750K) or manual trigger. */
    private void compactAndResetSession(boolean manual) {
        if (!manual && lastPromptTokens < COMPACT_THRESHOLD_TOKENS) return;
        final List<JSONObject> snapshot;
        synchronized (chatHistory) {
            if (chatHistory.isEmpty()) return;
            snapshot = new ArrayList<>(chatHistory);
            chatHistory.clear();
        }
        String apiKey = cfg.optString("deepseek_api_key", "");
        String baseUrl = cfg.optString("deepseek_base_url", "https://api.deepseek.com").replaceAll("/+$", "");
        String model = cfg.optString("deepseek_model", "deepseek-flash");
        if (apiKey.isEmpty()) {
            saveSessionHistory();
            return;
        }
        httpPool.execute(() -> {
            try {
                StringBuilder conv = new StringBuilder();
                if (!rollingSummary.isEmpty()) {
                    conv.append("此前会话摘要：").append(rollingSummary).append("\n");
                }
                // Feed up to last 40 messages for crisp summary
                int start = Math.max(0, snapshot.size() - 40);
                for (int i = start; i < snapshot.size(); i++) {
                    JSONObject m = snapshot.get(i);
                    String role = "user".equals(m.optString("role")) ? "主人" : "小鱼";
                    String c = m.optString("content", "");
                    int tagIdx = c.indexOf("\n[实时状态:");
                    if (tagIdx > 0) c = c.substring(0, tagIdx);
                    conv.append(role).append("：").append(c).append("\n");
                }
                JSONArray msgs = new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "把下面的长期对话压缩成一段不超过150字的中文客观摘要，保留主人的重要事实、计划、偏好和近期进展，供新会话无缝衔接。"))
                        .put(new JSONObject().put("role", "user").put("content", conv.toString()));
                JSONObject payload = new JSONObject()
                        .put("model", model)
                        .put("thinking", new JSONObject().put("type", "disabled"))
                        .put("messages", msgs)
                        .put("max_tokens", 260)
                        .put("temperature", 0.3)
                        .put("stream", false);
                HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/chat/completions").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (conn.getResponseCode() == 200) {
                    JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                    String sum = data.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
                    if (!sum.isEmpty()) {
                        rollingSummary = sum;
                        Log.i(TAG, "[SessionCompact] Reset to fresh session (manual=" + manual + "), summary=" + sum);
                    }
                }
                conn.disconnect();
            } catch (Exception e) {
                Log.w(TAG, "[SessionCompact] error: " + e.getMessage());
            } finally {
                lastPromptTokens = 0;
                lastCacheHitTokens = 0;
                saveSessionHistory();
            }
        });
    }

    private JSONObject buildTokenStatsJson() {
        JSONObject j = new JSONObject();
        try {
            int lastHitPct = lastPromptTokens > 0 ? (int) Math.round(lastCacheHitTokens * 100.0 / lastPromptTokens) : 0;
            int totalHitPct = totalPromptTokens > 0 ? (int) Math.round(totalCacheHitTokens * 100.0 / totalPromptTokens) : 0;
            double ctxPct = Math.round((lastPromptTokens * 10000.0) / CONTEXT_LIMIT_TOKENS) / 100.0;
            j.put("total_turns", totalTurns)
                    .put("total_prompt_tokens", totalPromptTokens)
                    .put("total_cache_hit_tokens", totalCacheHitTokens)
                    .put("total_completion_tokens", totalCompletionTokens)
                    .put("total_cache_hit_pct", totalHitPct)
                    .put("last_prompt_tokens", lastPromptTokens)
                    .put("last_cache_hit_tokens", lastCacheHitTokens)
                    .put("last_completion_tokens", lastCompletionTokens)
                    .put("last_cache_hit_pct", lastHitPct)
                    .put("context_limit", CONTEXT_LIMIT_TOKENS)
                    .put("compact_threshold", COMPACT_THRESHOLD_TOKENS)
                    .put("context_used_pct", ctxPct)
                    .put("last_memory_hits", lastMemoryHits)
                    .put("history_msgs", chatHistory.size())
                    .put("rolling_summary", rollingSummary);
        } catch (Exception ignored) {}
        return j;
    }

    private String appendDailyMemory(String note) {
        try {
            File tf = new File(memoryDir, formatCst("yyyy-MM-dd") + ".md");
            String line = "- [" + formatCst("HH:mm") + "] " + note.trim() + "\n";
            try (FileOutputStream fos = new FileOutputStream(tf, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
        return "已记住：" + note;
    }

    // ==================== Agent Tools & Streaming DeepSeek + WS TTS ====================
    private JSONArray buildAgentTools() {
        String json = "["
                + "{\"type\":\"function\",\"function\":{\"name\":\"get_live_status\",\"description\":\"获取北京时间、本地天气、自定义倒计时、DeepSeek余额和手机供电电流温度\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"get_device_info\",\"description\":\"查询手机的深度硬件体检信息：内存RAM占用、存储剩余空间、开机运行时长、局域网IP、电池温度电流与直供电状态\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"description\":\"实时联网搜索最新资讯、新闻热搜、实时金价汇率、比赛比分、百科知识或任意需要查网的问题\",\"parameters\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"简洁精准的搜索关键词\"}},\"required\":[\"query\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"save_memory\",\"description\":\"记录主人的近况、学习进展、心情或计划到今日记忆日记\",\"parameters\":{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\"}},\"required\":[\"note\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"play_action\",\"description\":\"让屏幕上的AI娘做灵动动作：wave(挥手划屏打招呼)、drowsy(打瞌睡揉眼)、sway(开心摇摆)、lean(趴在桌边待机)\",\"parameters\":{\"type\":\"object\",\"properties\":{\"action\":{\"type\":\"string\",\"enum\":[\"wave\",\"drowsy\",\"sway\",\"lean\"]}},\"required\":[\"action\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"switch_character\",\"description\":\"切换桌面角色：deepseek(蓝发鲸鱼DeepSeek娘) 或 gemini(紫发猫耳Gemini娘)\",\"parameters\":{\"type\":\"object\",\"properties\":{\"character\":{\"type\":\"string\",\"enum\":[\"deepseek\",\"gemini\"]}},\"required\":[\"character\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"set_voice\",\"description\":\"切换说话音色\",\"parameters\":{\"type\":\"object\",\"properties\":{\"voice_id\":{\"type\":\"string\",\"enum\":[\"ds_stella\",\"mimo_bingtang_energetic\",\"mimo_bingtang_tsundere\"]}},\"required\":[\"voice_id\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"set_screen_brightness\",\"description\":\"调节屏幕亮度：支持设为具体百分比(0~100)、调亮一点(up)、调暗一点(down)或恢复自动亮度(auto)\",\"parameters\":{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"set\",\"up\",\"down\",\"auto\"]},\"percent\":{\"type\":\"integer\"}},\"required\":[\"mode\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"set_media_volume\",\"description\":\"调节媒体音量大小：支持设为具体百分比(0~100)、大声一点(up)、小声一点(down)或静音(mute)\",\"parameters\":{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"set\",\"up\",\"down\",\"mute\"]},\"percent\":{\"type\":\"integer\"}},\"required\":[\"mode\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"add_reminder\",\"description\":\"设置几分钟后的语音提醒\",\"parameters\":{\"type\":\"object\",\"properties\":{\"minutes\":{\"type\":\"integer\"},\"message\":{\"type\":\"string\"}},\"required\":[\"minutes\",\"message\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"look_at_camera\",\"description\":\"调用手机前摄或后摄拍一张实时画面查看主人、桌前状态或眼前物体/题目（仅内存识别不保存），当主人说看看我、看看手里是什么、帮我看看这道题时调用\",\"parameters\":{\"type\":\"object\",\"properties\":{\"camera\":{\"type\":\"string\",\"enum\":[\"front\",\"back\"],\"description\":\"front=前摄看主人/桌前(默认)，back=后摄看手机背面方向\"},\"focus\":{\"type\":\"string\",\"description\":\"需要重点看清并回答的内容\"}},\"required\":[\"focus\"]}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"search_notes\",\"description\":\"检索主人上传到手机本地的个人笔记、考研复习资料、背诵清单或错题本，当主人让你查笔记、抽背知识点、复习或考考他时调用\",\"parameters\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"需要检索的知识点或关键词\"}},\"required\":[\"query\"]}}}"
                + "]";
        try {
            return new JSONArray(json);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private String executeTool(String name, JSONObject args) {
        try {
            if ("get_live_status".equals(name)) {
                return new JSONObject()
                        .put("time", formatCst("yyyy-MM-dd HH:mm:ss"))
                        .put("weather", weatherObj)
                        .put("balance", balanceObj)
                        .put("countdowns", computeCountdowns())
                        .put("battery", readBatteryInfo()).toString();
            }
            if ("get_device_info".equals(name)) {
                return readDeviceInfo().toString();
            }
            if ("web_search".equals(name)) {
                String q = args.optString("query", "").trim();
                if (q.isEmpty()) return "搜索词为空";
                String apiKey = cfg.optString("deepseek_api_key", "");
                if (apiKey.isEmpty()) return "未配置 DeepSeek API Key";
                HttpURLConnection conn = (HttpURLConnection) new URL("https://api.deepseek.com/v1/tools/search").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(12000);
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] body = new JSONObject().put("query", q).put("count", 4).put("need_content", false)
                        .toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) { os.write(body); }
                int code = conn.getResponseCode();
                if (code != 200) return "联网搜索失败(" + code + ")";
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                JSONArray items = data.optJSONArray("results");
                if (items == null) items = data.optJSONArray("data");
                StringBuilder sb = new StringBuilder();
                if (items != null) {
                    for (int i = 0; i < Math.min(4, items.length()); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String title = it.optString("title", "");
                        String snip = it.optString("snippet", it.optString("summary", it.optString("content", "")));
                        if (snip.length() > 220) snip = snip.substring(0, 220);
                        if (!title.isEmpty() || !snip.isEmpty()) {
                            sb.append("- ").append(title).append(": ").append(snip).append("\n");
                        }
                    }
                }
                return sb.length() > 0 ? sb.toString() : data.toString().substring(0, Math.min(1200, data.toString().length()));
            }
            if ("save_memory".equals(name)) {
                return appendDailyMemory(args.optString("note", ""));
            }
            if ("play_action".equals(name)) {
                String act = args.optString("action", "wave");
                action = ("lean".equals(act) || "sway".equals(act)) ? act : "lean";
                broadcastUi(new JSONObject().put("type", "action").put("action", act));
                return "已触发动作：" + act;
            }
            if ("switch_character".equals(name)) {
                String ch = args.optString("character", "deepseek");
                character = ch;
                broadcastUi(new JSONObject().put("type", "character").put("character", ch));
                return "已切换为 " + ch + " 娘";
            }
            if ("set_voice".equals(name)) {
                String vid = args.optString("voice_id", "");
                if (isValidVoice(vid)) {
                    voiceId = vid;
                    return "已切换音色为 " + vid;
                }
                return "未知音色";
            }
            if ("set_screen_brightness".equals(name)) {
                String mode = args.optString("mode", "set");
                if ("auto".equals(mode)) {
                    broadcastUi(new JSONObject().put("type", "device_ctrl").put("cmd", "brightness").put("percent", -1));
                    return "已恢复环境光自动调节亮度";
                }
                int pct;
                if ("up".equals(mode)) pct = Math.min(100, brightnessPct + 20);
                else if ("down".equals(mode)) pct = Math.max(8, brightnessPct - 20);
                else pct = Math.max(5, Math.min(100, args.optInt("percent", 55)));
                brightnessPct = pct;
                broadcastUi(new JSONObject().put("type", "device_ctrl").put("cmd", "brightness").put("percent", pct));
                return "屏幕亮度已调到 " + pct + "%";
            }
            if ("set_media_volume".equals(name)) {
                String mode = args.optString("mode", "set");
                int pct;
                if ("mute".equals(mode)) pct = 0;
                else if ("up".equals(mode)) pct = Math.min(100, volumePct + 20);
                else if ("down".equals(mode)) pct = Math.max(10, volumePct - 20);
                else pct = Math.max(0, Math.min(100, args.optInt("percent", 65)));
                volumePct = pct;
                broadcastUi(new JSONObject().put("type", "device_ctrl").put("cmd", "volume").put("percent", pct));
                return "媒体音量已调到 " + pct + "%";
            }
            if ("add_reminder".equals(name)) {
                int mins = Math.max(1, Math.min(720, args.optInt("minutes", 30)));
                String msg = args.optString("message", "该休息一下啦~");
                long due = (System.currentTimeMillis() / 1000L) + mins * 60L;
                reminders.add(new Reminder(UUID.randomUUID().toString().substring(0, 8), due, msg));
                saveReminders();
                return "已设定 " + mins + " 分钟后的提醒：" + msg;
            }
            if ("look_at_camera".equals(name)) {
                if (faceWatcher == null) return "摄像头模块未就绪";
                String cam = args.optString("camera", "front");
                String focus = args.optString("focus", "看看眼前画面里有什么");
                boolean useBack = "back".equalsIgnoreCase(cam);
                byte[] jpg = faceWatcher.captureJpeg(useBack);
                if (jpg == null || jpg.length == 0) {
                    return "暂时没能拍到清晰画面（摄像头可能正忙或未授权）";
                }
                String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
                String desc = describeImageWithVlm(b64, focus);
                Log.i(TAG, "[VisionTool] look_at_camera(" + cam + ") -> " + desc);
                return "摄像头实时画面识别结果：" + desc;
            }
            if ("search_notes".equals(name)) {
                String q = args.optString("query", "").trim();
                return searchLocalNotesFormatted(q, 4);
            }
        } catch (Exception e) {
            return "工具执行出错：" + e.getMessage();
        }
        return "未知工具";
    }

    private void cancelCurrentReply() {
        currentTurnId.incrementAndGet();
        Future<?> f = currentReplyFuture;
        if (f != null && !f.isDone()) f.cancel(true);
        currentReplyFuture = null;
        DeepSeekWsTtsClient ws = activeTtsWs;
        activeTtsWs = null;
        if (ws != null) ws.close();
        isSpeaking = false;
    }

    private void startAgentReplyAsync(String userText, String visionDesc) {
        cancelCurrentReply();
        try {
            broadcastUi(new JSONObject().put("type", "stop_audio"));
        } catch (Exception ignored) {}
        currentReplyFuture = replyPool.submit(() -> streamAgentReply(userText, visionDesc));
    }

    private JSONObject streamAgentReply(String userText, String visionDesc) {
        int turnId = currentTurnId.get();
        long tStart = System.currentTimeMillis();
        JSONObject result = new JSONObject();

        String apiKey = cfg.optString("deepseek_api_key", "");
        if (apiKey.isEmpty()) {
            String reply = "主人，还没有配置 DeepSeek API Key 哦~";
            lastReply = reply;
            try {
                broadcastUi(new JSONObject().put("type", "wake").put("reply", reply).put("audio_url", JSONObject.NULL));
                result.put("reply", reply).put("voice", voiceId);
            } catch (Exception ignored) {}
            return result;
        }

        // 100% STATIC system prompt (zero changing timestamps/weather) so DeepSeek Context Caching hits 90% discount!
        String charLabel = "deepseek".equals(character)
                ? "DeepSeek娘（蓝发鲸鱼女仆“小鱼”）" : "Gemini娘（紫发异瞳猫耳“小鱼”）";
        String sysPrompt = loadStaticPersona()
                + "\n\n# 当前形象：" + charLabel + "\n唤醒名：小鱼\n"
                + "提示：回复请简短自然口语化（1~3句，不要带链接和引用编号），适合语音播报；需要查最新资讯/新闻/实时信息请调用 web_search，需要查手机状态调用 get_device_info，主人让你看他/看东西/看题请调用 look_at_camera，需要挥手/犯困/摇摆/换角色/调亮度音量调用对应工具！\n"
                + "连聊互动规则：如果你的回答里向主人提了问题、或者明显期待主人紧接着回答互动，请在整段回复的最末尾紧跟输出 `[LISTEN]`（注意不要解释它）；如果只是单纯执行完毕指令、汇报结果或道晚安结束话题，则不要输出 `[LISTEN]`。\n"
                + "情绪动作规则：如果语气适合配合动作，可在回复末尾顺带输出 `[WAVE]`（开心/打招呼/加油）、`[DROWSY]`（困倦/晚安/揉眼）或 `[SWAY]`（撒娇/开心摇摆），系统会自动播放对应动作并隐藏该标记。";

        // Dynamic context + on-demand Top-3 memory hits + rolling summary go at the END of the latest user message!
        StringBuilder dynCtx = new StringBuilder();
        dynCtx.append("\n[实时状态: ")
                .append(formatCst("MM-dd HH:mm")).append(" ")
                .append(WEEKDAYS_CN[Calendar.getInstance(CST).get(Calendar.DAY_OF_WEEK)]).append(" | ")
                .append(weatherObj.optString("city", "北京")).append(" ")
                .append(weatherObj.optString("desc", "晴")).append(" ").append(weatherObj.optString("temp", "--"));
        JSONArray cds = computeCountdowns();
        if (cds.length() > 0) {
            JSONObject c0 = cds.optJSONObject(0);
            if (c0 != null) dynCtx.append(" | ").append(c0.optString("label")).append(c0.optLong("days")).append("天");
        }
        JSONObject stObj = computeSolarTermJson();
        if (stObj.has("current")) {
            if (stObj.optBoolean("is_today", false)) {
                dynCtx.append(" | 今日交节:").append(stObj.optString("current"));
            } else {
                dynCtx.append(" | 当前处于").append(stObj.optString("current")).append("时节(非今日交节");
                if (stObj.optInt("days_to_next", -1) >= 0) {
                    dynCtx.append(",距").append(stObj.optString("next")).append(stObj.optInt("days_to_next")).append("天");
                }
                dynCtx.append(")");
            }
        }
        if (lastSpeakerName != null && !lastSpeakerName.isEmpty() && !"陌生人".equals(lastSpeakerName)) {
            dynCtx.append(" | 说话人:").append(lastSpeakerName);
        }
        long nowSecDyn = System.currentTimeMillis() / 1000L;
        if (lastFaceName != null && !lastFaceName.isEmpty() && !"陌生人".equals(lastFaceName)
                && (nowSecDyn - lastFaceIdentifiedAt) < 900L) {
            dynCtx.append(" | 桌前人脸:").append(lastFaceName);
        }
        dynCtx.append("]");

        List<String> memHits = retrieveRelevantMemories(userText, 3);
        lastMemoryHits = memHits.size();
        if (!memHits.isEmpty()) {
            dynCtx.append("\n[命中记忆:");
            for (String mh : memHits) dynCtx.append(" ").append(mh).append(";");
            dynCtx.append("]");
        }

        String baseUser = (visionDesc != null && !visionDesc.isEmpty())
                ? ("[摄像头画面：" + visionDesc + "]\n主人说：" + userText) : userText;
        String finalUserContent = baseUser + dynCtx.toString();

        JSONArray messages = new JSONArray();
        try {
            // Keep rollingSummary inside static system prefix ONLY when a fresh compacted session started (never changes mid-session!)
            String fullSys = rollingSummary.isEmpty() ? sysPrompt : (sysPrompt + "\n\n# 此前会话摘要：\n" + rollingSummary);
            messages.put(new JSONObject().put("role", "system").put("content", fullSys));
            // Pure append-only history: NEVER pop from front mid-session so DeepSeek 1M prefix cache hits ~90-98%!
            synchronized (chatHistory) {
                for (int i = 0; i < chatHistory.size(); i++) {
                    messages.put(chatHistory.get(i));
                }
            }
            messages.put(new JSONObject().put("role", "user").put("content", finalUserContent));

            broadcastUi(new JSONObject().put("type", "stream_start").put("turn_id", turnId).put("user_text", userText));
        } catch (Exception ignored) {}

        isSpeaking = true;
        pendingFollowUpListen = false;
        speechMaxEndSec = (System.currentTimeMillis() / 1000.0) + 20.0;
        boolean useDsWsTts = "ds_stella".equals(voiceId);
        double playRate = 1.05;
        DeepSeekWsTtsClient wsTts = null;
        boolean dsWsSentAny = false;
        final boolean[] firstAudioLogged = {false};

        StringBuilder fullReply = new StringBuilder();
        StringBuilder sentBuf = new StringBuilder();
        StringBuilder tagHoldBuf = new StringBuilder();
        boolean wantFollowUp = false;
        int chunkSeq = 0;
        String baseUrl = cfg.optString("deepseek_base_url", "https://api.deepseek.com").replaceAll("/+$", "");
        String model = cfg.optString("deepseek_model", "deepseek-flash");
        boolean thinkingEnabled = cfg.optBoolean("thinking_enabled", false);
        String reasoningEffort = cfg.optString("reasoning_effort", "low");
        StringBuilder lastReasoning = new StringBuilder();

        try {
            for (int round = 0; round < 3; round++) {
                if (turnId != currentTurnId.get()) return result;

                JSONObject payload = new JSONObject()
                        .put("model", model)
                        .put("thinking", new JSONObject().put("type", thinkingEnabled ? "enabled" : "disabled"))
                        .put("messages", messages)
                        .put("tools", buildAgentTools())
                        .put("max_tokens", thinkingEnabled ? 2048 : 512)
                        .put("stream", true)
                        .put("stream_options", new JSONObject().put("include_usage", true));
                if (thinkingEnabled) {
                    payload.put("reasoning_effort", reasoningEffort);
                } else {
                    payload.put("temperature", 0.8);
                }

                HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/chat/completions").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }

                int status = conn.getResponseCode();
                if (status != 200) {
                    String errMsg = "连接大脑出错了（" + status + "）";
                    fullReply.append(errMsg);
                    String audioUrl = synthesizeTts(errMsg, voiceId);
                    if (audioUrl != null) {
                        broadcastUi(new JSONObject().put("type", "audio_chunk").put("turn_id", turnId)
                                .put("seq", 0).put("text", errMsg).put("audio_url", audioUrl).put("rate", playRate));
                    }
                    conn.disconnect();
                    break;
                }

                Map<Integer, JSONObject> toolCallsMap = new HashMap<>();
                StringBuilder turnText = new StringBuilder();
                StringBuilder turnReasoning = new StringBuilder();

                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (turnId != currentTurnId.get()) {
                            conn.disconnect();
                            return result;
                        }
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("data:")) continue;
                        String dataStr = trimmed.substring(5).trim();
                        if ("[DONE]".equals(dataStr)) break;
                        JSONObject chunk;
                        try { chunk = new JSONObject(dataStr); } catch (Exception e) { continue; }
                        // Capture real DeepSeek token & prefix-cache hit usage
                        JSONObject usage = chunk.optJSONObject("usage");
                        if (usage != null) {
                            int pTok = usage.optInt("prompt_tokens", 0);
                            int hitTok = usage.optInt("prompt_cache_hit_tokens", 0);
                            int cTok = usage.optInt("completion_tokens", 0);
                            if (pTok > 0) {
                                lastPromptTokens = pTok;
                                lastCacheHitTokens = hitTok;
                                lastCompletionTokens = cTok;
                                totalPromptTokens += pTok;
                                totalCacheHitTokens += hitTok;
                                totalCompletionTokens += cTok;
                                totalTurns++;
                                int hitPct = (int) Math.round(hitTok * 100.0 / pTok);
                                Log.i(TAG, "[TokenUsage] prompt=" + pTok + " cache_hit=" + hitTok + " (" + hitPct + "%) completion=" + cTok + " mem_hits=" + lastMemoryHits);
                            }
                        }
                        JSONArray choices = chunk.optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject delta = choices.optJSONObject(0).optJSONObject("delta");
                        if (delta == null) continue;

                        JSONArray tcs = delta.optJSONArray("tool_calls");
                        if (tcs != null) {
                            for (int i = 0; i < tcs.length(); i++) {
                                JSONObject tc = tcs.optJSONObject(i);
                                if (tc == null) continue;
                                int idx = tc.optInt("index", 0);
                                JSONObject entry = toolCallsMap.get(idx);
                                if (entry == null) {
                                    entry = new JSONObject()
                                            .put("id", "")
                                            .put("type", "function")
                                            .put("function", new JSONObject().put("name", "").put("arguments", ""));
                                    toolCallsMap.put(idx, entry);
                                }
                                if (tc.has("id") && !tc.isNull("id")) entry.put("id", tc.optString("id"));
                                JSONObject fn = tc.optJSONObject("function");
                                if (fn != null) {
                                    JSONObject efn = entry.getJSONObject("function");
                                    if (fn.has("name") && !fn.isNull("name")) {
                                        efn.put("name", efn.optString("name") + fn.optString("name"));
                                    }
                                    if (fn.has("arguments") && !fn.isNull("arguments")) {
                                        efn.put("arguments", efn.optString("arguments") + fn.optString("arguments"));
                                    }
                                }
                            }
                        }

                        String rPiece = delta.isNull("reasoning_content") ? "" : delta.optString("reasoning_content", "");
                        if (!rPiece.isEmpty()) {
                            turnReasoning.append(rPiece);
                        }
                        String piece = delta.isNull("content") ? "" : delta.optString("content", "");
                        if (!piece.isEmpty()) {
                            // Stream-safe filter for [LISTEN], [WAVE], [DROWSY], [SWAY] tags (never sent to TTS or UI bubble!)
                            String emit = "";
                            if (tagHoldBuf.length() > 0 || piece.indexOf('[') >= 0) {
                                tagHoldBuf.append(piece);
                                String held = tagHoldBuf.toString();
                                boolean matchedTag = false;
                                if (held.contains("[LISTEN]")) { wantFollowUp = true; held = held.replace("[LISTEN]", ""); matchedTag = true; }
                                if (held.contains("[WAVE]")) { held = held.replace("[WAVE]", ""); matchedTag = true; broadcastUi(new JSONObject().put("type", "action").put("action", "wave")); }
                                if (held.contains("[DROWSY]")) { held = held.replace("[DROWSY]", ""); matchedTag = true; broadcastUi(new JSONObject().put("type", "action").put("action", "drowsy")); }
                                if (held.contains("[SWAY]")) { held = held.replace("[SWAY]", ""); matchedTag = true; broadcastUi(new JSONObject().put("type", "action").put("action", "sway")); }
                                if (matchedTag) {
                                    emit = held;
                                    tagHoldBuf.setLength(0);
                                } else {
                                    int lb = held.lastIndexOf('[');
                                    if (lb > 0) {
                                        emit = held.substring(0, lb);
                                        tagHoldBuf.setLength(0);
                                        tagHoldBuf.append(held.substring(lb));
                                    }
                                    String remTag = tagHoldBuf.toString();
                                    boolean couldBeTag = "[LISTEN]".startsWith(remTag) || "[WAVE]".startsWith(remTag)
                                            || "[DROWSY]".startsWith(remTag) || "[SWAY]".startsWith(remTag);
                                    if (remTag.length() > 10 || (remTag.length() > 1 && !couldBeTag)) {
                                        emit += remTag;
                                        tagHoldBuf.setLength(0);
                                    }
                                }
                            } else {
                                emit = piece;
                            }
                            if (!emit.isEmpty()) {
                                turnText.append(emit);
                                fullReply.append(emit);
                                broadcastUi(new JSONObject()
                                        .put("type", "stream_delta")
                                        .put("turn_id", turnId)
                                        .put("delta", emit)
                                        .put("full", fullReply.toString()));

                                if (useDsWsTts && wsTts == null) {
                                    try {
                                        DeepSeekWsTtsClient client = new DeepSeekWsTtsClient();
                                        client.connect(apiKey, "stella", pcmBytes -> {
                                            if (turnId != currentTurnId.get()) return;
                                            if (!firstAudioLogged[0]) {
                                                firstAudioLogged[0] = true;
                                                Log.i(TAG, "[Stream WS-TTS] First PCM audio ready in " + (System.currentTimeMillis() - tStart) + "ms!");
                                            }
                                            try {
                                                broadcastUi(new JSONObject()
                                                        .put("type", "pcm_chunk")
                                                        .put("turn_id", turnId)
                                                        .put("sr", 24000)
                                                        .put("rate", playRate)
                                                        .put("b64", Base64.encodeToString(pcmBytes, Base64.NO_WRAP)));
                                            } catch (Exception ignored) {}
                                        });
                                        wsTts = client;
                                        activeTtsWs = client;
                                    } catch (Exception wse) {
                                        Log.w(TAG, "WS-TTS connect failed, fallback to chunked: " + wse.getMessage());
                                        useDsWsTts = false;
                                    }
                                }

                                if (useDsWsTts && wsTts != null && !wsTts.isClosed()) {
                                    try {
                                        wsTts.sendText(emit);
                                        dsWsSentAny = true;
                                    } catch (Exception e) {
                                        useDsWsTts = false;
                                    }
                                } else {
                                    sentBuf.append(emit);
                                    Pattern pat = (chunkSeq == 0 && sentBuf.length() >= 8) ? FIRST_CLAUSE_RE : SENTENCE_END_RE;
                                    Matcher m = pat.matcher(sentBuf.toString());
                                    if (m.find()) {
                                        int cut = m.end();
                                        String seg = sentBuf.substring(0, cut).trim();
                                        sentBuf.delete(0, cut);
                                        if (!seg.isEmpty()) {
                                            String aUrl = synthesizeTts(seg, voiceId);
                                            if (aUrl != null && turnId == currentTurnId.get()) {
                                                broadcastUi(new JSONObject().put("type", "audio_chunk").put("turn_id", turnId)
                                                        .put("seq", chunkSeq++).put("text", seg).put("audio_url", aUrl).put("rate", playRate));
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                conn.disconnect();

                if (!toolCallsMap.isEmpty()) {
                    List<Integer> keys = new ArrayList<>(toolCallsMap.keySet());
                    Collections.sort(keys);
                    JSONArray tcArr = new JSONArray();
                    for (int k : keys) tcArr.put(toolCallsMap.get(k));
                    JSONObject asstMsg = new JSONObject().put("role", "assistant").put("tool_calls", tcArr);
                    if (turnText.length() > 0) asstMsg.put("content", turnText.toString());
                    else asstMsg.put("content", JSONObject.NULL);
                    if (thinkingEnabled || turnReasoning.length() > 0) {
                        asstMsg.put("reasoning_content", turnReasoning.toString());
                    }
                    messages.put(asstMsg);

                    for (int k : keys) {
                        JSONObject tc = toolCallsMap.get(k);
                        JSONObject fn = tc.getJSONObject("function");
                        String fnName = fn.optString("name", "");
                        JSONObject fnArgs;
                        try { fnArgs = new JSONObject(fn.optString("arguments", "{}")); } catch (Exception e) { fnArgs = new JSONObject(); }
                        String toolRes = executeTool(fnName, fnArgs);
                        messages.put(new JSONObject()
                                .put("role", "tool")
                                .put("tool_call_id", tc.optString("id", ""))
                                .put("content", toolRes));
                    }
                    continue;
                }
                lastReasoning.setLength(0);
                lastReasoning.append(turnReasoning);
                break;
            }

            // Flush any leftover non-tag characters from tagHoldBuf
            if (tagHoldBuf.length() > 0) {
                String rem = tagHoldBuf.toString();
                if (rem.contains("[LISTEN]")) {
                    wantFollowUp = true;
                    rem = rem.replace("[LISTEN]", "");
                }
                if (!rem.isEmpty()) {
                    fullReply.append(rem);
                    if (useDsWsTts && wsTts != null && !wsTts.isClosed()) {
                        wsTts.sendText(rem);
                        dsWsSentAny = true;
                    } else {
                        sentBuf.append(rem);
                    }
                }
                tagHoldBuf.setLength(0);
            }

            if (fullReply.toString().trim().isEmpty()) {
                String fallback = "我在呢，主人再说一遍好不好~";
                fullReply.append(fallback);
                if (useDsWsTts && wsTts != null && !wsTts.isClosed()) {
                    wsTts.sendText(fallback);
                    dsWsSentAny = true;
                } else {
                    sentBuf.append(fallback);
                }
            }

            if (useDsWsTts && wsTts != null) {
                if (!wsTts.isClosed()) {
                    if (dsWsSentAny) {
                        wsTts.finishText();
                        wsTts.awaitDone(18000);
                    } else {
                        wsTts.close();
                    }
                }
            } else if (sentBuf.toString().trim().length() > 0 && turnId == currentTurnId.get()) {
                String tail = sentBuf.toString().trim();
                String aUrl = synthesizeTts(tail, voiceId);
                if (aUrl != null && turnId == currentTurnId.get()) {
                    broadcastUi(new JSONObject().put("type", "audio_chunk").put("turn_id", turnId)
                            .put("seq", chunkSeq++).put("text", tail).put("audio_url", aUrl).put("rate", playRate));
                }
            }

            if (turnId == currentTurnId.get()) {
                String finalTxt = fullReply.toString().replace("[LISTEN]", "").trim();
                lastReply = finalTxt;
                lastReplyTsSec = System.currentTimeMillis() / 1000.0;
                pendingFollowUpListen = wantFollowUp;
                if (wantFollowUp) {
                    Log.i(TAG, "[FollowUp] DeepSeek requested interactive follow-up -> will chime & listen after playback_done!");
                }
                // Estimate playback tail so mic stays cleanly muted even if playback_done arrives late
                double estPlaySec = Math.min(18.0, Math.max(2.0, finalTxt.length() * 0.22));
                speechMaxEndSec = Math.max(speechMaxEndSec, lastReplyTsSec + estPlaySec + 1.0);
                synchronized (chatHistory) {
                    // Store exact sent user content + assistant reasoning_content (required when tools + thinking enabled!)
                    chatHistory.add(new JSONObject().put("role", "user").put("content", finalUserContent));
                    JSONObject asstHist = new JSONObject().put("role", "assistant").put("content", finalTxt);
                    if (thinkingEnabled || lastReasoning.length() > 0) {
                        asstHist.put("reasoning_content", lastReasoning.toString());
                    }
                    chatHistory.add(asstHist);
                }
                saveSessionHistory();
                compactAndResetSession(false); // Only compacts & starts fresh session when >= 75% of 1M (750K tokens)!
                broadcastUi(new JSONObject().put("type", "stream_end").put("turn_id", turnId).put("full", finalTxt));
                result.put("reply", finalTxt).put("voice", voiceId).put("follow_up", wantFollowUp).put("token_stats", buildTokenStatsJson());
            }
        } catch (Exception e) {
            Log.e(TAG, "streamAgentReply error", e);
            boolean isNetErr = !networkOnline
                    || (e instanceof java.net.UnknownHostException)
                    || (e instanceof java.net.ConnectException)
                    || (e instanceof java.net.SocketTimeoutException)
                    || (e instanceof javax.net.ssl.SSLException);
            String fallbackMsg = isNetErr
                    ? "主人，家里好像暂时断网啦，等 Wi-Fi 恢复了我再继续陪你聊哦~"
                    : "哎呀，刚刚思考卡壳了一下，主人再跟我说一遍好不好~";
            addEventLog("net", isNetErr ? "离线兜底触发: " + e.getClass().getSimpleName() : "对话异常: " + e.getMessage());
            try {
                broadcastUi(new JSONObject().put("type", "stream_delta").put("turn_id", turnId).put("delta", fallbackMsg));
                broadcastUi(new JSONObject().put("type", "stream_end").put("turn_id", turnId).put("full", fallbackMsg));
                result.put("reply", fallbackMsg).put("offline", isNetErr);
            } catch (Exception ignored) {}
        } finally {
            if (wsTts != null) wsTts.close();
            if (activeTtsWs == wsTts) activeTtsWs = null;
        }
        return result;
    }

    private String synthesizeTts(String text, String vid) {
        String clean = text.replaceAll("[*#`~]", "").trim();
        if (clean.isEmpty()) return null;

        // 1. DeepSeek HTTP TTS
        if ("ds_stella".equals(vid)) {
            String dsKey = cfg.optString("deepseek_api_key", "");
            if (!dsKey.isEmpty()) {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL("https://api.deepseek.com/v1/tools/tts").openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(20000);
                    conn.setRequestProperty("Authorization", "Bearer " + dsKey);
                    conn.setRequestProperty("Content-Type", "application/json");
                    byte[] body = new JSONObject()
                            .put("text", clean).put("voice_id", "stella")
                            .put("format", "wav").put("filter_markdown", true)
                            .toString().getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = conn.getOutputStream()) { os.write(body); }
                    if (conn.getResponseCode() == 200) {
                        byte[] raw = readStreamBytes(conn.getInputStream());
                        conn.disconnect();
                        if (raw.length > 100 && raw[0] == 'R' && raw[1] == 'I') {
                            return saveTtsCache(raw, ".wav");
                        }
                    } else {
                        conn.disconnect();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "DeepSeek HTTP TTS error: " + e.getMessage());
                }
            }
        }

        // 2. Xiaomi MiMo-V2.5-TTS
        String mimoKey = cfg.optString("mimo_api_key", "");
        if (!mimoKey.isEmpty()) {
            try {
                String mimoUrl = cfg.optString("mimo_base_url", "https://api.xiaomimimo.com/v1").replaceAll("/+$", "") + "/chat/completions";
                JSONArray msgs = new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", getMimoStyle(vid)))
                        .put(new JSONObject().put("role", "assistant").put("content", clean));
                JSONObject payload = new JSONObject()
                        .put("model", cfg.optString("mimo_tts_model", "mimo-v2.5-tts"))
                        .put("messages", msgs)
                        .put("audio", new JSONObject().put("format", "wav").put("voice", "冰糖"))
                        .put("stream", false);
                HttpURLConnection conn = (HttpURLConnection) new URL(mimoUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Authorization", "Bearer " + mimoKey);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) { os.write(payload.toString().getBytes(StandardCharsets.UTF_8)); }
                if (conn.getResponseCode() == 200) {
                    JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                    conn.disconnect();
                    JSONArray ch = data.optJSONArray("choices");
                    if (ch != null && ch.length() > 0) {
                        JSONObject audio = ch.optJSONObject(0).optJSONObject("message").optJSONObject("audio");
                        if (audio != null) {
                            String b64 = audio.optString("data", "");
                            if (!b64.isEmpty()) {
                                return saveTtsCache(Base64.decode(b64, Base64.DEFAULT), ".wav");
                            }
                        }
                    }
                } else {
                    conn.disconnect();
                }
            } catch (Exception e) {
                Log.w(TAG, "MiMo TTS error: " + e.getMessage());
            }
        }
        return null;
    }

    private String saveTtsCache(byte[] raw, String ext) throws IOException {
        String fname = "tts_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + ext;
        File out = new File(ttsCacheDir, fname);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(raw);
        }
        // Keep last 30 files
        File[] files = ttsCacheDir.listFiles((dir, name) -> name.startsWith("tts_"));
        if (files != null && files.length > 30) {
            java.util.Arrays.sort(files, Comparator.comparingLong(File::lastModified));
            for (int i = 0; i < files.length - 30; i++) {
                files[i].delete();
            }
        }
        return "/tts/" + fname;
    }

    private String describeImageWithVlm(String imgB64, String question) {
        String vkey = cfg.optString("vision_api_key", "");
        if (vkey.isEmpty()) vkey = cfg.optString("deepseek_api_key", "");
        if (vkey.isEmpty()) return "（尚未配置 DeepSeek API Key）";
        String vurl = cfg.optString("vision_base_url", "https://api.deepseek.com").replaceAll("/+$", "") + "/chat/completions";
        try {
            JSONArray content = new JSONArray()
                    .put(new JSONObject().put("type", "text").put("text", "请用简洁生动的中文描述你在桌面摄像头里看到的画面，重点回答：" + question))
                    .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + imgB64)));
            JSONObject payload = new JSONObject()
                    .put("model", cfg.optString("vision_model", "deepseek-flash"))
                    .put("thinking", new JSONObject().put("type", "disabled"))
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)))
                    .put("max_tokens", 1024);
            HttpURLConnection conn = (HttpURLConnection) new URL(vurl).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("Authorization", "Bearer " + vkey);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) { os.write(payload.toString().getBytes(StandardCharsets.UTF_8)); }
            if (conn.getResponseCode() == 200) {
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                conn.disconnect();
                return data.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
            }
            int st = conn.getResponseCode();
            conn.disconnect();
            return "（识图错误 " + st + "）";
        } catch (Exception e) {
            return "（识图异常：" + e.getMessage() + "）";
        }
    }

    // ==================== Direct Sensor Event Handler ====================
    public JSONObject handleSensorEventDirect(JSONObject body) {
        JSONObject res = new JSONObject();
        try {
            String ev = body.optString("event", "");
            if ("lux".equals(ev)) {
                lux = body.optInt("lux", -1);
                return res.put("ok", true).put("lux", lux);
            }
            if ("pressure".equals(ev)) {
                int tenths = body.optInt("lux", -1);
                if (tenths > 5000) pressureHpa = tenths / 10.0;
                return res.put("ok", true).put("pressure_hpa", pressureHpa);
            }
            if ("air_stop".equals(ev)) {
                cancelCurrentReply();
                awakeUntilSec = 0.0;
                broadcastUi(new JSONObject().put("type", "stop_audio"));
                broadcastState(false, "喊“小鱼小鱼”唤醒");
                return res.put("ok", true).put("stopped", true);
            }
            if ("double_tap".equals(ev)) {
                triggerWakeResponse();
                return res.put("ok", true).put("woke", true);
            }
            if ("shake".equals(ev)) {
                cancelCurrentReply();
                broadcastUi(new JSONObject().put("type", "stop_audio"));
                broadcastUi(new JSONObject().put("type", "action").put("action", "drowsy"));
                startAgentReplyAsync("（主人把你从支架上拿起来轻轻晃了一下，用可爱撒娇的语气说一句晕乎乎的话，不超过18个字）", null);
                return res.put("ok", true).put("shook", true);
            }
            res.put("ok", false);
        } catch (Exception ignored) {}
        return res;
    }

    // ==================== HTTP/1.1 + WebSocket Server ====================
    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            OutputStream out = socket.getOutputStream();

            String reqLine = readLineCrlf(in);
            if (reqLine == null || reqLine.isEmpty()) {
                socket.close();
                return;
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                socket.close();
                return;
            }
            String method = parts[0];
            String rawTarget = parts[1];
            String path = rawTarget.contains("?") ? rawTarget.substring(0, rawTarget.indexOf('?')) : rawTarget;
            path = URLDecoder.decode(path, "UTF-8");

            Map<String, String> headers = new HashMap<>();
            String hline;
            while ((hline = readLineCrlf(in)) != null && !hline.isEmpty()) {
                int idx = hline.indexOf(':');
                if (idx > 0) {
                    headers.put(hline.substring(0, idx).trim().toLowerCase(Locale.US), hline.substring(idx + 1).trim());
                }
            }

            // WebSocket Upgrade for /ws/ui
            if ("/ws/ui".equals(path) && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                handleUiWebSocket(socket, in, out, headers.get("sec-websocket-key"));
                return;
            }

            // Read request body if Content-Length present
            byte[] reqBody = new byte[0];
            if (headers.containsKey("content-length")) {
                int cl = Integer.parseInt(headers.get("content-length"));
                if (cl > 0 && cl <= 16 * 1024 * 1024) {
                    reqBody = new byte[cl];
                    readFully(in, reqBody, 0, cl);
                }
            }

            if ("OPTIONS".equals(method)) {
                sendTextResponse(out, 204, "text/plain", "");
                socket.close();
                return;
            }

            // Route API & Static endpoints
            if (("GET".equals(method) || "HEAD".equals(method)) && ("/".equals(path) || "/index.html".equals(path))) {
                serveAsset(out, "static/index.html", headers.get("range"), "HEAD".equals(method));
            } else if (("GET".equals(method) || "HEAD".equals(method)) && ("/admin".equals(path) || "/admin/".equals(path) || "/admin.html".equals(path))) {
                serveAsset(out, "static/admin/index.html", headers.get("range"), "HEAD".equals(method));
            } else if (("GET".equals(method) || "HEAD".equals(method)) && path.startsWith("/static/")) {
                String rel = path.substring(1); // "static/..."
                if (rel.contains("..")) {
                    sendTextResponse(out, 403, "text/plain", "Forbidden");
                } else {
                    serveAsset(out, rel, headers.get("range"), "HEAD".equals(method));
                }
            } else if (("GET".equals(method) || "HEAD".equals(method)) && path.startsWith("/tts/")) {
                String fname = path.substring(5);
                if (fname.contains("/") || fname.contains("..")) {
                    sendTextResponse(out, 403, "text/plain", "Forbidden");
                } else {
                    serveFile(out, new File(ttsCacheDir, fname), headers.get("range"), "HEAD".equals(method));
                }
            } else if ("GET".equals(method) && "/api/status".equals(path)) {
                sendJson(out, 200, buildStatusJson());
            } else if ("GET".equals(method) && "/api/device_info".equals(path)) {
                sendJson(out, 200, readDeviceInfo());
            } else if ("GET".equals(method) && "/api/config".equals(path)) {
                JSONObject safe = new JSONObject(cfg.toString());
                String dsKey = cfg.optString("deepseek_api_key", "");
                safe.put("deepseek_api_key_set", !dsKey.isEmpty());
                safe.put("deepseek_api_key_mask", maskKey(dsKey));
                safe.put("deepseek_api_key", "");
                String mmKey = cfg.optString("mimo_api_key", "");
                safe.put("mimo_api_key_set", !mmKey.isEmpty());
                safe.put("mimo_api_key_mask", maskKey(mmKey));
                safe.put("mimo_api_key", "");
                safe.put("presence_enabled", cfg.optBoolean("presence_enabled", true));
                safe.put("presence_interval_min", cfg.optInt("presence_interval_min", 5));
                safe.put("presence_misses_to_sleep", cfg.optInt("presence_misses_to_sleep", 2));
                safe.put("smart_care_enabled", cfg.optBoolean("smart_care_enabled", true));
                safe.put("sit_care_minutes", cfg.optInt("sit_care_minutes", 90));
                safe.put("return_greet_enabled", cfg.optBoolean("return_greet_enabled", true));
                safe.put("return_greet_away_min", cfg.optInt("return_greet_away_min", 30));
                safe.put("speaker_strict_mode", cfg.optBoolean("speaker_strict_mode", false));
                safe.put("speaker_threshold", cfg.optDouble("speaker_threshold", 0.56));
                safe.put("face_threshold", cfg.optDouble("face_threshold", 0.38));
                safe.put("weather_fx_mode", cfg.optString("weather_fx_mode", "auto"));
                safe.put("gps", buildGpsJson());
                safe.put("background", cfg.optString("background", "auto"));
                safe.put("thinking_enabled", cfg.optBoolean("thinking_enabled", false));
                safe.put("reasoning_effort", cfg.optString("reasoning_effort", "low"));
                safe.put("sensors", getSensorsConfig());
                String lanIp = getLanIp();
                safe.put("lan_ip", lanIp);
                safe.put("admin_url", "http://" + lanIp + ":" + port + "/admin");
                sendJson(out, 200, safe);
            } else if ("POST".equals(method) && "/api/config".equals(path)) {
                JSONObject upd = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                java.util.Iterator<String> it = upd.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k.endsWith("_set") || k.endsWith("_mask") || "lan_ip".equals(k) || "admin_url".equals(k)) continue;
                    Object v = upd.get(k);
                    if ((k.endsWith("_api_key")) && v instanceof String && ((String) v).trim().isEmpty()) continue;
                    cfg.put(k, v);
                }
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(cfg.toString(2).getBytes(StandardCharsets.UTF_8));
                }
                String defV = cfg.optString("default_voice", voiceId);
                if (isValidVoice(defV)) voiceId = defV;
                if (faceWatcher != null) {
                    faceWatcher.updateConfig(
                            cfg.optBoolean("presence_enabled", true),
                            cfg.optInt("presence_interval_min", 5),
                            cfg.optInt("presence_misses_to_sleep", 2)
                    );
                }
                if (upd.has("sensors") && sensorConfigListener != null) {
                    JSONObject sc = getSensorsConfig();
                    sensorConfigListener.onSensorConfigChanged(sc);
                    broadcastUi(new JSONObject().put("type", "sensors_cfg").put("sensors", sc));
                    addEventLog("sensor", "更新传感器配置: 双击=" + sc.optString("double_tap_sensitivity")
                            + " 视差=" + sc.optBoolean("gyro_parallax_enabled"));
                }
                if (upd.has("background")) {
                    broadcastUi(new JSONObject().put("type", "background").put("background", cfg.optString("background", "auto")));
                }
                if (upd.has("weather_fx_mode")) {
                    broadcastUi(new JSONObject().put("type", "weather_fx").put("mode", cfg.optString("weather_fx_mode", "auto")));
                }
                httpPool.execute(this::refreshBalance);
                httpPool.execute(this::refreshWeather);
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("GET".equals(method) && "/api/geo".equals(path)) {
                String q = "";
                if (rawTarget.contains("q=")) {
                    q = rawTarget.substring(rawTarget.indexOf("q=") + 2);
                    if (q.contains("&")) q = q.substring(0, q.indexOf('&'));
                    q = URLDecoder.decode(q, "UTF-8").trim();
                }
                sendJson(out, 200, geocodeCity(q));
            } else if ("GET".equals(method) && "/api/memory".equals(path)) {
                sendJson(out, 200, listAndReadMemory());
            } else if ("POST".equals(method) && "/api/memory".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String fname = body.optString("file", "").trim();
                String content = body.optString("content", "");
                if (!fname.matches("^[A-Za-z0-9._-]+\\.md$")) {
                    sendJson(out, 400, new JSONObject().put("ok", false).put("error", "invalid filename"));
                } else {
                    File target = new File(memoryDir, fname);
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        fos.write(content.getBytes(StandardCharsets.UTF_8));
                    }
                    sendJson(out, 200, new JSONObject().put("ok", true).put("file", fname));
                }
            } else if ("POST".equals(method) && "/api/chat".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String text = body.optString("text", "").trim();
                if (text.isEmpty()) {
                    sendJson(out, 400, new JSONObject().put("error", "empty"));
                } else {
                    cancelCurrentReply();
                    broadcastUi(new JSONObject().put("type", "stop_audio"));
                    JSONObject res = streamAgentReply(text, null);
                    sendJson(out, 200, res);
                }
            } else if ("POST".equals(method) && "/api/vision".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String imgB64 = body.optString("image_base64", "");
                if (imgB64.contains(",")) imgB64 = imgB64.substring(imgB64.indexOf(',') + 1);
                String q = body.optString("question", "看看主人现在在干嘛，用可爱的口吻打招呼或吐槽一句").trim();
                String desc = describeImageWithVlm(imgB64, q);
                cancelCurrentReply();
                broadcastUi(new JSONObject().put("type", "stop_audio"));
                JSONObject res = streamAgentReply(q, desc);
                sendJson(out, 200, res);
            } else if ("POST".equals(method) && "/api/action".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                if (body.has("character")) {
                    character = body.optString("character", "deepseek");
                    broadcastUi(new JSONObject().put("type", "character").put("character", character));
                }
                if (body.has("action")) {
                    String act = body.optString("action", "lean");
                    action = ("lean".equals(act) || "sway".equals(act)) ? act : "lean";
                    broadcastUi(new JSONObject().put("type", "action").put("action", act));
                }
                sendJson(out, 200, new JSONObject().put("character", character).put("action", action));
            } else if ("POST".equals(method) && "/api/voice".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String vid = body.optString("voice_id", "");
                if (!isValidVoice(vid)) {
                    sendJson(out, 400, new JSONObject().put("error", "invalid voice"));
                } else {
                    voiceId = vid;
                    String sample = "音色切换好啦，喊小鱼小鱼就能随时叫我哦~";
                    String audio = synthesizeTts(sample, vid);
                    broadcastUi(new JSONObject().put("type", "stop_audio"));
                    broadcastUi(new JSONObject().put("type", "wake").put("reply", sample).put("audio_url", audio).put("rate", 1.05));
                    sendJson(out, 200, new JSONObject().put("voice", vid).put("reply", sample).put("audio_url", audio));
                }
            } else if ("POST".equals(method) && "/api/sensor_event".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                sendJson(out, 200, handleSensorEventDirect(body));
            } else if ("GET".equals(method) && "/api/presence_status".equals(path)) {
                sendJson(out, 200, faceWatcher != null ? faceWatcher.getStatusJson() : new JSONObject().put("enabled", false));
            } else if ("POST".equals(method) && "/api/presence_check".equals(path)) {
                JSONObject res = faceWatcher != null ? faceWatcher.runCheck("manual_test") : new JSONObject().put("enabled", false);
                sendJson(out, 200, res);
            } else if ("GET".equals(method) && "/api/screenshot".equals(path)) {
                byte[] jpg = screenshotProvider != null ? screenshotProvider.captureJpeg() : null;
                if (jpg == null || jpg.length == 0) {
                    sendJson(out, 503, new JSONObject().put("ok", false).put("error", "screen unavailable"));
                } else {
                    String hdr = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpg.length + "\r\n"
                            + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                            + "Access-Control-Allow-Origin: *\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.UTF_8));
                    out.write(jpg);
                    out.flush();
                }
            } else if ("POST".equals(method) && "/api/session/compact".equals(path)) {
                compactAndResetSession(true);
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("GET".equals(method) && "/api/reminders".equals(path)) {
                sendJson(out, 200, buildRemindersJson());
            } else if ("POST".equals(method) && "/api/reminders".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                int mins = Math.max(1, Math.min(1440, body.optInt("minutes", 30)));
                String msg = body.optString("message", "该休息一下啦~").trim();
                if (msg.isEmpty()) msg = "该休息一下啦~";
                long due = body.optLong("due_sec", (System.currentTimeMillis() / 1000L) + mins * 60L);
                String rid = UUID.randomUUID().toString().substring(0, 8);
                reminders.add(new Reminder(rid, due, msg));
                saveReminders();
                sendJson(out, 200, new JSONObject().put("ok", true).put("id", rid).put("reminders", buildRemindersJson().optJSONArray("reminders")));
            } else if ("POST".equals(method) && "/api/reminders/delete".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String rid = body.optString("id", "").trim();
                boolean removed = false;
                for (Reminder r : reminders) {
                    if (r.id.equals(rid)) {
                        reminders.remove(r);
                        removed = true;
                        break;
                    }
                }
                if (removed) saveReminders();
                sendJson(out, 200, new JSONObject().put("ok", true).put("removed", removed));
            } else if ("POST".equals(method) && "/api/memory/distill".equals(path)) {
                sendJson(out, 200, distillDailyMemory(true));
            } else if ("GET".equals(method) && "/api/hotupdate/list".equals(path)) {
                sendJson(out, 200, listOverridesJson());
            } else if ("POST".equals(method) && "/api/hotupdate/upload".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                sendJson(out, 200, handleHotUpdateUpload(body));
            } else if ("POST".equals(method) && "/api/hotupdate/reset".equals(path)) {
                JSONObject body = reqBody.length > 0 ? new JSONObject(new String(reqBody, StandardCharsets.UTF_8)) : new JSONObject();
                sendJson(out, 200, handleHotUpdateReset(body));
            } else if ("GET".equals(method) && "/api/speakers".equals(path)) {
                sendJson(out, 200, buildSpeakersJson());
            } else if ("POST".equals(method) && "/api/speakers/enroll_start".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String name = body.optString("name", "主人").trim();
                if (name.isEmpty()) name = "主人";
                int samples = Math.max(1, Math.min(5, body.optInt("samples", 3)));
                enrollingSpeaker = name;
                enrollingTotal = samples;
                enrollingRemaining = samples;
                broadcastState(true, "请连续说 " + samples + " 句话以录入「" + name + "」声纹 (0/" + samples + ")…");
                sendJson(out, 200, new JSONObject().put("ok", true).put("enrolling", name).put("samples", samples));
            } else if ("POST".equals(method) && "/api/speakers/enroll_cancel".equals(path)) {
                enrollingSpeaker = null;
                enrollingRemaining = 0;
                broadcastState(false, "喊“小鱼小鱼”唤醒");
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("POST".equals(method) && "/api/speakers/delete".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String name = body.optString("name", "").trim();
                synchronized (speakerProfiles) {
                    speakerProfiles.remove(name);
                }
                saveSpeakers();
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("GET".equals(method) && "/api/faces".equals(path)) {
                sendJson(out, 200, buildFacesJson());
            } else if ("POST".equals(method) && "/api/faces/enroll".equals(path)) {
                JSONObject body = reqBody.length > 0 ? new JSONObject(new String(reqBody, StandardCharsets.UTF_8)) : new JSONObject();
                String name = body.optString("name", "主人").trim();
                if (name.isEmpty()) name = "主人";
                int samples = Math.max(1, Math.min(5, body.optInt("samples", 3)));
                sendJson(out, 200, enrollFaceSync(name, samples));
            } else if ("POST".equals(method) && "/api/faces/identify".equals(path)) {
                sendJson(out, 200, identifyFaceSync());
            } else if ("POST".equals(method) && "/api/return_greet/test".equals(path)) {
                sendJson(out, 200, triggerReturnGreetingSync(true));
            } else if ("POST".equals(method) && "/api/poke".equals(path)) {
                sendJson(out, 200, handlePokeEasterEgg());
            } else if ("GET".equals(method) && "/api/notes".equals(path)) {
                sendJson(out, 200, listAndReadNotes());
            } else if ("POST".equals(method) && "/api/notes".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String fname = body.optString("file", "").trim();
                String content = body.optString("content", "");
                if (!fname.matches("^[A-Za-z0-9\\u4e00-\\u9fa5._ -]+\\.(md|txt)$") || fname.contains("..")) {
                    sendJson(out, 400, new JSONObject().put("ok", false).put("error", "文件名须以 .md 或 .txt 结尾且不含特殊路径符"));
                } else {
                    if (!notesDir.exists()) notesDir.mkdirs();
                    File target = new File(notesDir, fname);
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        fos.write(content.getBytes(StandardCharsets.UTF_8));
                    }
                    sendJson(out, 200, new JSONObject().put("ok", true).put("file", fname).put("chars", content.length()));
                }
            } else if ("POST".equals(method) && "/api/notes/delete".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String fname = body.optString("file", "").trim();
                boolean ok = false;
                if (!fname.contains("/") && !fname.contains("..")) {
                    File target = new File(notesDir, fname);
                    if (target.exists()) ok = target.delete();
                }
                sendJson(out, 200, new JSONObject().put("ok", ok));
            } else if ("POST".equals(method) && "/api/notes/search".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String q = body.optString("query", "").trim();
                JSONObject sRes = searchLocalNotesJson(q, 5);
                addEventLog("rag", "笔记检索「" + q + "」命中 " + sRes.optJSONArray("hits").length() + " 条");
                sendJson(out, 200, sRes);
            } else if ("GET".equals(method) && "/api/logs".equals(path)) {
                JSONArray arr = new JSONArray();
                synchronized (eventLogs) {
                    for (JSONObject row : eventLogs) arr.put(row);
                }
                sendJson(out, 200, new JSONObject().put("ok", true).put("logs", arr));
            } else if ("POST".equals(method) && "/api/logs/clear".equals(path)) {
                synchronized (eventLogs) { eventLogs.clear(); }
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("GET".equals(method) && "/api/backup/export".equals(path)) {
                sendJson(out, 200, exportFullBackupJson());
            } else if ("POST".equals(method) && "/api/backup/import".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                sendJson(out, 200, importFullBackupJson(body));
            } else if ("POST".equals(method) && "/api/faces/delete".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String name = body.optString("name", "").trim();
                synchronized (faceProfiles) {
                    faceProfiles.remove(name);
                }
                saveFaces();
                sendJson(out, 200, new JSONObject().put("ok", true));
            } else if ("POST".equals(method) && "/api/gps/refresh".equals(path)) {
                startGpsTracking();
                httpPool.execute(this::refreshWeather);
                sendJson(out, 200, buildGpsJson());
            } else if ("POST".equals(method) && "/api/screen".equals(path)) {
                JSONObject body = new JSONObject(new String(reqBody, StandardCharsets.UTF_8));
                String act = body.optString("action", "wake");
                if ("sleep".equals(act)) {
                    if (onSleepScreenCallback != null) onSleepScreenCallback.run();
                } else {
                    if (faceWatcher != null) faceWatcher.resetMissesOnUserActivity();
                    if (onWakeScreenCallback != null) onWakeScreenCallback.run();
                }
                sendJson(out, 200, new JSONObject().put("ok", true).put("action", act));
            } else if ("POST".equals(method) && "/api/presence_greet".equals(path)) {
                int h = Calendar.getInstance(CST).get(Calendar.HOUR_OF_DAY);
                String p;
                if (h >= 5 && h < 11) p = "主人刚坐回书桌前，用简短元气的早安问候他并提一句今日天气。";
                else if (h >= 11 && h < 18) p = "主人坐回书桌前了，简短元气地陪他继续加油。";
                else if (h >= 18 && h < 23) p = "晚上主人来到桌前了，温柔简短打个招呼。";
                else p = "深夜了主人还在桌前，傲娇关心催他早点休息。";
                cancelCurrentReply();
                JSONObject res = streamAgentReply(p, null);
                sendJson(out, 200, res);
            } else {
                sendTextResponse(out, 404, "text/plain", "Not Found: " + path);
            }
            socket.close();
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private JSONObject buildStatusJson() {
        JSONObject j = new JSONObject();
        try {
            Calendar cal = Calendar.getInstance(CST);
            boolean isAwake = (System.currentTimeMillis() / 1000.0) < awakeUntilSec;
            boolean ready = voiceDaemon != null && voiceDaemon.isReady();
            String micStatus = isAwake ? "正在听你说话…"
                    : (ready ? "喊“小鱼小鱼”唤醒" : (extractStatus != null ? extractStatus : "语音引擎加载中…"));
            j.put("time", formatCst("HH:mm"))
                    .put("sec", formatCst("ss"))
                    .put("date", formatCst("MM-dd"))
                    .put("full_date", formatCst("yyyy-MM-dd"))
                    .put("weekday", WEEKDAYS_CN[cal.get(Calendar.DAY_OF_WEEK)])
                    .put("character", character)
                    .put("action", action)
                    .put("awake", isAwake)
                    .put("mic_status", micStatus)
                    .put("asr_ready", ready)
                    .put("daemon_ready", ready)
                    .put("last_reply", lastReply)
                    .put("balance", balanceObj)
                    .put("weather", weatherObj)
                    .put("solar_term", computeSolarTermJson())
                    .put("countdowns", computeCountdowns())
                    .put("battery", readBatteryInfo())
                    .put("voice", voiceId)
                    .put("background", cfg.optString("background", "auto"))
                    .put("weather_fx_mode", cfg.optString("weather_fx_mode", "auto"))
                    .put("network_online", networkOnline)
                    .put("sensors", getSensorsConfig())
                    .put("gps", buildGpsJson())
                    .put("speaker", new JSONObject()
                            .put("last_name", lastSpeakerName)
                            .put("last_score", Math.round(lastSpeakerScore * 1000.0) / 1000.0)
                            .put("enrolling", enrollingSpeaker != null ? enrollingSpeaker : ""))
                    .put("face_id", new JSONObject()
                            .put("last_name", lastFaceName)
                            .put("last_score", Math.round(lastFaceScore * 1000.0) / 1000.0)
                            .put("updated_at", lastFaceIdentifiedAt))
                    .put("token_stats", buildTokenStatsJson())
                    .put("voices", buildVoicesJson())
                    .put("events", new JSONArray())
                    .put("event_seq", 0);
        } catch (Exception ignored) {}
        return j;
    }

    // ==================== UI WebSocket (/ws/ui) ====================
    private void handleUiWebSocket(Socket socket, InputStream in, OutputStream out, String wsKey) throws Exception {
        if (wsKey == null) {
            socket.close();
            return;
        }
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        String accept = Base64.encodeToString(sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.UTF_8));
        out.flush();
        socket.setSoTimeout(0);

        UiWsClient client = new UiWsClient(socket, out);
        uiClients.add(client);
        try {
            boolean isAwake = (System.currentTimeMillis() / 1000.0) < awakeUntilSec;
            boolean ready = voiceDaemon != null && voiceDaemon.isReady();
            String ms = isAwake ? "正在听你说话…" : (ready ? "喊“小鱼小鱼”唤醒" : (extractStatus != null ? extractStatus : "语音引擎加载中…"));
            client.sendText(new JSONObject()
                    .put("type", "state").put("awake", isAwake)
                    .put("character", character).put("mic_status", ms).toString());

            // Read loop for incoming UI messages (playback_done, ping, close)
            while (running && !socket.isClosed()) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
                }
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask, 0, 4);
                if (len > 2 * 1024 * 1024) break;
                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    readFully(in, payload, 0, (int) len);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                    }
                }
                if (opcode == 0x8) break;
                if (opcode == 0x9) {
                    client.sendPong(payload);
                } else if (opcode == 0x1) {
                    try {
                        JSONObject msg = new JSONObject(new String(payload, StandardCharsets.UTF_8));
                        if ("playback_done".equals(msg.optString("type"))) {
                            boolean wasSpeakingTts = isSpeaking;
                            isSpeaking = false;
                            speechMaxEndSec = 0.0;
                            double nowSec = System.currentTimeMillis() / 1000.0;
                            if (pendingFollowUpListen) {
                                pendingFollowUpListen = false;
                                double chimeMute = Math.max(0.45, 1.12 - 0.50); // 0.62s for 1.12s MiMo "deep deep~"
                                muteMicUntilSec = nowSec + chimeMute;
                                awakeUntilSec = nowSec + chimeMute + 6.0;
                                Log.i(TAG, "[FollowUp] Playback finished -> MiMo deepdeep chime (unmute at 0.62s) + 6s auto-listen!");
                                broadcastUi(new JSONObject().put("type", "followup_chime"));
                                broadcastState(true, "deep deep~ 请继续说…");
                            } else if (wasSpeakingTts) {
                                // Only apply short 0.22s reverb tail for full TTS replies (never re-mute after wake MP3!)
                                muteMicUntilSec = Math.max(muteMicUntilSec, nowSec + 0.22);
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
        } finally {
            uiClients.remove(client);
            client.close();
        }
    }

    private void broadcastState(boolean awake, String micStatus) {
        try {
            broadcastUi(new JSONObject().put("type", "state").put("awake", awake).put("mic_status", micStatus));
        } catch (Exception ignored) {}
    }

    private void broadcastUi(JSONObject msg) {
        if (uiClients.isEmpty()) return;
        String json = msg.toString();
        for (UiWsClient c : uiClients) {
            if (!c.sendText(json)) {
                uiClients.remove(c);
                c.close();
            }
        }
    }

    private static class UiWsClient {
        private final Socket socket;
        private final OutputStream out;

        UiWsClient(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized boolean sendText(String text) {
            return sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void sendPong(byte[] payload) {
            sendFrame(0xA, payload);
        }

        private boolean sendFrame(int opcode, byte[] payload) {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(payload.length + 10);
                baos.write(0x80 | (opcode & 0x0F));
                int len = payload.length;
                if (len < 126) {
                    baos.write(len);
                } else if (len < 65536) {
                    baos.write(126);
                    baos.write((len >> 8) & 0xFF);
                    baos.write(len & 0xFF);
                } else {
                    baos.write(127);
                    for (int i = 7; i >= 0; i--) baos.write((int) ((len >>> (i * 8)) & 0xFF));
                }
                baos.write(payload);
                out.write(baos.toByteArray());
                out.flush();
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        void close() {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    // ==================== Static & Range File Serving ====================
    private void serveAsset(OutputStream out, String assetPath, String rangeHeader, boolean headOnly) throws IOException {
        File override = resolveOverrideFile(assetPath);
        if (override != null && override.exists() && override.isFile()) {
            serveFile(out, override, rangeHeader, headOnly);
            return;
        }
        AssetManager am = context.getAssets();
        long totalLen = -1;
        try (AssetFileDescriptor afd = am.openFd(assetPath)) {
            totalLen = afd.getLength();
        } catch (IOException ignored) {
            // Compressed asset: read to byte array to know exact length
        }

        String mime = guessMime(assetPath);
        if (totalLen >= 0) {
            try (InputStream is = am.open(assetPath)) {
                serveStreamWithRange(out, is, totalLen, mime, rangeHeader, headOnly);
            }
        } else {
            byte[] data;
            try (InputStream is = am.open(assetPath)) {
                data = readStreamBytes(is);
            } catch (IOException e) {
                sendTextResponse(out, 404, "text/plain", "Asset not found: " + assetPath);
                return;
            }
            serveBytesWithRange(out, data, mime, rangeHeader, headOnly);
        }
    }

    private void serveFile(OutputStream out, File f, String rangeHeader, boolean headOnly) throws IOException {
        if (!f.exists() || !f.isFile()) {
            sendTextResponse(out, 404, "text/plain", "File not found");
            return;
        }
        try (InputStream is = new FileInputStream(f)) {
            serveStreamWithRange(out, is, f.length(), guessMime(f.getName()), rangeHeader, headOnly);
        }
    }

    private void serveStreamWithRange(OutputStream out, InputStream is, long totalLen, String mime, String rangeHeader, boolean headOnly) throws IOException {
        long start = 0;
        long end = totalLen - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String s1 = spec.substring(0, dash).trim();
                String s2 = spec.substring(dash + 1).trim();
                if (!s1.isEmpty()) start = Long.parseLong(s1);
                if (!s2.isEmpty()) end = Long.parseLong(s2);
                if (end >= totalLen) end = totalLen - 1;
                if (start <= end && start < totalLen) partial = true;
            }
        }
        long contentLen = end - start + 1;
        StringBuilder hdr = new StringBuilder();
        hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(contentLen).append("\r\n");
        if (partial) {
            hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLen).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        if (!headOnly) {
            if (start > 0) skipFully(is, start);
            byte[] buf = new byte[32768];
            long rem = contentLen;
            while (rem > 0) {
                int n = is.read(buf, 0, (int) Math.min(buf.length, rem));
                if (n < 0) break;
                out.write(buf, 0, n);
                rem -= n;
            }
        }
        out.flush();
    }

    private void serveBytesWithRange(OutputStream out, byte[] data, String mime, String rangeHeader, boolean headOnly) throws IOException {
        int totalLen = data.length;
        int start = 0;
        int end = totalLen - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String s1 = spec.substring(0, dash).trim();
                String s2 = spec.substring(dash + 1).trim();
                if (!s1.isEmpty()) start = Integer.parseInt(s1);
                if (!s2.isEmpty()) end = Integer.parseInt(s2);
                if (end >= totalLen) end = totalLen - 1;
                if (start <= end && start < totalLen) partial = true;
            }
        }
        int contentLen = Math.max(0, end - start + 1);
        StringBuilder hdr = new StringBuilder();
        hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(contentLen).append("\r\n");
        if (partial) {
            hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLen).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        if (!headOnly && contentLen > 0) {
            out.write(data, start, contentLen);
        }
        out.flush();
    }

    private void sendJson(OutputStream out, int code, JSONObject obj) throws IOException {
        sendTextResponse(out, code, "application/json; charset=utf-8", obj.toString());
    }

    private void sendTextResponse(OutputStream out, int code, String mime, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String statusText = (code == 200) ? "OK" : (code == 204 ? "No Content" : (code == 400 ? "Bad Request" : "Error"));
        String hdr = "HTTP/1.1 " + code + " " + statusText + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        if (bytes.length > 0) out.write(bytes);
        out.flush();
    }

    private static String guessMime(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".webm")) return "video/webm";
        if (p.endsWith(".mp4")) return "video/mp4";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".wav")) return "audio/wav";
        if (p.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private String formatCst(String pattern) {
        SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.US);
        sdf.setTimeZone(CST);
        return sdf.format(new Date());
    }

    private static String maskKey(String k) {
        if (k == null || k.isEmpty()) return "";
        if (k.length() <= 8) return "****";
        return k.substring(0, 4) + "****" + k.substring(k.length() - 4);
    }

    private String getLanIp() {
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.connect(InetAddress.getByName("223.5.5.5"), 80);
            return ds.getLocalAddress().getHostAddress();
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }

    private JSONObject geocodeCity(String q) {
        JSONObject res = new JSONObject();
        try {
            if (q.isEmpty()) return res.put("results", new JSONArray());
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            String url = "https://geocoding-api.open-meteo.com/v1/search?name=" + enc + "&count=5&language=zh";
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            if (conn.getResponseCode() == 200) {
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                conn.disconnect();
                return data;
            }
            conn.disconnect();
            res.put("results", new JSONArray());
        } catch (Exception e) {
            try { res.put("results", new JSONArray()).put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    // ==================== Persistent Reminders ====================
    private void loadReminders() {
        try {
            if (!remindersFile.exists()) return;
            JSONArray arr = new JSONArray(readFileText(remindersFile));
            long nowSec = System.currentTimeMillis() / 1000L;
            int loaded = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                boolean fired = o.optBoolean("fired", false);
                long due = o.optLong("due_sec", 0L);
                if (fired && nowSec - due > 86400L) continue;
                if (!fired && due < nowSec - 3600L) continue; // Skip very stale unfired reminders > 1h past
                Reminder r = new Reminder(
                        o.optString("id", UUID.randomUUID().toString().substring(0, 8)),
                        due,
                        o.optString("message", "提醒")
                );
                r.fired = fired;
                reminders.add(r);
                loaded++;
            }
            Log.i(TAG, "[Reminders] Restored " + loaded + " reminders from disk");
        } catch (Exception e) {
            Log.w(TAG, "[Reminders] load err: " + e.getMessage());
        }
    }

    private synchronized void saveReminders() {
        try {
            JSONArray arr = new JSONArray();
            long nowSec = System.currentTimeMillis() / 1000L;
            for (Reminder r : reminders) {
                if (r.fired && nowSec - r.dueSec > 86400L) continue;
                arr.put(new JSONObject()
                        .put("id", r.id)
                        .put("due_sec", r.dueSec)
                        .put("message", r.message)
                        .put("fired", r.fired));
            }
            File tmp = new File(remindersFile.getParentFile(), "reminders.json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(remindersFile)) {
                try (FileOutputStream fos = new FileOutputStream(remindersFile)) {
                    fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "[Reminders] save err: " + e.getMessage());
        }
    }

    private JSONObject buildRemindersJson() {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
            sdf.setTimeZone(CST);
            long nowSec = System.currentTimeMillis() / 1000L;
            List<Reminder> sorted = new ArrayList<>(reminders);
            Collections.sort(sorted, Comparator.comparingLong(a -> a.dueSec));
            for (Reminder r : sorted) {
                long remMin = Math.max(0L, (r.dueSec - nowSec + 59L) / 60L);
                arr.put(new JSONObject()
                        .put("id", r.id)
                        .put("due_sec", r.dueSec)
                        .put("due_str", sdf.format(new Date(r.dueSec * 1000L)))
                        .put("remaining_min", r.fired ? 0 : remMin)
                        .put("message", r.message)
                        .put("fired", r.fired));
            }
            res.put("ok", true).put("reminders", arr);
        } catch (Exception ignored) {}
        return res;
    }

    // ==================== TTS Cache Auto-Pruning ====================
    private void pruneTtsCache() {
        try {
            File[] files = ttsCacheDir.listFiles();
            if (files == null || files.length == 0) return;
            long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
            List<File> kept = new ArrayList<>();
            int deleted = 0;
            for (File f : files) {
                if (!f.isFile()) continue;
                if (f.lastModified() < cutoff) {
                    if (f.delete()) deleted++;
                } else {
                    kept.add(f);
                }
            }
            if (kept.size() > 40) {
                Collections.sort(kept, Comparator.comparingLong(File::lastModified));
                for (int i = 0; i < kept.size() - 40; i++) {
                    if (kept.get(i).delete()) deleted++;
                }
            }
            if (deleted > 0) Log.i(TAG, "[TtsCache] Pruned " + deleted + " old cached audio files");
        } catch (Exception e) {
            Log.w(TAG, "[TtsCache] prune err: " + e.getMessage());
        }
    }

    // ==================== Presence-Aware Smart Care ====================
    private void onPresenceResult(boolean present, boolean wokeFromSleep) {
        long nowSec = System.currentTimeMillis() / 1000L;
        if (!present) {
            continuousSeatedStartSec = 0L;
            if (awaySinceSec == 0L) {
                awaySinceSec = nowSec;
            }
            return;
        }
        long awaySec = (awaySinceSec > 0L) ? (nowSec - awaySinceSec) : 0L;
        awaySinceSec = 0L;

        // 1. Check 30-minute away personalized return greeting (runs YuNet+SFace face ID first!)
        long minAwaySec = Math.max(5, cfg.optInt("return_greet_away_min", 30)) * 60L;
        boolean shouldReturnGreet = cfg.optBoolean("return_greet_enabled", true)
                && awaySec >= minAwaySec
                && (nowSec - lastReturnGreetSec) >= minAwaySec;

        if (shouldReturnGreet) {
            lastReturnGreetSec = nowSec;
            Log.i(TAG, "[ReturnGreet] User returned after " + (awaySec / 60L) + " min away -> identifying face & greeting!");
            httpPool.execute(() -> {
                try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                triggerReturnGreetingSync(false);
            });
        } else {
            // Normal periodic face identification when already seated
            boolean hasFaces;
            synchronized (faceProfiles) {
                hasFaces = !faceProfiles.isEmpty();
            }
            if (hasFaces && (wokeFromSleep || nowSec - lastFaceIdentifiedAt >= 240L)) {
                httpPool.execute(() -> {
                    try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                    identifyFaceSync();
                });
            }
        }
        if (continuousSeatedStartSec == 0L || wokeFromSleep) {
            continuousSeatedStartSec = nowSec;
            return;
        }
        if (!cfg.optBoolean("smart_care_enabled", true)) return;
        int sitMin = cfg.optInt("sit_care_minutes", 90);
        if (sitMin > 0
                && (nowSec - continuousSeatedStartSec) >= sitMin * 60L
                && (nowSec - lastSitCareSec) >= sitMin * 60L) {
            lastSitCareSec = nowSec;
            continuousSeatedStartSec = nowSec;
            String msg = "主人，你已经在桌前专注满" + sitMin + "分钟啦，起来伸个懒腰、喝口水放松一下吧~";
            Log.i(TAG, "[SmartCare] Prolonged sitting alert (" + sitMin + "min)");
            httpPool.execute(() -> speakCareMessage(msg));
        }
    }

    private void checkWeatherShiftCare(String city, double tempVal, int code, String desc) {
        long nowSec = System.currentTimeMillis() / 1000L;
        double oldTemp = prevWeatherTemp;
        int oldCode = prevWeatherCode;
        prevWeatherTemp = tempVal;
        prevWeatherCode = code;
        if (oldCode < 0 || Double.isNaN(oldTemp)) return;
        if (!cfg.optBoolean("smart_care_enabled", true)) return;
        if (faceWatcher == null || !faceWatcher.isUserPresent()) return;
        if (nowSec - lastWeatherCareSec < 4L * 3600L) return;

        String careMsg = null;
        if (oldCode < 51 && code >= 51) {
            careMsg = "主人，外面" + city + "刚转成" + desc + "天气啦，出门记得带伞添衣哦~";
        } else if (oldTemp - tempVal >= 5.0) {
            careMsg = "主人，外面降温挺明显的，现在" + Math.round(tempVal) + "度啦，注意别着凉哦~";
        }
        if (careMsg != null) {
            lastWeatherCareSec = nowSec;
            final String finalMsg = careMsg;
            Log.i(TAG, "[SmartCare] Weather shift alert: " + finalMsg);
            httpPool.execute(() -> speakCareMessage(finalMsg));
        }
    }

    private JSONObject triggerReturnGreetingSync(boolean isTest) {
        JSONObject res = new JSONObject();
        try {
            boolean hasFaces;
            synchronized (faceProfiles) { hasFaces = !faceProfiles.isEmpty(); }
            String who = "主人";
            double score = 0.0;
            if (hasFaces) {
                JSONObject idRes = identifyFaceSync();
                String matched = idRes.optString("name", "");
                score = idRes.optDouble("score", 0.0);
                if (matched.isEmpty() || "陌生人".equals(matched) || "未录入人脸".equals(matched)) {
                    if (!isTest) {
                        Log.i(TAG, "[ReturnGreet] Skipping greeting for unrecognized face (" + matched + ")");
                        return res.put("ok", false).put("skipped", true).put("name", matched);
                    }
                    who = "主人";
                } else {
                    who = matched;
                }
            }

            int h = Calendar.getInstance(CST).get(Calendar.HOUR_OF_DAY);
            String[] pool;
            if (h >= 5 && h < 11) {
                pool = new String[]{
                        "早安，" + who + "！新的一天也要元气满满哦~",
                        who + "早上好呀！小鱼已经在这里等你啦~"
                };
            } else if (h >= 11 && h < 14) {
                pool = new String[]{
                        "欢迎回来，" + who + "！中午记得好好吃饭休息一下哦~",
                        who + "回来啦！午休时间也要照顾好自己呀~"
                };
            } else if (h >= 14 && h < 18) {
                pool = new String[]{
                        "欢迎回来，" + who + "！下午继续一起加油呀~",
                        "呀，" + who + "回来啦！喝口水接着冲吧~"
                };
            } else if (h >= 18 && h < 23) {
                pool = new String[]{
                        "欢迎回来，" + who + "！忙了一阵辛苦啦~",
                        who + "回来啦！晚上也由小鱼陪着你哦~"
                };
            } else {
                pool = new String[]{
                        "这么晚还回来呀，" + who + "，注意别熬太晚早点休息哦~",
                        who + "夜深啦，忙完这一小会儿就去睡吧~"
                };
            }
            String greet = pool[rng.nextInt(pool.length)];
            broadcastUi(new JSONObject().put("type", "action").put("action", "wave"));
            speakCareMessage(greet);
            Log.i(TAG, "[ReturnGreet] Greeted " + who + " (score=" + score + "): " + greet);
            return res.put("ok", true).put("name", who).put("score", score).put("reply", greet);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    private void speakCareMessage(String msg) {
        try {
            double nowSec = System.currentTimeMillis() / 1000.0;
            if (isSpeaking || nowSec < awakeUntilSec) return;
            String audio = synthesizeTts(msg, voiceId);
            lastReply = msg;
            lastReplyTsSec = nowSec;
            broadcastUi(new JSONObject().put("type", "wake").put("reply", msg).put("audio_url", audio).put("rate", 1.05));
        } catch (Exception e) {
            Log.w(TAG, "[SmartCare] speak err: " + e.getMessage());
        }
    }

    // ==================== Auto Daily Memory Distillation ====================
    private JSONObject distillDailyMemory(boolean manual) {
        JSONObject res = new JSONObject();
        if (distillingMemory) {
            try { return res.put("ok", false).put("message", "正在提炼中，请稍候"); } catch (Exception ignored) { return res; }
        }
        distillingMemory = true;
        try {
            String apiKey = cfg.optString("deepseek_api_key", "");
            if (apiKey.isEmpty()) return res.put("ok", false).put("message", "未配置 DeepSeek API Key");

            List<JSONObject> snap;
            synchronized (chatHistory) {
                int start = Math.max(0, chatHistory.size() - 40);
                snap = new ArrayList<>(chatHistory.subList(start, chatHistory.size()));
            }
            StringBuilder transcript = new StringBuilder();
            int validCount = 0;
            for (JSONObject m : snap) {
                String role = m.optString("role", "");
                String content = m.optString("content", "").trim();
                if ((!"user".equals(role) && !"assistant".equals(role)) || content.isEmpty()) continue;
                int dynIdx = content.indexOf("\n\n[实时状态]");
                if (dynIdx > 0) content = content.substring(0, dynIdx).trim();
                if (content.length() > 180) content = content.substring(0, 180) + "…";
                transcript.append("user".equals(role) ? "主人: " : "小鱼: ").append(content).append("\n");
                validCount++;
            }
            if (validCount < 2) {
                return res.put("ok", false).put("message", "当前对话太少，暂无可提炼的长期记忆");
            }

            String base = cfg.optString("deepseek_base_url", "https://api.deepseek.com").replaceAll("/+$", "");
            String model = cfg.optString("deepseek_model", "deepseek-flash");
            JSONArray msgs = new JSONArray()
                    .put(new JSONObject().put("role", "system").put("content",
                            "你是私人记忆整理助手。请从下面的对话记录中提炼出值得长期记住的事实（如主人的学习/考研进展、计划、偏好、心情、重要人物或约定）。\n"
                                    + "要求：\n"
                                    + "1. 输出 1~5 条简洁中文要点，每条用「- 」开头，单条不超过 35 字。\n"
                                    + "2. 忽略寒暄、测试唤醒和无意义的闲聊。\n"
                                    + "3. 如果确实没有任何值得长期记住的内容，只回复 NONE。"))
                    .put(new JSONObject().put("role", "user").put("content", transcript.toString()));

            JSONObject payload = new JSONObject()
                    .put("model", model)
                    .put("messages", msgs)
                    .put("stream", false)
                    .put("max_tokens", 320)
                    .put("thinking", new JSONObject().put("type", "disabled"));

            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                conn.disconnect();
                return res.put("ok", false).put("message", "DeepSeek API 返回 " + code);
            }
            JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
            conn.disconnect();
            String summary = data.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim();
            lastDistillMsgCount = chatHistory.size();
            lastDistillDate = formatCst("yyyy-MM-dd");

            if (summary.isEmpty() || "NONE".equalsIgnoreCase(summary)) {
                return res.put("ok", true).put("added", false).put("message", "本次对话多为日常寒暄，无需写入新记忆");
            }
            String todayFile = formatCst("yyyy-MM-dd") + ".md";
            File f = new File(memoryDir, todayFile);
            String header = f.exists() ? "\n" : ("# " + formatCst("yyyy-MM-dd") + " 记忆日记\n\n");
            String block = header + "## " + formatCst("HH:mm") + (manual ? " 手动提炼\n" : " 自动沉淀\n") + summary + "\n";
            try (FileOutputStream fos = new FileOutputStream(f, true)) {
                fos.write(block.getBytes(StandardCharsets.UTF_8));
            }
            Log.i(TAG, "[MemoryDistill] Saved daily summary to " + todayFile);
            return res.put("ok", true).put("added", true).put("file", todayFile).put("summary", summary);
        } catch (Exception e) {
            Log.w(TAG, "[MemoryDistill] err: " + e.getMessage());
            try { res.put("ok", false).put("message", e.getMessage()); } catch (Exception ignored) {}
            return res;
        } finally {
            distillingMemory = false;
        }
    }

    // ==================== LAN Frontend Hot-Update ====================
    private File resolveOverrideFile(String relPath) {
        if (relPath == null || relPath.isEmpty() || relPath.contains("..")) return null;
        String clean = relPath.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (!clean.startsWith("static/")) clean = "static/" + clean;
        try {
            String baseCanon = staticOverrideDir.getCanonicalPath();
            File target = new File(staticOverrideDir, clean);
            String targetCanon = target.getCanonicalPath();
            if (!targetCanon.startsWith(baseCanon + File.separator)) return null;
            return target;
        } catch (Exception e) {
            return null;
        }
    }

    private void collectOverrideFiles(File dir, String prefix, JSONArray out) throws Exception {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String rel = prefix.isEmpty() ? f.getName() : (prefix + "/" + f.getName());
            if (f.isDirectory()) {
                collectOverrideFiles(f, rel, out);
            } else if (f.isFile()) {
                out.put(new JSONObject()
                        .put("path", rel)
                        .put("size", f.length())
                        .put("updated_at", f.lastModified() / 1000L));
            }
        }
    }

    private JSONObject listOverridesJson() {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            if (staticOverrideDir.exists()) {
                collectOverrideFiles(staticOverrideDir, "", arr);
            }
            res.put("ok", true).put("files", arr);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONObject handleHotUpdateUpload(JSONObject body) {
        JSONObject res = new JSONObject();
        try {
            String relPath = body.optString("path", "").trim();
            File target = resolveOverrideFile(relPath);
            if (target == null) return res.put("ok", false).put("error", "无效路径（须位于 static/ 下且不含 ..）");
            byte[] data;
            if (body.has("base64") && !body.optString("base64", "").isEmpty()) {
                String b64 = body.optString("base64", "");
                if (b64.contains(",")) b64 = b64.substring(b64.indexOf(',') + 1);
                data = Base64.decode(b64, Base64.DEFAULT);
            } else if (body.has("content")) {
                data = body.optString("content", "").getBytes(StandardCharsets.UTF_8);
            } else {
                return res.put("ok", false).put("error", "缺少 content 或 base64");
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
            }
            boolean reload = body.optBoolean("reload_ui", true);
            if (reload) {
                broadcastUi(new JSONObject().put("type", "reload_ui"));
            }
            Log.i(TAG, "[HotUpdate] Saved override " + relPath + " (" + data.length + " bytes, reload=" + reload + ")");
            return res.put("ok", true).put("path", relPath).put("size", data.length);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    private void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private JSONObject handleHotUpdateReset(JSONObject body) {
        JSONObject res = new JSONObject();
        try {
            String relPath = body.optString("path", "").trim();
            if (!relPath.isEmpty()) {
                File target = resolveOverrideFile(relPath);
                if (target != null && target.exists()) target.delete();
            } else if (staticOverrideDir.exists()) {
                File[] children = staticOverrideDir.listFiles();
                if (children != null) {
                    for (File c : children) deleteRecursive(c);
                }
            }
            broadcastUi(new JSONObject().put("type", "reload_ui"));
            Log.i(TAG, "[HotUpdate] Reset override (" + (relPath.isEmpty() ? "ALL" : relPath) + ")");
            return res.put("ok", true);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    // ==================== Real-Time Android GPS Location ====================
    public synchronized void startGpsTracking() {
        try {
            boolean hasFine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean hasCoarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            if (!hasFine && !hasCoarse) {
                Log.w(TAG, "[GPS] Location permission not granted yet");
                return;
            }
            if (locationManager == null) {
                locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            }
            if (locationManager == null) return;

            // Check best last-known location immediately across all providers
            Location best = null;
            for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    if (locationManager.isProviderEnabled(prov)) {
                        Location loc = locationManager.getLastKnownLocation(prov);
                        if (loc != null && (best == null || loc.getTime() > best.getTime())) {
                            best = loc;
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (best != null) {
                applyGpsLocation(best);
            }

            if (gpsStarted) return;
            gpsStarted = true;
            gpsListener = new LocationListener() {
                @Override
                public void onLocationChanged(Location loc) {
                    applyGpsLocation(loc);
                }
                @Override public void onStatusChanged(String p, int s, Bundle e) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            Looper mainLooper = Looper.getMainLooper();
            boolean hasFix = !Double.isNaN(gpsLat) && "gps".equals(gpsProvider);
            long intervalMs = hasFix ? (10L * 60L * 1000L) : 2000L; // Fast 2s search until first satellite fix
            float minDist = hasFix ? 500f : 0f;
            for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    if (locationManager.isProviderEnabled(prov)) {
                        locationManager.requestLocationUpdates(prov, intervalMs, minDist, gpsListener, mainLooper);
                        Log.i(TAG, "[GPS] Registered live listener on provider=" + prov + " (interval=" + (intervalMs / 1000) + "s)");
                    }
                } catch (Exception e) {
                    Log.w(TAG, "[GPS] register " + prov + " err: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "[GPS] startGpsTracking err: " + e.getMessage());
        }
    }

    /** Instant real-time indoor fallback via IP geolocation while waiting for hardware GPS satellites. */
    private void resolveIpLocationFallback() {
        String[] urls = {
                "http://ip-api.com/json/?lang=zh-CN",
                "https://ipwho.is/?lang=zh-CN"
        };
        for (String u : urls) {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
                if (conn.getResponseCode() == 200) {
                    JSONObject d = new JSONObject(readStreamText(conn.getInputStream()));
                    conn.disconnect();
                    double lat = d.has("lat") ? d.optDouble("lat", Double.NaN) : d.optDouble("latitude", Double.NaN);
                    double lon = d.has("lon") ? d.optDouble("lon", Double.NaN) : d.optDouble("longitude", Double.NaN);
                    String city = d.optString("city", d.optString("regionName", "")).trim();
                    if (city.endsWith("市") && city.length() > 2) city = city.substring(0, city.length() - 1);
                    if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                        gpsLat = lat;
                        gpsLon = lon;
                        if (!city.isEmpty()) gpsCity = city;
                        gpsProvider = "ip_auto";
                        gpsAccuracy = 3000f;
                        gpsUpdatedAt = System.currentTimeMillis() / 1000L;
                        saveGpsCache();
                        Log.i(TAG, String.format(Locale.US, "[GPS] Indoor real-time IP auto-location: %s (%.4f, %.4f)", gpsCity, gpsLat, gpsLon));
                        return;
                    }
                } else {
                    conn.disconnect();
                }
            } catch (Exception e) {
                Log.w(TAG, "[GPS] IP fallback (" + u + ") err: " + e.getMessage());
            }
        }
    }

    private void applyGpsLocation(Location loc) {
        if (loc == null) return;
        double newLat = loc.getLatitude();
        double newLon = loc.getLongitude();
        boolean wasNotGps = !"gps".equals(gpsProvider);
        boolean moved = Double.isNaN(gpsLat) || Math.abs(newLat - gpsLat) > 0.01 || Math.abs(newLon - gpsLon) > 0.01;
        gpsLat = newLat;
        gpsLon = newLon;
        gpsProvider = loc.getProvider() != null ? loc.getProvider() : "gps";
        gpsAccuracy = loc.hasAccuracy() ? loc.getAccuracy() : -1f;
        gpsUpdatedAt = System.currentTimeMillis() / 1000L;
        Log.i(TAG, String.format(Locale.US, "[GPS] Fix (%s): lat=%.5f lon=%.5f acc=%.0fm",
                gpsProvider, gpsLat, gpsLon, gpsAccuracy));
        // Once hardware GPS gets its first lock, throttle back to 10-min/500m updates to save battery
        if (wasNotGps && "gps".equals(gpsProvider) && locationManager != null && gpsListener != null) {
            try {
                locationManager.removeUpdates(gpsListener);
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 10L * 60L * 1000L, 500f, gpsListener, Looper.getMainLooper());
                Log.i(TAG, "[GPS] First satellite lock acquired -> throttled GPS polling to 10min");
            } catch (Exception ignored) {}
        }
        if (moved || gpsCity.isEmpty()) {
            httpPool.execute(() -> {
                String city = reverseGeocodeCity(gpsLat, gpsLon);
                if (!city.isEmpty()) {
                    gpsCity = city;
                    Log.i(TAG, "[GPS] Reverse-geocoded city -> " + gpsCity);
                }
                saveGpsCache();
                refreshWeather();
            });
        } else {
            saveGpsCache();
        }
    }

    private String reverseGeocodeCity(double lat, double lon) {
        try {
            String url = String.format(Locale.US,
                    "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.5f&longitude=%.5f&localityLanguage=zh",
                    lat, lon);
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            if (conn.getResponseCode() == 200) {
                JSONObject data = new JSONObject(readStreamText(conn.getInputStream()));
                conn.disconnect();
                String city = data.optString("city", "").trim();
                String locality = data.optString("locality", "").trim();
                String admin = data.optString("principalSubdivision", "").trim();
                String picked = !city.isEmpty() ? city : (!locality.isEmpty() ? locality : admin);
                if (picked.endsWith("市") && picked.length() > 2) {
                    picked = picked.substring(0, picked.length() - 1);
                }
                return picked;
            }
            conn.disconnect();
        } catch (Exception e) {
            Log.w(TAG, "[GPS] reverseGeocode err: " + e.getMessage());
        }
        return "";
    }

    private void loadGpsCache() {
        try {
            if (!gpsCacheFile.exists()) return;
            JSONObject j = new JSONObject(readFileText(gpsCacheFile));
            if (j.has("lat") && j.has("lon")) {
                gpsLat = j.optDouble("lat", Double.NaN);
                gpsLon = j.optDouble("lon", Double.NaN);
                gpsCity = j.optString("city", "");
                gpsProvider = j.optString("provider", "cached_gps");
                gpsUpdatedAt = j.optLong("updated_at", 0L);
                Log.i(TAG, "[GPS] Restored last GPS cache: " + gpsCity + " (" + gpsLat + "," + gpsLon + ")");
            }
        } catch (Exception ignored) {}
    }

    private void saveGpsCache() {
        try {
            if (Double.isNaN(gpsLat) || Double.isNaN(gpsLon)) return;
            JSONObject j = new JSONObject()
                    .put("lat", gpsLat)
                    .put("lon", gpsLon)
                    .put("city", gpsCity)
                    .put("provider", gpsProvider)
                    .put("updated_at", gpsUpdatedAt);
            try (FileOutputStream fos = new FileOutputStream(gpsCacheFile)) {
                fos.write(j.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    private JSONObject buildGpsJson() {
        JSONObject j = new JSONObject();
        try {
            boolean ok = !Double.isNaN(gpsLat) && !Double.isNaN(gpsLon);
            j.put("ok", ok)
                    .put("lat", ok ? Math.round(gpsLat * 100000.0) / 100000.0 : JSONObject.NULL)
                    .put("lon", ok ? Math.round(gpsLon * 100000.0) / 100000.0 : JSONObject.NULL)
                    .put("city", gpsCity)
                    .put("provider", gpsProvider)
                    .put("accuracy_m", gpsAccuracy >= 0 ? Math.round(gpsAccuracy) : JSONObject.NULL)
                    .put("updated_at", gpsUpdatedAt);
        } catch (Exception ignored) {}
        return j;
    }

    // ==================== Local 3D-Speaker Voiceprint Profiles ====================
    private static class SpeakerMatchResult {
        final String name;
        final double score;
        SpeakerMatchResult(String name, double score) { this.name = name; this.score = score; }
    }

    private void loadSpeakers() {
        try {
            if (!speakersFile.exists()) return;
            JSONObject root = new JSONObject(readFileText(speakersFile));
            synchronized (speakerProfiles) {
                speakerProfiles.clear();
                java.util.Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String name = it.next();
                    JSONArray samples = root.optJSONArray(name);
                    if (samples == null) continue;
                    List<float[]> list = new ArrayList<>();
                    for (int i = 0; i < samples.length(); i++) {
                        JSONArray vec = samples.optJSONArray(i);
                        if (vec == null || vec.length() == 0) continue;
                        float[] arr = new float[vec.length()];
                        for (int k = 0; k < vec.length(); k++) arr[k] = (float) vec.optDouble(k, 0.0);
                        list.add(arr);
                    }
                    if (!list.isEmpty()) speakerProfiles.put(name, list);
                }
            }
            Log.i(TAG, "[SpeakerID] Loaded " + speakerProfiles.size() + " enrolled speakers");
        } catch (Exception e) {
            Log.w(TAG, "[SpeakerID] load err: " + e.getMessage());
        }
    }

    private void saveSpeakers() {
        try {
            JSONObject root = new JSONObject();
            synchronized (speakerProfiles) {
                for (Map.Entry<String, List<float[]>> en : speakerProfiles.entrySet()) {
                    JSONArray samples = new JSONArray();
                    for (float[] vec : en.getValue()) {
                        JSONArray a = new JSONArray();
                        for (float v : vec) a.put(Math.round(v * 10000.0) / 10000.0);
                        samples.put(a);
                    }
                    root.put(en.getKey(), samples);
                }
            }
            try (FileOutputStream fos = new FileOutputStream(speakersFile)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "[SpeakerID] save err: " + e.getMessage());
        }
    }

    private int addSpeakerEmbedding(String name, float[] emb) {
        int count;
        synchronized (speakerProfiles) {
            List<float[]> list = speakerProfiles.computeIfAbsent(name, k -> new ArrayList<>());
            if (list.size() >= 8) list.remove(0);
            list.add(emb);
            count = list.size();
        }
        saveSpeakers();
        return count;
    }

    private SpeakerMatchResult matchSpeaker(float[] emb) {
        String bestName = "";
        double bestScore = -1.0;
        synchronized (speakerProfiles) {
            for (Map.Entry<String, List<float[]>> en : speakerProfiles.entrySet()) {
                for (float[] ref : en.getValue()) {
                    if (ref.length != emb.length) continue;
                    double dot = 0.0;
                    for (int i = 0; i < emb.length; i++) dot += emb[i] * ref[i];
                    if (dot > bestScore) {
                        bestScore = dot;
                        bestName = en.getKey();
                    }
                }
            }
        }
        return new SpeakerMatchResult(bestName, bestScore);
    }

    private JSONObject buildSpeakersJson() {
        JSONObject res = new JSONObject();
        JSONArray list = new JSONArray();
        try {
            synchronized (speakerProfiles) {
                for (Map.Entry<String, List<float[]>> en : speakerProfiles.entrySet()) {
                    list.put(new JSONObject().put("name", en.getKey()).put("samples", en.getValue().size()));
                }
            }
            res.put("ok", true)
                    .put("speakers", list)
                    .put("enrolling", enrollingSpeaker != null ? enrollingSpeaker : "")
                    .put("strict_mode", cfg.optBoolean("speaker_strict_mode", false))
                    .put("threshold", cfg.optDouble("speaker_threshold", 0.56))
                    .put("last_speaker", lastSpeakerName)
                    .put("last_score", Math.round(lastSpeakerScore * 1000.0) / 1000.0);
        } catch (Exception ignored) {}
        return res;
    }

    // ==================== Local SFace 128-dim Face Recognition Profiles ====================
    private void loadFaces() {
        try {
            if (!facesFile.exists()) return;
            JSONObject root = new JSONObject(readFileText(facesFile));
            synchronized (faceProfiles) {
                faceProfiles.clear();
                java.util.Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String name = it.next();
                    JSONArray samples = root.optJSONArray(name);
                    if (samples == null) continue;
                    List<float[]> list = new ArrayList<>();
                    for (int i = 0; i < samples.length(); i++) {
                        JSONArray vec = samples.optJSONArray(i);
                        if (vec == null || vec.length() == 0) continue;
                        float[] arr = new float[vec.length()];
                        for (int k = 0; k < vec.length(); k++) arr[k] = (float) vec.optDouble(k, 0.0);
                        list.add(arr);
                    }
                    if (!list.isEmpty()) faceProfiles.put(name, list);
                }
            }
            Log.i(TAG, "[FaceID] Loaded " + faceProfiles.size() + " enrolled faces");
        } catch (Exception e) {
            Log.w(TAG, "[FaceID] load err: " + e.getMessage());
        }
    }

    private void saveFaces() {
        try {
            JSONObject root = new JSONObject();
            synchronized (faceProfiles) {
                for (Map.Entry<String, List<float[]>> en : faceProfiles.entrySet()) {
                    JSONArray samples = new JSONArray();
                    for (float[] vec : en.getValue()) {
                        JSONArray a = new JSONArray();
                        for (float v : vec) a.put(Math.round(v * 10000.0) / 10000.0);
                        samples.put(a);
                    }
                    root.put(en.getKey(), samples);
                }
            }
            try (FileOutputStream fos = new FileOutputStream(facesFile)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "[FaceID] save err: " + e.getMessage());
        }
    }

    private JSONObject enrollFaceSync(String name, int samples) {
        JSONObject res = new JSONObject();
        try {
            if (faceWatcher == null) return res.put("ok", false).put("error", "摄像头模块未就绪");
            int added = 0;
            for (int i = 0; i < samples; i++) {
                float[] emb = faceWatcher.captureAndExtractFaceEmbedding();
                if (emb != null && emb.length > 0) {
                    synchronized (faceProfiles) {
                        List<float[]> list = faceProfiles.computeIfAbsent(name, k -> new ArrayList<>());
                        if (list.size() >= 10) list.remove(0);
                        list.add(emb);
                    }
                    added++;
                }
                if (i + 1 < samples) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                }
            }
            if (added > 0) {
                saveFaces();
                int total;
                synchronized (faceProfiles) {
                    total = faceProfiles.containsKey(name) ? faceProfiles.get(name).size() : added;
                }
                Log.i(TAG, "[FaceID] Enrolled " + name + " (+" + added + ", total=" + total + ")");
                return res.put("ok", true).put("name", name).put("added", added).put("total", total);
            }
            return res.put("ok", false).put("error", "未检测到清晰正脸，请面向手机屏幕并保持光线充足后重试");
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    private SpeakerMatchResult matchFace(float[] emb) {
        String bestName = "";
        double bestScore = -1.0;
        synchronized (faceProfiles) {
            for (Map.Entry<String, List<float[]>> en : faceProfiles.entrySet()) {
                for (float[] ref : en.getValue()) {
                    if (ref.length != emb.length) continue;
                    double dot = 0.0;
                    for (int i = 0; i < emb.length; i++) dot += emb[i] * ref[i];
                    if (dot > bestScore) {
                        bestScore = dot;
                        bestName = en.getKey();
                    }
                }
            }
        }
        return new SpeakerMatchResult(bestName, bestScore);
    }

    private JSONObject identifyFaceSync() {
        JSONObject res = new JSONObject();
        try {
            if (faceWatcher == null) return res.put("ok", false).put("error", "摄像头未就绪");
            float[] emb = faceWatcher.captureAndExtractFaceEmbedding();
            if (emb == null || emb.length == 0) {
                return res.put("ok", false).put("error", "未检测到清晰人脸");
            }
            boolean hasEnrolled;
            synchronized (faceProfiles) { hasEnrolled = !faceProfiles.isEmpty(); }
            if (!hasEnrolled) {
                return res.put("ok", true).put("name", "未录入人脸").put("score", 0.0);
            }
            SpeakerMatchResult mr = matchFace(emb);
            double th = cfg.optDouble("face_threshold", 0.38);
            String matched = (mr.score >= th) ? mr.name : "陌生人";
            lastFaceName = matched;
            lastFaceScore = mr.score;
            lastFaceIdentifiedAt = System.currentTimeMillis() / 1000L;
            Log.i(TAG, String.format(Locale.US, "[FaceID] Identified -> %s (score=%.3f, th=%.2f)", matched, mr.score, th));
            addEventLog("face", String.format(Locale.US, "人脸识别 → %s (置信度 %.3f / 阈值 %.2f)", matched, mr.score, th));
            return res.put("ok", true)
                    .put("name", matched)
                    .put("score", Math.round(mr.score * 1000.0) / 1000.0)
                    .put("threshold", th);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    private JSONObject buildFacesJson() {
        JSONObject res = new JSONObject();
        JSONArray list = new JSONArray();
        try {
            synchronized (faceProfiles) {
                for (Map.Entry<String, List<float[]>> en : faceProfiles.entrySet()) {
                    list.put(new JSONObject().put("name", en.getKey()).put("samples", en.getValue().size()));
                }
            }
            res.put("ok", true)
                    .put("faces", list)
                    .put("threshold", cfg.optDouble("face_threshold", 0.38))
                    .put("last_name", lastFaceName)
                    .put("last_score", Math.round(lastFaceScore * 1000.0) / 1000.0)
                    .put("updated_at", lastFaceIdentifiedAt);
        } catch (Exception ignored) {}
        return res;
    }

    // ==================== 24 Chinese Solar Terms (二十四节气) ====================
    private static final String[] SOLAR_TERM_NAMES = {
            "小寒", "大寒", "立春", "雨水", "惊蛰", "春分",
            "清明", "谷雨", "立夏", "小满", "芒种", "夏至",
            "小暑", "大暑", "立秋", "处暑", "白露", "秋分",
            "寒露", "霜降", "立冬", "小雪", "大雪", "冬至"
    };
    private static final double[] SOLAR_TERM_C21 = {
            5.4055, 20.12, 3.87, 18.73, 5.63, 20.646,
            4.81, 20.1, 5.52, 21.04, 5.678, 21.37,
            7.108, 22.83, 7.5, 23.13, 7.646, 23.042,
            8.318, 23.438, 7.438, 22.36, 7.18, 21.94
    };
    private static final String[] SOLAR_TERM_FX = {
            "snow", "snow", "petals", "rain", "petals", "petals",
            "petals", "rain", "fireflies", "fireflies", "fireflies", "fireflies",
            "fireflies", "fireflies", "leaves", "leaves", "leaves", "leaves",
            "leaves", "leaves", "snow", "snow", "snow", "snow"
    };
    private static final String[] SOLAR_TERM_POEMS = {
            "小寒料峭，梅枝初绽", "大寒岁暮，静候春归", "立春风暖，万物始苏", "好雨知时，润物无声",
            "春雷初动，桃李争妍", "春分昼夜平，花影正轻", "清明风清，新柳如烟", "谷雨生百谷，细雨润新茶",
            "立夏风薰，草木葱茏", "小满盈盈，夏日初长", "芒种忙收，萤火初生", "夏至昼最长，星河正朗",
            "小暑温风至，蝉鸣伴清茶", "大暑流萤舞，静心自生凉", "立秋凉风起，一叶知秋", "处暑暑气消，天高云淡",
            "白露生秋水，星月更澄明", "秋分桂香浓，金风送爽", "寒露霜华近，红叶染秋山", "霜降木叶落，秋色正阑珊",
            "立冬始收藏，暖灯伴书香", "小雪寒风起，晚来天欲雪", "大雪仲冬盛，温茶宜伴读", "冬至一阳生，昼短情更长"
    };

    private static int solarTermDay(int year, int idx) {
        int y = year % 100;
        int leap = (idx < 2) ? ((y - 1) / 4) : (y / 4);
        return (int) Math.floor(y * 0.2422 + SOLAR_TERM_C21[idx]) - leap;
    }

    private JSONObject computeSolarTermJson() {
        JSONObject j = new JSONObject();
        try {
            Calendar today = Calendar.getInstance(CST);
            today.set(Calendar.HOUR_OF_DAY, 0);
            today.set(Calendar.MINUTE, 0);
            today.set(Calendar.SECOND, 0);
            today.set(Calendar.MILLISECOND, 0);
            long todayMs = today.getTimeInMillis();
            int yr = today.get(Calendar.YEAR);

            // Build sorted list of solar terms spanning prev Dec -> current year -> next Jan
            List<long[]> events = new ArrayList<>(); // [ms, idx]
            for (int yOff = -1; yOff <= 1; yOff++) {
                int cy = yr + yOff;
                for (int i = 0; i < 24; i++) {
                    int month = i / 2; // 0..11
                    int day = solarTermDay(cy, i);
                    Calendar c = Calendar.getInstance(CST);
                    c.set(cy, month, day, 0, 0, 0);
                    c.set(Calendar.MILLISECOND, 0);
                    events.add(new long[]{c.getTimeInMillis(), i});
                }
            }

            long[] curEv = events.get(0);
            long[] nextEv = events.get(1);
            for (int k = 0; k < events.size(); k++) {
                if (events.get(k)[0] <= todayMs) {
                    curEv = events.get(k);
                    if (k + 1 < events.size()) nextEv = events.get(k + 1);
                } else {
                    nextEv = events.get(k);
                    break;
                }
            }
            int curIdx = (int) curEv[1];
            int nextIdx = (int) nextEv[1];
            long daysToNext = Math.max(0L, Math.round((nextEv[0] - todayMs) / 86400000.0));
            boolean isToday = (curEv[0] == todayMs);

            SimpleDateFormat sdf = new SimpleDateFormat("MM-dd", Locale.US);
            sdf.setTimeZone(CST);
            j.put("current", SOLAR_TERM_NAMES[curIdx])
                    .put("current_date", sdf.format(new Date(curEv[0])))
                    .put("is_today", isToday)
                    .put("next", SOLAR_TERM_NAMES[nextIdx])
                    .put("next_date", sdf.format(new Date(nextEv[0])))
                    .put("days_to_next", daysToNext)
                    .put("fx", SOLAR_TERM_FX[curIdx])
                    .put("poem", SOLAR_TERM_POEMS[curIdx]);
        } catch (Exception ignored) {}
        return j;
    }

    // ==================== Local Personal Notes / Study RAG Engine ====================
    private JSONObject listAndReadNotes() {
        JSONObject res = new JSONObject();
        JSONArray files = new JSONArray();
        JSONObject contents = new JSONObject();
        try {
            File[] list = notesDir.listFiles((d, name) -> name.endsWith(".md") || name.endsWith(".txt"));
            if (list != null) {
                java.util.Arrays.sort(list, Comparator.comparing(File::getName));
                for (File f : list) {
                    String txt = readFileText(f);
                    files.put(new JSONObject()
                            .put("name", f.getName())
                            .put("size", f.length())
                            .put("chars", txt.length())
                            .put("updated_at", f.lastModified() / 1000L));
                    contents.put(f.getName(), txt);
                }
            }
            res.put("ok", true).put("files", files).put("contents", contents);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONObject searchLocalNotesJson(String query, int topK) {
        JSONObject res = new JSONObject();
        JSONArray hitsArr = new JSONArray();
        try {
            List<String[]> hits = searchLocalNotesRaw(query, topK);
            for (String[] h : hits) {
                hitsArr.put(new JSONObject().put("file", h[0]).put("score", Double.parseDouble(h[1])).put("snippet", h[2]));
            }
            res.put("ok", true).put("query", query).put("hits", hitsArr);
        } catch (Exception ignored) {}
        return res;
    }

    private String searchLocalNotesFormatted(String query, int topK) {
        List<String[]> hits = searchLocalNotesRaw(query, topK);
        if (hits.isEmpty()) {
            return "本地笔记库里暂未找到与「" + query + "」相关的内容（可在后台「笔记 RAG」页上传 .md/.txt 复习资料）。";
        }
        StringBuilder sb = new StringBuilder("从主人本地笔记库检索到以下原文：\n");
        for (int i = 0; i < hits.size(); i++) {
            sb.append(i + 1).append(". [").append(hits.get(i)[0]).append("] ").append(hits.get(i)[2]).append("\n");
        }
        return sb.toString();
    }

    private List<String[]> searchLocalNotesRaw(String query, int topK) {
        List<String[]> results = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return results;
        String qLower = query.trim().toLowerCase(Locale.US);
        String qClean = qLower.replaceAll("[\\s，。！？,.!?：:；;、“”\"'（）()\\[\\]#*-]+", "");
        java.util.Set<String> qGrams = new java.util.HashSet<>();
        for (int i = 0; i + 1 < qClean.length(); i++) {
            qGrams.add(qClean.substring(i, i + 2));
        }
        for (String w : qLower.split("[\\s，。！？,.!?/]+")) {
            if (w.length() >= 2) qGrams.add(w);
        }

        File[] list = notesDir.listFiles((d, name) -> name.endsWith(".md") || name.endsWith(".txt"));
        if (list == null || list.length == 0) return results;

        List<Object[]> scored = new ArrayList<>();
        for (File f : list) {
            try {
                String text = readFileText(f);
                String[] blocks = text.split("\\n\\s*\\n+");
                for (String rawBlk : blocks) {
                    String blk = rawBlk.trim();
                    if (blk.length() < 6) continue;
                    String bLower = blk.toLowerCase(Locale.US);
                    double score = 0.0;
                    if (bLower.contains(qLower)) score += 12.0;
                    for (String g : qGrams) {
                        if (bLower.contains(g)) score += (g.length() >= 3 ? 2.5 : 1.5);
                    }
                    if (score > 0.0) {
                        String snip = blk.length() > 360 ? (blk.substring(0, 360) + "…") : blk;
                        scored.add(new Object[]{score, f.getName(), snip});
                    }
                }
            } catch (Exception ignored) {}
        }
        scored.sort((a, b) -> Double.compare((Double) b[0], (Double) a[0]));
        for (int i = 0; i < Math.min(topK, scored.size()); i++) {
            Object[] row = scored.get(i);
            results.add(new String[]{(String) row[1], String.format(Locale.US, "%.1f", (Double) row[0]), (String) row[2]});
        }
        return results;
    }

    // ==================== Interactive Poke Easter Egg ====================
    private final Object pokeLock = new Object();
    private long lastPokeAtMs = 0L;

    private JSONObject handlePokeEasterEgg() {
        JSONObject res = new JSONObject();
        try {
            long now = System.currentTimeMillis();
            synchronized (pokeLock) {
                if (now - lastPokeAtMs < 3000L) {
                    res.put("ok", false).put("throttled", true);
                    return res;
                }
                lastPokeAtMs = now;
            }
            JSONObject st = computeSolarTermJson();
            String stName = st.optString("current", "小雪");
            String stPoem = st.optString("poem", "晚来天欲雪");
            boolean stIsToday = st.optBoolean("is_today", false);
            String stPhrase = stIsToday ? ("今天正好是" + stName + "节气") : ("现在正是" + stName + "时节");
            JSONArray cds = computeCountdowns();
            String cdHint = "";
            if (cds.length() > 0) {
                JSONObject c0 = cds.optJSONObject(0);
                if (c0 != null) cdHint = "距离" + c0.optString("label") + "还有" + c0.optLong("days") + "天，";
            }
            String who = (lastFaceName != null && !lastFaceName.isEmpty() && !"陌生人".equals(lastFaceName))
                    ? lastFaceName : "主人";
            String presStr = pressureHpa > 500.0 ? String.format(Locale.US, "现在室内气压 %.1f 百帕，", pressureHpa) : "";

            String[][] eggs = {
                    {"wave", "嘿嘿，别戳啦" + who + "！" + stPhrase + "，" + stPoem + "~"},
                    {"sway", who + "是不是学累啦？" + cdHint + "小鱼给你充个电，继续加油哦！"},
                    {"wave", "呀！被" + who + "戳中痒痒肉啦，有事直接喊小鱼小鱼就行~"},
                    {"drowsy", "唔…人家刚眯了一小会儿，就被" + who + "戳醒啦~"},
                    {"sway", presStr + "电池才 " + readBatteryInfo().optInt("temp_c", 35) + " 度，凉快得很呢，放心陪你~"},
            };
            String[] pick = eggs[rng.nextInt(eggs.length)];
            addEventLog("poke", "戳一戳彩蛋 [" + pick[0] + "]: " + pick[1]);
            broadcastUi(new JSONObject().put("type", "action").put("action", pick[0]));
            httpPool.execute(() -> speakCareMessage(pick[1]));
            return res.put("ok", true).put("action", pick[0]).put("reply", pick[1]);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    // ==================== Full Data Backup & Restore ====================
    private JSONObject exportFullBackupJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("schema", "catgirldesk-backup-v1");
            out.put("exported_at", formatCst("yyyy-MM-dd HH:mm:ss"));
            out.put("config", configFile.exists() ? new JSONObject(readFileText(configFile)) : new JSONObject(cfg.toString()));
            out.put("speakers", speakersFile.exists() ? new JSONObject(readFileText(speakersFile)) : new JSONObject());
            out.put("faces", facesFile.exists() ? new JSONObject(readFileText(facesFile)) : new JSONObject());
            out.put("reminders", remindersFile.exists() ? new JSONArray(readFileText(remindersFile)) : new JSONArray());
            out.put("session_history", sessionFile.exists() ? new JSONObject(readFileText(sessionFile)) : new JSONObject());

            JSONObject memMap = new JSONObject();
            File[] memList = memoryDir.listFiles((d, n) -> n.endsWith(".md"));
            if (memList != null) {
                for (File f : memList) memMap.put(f.getName(), readFileText(f));
            }
            out.put("memory", memMap);

            JSONObject notesMap = new JSONObject();
            File[] noteList = notesDir.listFiles((d, n) -> n.endsWith(".md") || n.endsWith(".txt"));
            if (noteList != null) {
                for (File f : noteList) notesMap.put(f.getName(), readFileText(f));
            }
            out.put("notes", notesMap);
            addEventLog("backup", "导出完整数据备份 (" + memMap.length() + " 篇记忆, " + notesMap.length() + " 篇笔记)");
        } catch (Exception e) {
            try { out.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    private JSONObject importFullBackupJson(JSONObject body) {
        JSONObject res = new JSONObject();
        try {
            if (!"catgirldesk-backup-v1".equals(body.optString("schema", ""))) {
                return res.put("ok", false).put("error", "无效的备份文件格式");
            }
            int restoredCount = 0;
            if (body.has("config") && body.optJSONObject("config") != null) {
                writeTextFile(configFile, body.getJSONObject("config").toString(2));
                loadConfig();
                String defV = cfg.optString("default_voice", voiceId);
                if (isValidVoice(defV)) voiceId = defV;
                if (faceWatcher != null) {
                    faceWatcher.updateConfig(
                            cfg.optBoolean("presence_enabled", true),
                            cfg.optInt("presence_interval_min", 5),
                            cfg.optInt("presence_misses_to_sleep", 2)
                    );
                }
                restoredCount++;
            }
            if (body.has("speakers") && body.optJSONObject("speakers") != null) {
                writeTextFile(speakersFile, body.getJSONObject("speakers").toString(2));
                loadSpeakers();
                restoredCount++;
            }
            if (body.has("faces") && body.optJSONObject("faces") != null) {
                writeTextFile(facesFile, body.getJSONObject("faces").toString(2));
                loadFaces();
                restoredCount++;
            }
            if (body.has("reminders") && body.optJSONArray("reminders") != null) {
                writeTextFile(remindersFile, body.getJSONArray("reminders").toString(2));
                loadReminders();
                restoredCount++;
            }
            if (body.has("session_history") && body.optJSONObject("session_history") != null) {
                writeTextFile(sessionFile, body.getJSONObject("session_history").toString(2));
                loadSessionHistory();
                restoredCount++;
            }
            JSONObject memMap = body.optJSONObject("memory");
            if (memMap != null) {
                if (!memoryDir.exists()) memoryDir.mkdirs();
                java.util.Iterator<String> it = memMap.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!k.contains("/") && !k.contains("..") && k.endsWith(".md")) {
                        writeTextFile(new File(memoryDir, k), memMap.optString(k, ""));
                        restoredCount++;
                    }
                }
            }
            JSONObject notesMap = body.optJSONObject("notes");
            if (notesMap != null) {
                if (!notesDir.exists()) notesDir.mkdirs();
                java.util.Iterator<String> it = notesMap.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!k.contains("/") && !k.contains("..") && (k.endsWith(".md") || k.endsWith(".txt"))) {
                        writeTextFile(new File(notesDir, k), notesMap.optString(k, ""));
                        restoredCount++;
                    }
                }
            }
            if (sensorConfigListener != null) sensorConfigListener.onSensorConfigChanged(getSensorsConfig());
            addEventLog("backup", "已从备份恢复 " + restoredCount + " 项数据");
            return res.put("ok", true).put("restored", restoredCount);
        } catch (Exception e) {
            try { res.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    private static void writeTextFile(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private JSONObject listAndReadMemory() {
        JSONObject res = new JSONObject();
        try {
            String todayName = formatCst("yyyy-MM-dd") + ".md";
            JSONArray filesArr = new JSONArray();
            JSONObject contents = new JSONObject();
            File[] list = memoryDir.listFiles((d, name) -> name.endsWith(".md"));
            List<String> names = new ArrayList<>();
            names.add("SOUL.md");
            names.add("USER.md");
            names.add(todayName);
            if (list != null) {
                java.util.Arrays.sort(list, (a, b) -> b.getName().compareTo(a.getName()));
                for (File f : list) {
                    if (!names.contains(f.getName())) names.add(f.getName());
                }
            }
            for (String n : names) {
                filesArr.put(n);
                File f = new File(memoryDir, n);
                contents.put(n, f.exists() ? readFileText(f) : "");
            }
            res.put("today", todayName).put("files", filesArr).put("contents", contents);
        } catch (Exception ignored) {}
        return res;
    }

    private static String readFileText(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            return readStreamText(fis);
        }
    }

    private static String readStreamText(InputStream is) throws IOException {
        return new String(readStreamBytes(is), StandardCharsets.UTF_8);
    }

    private static byte[] readStreamBytes(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static void readFully(InputStream is, byte[] buf, int off, int len) throws IOException {
        int rem = len;
        while (rem > 0) {
            int n = is.read(buf, off, rem);
            if (n < 0) throw new EOFException();
            off += n;
            rem -= n;
        }
    }

    private static void skipFully(InputStream is, long n) throws IOException {
        long rem = n;
        while (rem > 0) {
            long skipped = is.skip(rem);
            if (skipped <= 0) {
                if (is.read() < 0) break;
                rem--;
            } else {
                rem -= skipped;
            }
        }
    }

    private static String readLineCrlf(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        while (true) {
            int b = is.read();
            if (b < 0) return baos.size() == 0 ? null : baos.toString("UTF-8");
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int end = (arr.length > 0 && arr[arr.length - 1] == '\r') ? arr.length - 1 : arr.length;
                return new String(arr, 0, end, StandardCharsets.UTF_8);
            }
            baos.write(b);
        }
    }
}
