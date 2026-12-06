package dev.liberio.schemora.internal.util;

import java.net.InetAddress;

/** Name of the machine or pod, recorded in history rows to answer "which pod did this?". */
public final class Hosts {

    private static volatile String cached;

    private Hosts() {
    }

    public static String name() {
        String name = cached;
        if (name == null) {
            name = lookup();
            cached = name;
        }
        return name;
    }

    private static String lookup() {
        String env = System.getenv("HOSTNAME"); // the pod name in Kubernetes
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
