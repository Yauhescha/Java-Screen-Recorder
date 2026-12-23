package com.example.screenrecorder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One immutable audio trim point per FFmpeg process, including each resume or retry. */
final class CaptureTimeline {
    private static final Pattern START = Pattern.compile("\\bstart:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final long LOG_GRACE_MS = 40;
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile long launch;
    private volatile long firstInput;
    private volatile Anchor anchor;

    record Anchor(long epochNanos, String source) {}

    void markFfmpegLaunch() {
        launch = epochNanosNow();
    }

    // Only the FFmpeg reader calls this. Never use a second screen, camera,
    // microphone or output file's start as the first screen's timestamp.
    void acceptLogLine(String line) {
        if (anchor != null) return;
        String text = line.stripLeading();
        if (text.startsWith("Input #0,")) {
            firstInput = epochNanosNow();
            return;
        }
        if (firstInput == 0) return;
        if (text.startsWith("Duration:")) {
            Matcher m = START.matcher(text);
            if (m.find()) {
                double seconds = Double.parseDouble(m.group(1));
                long timestamp = Math.round(seconds * 1_000_000_000d);
                // Reject relative timestamps, stale epochs and bogus device clocks.
                if (launch != 0 && timestamp >= launch - 100_000_000L
                        && timestamp <= epochNanosNow() + 100_000_000L) {
                    publish(timestamp, "first screen frame");
                    return;
                }
            }
            publish(firstInput, "screen input announcement (estimated)");
        } else if (text.startsWith("Input #") || text.startsWith("Stream #0:")) {
            publish(firstInput, "screen input announcement (estimated)");
        }
    }

    private synchronized void publish(long time, String source) {
        if (anchor == null) {
            anchor = new Anchor(time, source);
            ready.countDown();
        }
    }

    Anchor audioAnchor() throws InterruptedException {
        // Video is input #0. FFmpeg may be waiting for our first PCM bytes
        // before it can open its next input. Allow only a short stderr race.
        long connected = epochNanosNow();
        if (!ready.await(LOG_GRACE_MS, TimeUnit.MILLISECONDS)) {
            long seen = firstInput;
            publish(seen == 0 ? connected : seen, "first input/PCM connection (estimated)");
        }
        return anchor;
    }

    static long epochNanosNow() {
        return System.currentTimeMillis() * 1_000_000L;
    }
}
