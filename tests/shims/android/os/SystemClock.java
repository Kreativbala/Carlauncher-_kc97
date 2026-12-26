package android.os;

public class SystemClock {
    public static long nowMs = 100_000L;
    public static long elapsedRealtime() { return nowMs; }
    public static long elapsedRealtimeNanos() { return nowMs * 1_000_000L; }
}
