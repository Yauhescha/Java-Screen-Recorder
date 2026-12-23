package com.example.screenrecorder;

/**
 * Maps device packets to a monotonic PCM sample position. A raw s16le socket
 * carries no timestamps, so missing time must be represented before sending.
 * Each instance belongs to one capture thread and one recording segment.
 */
final class PcmClock {
    private final int rate;
    private final long started;
    private long written;
    private long firstQpc;
    private long firstQpcFrame;
    private boolean fillingSilence;

    PcmClock(int rate, long startedNanos) {
        this.rate = rate;
        this.started = startedNanos;
    }

    private long elapsedFrames(long now) {
        return Math.round((now - started) * (rate / 1_000_000_000d));
    }

    // Some loopback endpoints emit no packets during silence. Keep a 40 ms
    // margin for normal driver batching. Never count timer wakeups as samples.
    int idle(long now) {
        long missing = elapsedFrames(now) - rate / 25 - written;
        if (missing < rate / 100) return 0;
        int frames = (int) Math.min(missing, rate);
        written += frames;
        fillingSilence = true;
        return frames;
    }

    // Positive adjustment inserts silence before this packet. Negative skips
    // overlap with the existing stream. QPC denotes the FIRST frame in 100 ns
    // units. Java Sound supplies a backlog in frames instead of a QPC stamp.
    int packet(int frames, long now, long qpc, int backlog) {
        long observed = Math.max(0, elapsedFrames(now) - frames - backlog);
        long position = observed;
        if (qpc > 0) {
            long mapped = firstQpcFrame + Math.round((qpc - firstQpc) * (rate / 10_000_000d));
            if (firstQpc == 0 || qpc < firstQpc || Math.abs(mapped - observed) > rate / 4) {
                firstQpc = qpc;
                firstQpcFrame = observed;
            } else {
                position = mapped;
            }
        }

        long offset = position - written;
        int adjustment = 0;
        if (fillingSilence || Math.abs(offset) > (qpc > 0 ? rate / 25 : rate / 5)) {
            // Recover after silence or a genuine discontinuity. Bound work for
            // a single packet if the machine has just resumed from sleep.
            adjustment = (int) Math.max(-frames, Math.min(offset, rate * 2L));
        } else if (Math.abs(offset) > (qpc > 0 ? rate / 100 : rate / 20)) {
            // Limit steady clock drift to one sample per packet, without
            // repeatedly cutting whole syllables to follow scheduler jitter.
            adjustment = Long.signum(offset);
        }
        written += frames + adjustment;
        fillingSilence = false;
        return adjustment;
    }
}
