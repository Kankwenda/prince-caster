package com.prince.caster;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Constantes du protocole et outils reseau. */
final class Net {
    static final int TCP_PORT = 47800;
    static final int UDP_PORT = 47801;
    static final int MAGIC = 0x50435354;
    static final String BEACON = "PRINCECASTER|";

    static final byte CONFIG = 1;
    static final byte KEY = 2;
    static final byte DELTA = 3;
    static final byte AUDIO = 4;
    static final byte PING = 5;

    static final int SAMPLE_RATE = 32000;

    static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName();
                if (!(n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")
                        || n.startsWith("eth") || n.startsWith("rndis"))) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Annonce ce telephone sur tous les reseaux locaux. */
    static void sendBeacon(DatagramSocket socket, String name) {
        byte[] data = (BEACON + name).getBytes(StandardCharsets.UTF_8);
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b == null) continue;
                    try {
                        socket.send(new DatagramPacket(data, data.length, b, UDP_PORT));
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }
}
