package com.example.screenrecorder;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/** Standalone checks. Does not access a real microphone, screen or Windows API. */
public final class SyncRegression {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        testAnchor();
        testTwoConnections();
        testAlignment(48000, 2, 137);
        testAlignment(44100, 1, 150);
        testAlignment(16000, 1, -30);
        testClock();
        System.out.println("Sync regression checks passed");
    }

    private static String epoch(long millis) { return java.math.BigDecimal.valueOf(millis, 3).toPlainString(); }

    private static void testAnchor() throws Exception {
        CaptureTimeline t = new CaptureTimeline();
        t.markFfmpegLaunch();
        long first = System.currentTimeMillis();
        t.acceptLogLine("Input #0, gdigrab, from 'desktop':");
        t.acceptLogLine("  Duration: N/A, start: " + epoch(first) + ", bitrate: N/A");
        var anchor = t.audioAnchor();
        check(Math.abs(anchor.epochNanos() - first * 1000000L) < 1000, "GDI timestamp lost");
        check(anchor.source().equals("first screen frame"), "missing screen timestamp");
        t.acceptLogLine("Input #1, dshow, from 'camera':");
        t.acceptLogLine("  Duration: N/A, start: " + epoch(first + 50));
        check(t.audioAnchor() == anchor, "camera overwrote screen time");

        t = new CaptureTimeline();
        t.markFfmpegLaunch();
        t.acceptLogLine("Input #0, lavfi, from 'ddagrab':");
        t.acceptLogLine("  Duration: N/A, start: 0.000000, bitrate: N/A");
        check(t.audioAnchor().source().contains("announcement"), "relative PTS used as epoch");
    }

    private static void testTwoConnections() throws Exception {
        CaptureTimeline t = new CaptureTimeline();
        t.markFfmpegLaunch();
        try (Pcm a = new Pcm(48000, 2); Pcm b = new Pcm(44100, 1)) {
            a.prepare();
            b.prepare();
            a.start(t, s -> {});
            b.start(t, s -> {});
            CaptureTimeline.Anchor first = null;
            for (Pcm source : new Pcm[]{a, b}) {
                source.pcmBuffer.appendSilenceFrames(source.rate * 2);
                try (Socket client = new Socket("127.0.0.1", URI.create(source.inputUrl()).getPort())) {
                    client.setSoTimeout(750);
                    check(client.getInputStream().read() == 0, "no PCM before first frame");
                    if (first == null) {
                        first = t.audioAnchor();
                        t.acceptLogLine("Input #0, gdigrab, from 'desktop':");
                        t.acceptLogLine("  Duration: N/A, start: " + epoch(System.currentTimeMillis()));
                    }
                    check(t.audioAnchor() == first, "tracks used different fallback timestamps");
                }
            }
        }
    }

    private static void testAlignment(int rate, int channels, int trimMs) throws Exception {
        TimedPcmBuffer buffer = new TimedPcmBuffer(rate, channels);
        buffer.markCaptureStarted(1_000_000_000L);
        int frames = rate / 4;
        byte[] raw = new byte[frames * channels * 2];
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) b.putShort((short) (i + 1));
        }
        buffer.append(raw, raw.length);
        var bytes = new ByteArrayOutputStream();
        buffer.streamAlignedTo(1_000_000_000L + trimMs * 1_000_000L,
                new BufferedOutputStream(bytes), () -> bytes.size() == 0, s -> {}, "test");
        int trim = Math.round(trimMs * rate / 1000f);
        check(bytes.size() == (frames - trim) * channels * 2, "wrong trim/pad length");
        ByteBuffer actual = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = trim; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) check(actual.getShort() == Math.max(0, i + 1), "sample shift");
        }
    }

    private static void testClock() {
        PcmClock system = new PcmClock(48000, 0);
        long total = 0;
        long qpc = 10_000_000L;
        for (int i = 0; i < 100; i++) {
            total += 480 + system.packet(480, (i + 1) * 10_000_000L, qpc + i * 100_000L, 0);
        }
        for (long ms = 1001; ms < 61000; ms += 17) {
            total += system.idle(ms * 1_000_000L);
        }
        total += system.packet(480, 61_015_000_000L, qpc + 610_000_000L, 0);
        check(total == 61L * 48000, "audio moved after one minute of silence");
        total += 480;
        for (int i = 1; i < 100; i++) {
            // Alternating native timestamps and unreliable timestamps.
            total += 480 + system.packet(480, 61_010_000_000L + i * 10_000_000L,
                    i % 2 == 0 ? 0 : qpc + 610_000_000L + i * 100_000L, 0);
        }
        check(total == 62L * 48000, "idle padding overlapped active audio");

        for (int sign : new int[]{-1, 1}) {
            PcmClock mic = new PcmClock(48000, 0);
            long count = 0;
            long time = 0;
            for (int i = 0; i < 180000; i++) {
                time += 20_000_000L + sign * 4000L; // 200 ppm fast or slow, one simulated hour
                count += 960 + mic.packet(960, time, 0, 0);
            }
            check(Math.abs(count / 48000d - time / 1e9) < 0.051, "microphone drift");
        }
    }

    static final class Pcm extends TcpPcmSource {
        final int rate;
        final int channelCount;
        long started;
        Pcm(int rate, int channels) { this.rate = rate; this.channelCount = channels; }
        @Override public int sampleRate() { return rate; }
        @Override public int channels() { return channelCount; }
        @Override public void start(CaptureTimeline t, Consumer<String> log) {
            running = true;
            startSender(t, log, "test " + rate);
            started = CaptureTimeline.epochNanosNow();
            pcmBuffer.markCaptureStarted(started);
        }
        @Override public void stop() { running = false; closeServer(); interruptWorkers(); }
    }
}
