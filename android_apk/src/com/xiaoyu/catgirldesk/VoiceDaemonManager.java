package com.xiaoyu.catgirldesk;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Manages the bundled native C++ voice_daemon (Silero VAD + Streaming KWS + SenseVoice ASR).
 * Extracts ONNX models once from APK assets into app internal filesDir, then executes
 * libvoice_daemon.so from nativeLibraryDir with LD_LIBRARY_PATH=nativeLibraryDir (no Termux/Root).
 */
public class VoiceDaemonManager {
    private static final String TAG = "VoiceDaemonMgr";
    private static final String MARKER_NAME = ".models_v4";

    public interface EventListener {
        void onReady();
        void onWake(float[] embedding);
        void onWakeCmdHint();
        void onVadStart();
        void onAsr(String text, int ms, double rms, float[] embedding);
        void onExtractProgress(String status);
    }

    private final Context context;
    private final EventListener listener;
    private volatile boolean running = false;
    private volatile boolean ready = false;
    private volatile Process process;
    private volatile OutputStream stdinStream;
    private final Object writeLock = new Object();

    public VoiceDaemonManager(Context context, EventListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isReady() {
        return ready;
    }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::runLoop, "VoiceDaemonLoop");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        ready = false;
        Process p = process;
        process = null;
        stdinStream = null;
        if (p != null) {
            try { p.destroy(); } catch (Exception ignored) {}
        }
    }

    public void feedPcm(byte[] pcm, int len) {
        OutputStream os = stdinStream;
        if (os == null || !running) return;
        synchronized (writeLock) {
            try {
                os.write(pcm, 0, len);
                os.flush();
            } catch (IOException e) {
                stdinStream = null;
            }
        }
    }

    private void runLoop() {
        // Let Activity & WebView finish first-frame rendering cleanly before heavy ONNX model load
        try { Thread.sleep(1800); } catch (InterruptedException ignored) {}
        try {
            ensureAssetsExtracted();
        } catch (Exception e) {
            Log.e(TAG, "Failed to extract models from APK assets", e);
            return;
        }

        File modelsDir = new File(context.getFilesDir(), "models");
        File vadOnnx = new File(modelsDir, "silero_vad.onnx");
        File kwsDir = new File(modelsDir, "kws");
        File svModel = new File(modelsDir, "sensevoice/model.int8.onnx");
        File svTokens = new File(modelsDir, "sensevoice/tokens.txt");
        File spkModel = new File(modelsDir, "speaker.onnx");

        String nativeDir = context.getApplicationInfo().nativeLibraryDir;
        File daemonBin = new File(nativeDir, "libvoice_daemon.so");
        Log.i(TAG, "Native dir: " + nativeDir + ", daemon exists=" + daemonBin.exists() + ", canExec=" + daemonBin.canExecute() + ", spkModel=" + spkModel.exists());

        while (running) {
            try {
                ProcessBuilder pb = spkModel.exists()
                        ? new ProcessBuilder(
                                daemonBin.getAbsolutePath(),
                                vadOnnx.getAbsolutePath(),
                                kwsDir.getAbsolutePath(),
                                svModel.getAbsolutePath(),
                                svTokens.getAbsolutePath(),
                                spkModel.getAbsolutePath())
                        : new ProcessBuilder(
                                daemonBin.getAbsolutePath(),
                                vadOnnx.getAbsolutePath(),
                                kwsDir.getAbsolutePath(),
                                svModel.getAbsolutePath(),
                                svTokens.getAbsolutePath());
                pb.environment().put("LD_LIBRARY_PATH", nativeDir);
                Process p = pb.start();
                process = p;
                stdinStream = p.getOutputStream();

                // Drain stderr in a daemon thread
                Thread errThread = new Thread(() -> {
                    try (BufferedReader er = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = er.readLine()) != null) {
                            if (!line.trim().isEmpty()) {
                                Log.d(TAG, "[stderr] " + line);
                            }
                        }
                    } catch (Exception ignored) {}
                }, "VoiceDaemonStderr");
                errThread.setDaemon(true);
                errThread.start();

                // Read JSON events from stdout
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (running && (line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("{")) continue;
                        try {
                            JSONObject ev = new JSONObject(trimmed);
                            String type = ev.optString("event", "");
                            if ("ready".equals(type)) {
                                ready = true;
                                Log.i(TAG, "VoiceDaemon READY (VAD + KWS + SenseVoice + 3D-Speaker dim=" + ev.optInt("speaker_dim", 0) + ")");
                                if (listener != null) listener.onReady();
                            } else if ("wake".equals(type)) {
                                float[] emb = null;
                                JSONArray arr = ev.optJSONArray("emb");
                                if (arr != null && arr.length() > 0) {
                                    emb = new float[arr.length()];
                                    for (int i = 0; i < arr.length(); i++) {
                                        emb[i] = (float) arr.optDouble(i, 0.0);
                                    }
                                }
                                if (listener != null) listener.onWake(emb);
                            } else if ("wake_cmd_hint".equals(type)) {
                                if (listener != null) listener.onWakeCmdHint();
                            } else if ("vad_start".equals(type)) {
                                if (listener != null) listener.onVadStart();
                            } else if ("asr".equals(type)) {
                                String text = ev.optString("text", "").trim();
                                int ms = ev.optInt("ms", 0);
                                double rms = ev.optDouble("rms", 0.0);
                                float[] emb = null;
                                JSONArray arr = ev.optJSONArray("emb");
                                if (arr != null && arr.length() > 0) {
                                    emb = new float[arr.length()];
                                    for (int i = 0; i < arr.length(); i++) {
                                        emb[i] = (float) arr.optDouble(i, 0.0);
                                    }
                                }
                                if (!text.isEmpty() && listener != null) {
                                    listener.onAsr(text, ms, rms, emb);
                                }
                            }
                        } catch (Exception je) {
                            Log.w(TAG, "JSON parse error: " + trimmed);
                        }
                    }
                }

                int code = p.waitFor();
                ready = false;
                stdinStream = null;
                Log.w(TAG, "VoiceDaemon exited with code=" + code);
            } catch (Exception e) {
                ready = false;
                stdinStream = null;
                Log.e(TAG, "VoiceDaemon launch/run error", e);
            }
            if (running) {
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void ensureAssetsExtracted() throws IOException {
        File filesDir = context.getFilesDir();
        File modelsDir = new File(filesDir, "models");
        File marker = new File(modelsDir, MARKER_NAME);

        // Always seed default memory files if absent
        File memDir = new File(filesDir, "memory");
        if (!memDir.exists()) memDir.mkdirs();
        copyAssetIfMissing("memory/SOUL.md", new File(memDir, "SOUL.md"));
        copyAssetIfMissing("memory/USER.md", new File(memDir, "USER.md"));

        if (marker.exists()
                && new File(modelsDir, "sensevoice/model.int8.onnx").exists()
                && new File(modelsDir, "speaker.onnx").exists()
                && new File(modelsDir, "face_sface.onnx").exists()
                && new File(modelsDir, "face_yunet.onnx").exists()) {
            Log.i(TAG, "Models already extracted, skipping copy.");
            return;
        }

        if (listener != null) listener.onExtractProgress("首次启动：正在释放离线语音模型…");
        long t0 = System.currentTimeMillis();
        copyAssetDir("models", modelsDir);
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            fos.write("ok\n".getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "Extracted ONNX models in " + (System.currentTimeMillis() - t0) + "ms");
    }

    private void copyAssetIfMissing(String assetPath, File dst) {
        if (dst.exists() && dst.length() > 0) return;
        try {
            copySingleAsset(assetPath, dst);
        } catch (IOException e) {
            Log.w(TAG, "Optional asset missing: " + assetPath);
        }
    }

    private void copyAssetDir(String assetDir, File outDir) throws IOException {
        AssetManager am = context.getAssets();
        String[] list = am.list(assetDir);
        if (list == null || list.length == 0) {
            copySingleAsset(assetDir, outDir);
            return;
        }
        if (!outDir.exists()) outDir.mkdirs();
        for (String child : list) {
            String childAsset = assetDir + "/" + child;
            File childOut = new File(outDir, child);
            String[] sub = am.list(childAsset);
            if (sub != null && sub.length > 0) {
                copyAssetDir(childAsset, childOut);
            } else {
                copySingleAsset(childAsset, childOut);
            }
        }
    }

    private void copySingleAsset(String assetPath, File outFile) throws IOException {
        File parent = outFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        byte[] buf = new byte[65536];
        try (InputStream is = context.getAssets().open(assetPath);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
        }
    }
}
