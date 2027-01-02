package com.prince.caster;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Capture l'ecran et le son, encode et diffuse. */
public class ShareService extends Service {
    static volatile boolean running;
    static volatile int viewers;
    static volatile String error;
    static volatile boolean allowControl;
    private volatile int videoW;
    private volatile int videoH;

    static final String STOP = "com.prince.caster.STOP";

    private MediaProjection projection;
    private VirtualDisplay display;
    private Server server;
    private Thread videoThread;
    private Thread audioThread;
    private volatile boolean active;
    private volatile boolean reconfigure;
    private volatile boolean needKeyFrame;
    private int maxEdge;
    private int bitrate;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private DisplayManager.DisplayListener displayListener;
    private boolean portrait;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;
        try {
            goForeground();
            maxEdge = intent.getIntExtra("edge", 1280);
            bitrate = intent.getIntExtra("bitrate", 5_000_000);
            Intent data = intent.getParcelableExtra("data");
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    stopSelf();
                }
            }, new Handler(Looper.getMainLooper()));

            server = new Server(intent.getStringExtra("pin"), new Server.Listener() {
                @Override
                public void onNewViewer() {
                    // Relance l'encodeur : image complete immediate, meme si l'ecran ne bouge pas.
                    reconfigure = true;
                }

                @Override
                public void onNeedKeyFrame() {
                    needKeyFrame = true;
                }

                @Override
                public void onCommand(byte type, byte[] data) {
                    if (!allowControl) return;
                    DisplayMetrics m = metrics();
                    ControlService.run(type, data, videoW, videoH, m.widthPixels, m.heightPixels);
                }
            });
            server.start();

            acquireLocks();
            active = true;
            running = true;
            error = null;
            portrait = isPortrait();
            watchRotation();
            videoThread = new Thread(this::videoLoop);
            videoThread.start();
            startAudio();
        } catch (Exception e) {
            error = "Impossible de démarrer : " + e.getMessage();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void goForeground() {
        String channel = "cast";
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(channel, "Partage", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ShareService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channel) : new Notification.Builder(this);
        Notification n = b.setContentTitle("Prince Caster")
                .setContentText("Partage d'écran en cours")
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Arrêter", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    @SuppressWarnings("deprecation")
    private void acquireLocks() {
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "caster:cpu");
        wakeLock.acquire(6 * 60 * 60 * 1000L);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "caster:wifi");
        wifiLock.acquire();
    }

    @SuppressWarnings("deprecation")
    private DisplayMetrics metrics() {
        DisplayMetrics m = new DisplayMetrics();
        getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m);
        return m;
    }

    private boolean isPortrait() {
        DisplayMetrics m = metrics();
        return m.heightPixels >= m.widthPixels;
    }

    private void watchRotation() {
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int id) {
            }

            @Override
            public void onDisplayRemoved(int id) {
            }

            @Override
            public void onDisplayChanged(int id) {
                if (id != Display.DEFAULT_DISPLAY) return;
                boolean p = isPortrait();
                if (p != portrait) {
                    portrait = p;
                    reconfigure = true;
                }
            }
        };
        getSystemService(DisplayManager.class)
                .registerDisplayListener(displayListener, new Handler(Looper.getMainLooper()));
    }

    private static int align(float v) {
        return Math.max(16, Math.round(v / 16f) * 16);
    }

    private static MediaCodec createEncoder(int w, int h, int rate) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, rate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        f.setFloat("max-fps-to-encoder", 60f);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            codec.release();
            throw e;
        }
        return codec;
    }

    private void videoLoop() {
        MediaCodec codec = null;
        Surface surface = null;
        try {
            while (active) {
                reconfigure = false;
                DisplayMetrics m = metrics();
                float scale = Math.min(1f, maxEdge / (float) Math.max(m.widthPixels, m.heightPixels));
                int w = align(m.widthPixels * scale);
                int h = align(m.heightPixels * scale);
                try {
                    codec = createEncoder(w, h, bitrate);
                } catch (Exception e) {
                    // Encodeur trop faible pour cette qualite : on reduit.
                    if (maxEdge <= 640) throw e;
                    maxEdge = maxEdge * 3 / 4;
                    continue;
                }
                videoW = w;
                videoH = h;
                surface = codec.createInputSurface();
                codec.start();
                if (display == null) {
                    display = projection.createVirtualDisplay("PrinceCaster", w, h, m.densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
                } else {
                    display.setSurface(null);
                    display.resize(w, h, m.densityDpi);
                    display.setSurface(surface);
                }

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                while (active && !reconfigure) {
                    if (needKeyFrame) {
                        needKeyFrame = false;
                        Bundle b = new Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        codec.setParameters(b);
                    }
                    viewers = server.count();
                    int i = codec.dequeueOutputBuffer(info, 10_000);
                    if (i < 0) continue;
                    ByteBuffer buf = codec.getOutputBuffer(i);
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    byte[] bytes = new byte[info.size];
                    buf.get(bytes);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        ByteBuffer cfg = ByteBuffer.allocate(8 + bytes.length);
                        cfg.putInt(w).putInt(h).put(bytes);
                        server.send(Net.CONFIG, cfg.array());
                    } else if (info.size > 0) {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        server.send(key ? Net.KEY : Net.DELTA, bytes);
                    }
                    codec.releaseOutputBuffer(i, false);
                }
                display.setSurface(null);
                codec.stop();
                codec.release();
                codec = null;
                surface.release();
                surface = null;
            }
        } catch (Exception e) {
            if (active) {
                error = "Erreur vidéo : " + e.getMessage();
                stopSelf();
            }
        } finally {
            if (codec != null) codec.release();
            if (surface != null) surface.release();
        }
    }

    private void startAudio() {
        if (Build.VERSION.SDK_INT < 29
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        audioThread = new Thread(() -> {
            AudioRecord rec = null;
            try {
                AudioPlaybackCaptureConfiguration cfg =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                                .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(Net.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build();
                rec = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(12800)
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
                rec.startRecording();
                byte[] buf = new byte[1280];
                while (active) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n < 0) break;
                    if (n > 0 && server.count() > 0) server.send(Net.AUDIO, Arrays.copyOf(buf, n));
                }
            } catch (Exception ignored) {
                // Son indisponible : la video continue.
            } finally {
                if (rec != null) rec.release();
            }
        });
        audioThread.start();
    }

    private static void join(Thread t) {
        if (t == null) return;
        try {
            t.join(1000);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        active = false;
        running = false;
        allowControl = false;
        viewers = 0;
        if (displayListener != null) {
            getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        }
        join(videoThread);
        join(audioThread);
        if (display != null) display.release();
        if (projection != null) projection.stop();
        if (server != null) server.stop();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }
}
