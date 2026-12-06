package com.xiaoyu.catgirldesk;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Lightweight RFC 6455 TLS WebSocket client for DeepSeek Official Streaming PCM TTS:
 * wss://api.deepseek.com/v1/tools/tts?voice_id=stella&format=pcm&filter_markdown=true
 */
public class DeepSeekWsTtsClient {
    private static final String TAG = "DSWsTts";
    private static final SecureRandom RNG = new SecureRandom();

    public interface PcmCallback {
        void onPcmChunk(byte[] pcmBytes);
    }

    private SSLSocket socket;
    private OutputStream out;
    private BufferedInputStream in;
    private final Object sendLock = new Object();
    private volatile boolean closed = false;
    private final CountDownLatch doneLatch = new CountDownLatch(1);
    private Thread readerThread;

    public void connect(String apiKey, String voiceId, PcmCallback callback) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) factory.createSocket();
        socket.connect(new InetSocketAddress("api.deepseek.com", 443), 8000);
        socket.setSoTimeout(20000);
        socket.setTcpNoDelay(true);
        socket.startHandshake();

        out = socket.getOutputStream();
        in = new BufferedInputStream(socket.getInputStream(), 32768);

        byte[] nonce = new byte[16];
        RNG.nextBytes(nonce);
        String wsKey = Base64.encodeToString(nonce, Base64.NO_WRAP);

        String path = "/v1/tools/tts?voice_id=" + voiceId + "&format=pcm&filter_markdown=true";
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: api.deepseek.com\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Authorization: Bearer " + apiKey + "\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.UTF_8));
        out.flush();

        String statusLine = readHeaderLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            close();
            throw new IOException("WS TTS handshake failed: " + statusLine);
        }
        String hdr;
        while ((hdr = readHeaderLine(in)) != null && !hdr.isEmpty()) {
            // consume response headers
        }

        readerThread = new Thread(() -> readLoop(callback), "DSWsTtsReader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public boolean isClosed() {
        return closed;
    }

    public void sendText(String text) throws IOException {
        if (closed || text == null || text.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("event", "text");
            obj.put("text", text);
            sendFrame(0x1, obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw e;
        } catch (Exception ignored) {}
    }

    public void finishText() throws IOException {
        if (closed) return;
        sendFrame(0x1, "{\"event\":\"finish_text\"}".getBytes(StandardCharsets.UTF_8));
    }

    public void awaitDone(long timeoutMs) {
        try {
            doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
    }

    public void close() {
        closed = true;
        try {
            if (out != null) {
                synchronized (sendLock) {
                    sendFrameRaw(0x8, new byte[0]);
                }
            }
        } catch (Exception ignored) {}
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        doneLatch.countDown();
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (closed) return;
            sendFrameRaw(opcode, payload);
        }
    }

    private void sendFrameRaw(int opcode, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | (opcode & 0x0F));
        int len = payload.length;
        if (len < 126) {
            frame.write(0x80 | len);
        } else if (len < 65536) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((int) ((len >>> (i * 8)) & 0xFF));
            }
        }
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < len; i++) {
            frame.write(payload[i] ^ mask[i & 3]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private void readLoop(PcmCallback callback) {
        ByteArrayOutputStream pcmBuf = new ByteArrayOutputStream(16384);
        boolean firstChunk = true;
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;

                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    int hi = readByteExact(in);
                    int lo = readByteExact(in);
                    len = ((hi << 8) | lo);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | readByteExact(in);
                    }
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(in, mask, 0, 4);
                }
                if (len > 8 * 1024 * 1024) break;
                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    readFully(in, payload, 0, (int) len);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= mask[i & 3];
                        }
                    }
                }

                if (opcode == 0x8) {
                    // Close frame
                    break;
                } else if (opcode == 0x9) {
                    // Ping -> Pong
                    sendFrame(0xA, payload);
                } else if (opcode == 0x2 || opcode == 0x0) {
                    // Binary PCM audio frame (or continuation)
                    if (payload.length > 0) {
                        pcmBuf.write(payload);
                        int thresh = firstChunk ? 4800 : 9600;
                        if (pcmBuf.size() >= thresh) {
                            byte[] all = pcmBuf.toByteArray();
                            int cut = all.length - (all.length % 2);
                            if (cut > 0) {
                                byte[] outBytes = new byte[cut];
                                System.arraycopy(all, 0, outBytes, 0, cut);
                                pcmBuf.reset();
                                if (all.length > cut) {
                                    pcmBuf.write(all, cut, all.length - cut);
                                }
                                firstChunk = false;
                                if (callback != null && !closed) {
                                    callback.onPcmChunk(outBytes);
                                }
                            }
                        }
                    }
                }
            }
            // Flush tail PCM
            if (!closed && pcmBuf.size() >= 2) {
                byte[] all = pcmBuf.toByteArray();
                int cut = all.length - (all.length % 2);
                if (cut > 0 && callback != null) {
                    byte[] outBytes = new byte[cut];
                    System.arraycopy(all, 0, outBytes, 0, cut);
                    callback.onPcmChunk(outBytes);
                }
            }
        } catch (Exception e) {
            if (!closed) Log.w(TAG, "WS TTS read loop ended: " + e.getMessage());
        } finally {
            closed = true;
            try { if (socket != null) socket.close(); } catch (Exception ignored) {}
            doneLatch.countDown();
        }
    }

    private static int readByteExact(InputStream is) throws IOException {
        int b = is.read();
        if (b < 0) throw new EOFException();
        return b;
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

    private static String readHeaderLine(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int b = is.read();
            if (b < 0) return baos.size() == 0 ? null : baos.toString("UTF-8");
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int end = (arr.length > 0 && arr[arr.length - 1] == '\r') ? arr.length - 1 : arr.length;
                return new String(arr, 0, end, StandardCharsets.UTF_8);
            }
            baos.write(b);
            prev = b;
        }
    }
}
