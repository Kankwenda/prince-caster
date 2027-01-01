package com.prince.caster;

import android.app.Activity;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/** Recoit et affiche l'ecran partage. */
public class ViewerActivity extends Activity implements SurfaceHolder.Callback {
    private FrameLayout root;
    private SurfaceView view;
    private TextView label;
    private String ip;
    private String pin;
    private int videoW;
    private int videoH;
    private Session session;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ip = getIntent().getStringExtra("ip");
        pin = getIntent().getStringExtra("pin");
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new SurfaceView(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        label = new TextView(this);
        label.setTextColor(Color.WHITE);
        label.setText("Connexion…");
        root.addView(label, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.addOnLayoutChangeListener((v, a, b, c, d, e, f, g, h) -> root.post(this::fit));
        setContentView(root);
        view.getHolder().addCallback(this);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    /** Garde les proportions de l'ecran recu. */
    private void fit() {
        if (videoW == 0 || root.getWidth() == 0) return;
        float s = Math.min(root.getWidth() / (float) videoW, root.getHeight() / (float) videoH);
        int w = Math.round(videoW * s);
        int h = Math.round(videoH * s);
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (p.width != w || p.height != h) {
            p.width = w;
            p.height = h;
            view.setLayoutParams(p);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        session = new Session(holder.getSurface());
        session.start();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (session != null) session.close();
        session = null;
    }

    private void message(String s) {
        runOnUiThread(() -> {
            label.setText(s);
            label.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    private final class Session extends Thread {
        private final Surface surface;
        private volatile boolean running = true;
        private volatile Socket socket;
        private MediaCodec decoder;
        private Thread output;
        private volatile boolean drawing;

        Session(Surface surface) {
            this.surface = surface;
        }

        void close() {
            running = false;
            closeSocket();
            try {
                join(1500);
            } catch (InterruptedException ignored) {
            }
        }

        private void closeSocket() {
            try {
                if (socket != null) socket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void run() {
            AudioTrack audio = createAudio();
            while (running) {
                try {
                    socket = new Socket();
                    socket.setTcpNoDelay(true);
                    socket.connect(new InetSocketAddress(ip, Net.TCP_PORT), 4000);
                    socket.setSoTimeout(6000);
                    DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                    out.writeInt(Net.MAGIC);
                    out.writeUTF(pin);
                    out.flush();
                    DataInputStream in = new DataInputStream(
                            new BufferedInputStream(socket.getInputStream(), 65536));
                    if (in.readByte() != 1) {
                        runOnUiThread(() -> {
                            Toast.makeText(ViewerActivity.this, "Code PIN refusé", Toast.LENGTH_LONG).show();
                            finish();
                        });
                        break;
                    }
                    message("En attente de l'image…");
                    while (running) {
                        byte type = in.readByte();
                        int len = in.readInt();
                        if (len < 0 || len > 8_000_000) throw new IOException("paquet invalide");
                        byte[] data = new byte[len];
                        in.readFully(data);
                        if (type == Net.CONFIG) {
                            setupDecoder(data);
                            message("");
                        } else if (type == Net.KEY || type == Net.DELTA) {
                            feed(data, 0, data.length, 0);
                        } else if (type == Net.AUDIO && audio != null) {
                            // Non bloquant : le son ne retarde jamais l'image.
                            audio.write(data, 0, data.length, AudioTrack.WRITE_NON_BLOCKING);
                        }
                    }
                } catch (Exception e) {
                    if (running) message("Connexion perdue, nouvel essai…");
                } finally {
                    releaseDecoder();
                    closeSocket();
                }
                try {
                    if (running) Thread.sleep(1500);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (audio != null) audio.release();
        }

        private AudioTrack createAudio() {
            try {
                int min = AudioTrack.getMinBufferSize(Net.SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                AudioTrack t = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(Net.SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setBufferSizeInBytes(Math.max(min * 2, 6400))
                        .build();
                t.play();
                return t;
            } catch (Exception e) {
                return null;
            }
        }

        private void setupDecoder(byte[] data) throws IOException {
            releaseDecoder();
            ByteBuffer b = ByteBuffer.wrap(data);
            int w = b.getInt();
            int h = b.getInt();
            runOnUiThread(() -> {
                videoW = w;
                videoH = h;
                fit();
            });
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger("low-latency", 1);
            MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(f, surface, null, 0);
            codec.start();
            decoder = codec;
            drawing = true;
            output = new Thread(() -> {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                try {
                    while (drawing) {
                        int i = codec.dequeueOutputBuffer(info, 10_000);
                        if (i >= 0) codec.releaseOutputBuffer(i, true);
                    }
                } catch (Exception ignored) {
                }
            });
            output.start();
            feed(data, 8, data.length - 8, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
        }

        private void feed(byte[] data, int offset, int len, int flags) throws IOException {
            if (decoder == null) return;
            for (int tries = 0; running && tries < 100; tries++) {
                int i = decoder.dequeueInputBuffer(10_000);
                if (i < 0) continue;
                ByteBuffer in = decoder.getInputBuffer(i);
                in.clear();
                in.put(data, offset, len);
                decoder.queueInputBuffer(i, 0, len, System.nanoTime() / 1000, flags);
                return;
            }
            if (running) throw new IOException("décodeur bloqué");
        }

        private void releaseDecoder() {
            drawing = false;
            if (output != null) {
                try {
                    output.join(500);
                } catch (InterruptedException ignored) {
                }
                output = null;
            }
            if (decoder != null) {
                decoder.release();
                decoder = null;
            }
        }
    }
}
