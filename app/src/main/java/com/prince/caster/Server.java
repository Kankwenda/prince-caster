package com.prince.caster;

import android.os.Build;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/** Envoie le flux a plusieurs telephones a la fois. */
final class Server {
    interface Listener {
        void onNewViewer();
        void onNeedKeyFrame();
        void onCommand(byte type, byte[] data);
    }

    private static final int MAX_QUEUE = 90;

    private static final class Packet {
        final byte type;
        final byte[] data;

        Packet(byte type, byte[] data) {
            this.type = type;
            this.data = data;
        }
    }

    private final String pin;
    private final Listener listener;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> failures = new HashMap<>();
    private final Object lock = new Object();
    private Packet config;
    private volatile boolean running = true;
    private ServerSocket serverSocket;
    private DatagramSocket udp;

    Server(String pin, Listener listener) {
        this.pin = pin;
        this.listener = listener;
    }

    void start() throws IOException {
        serverSocket = new ServerSocket(Net.TCP_PORT);
        udp = new DatagramSocket();
        udp.setBroadcast(true);
        new Thread(this::acceptLoop).start();
        new Thread(() -> {
            while (running) {
                Net.sendBeacon(udp, Build.MODEL);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }).start();
    }

    int count() {
        return clients.size();
    }

    void send(byte type, byte[] data) {
        Packet p = new Packet(type, data);
        synchronized (lock) {
            if (type == Net.CONFIG) config = p;
            for (Client c : clients) c.offer(p);
        }
    }

    void stop() {
        running = false;
        try {
            serverSocket.close();
        } catch (Exception ignored) {
        }
        if (udp != null) udp.close();
        for (Client c : clients) c.close();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                new Thread(() -> handshake(s)).start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handshake(Socket s) {
        try {
            s.setSoTimeout(5000);
            s.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));
            if (in.readInt() != Net.MAGIC) {
                s.close();
                return;
            }
            String given = in.readUTF();
            String ip = s.getInetAddress().getHostAddress();
            boolean ok;
            synchronized (failures) {
                Integer n = failures.get(ip);
                ok = (n == null || n < 8) && pin.equals(given);
                if (!ok) failures.put(ip, n == null ? 1 : n + 1);
            }
            out.writeByte(ok ? 1 : 0);
            out.flush();
            if (!ok) {
                s.close();
                return;
            }
            Client c = new Client(s, out);
            synchronized (lock) {
                if (config != null) c.offer(config);
                clients.add(c);
            }
            listener.onNewViewer();
            s.setSoTimeout(0);
            new Thread(() -> readCommands(c, in)).start();
            c.writeLoop();
        } catch (Exception e) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Commandes envoyees par le PC. */
    private void readCommands(Client c, DataInputStream in) {
        try {
            while (running) {
                byte type = in.readByte();
                int len = in.readInt();
                if (len < 0 || len > 4096) break;
                byte[] data = new byte[len];
                in.readFully(data);
                listener.onCommand(type, data);
            }
        } catch (IOException ignored) {
        } finally {
            c.close();
        }
    }

    private final class Client {
        private final Socket socket;
        private final DataOutputStream out;
        private final LinkedBlockingDeque<Packet> queue = new LinkedBlockingDeque<>();
        private boolean needKey = true;

        Client(Socket socket, DataOutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        /** Telephone lent : on jette le retard au lieu de l'accumuler. */
        synchronized void offer(Packet p) {
            if (p.type == Net.CONFIG) {
                needKey = true;
                queue.add(p);
                return;
            }
            if (p.type == Net.AUDIO) {
                if (queue.size() < MAX_QUEUE) queue.add(p);
                return;
            }
            if (needKey && p.type != Net.KEY) return;
            if (queue.size() >= MAX_QUEUE) {
                for (Packet q : queue) {
                    if (q.type != Net.CONFIG) queue.remove(q);
                }
                needKey = true;
                listener.onNeedKeyFrame();
                return;
            }
            needKey = false;
            queue.add(p);
        }

        void writeLoop() {
            try {
                while (running && !socket.isClosed()) {
                    Packet p = queue.poll(1, TimeUnit.SECONDS);
                    if (p == null) {
                        out.writeByte(Net.PING);
                        out.writeInt(0);
                    } else {
                        out.writeByte(p.type);
                        out.writeInt(p.data.length);
                        out.write(p.data);
                    }
                    if (queue.isEmpty()) out.flush();
                }
            } catch (Exception ignored) {
            } finally {
                close();
            }
        }

        void close() {
            clients.remove(this);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
