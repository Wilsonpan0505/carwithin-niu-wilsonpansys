package com.example.carwithin;

/**
 * Bounds occasional huge H.264 frames on the NIU TCP path.
 *
 * Surface encoders occasionally emit a 120-260 KiB frame on a complex map
 * turn.  Sending it through the instrument's 4 KiB chunking stalls the queue
 * long enough that later frames are already stale.  We drop the first few
 * outliers, ask the encoder for an IDR and temporarily halve the bitrate;
 * after a quiet period the original bitrate is restored.
 */
final class NiuFrameGuard {
    static final class Decision {
        private final boolean drop;
        private final boolean requestKeyframe;
        private final Integer bitrate;
        private final String label;

        Decision(boolean drop, boolean requestKeyframe, Integer bitrate, String label) {
            this.drop = drop;
            this.requestKeyframe = requestKeyframe;
            this.bitrate = bitrate;
            this.label = label;
        }

        boolean drop() { return drop; }
        boolean requestKeyframe() { return requestKeyframe; }
        Integer bitrate() { return bitrate; }
        String label() { return label; }
    }

    private final int triggerBytes;
    private final int maxDrops;
    private final long restoreAfterMs;
    private int baseBitrate;
    private int drops;
    private long protectUntilMs;

    NiuFrameGuard(int triggerBytes, int maxDrops, long restoreAfterMs) {
        this.triggerBytes = triggerBytes;
        this.maxDrops = maxDrops;
        this.restoreAfterMs = restoreAfterMs;
    }

    Decision onFrame(int bytes, int bitrate, long nowMs) {
        if (bytes > triggerBytes && drops < maxDrops) {
            drops++;
            baseBitrate = bitrate;
            protectUntilMs = nowMs + restoreAfterMs;
            int temporary = Math.max(300_000, Math.min(bitrate, bitrate / 2));
            return new Decision(true, true, temporary,
                "丢弃 " + (bytes / 1024) + " KiB 大帧，临时 " + (temporary / 1000) + " kbps");
        }
        if (protectUntilMs > 0L && nowMs >= protectUntilMs) {
            protectUntilMs = 0L;
            drops = 0;
            return new Decision(false, true, baseBitrate,
                "恢复 " + (baseBitrate / 1000) + " kbps");
        }
        return null;
    }

    boolean protecting() {
        return protectUntilMs > 0L;
    }
}
