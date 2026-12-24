package dev.bastionac.core;

/** Confidence gates for extra observations without a trustworthy client clock. */
public final class PacketCadence {
    private PacketCadence() {}

    public static boolean regular(long dt) {
        return dt >= 20 && dt <= 110;
    }

    public static boolean timely(long age, int rtt) {
        return age >= 0 && age <= 5000 && rtt >= 0 && rtt <= 200;
    }

    public static boolean surfaceStride(long dt, double horizontal, double dy) {
        return regular(dt) && horizontal > .05 && horizontal <= .65 && Math.abs(dy) <= .01;
    }
}
