package com.xiaoyu.catgirldesk;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.Face;
import android.media.FaceDetector;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Periodic (every 10 min) front-camera face presence detector using native Android Camera2
 * hardware ISP face detection (STATISTICS_FACE_DETECT_MODE) + android.media.FaceDetector fallback.
 * - Opens front camera for ~1.8s, checks for faces, then immediately closes camera (0 heat).
 * - Works even while the screen is in OLED sleep mode (holds a brief PARTIAL_WAKE_LOCK).
 * - >= 2 consecutive misses -> sleep screen (without locking).
 * - Any face detected while sleeping -> wake screen immediately!
 */
public class FacePresenceWatcher {
    private static final String TAG = "FacePresence";

    public interface PresenceCallback {
        void onRequestScreenSleep();
        void onRequestScreenWake();
        boolean isScreenSleeping();
        void onBeginSilentCheck();
        void onEndSilentCheck(boolean faceFound);
    }

    public interface PresenceResultListener {
        void onPresenceResult(boolean present, boolean wokeFromSleep);
    }

    private final Context context;
    private final PresenceCallback callback;
    private volatile PresenceResultListener resultListener;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private volatile ScheduledFuture<?> scheduledTask;
    private HandlerThread camThread;
    private Handler camHandler;
    private volatile boolean started = false;

    private volatile boolean enabled = true;
    private volatile int intervalMinutes = 1;
    private volatile int missesToSleep = 2;
    private volatile int sleepBackoffMinutes = 5;
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private final AtomicInteger consecutiveMisses = new AtomicInteger(0);
    private final AtomicInteger sleepMisses = new AtomicInteger(0);
    private volatile long lastCheckTs = 0;
    private volatile int lastFaceCount = -1;
    private volatile String lastCheckSource = "none";

    public FacePresenceWatcher(Context context, PresenceCallback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void setResultListener(PresenceResultListener listener) {
        this.resultListener = listener;
    }

    public boolean isUserPresent() {
        return lastFaceCount > 0 && (callback == null || !callback.isScreenSleeping());
    }

    public void start() {
        started = true;
        camThread = new HandlerThread("FacePresenceCam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
        reschedule();
    }

    public synchronized void updateConfig(boolean en, int intervalMin, int misses) {
        this.enabled = en;
        this.intervalMinutes = Math.max(1, Math.min(60, intervalMin));
        this.missesToSleep = Math.max(1, Math.min(10, misses));
        if (!en) {
            consecutiveMisses.set(0);
            sleepMisses.set(0);
        }
        if (started) {
            reschedule();
        }
    }

    private int computeCurrentIntervalMinutes() {
        boolean sleeping = (callback != null && callback.isScreenSleeping());
        if (sleeping && sleepMisses.get() >= 2) {
            return Math.max(intervalMinutes, sleepBackoffMinutes);
        }
        return intervalMinutes;
    }

    private synchronized void reschedule() {
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
            scheduledTask = null;
        }
        if (enabled && !scheduler.isShutdown()) {
            int curMin = computeCurrentIntervalMinutes();
            long ms = curMin * 60L * 1000L;
            scheduledTask = scheduler.schedule(() -> {
                runCheck("scheduled_" + curMin + "m");
                reschedule();
            }, ms, TimeUnit.MILLISECONDS);
            Log.i(TAG, "Scheduled FacePresenceWatcher (next=" + curMin + "min, active=" + intervalMinutes
                    + "min, missesToSleep=" + missesToSleep + ", sleepMisses=" + sleepMisses.get() + ")");
        } else {
            Log.i(TAG, "FacePresenceWatcher paused (enabled=false)");
        }
    }

    public void stop() {
        enabled = false;
        if (scheduledTask != null) scheduledTask.cancel(false);
        scheduler.shutdownNow();
        if (camThread != null) {
            camThread.quitSafely();
        }
    }

    public void resetMissesOnUserActivity() {
        boolean hadBackoff = sleepMisses.get() >= 2;
        consecutiveMisses.set(0);
        sleepMisses.set(0);
        if (hadBackoff && started) {
            reschedule();
        }
    }

    public JSONObject getStatusJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("enabled", enabled)
                    .put("interval_minutes", intervalMinutes)
                    .put("current_interval_minutes", computeCurrentIntervalMinutes())
                    .put("sleep_backoff_minutes", sleepBackoffMinutes)
                    .put("misses_to_sleep", missesToSleep)
                    .put("consecutive_misses", consecutiveMisses.get())
                    .put("sleep_misses", sleepMisses.get())
                    .put("is_sleeping", callback != null && callback.isScreenSleeping())
                    .put("last_check_ts", lastCheckTs)
                    .put("last_face_count", lastFaceCount)
                    .put("last_source", lastCheckSource);
        } catch (Exception ignored) {}
        return j;
    }

    /** Trigger an immediate check (can be called by API or scheduler). Returns result JSON. */
    public JSONObject runCheck(String reason) {
        if (!enabled) return getStatusJson();
        if (!checking.compareAndSet(false, true)) {
            return getStatusJson();
        }
        PowerManager.WakeLock wl = null;
        boolean didSilentPromote = false;
        boolean faceFound = false;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CatgirlDesk:FaceCheck");
                wl.acquire(8000);
            }
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "No CAMERA permission, skipping face check");
                return getStatusJson();
            }
            // If display is off (proc state 12), briefly promote Activity to TOP behind pitch-black OLED mask
            // so Android 17 CameraService permits front camera access with zero visible flash!
            if (callback != null && (callback.isScreenSleeping() || (pm != null && !pm.isInteractive()))) {
                didSilentPromote = true;
                callback.onBeginSilentCheck();
                try { Thread.sleep(450); } catch (InterruptedException ignored) {}
            }

            int faces = detectFacesOnce();
            lastCheckTs = System.currentTimeMillis() / 1000L;
            lastFaceCount = faces;
            lastCheckSource = reason;

            if (faces > 0) {
                faceFound = true;
                consecutiveMisses.set(0);
                sleepMisses.set(0);
                Log.i(TAG, "[" + reason + "] Face DETECTED (" + faces + ") -> reset misses=0, sleepMisses=0");
                boolean woke = false;
                if (callback != null && (callback.isScreenSleeping() || didSilentPromote)) {
                    woke = true;
                    Log.i(TAG, "Screen was sleeping -> WAKING UP immediately!");
                    callback.onRequestScreenWake();
                }
                PresenceResultListener rl = resultListener;
                if (rl != null) rl.onPresenceResult(true, woke);
            } else if (faces == 0) {
                boolean wasSleeping = (callback != null && callback.isScreenSleeping());
                int misses = consecutiveMisses.incrementAndGet();
                if (wasSleeping) {
                    int sm = sleepMisses.incrementAndGet();
                    Log.i(TAG, "[" + reason + "] Sleeping NO face -> sleepMisses=" + sm
                            + (sm >= 2 ? (" (backoff -> " + sleepBackoffMinutes + "min)") : " (still 1min)"));
                } else {
                    Log.i(TAG, "[" + reason + "] NO face detected -> consecutiveMisses=" + misses + "/" + missesToSleep);
                    if (misses >= missesToSleep && callback != null) {
                        sleepMisses.set(0);
                        Log.i(TAG, "Reached " + misses + " consecutive misses -> ENTERING HARDWARE SLEEP");
                        callback.onRequestScreenSleep();
                    }
                }
                PresenceResultListener rl = resultListener;
                if (rl != null) rl.onPresenceResult(false, false);
            } else {
                Log.w(TAG, "[" + reason + "] Camera busy or error (faces=-1), keeping state unchanged");
            }
        } catch (Exception e) {
            Log.e(TAG, "Face check error: " + e.getMessage());
        } finally {
            if (didSilentPromote && callback != null) {
                callback.onEndSilentCheck(faceFound);
            }
            checking.set(false);
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Exception ignored) {}
            }
        }
        return getStatusJson();
    }

    /**
     * Opens front camera for ~1.8s, inspects hardware ISP STATISTICS_FACES across up to 10 frames,
     * plus runs android.media.FaceDetector on a 320x240 RGB_565 frame as backup.
     * Returns >=0 face count, or -1 if camera unavailable/busy.
     */
    private int detectFacesOnce() {
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return -1;

        String frontId = null;
        int faceDetectMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF;
        int sensorOrientation = 270;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id;
                    Integer orient = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (orient != null) sensorOrientation = orient;
                    int[] modes = cc.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
                    if (modes != null) {
                        for (int m : modes) {
                            if (m == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) {
                                faceDetectMode = m;
                            } else if (m == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE && faceDetectMode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
                                faceDetectMode = m;
                            }
                        }
                    }
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Camera query failed: " + e.getMessage());
            return -1;
        }
        if (frontId == null) return -1;

        final int useFaceMode = faceDetectMode;
        final int camOrient = sensorOrientation;
        final AtomicInteger maxFaces = new AtomicInteger(-1);
        final AtomicInteger frameCount = new AtomicInteger(0);
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final CameraDevice[] camHolder = new CameraDevice[1];
        final ImageReader reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2);

        reader.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return;
                int fc = frameCount.incrementAndGet();
                // Wait a few frames for auto-exposure to settle, then run backup software FaceDetector
                if (fc == 6 && maxFaces.get() <= 0) {
                    int swFaces = detectFacesSoftware(img, camOrient);
                    if (swFaces > 0) {
                        maxFaces.set(Math.max(maxFaces.get(), swFaces));
                        doneLatch.countDown();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (img != null) img.close();
            }
        }, camHandler);

        try {
            cm.openCamera(frontId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    camHolder[0] = camera;
                    maxFaces.compareAndSet(-1, 0);
                    try {
                        camera.createCaptureSession(
                                Collections.singletonList(reader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession session) {
                                        try {
                                            CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                            req.addTarget(reader.getSurface());
                                            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                            if (useFaceMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
                                                req.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, useFaceMode);
                                            }
                                            session.setRepeatingRequest(req.build(), new CameraCaptureSession.CaptureCallback() {
                                                int cbFrames = 0;
                                                @Override
                                                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                                                    cbFrames++;
                                                    Face[] faces = res.get(CaptureResult.STATISTICS_FACES);
                                                    if (faces != null && faces.length > 0) {
                                                        maxFaces.set(Math.max(maxFaces.get(), faces.length));
                                                        doneLatch.countDown();
                                                    } else if (cbFrames >= 16) {
                                                        doneLatch.countDown();
                                                    }
                                                }
                                            }, camHandler);
                                        } catch (Exception e) {
                                            doneLatch.countDown();
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession session) {
                                        doneLatch.countDown();
                                    }
                                },
                                camHandler
                        );
                    } catch (Exception e) {
                        doneLatch.countDown();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    doneLatch.countDown();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    Log.w(TAG, "Camera2 open error=" + error);
                    camera.close();
                    doneLatch.countDown();
                }
            }, camHandler);

            doneLatch.await(2600, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "detectFacesOnce exception: " + e.getMessage());
        } finally {
            if (camHolder[0] != null) {
                try { camHolder[0].close(); } catch (Exception ignored) {}
            }
            try { reader.close(); } catch (Exception ignored) {}
        }
        return maxFaces.get();
    }

    /** Backup software FaceDetector on Y-plane grayscale RGB_565 (even-width guaranteed). */
    private int detectFacesSoftware(Image img, int sensorOrient) {
        try {
            int w = img.getWidth();
            int h = img.getHeight();
            Image.Plane yPlane = img.getPlanes()[0];
            ByteBuffer yBuf = yPlane.getBuffer();
            int rowStride = yPlane.getRowStride();
            int[] pixels = new int[w * h];
            for (int row = 0; row < h; row++) {
                int rowOff = row * rowStride;
                for (int col = 0; col < w; col++) {
                    int y = yBuf.get(rowOff + col) & 0xFF;
                    pixels[row * w + col] = 0xFF000000 | (y << 16) | (y << 8) | y;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.RGB_565);
            FaceDetector fd = new FaceDetector(w, h, 3);
            FaceDetector.Face[] found = new FaceDetector.Face[3];
            int n = fd.findFaces(bmp, found);
            bmp.recycle();
            return n;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Captures a single crisp 640x480 JPEG frame from front or back camera directly into RAM (zero disk storage).
     * Shares the `checking` lock with FacePresenceWatcher so Camera2 never collides.
     */
    public byte[] captureJpeg(boolean useBackCamera) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "captureJpeg: no CAMERA permission");
            return null;
        }
        // Wait briefly if a periodic face check is currently using the camera
        long deadline = System.currentTimeMillis() + 3000L;
        while (!checking.compareAndSet(false, true)) {
            if (System.currentTimeMillis() > deadline) return null;
            try { Thread.sleep(100); } catch (InterruptedException ignored) { return null; }
        }
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return null;
            int targetFacing = useBackCamera ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
            String camId = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer f = cc.get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == targetFacing) {
                    camId = id;
                    break;
                }
            }
            if (camId == null) return null;

            final byte[][] outHolder = new byte[1][];
            final AtomicInteger gotFrames = new AtomicInteger(0);
            final CountDownLatch latch = new CountDownLatch(1);
            final CameraDevice[] camHolder = new CameraDevice[1];
            final ImageReader reader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);

            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    int idx = gotFrames.incrementAndGet();
                    // Skip first 2 frames so auto-exposure & white balance settle cleanly
                    if (idx >= 3 && outHolder[0] == null) {
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        outHolder[0] = bytes;
                        latch.countDown();
                    }
                } catch (Exception ignored) {
                } finally {
                    if (img != null) img.close();
                }
            }, camHandler);

            try {
                cm.openCamera(camId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        camHolder[0] = camera;
                        try {
                            CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            req.addTarget(reader.getSurface());
                            req.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                            req.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
                            req.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
                            req.set(CaptureRequest.JPEG_QUALITY, (byte) 82);
                            camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                                    new CameraCaptureSession.StateCallback() {
                                        @Override
                                        public void onConfigured(CameraCaptureSession session) {
                                            try {
                                                session.setRepeatingRequest(req.build(), null, camHandler);
                                            } catch (Exception e) {
                                                latch.countDown();
                                            }
                                        }
                                        @Override
                                        public void onConfigureFailed(CameraCaptureSession session) {
                                            latch.countDown();
                                        }
                                    }, camHandler);
                        } catch (Exception e) {
                            latch.countDown();
                        }
                    }
                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        camera.close();
                        latch.countDown();
                    }
                    @Override
                    public void onError(CameraDevice camera, int error) {
                        camera.close();
                        latch.countDown();
                    }
                }, camHandler);
                latch.await(3200, TimeUnit.MILLISECONDS);
            } finally {
                if (camHolder[0] != null) {
                    try { camHolder[0].close(); } catch (Exception ignored) {}
                }
                try { reader.close(); } catch (Exception ignored) {}
            }
            Log.i(TAG, "captureJpeg(" + (useBackCamera ? "back" : "front") + ") -> "
                    + (outHolder[0] != null ? (outHolder[0].length + " bytes") : "null"));
            return outHolder[0];
        } catch (Exception e) {
            Log.w(TAG, "captureJpeg error: " + e.getMessage());
            return null;
        } finally {
            checking.set(false);
        }
    }

    /**
     * Captures a front-camera frame, detects and crops the largest upright face to 112x112 RGB,
     * and runs native libface_embed.so (SFace ONNX) to return a 128-dim L2-normalized embedding.
     */
    public float[] captureAndExtractFaceEmbedding() {
        byte[] jpg = captureJpeg(false);
        if (jpg == null || jpg.length == 0) return null;
        return extractFaceEmbeddingFromJpeg(jpg);
    }

    public float[] extractFaceEmbeddingFromJpeg(byte[] jpg) {
        try {
            Bitmap orig = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            if (orig == null) return null;

            // Try all 4 orientations (front camera sensor on Pixel 4 is 270 deg; YuNet handles +/-60 deg side profiles!)
            int[] angles = {0, 270, 90, 180};
            for (int deg : angles) {
                Bitmap cand = orig;
                if (deg != 0) {
                    Matrix m = new Matrix();
                    m.postRotate(deg);
                    cand = Bitmap.createBitmap(orig, 0, 0, orig.getWidth(), orig.getHeight(), m, true);
                }
                // Letterbox into 640x640 RGB without distortion (0 scaling blur on 640x480 frames!)
                int sw = cand.getWidth();
                int sh = cand.getHeight();
                float scale = Math.min(640.0f / sw, 640.0f / sh);
                int dw = Math.max(1, Math.min(640, Math.round(sw * scale)));
                int dh = Math.max(1, Math.min(640, Math.round(sh * scale)));
                Bitmap resized = (dw == sw && dh == sh) ? cand : Bitmap.createScaledBitmap(cand, dw, dh, true);

                int[] px = new int[dw * dh];
                resized.getPixels(px, 0, dw, 0, 0, dw, dh);
                if (resized != cand) resized.recycle();
                if (cand != orig) cand.recycle();

                byte[] rgb640 = new byte[640 * 640 * 3];
                int offX = (640 - dw) / 2;
                int offY = (640 - dh) / 2;
                for (int y = 0; y < dh; y++) {
                    int dstRow = (offY + y) * 640 + offX;
                    int srcRow = y * dw;
                    for (int x = 0; x < dw; x++) {
                        int c = px[srcRow + x];
                        int o = (dstRow + x) * 3;
                        rgb640[o] = (byte) ((c >> 16) & 0xFF);
                        rgb640[o + 1] = (byte) ((c >> 8) & 0xFF);
                        rgb640[o + 2] = (byte) (c & 0xFF);
                    }
                }

                float[] emb = runNativeYunetSface(rgb640);
                if (emb != null && emb.length > 0) {
                    orig.recycle();
                    return emb;
                }
            }
            orig.recycle();
            Log.i(TAG, "[FaceID] YuNet found no face in frame");
            return null;
        } catch (Exception e) {
            Log.w(TAG, "[FaceID] extractFaceEmbeddingFromJpeg err: " + e.getMessage());
            return null;
        }
    }

    private float[] runNativeYunetSface(byte[] rgb640) {
        try {
            File modelsDir = new File(context.getFilesDir(), "models");
            File yunetFile = new File(modelsDir, "face_yunet.onnx");
            File sfaceFile = new File(modelsDir, "face_sface.onnx");
            if (!yunetFile.exists() || !sfaceFile.exists()) {
                Log.w(TAG, "[FaceID] YuNet or SFace model missing");
                return null;
            }
            String nativeDir = context.getApplicationInfo().nativeLibraryDir;
            File bin = new File(nativeDir, "libface_embed.so");
            if (!bin.exists()) {
                Log.w(TAG, "[FaceID] libface_embed.so missing");
                return null;
            }
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(),
                    yunetFile.getAbsolutePath(),
                    sfaceFile.getAbsolutePath());
            pb.environment().put("LD_LIBRARY_PATH", nativeDir);
            Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) {
                os.write(rgb640);
                os.flush();
            }
            String outLine = null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.trim().startsWith("{")) {
                        outLine = line.trim();
                        break;
                    }
                }
            }
            p.waitFor(6, TimeUnit.SECONDS);
            if (outLine == null) return null;
            JSONObject j = new JSONObject(outLine);
            if (!j.optBoolean("ok", false) || j.optInt("faces", 0) <= 0) return null;
            Log.i(TAG, "[FaceID] YuNet+5pt+SFace det_score=" + j.optDouble("det_score", 0));
            JSONArray arr = j.optJSONArray("emb");
            if (arr == null || arr.length() == 0) return null;
            float[] emb = new float[arr.length()];
            for (int i = 0; i < arr.length(); i++) emb[i] = (float) arr.optDouble(i, 0.0);
            return emb;
        } catch (Exception e) {
            Log.w(TAG, "[FaceID] runNativeYunetSface err: " + e.getMessage());
            return null;
        }
    }
}
