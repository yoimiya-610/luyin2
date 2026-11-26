package cn.luyin.player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Collects one bounded window of decoded audio, in file-relative time. */
final class AnalysisWindow {
    static final long LENGTH_US = 12_000_000;
    static final long HISTORY_US = 5_300_000;
    private static final int PEAKS = 120;
    private static final long TIMESTAMP_JITTER_US = 20_000;
    private final AcousticAnalyzer analyzer = new AcousticAnalyzer();
    private final short[] mono = new short[1024];
    private final float[] peaks = new float[PEAKS];
    private final long startUs, limitUs, decodeStartUs;
    private long endUs, segment;
    private long nextPcmUs, lastPacketUs;
    private int pcmRate;
    private boolean hasAudio;

    AnalysisWindow(long startUs, long durationUs) {
        this(startUs, durationUs, startUs);
    }

    AnalysisWindow(long startUs, long durationUs, long decodeStartUs) {
        this.startUs = startUs;
        this.decodeStartUs = decodeStartUs;
        endUs = startUs;
        limitUs = durationUs > startUs ? Math.min(startUs + LENGTH_US, durationUs) : startUs + LENGTH_US;
    }

    interface Samples {
        short read();
    }

    /** The source supplies interleaved channels and the timestamp of the first sample frame. */
    void accept(Samples samples, int frames, int channels, int rate, long timeUs) throws InterruptedException {
        if (rate < 4000 || channels < 1) throw new IllegalArgumentException("Invalid audio format");
        if (frames == 0) return;
        long packetUs = timeUs;
        // Adjacent decoded buffers can have rounded or repeated presentation timestamps.
        if (pcmRate == rate && (packetUs == lastPacketUs || Math.abs(packetUs - nextPcmUs) <= TIMESTAMP_JITTER_US)) {
            timeUs = nextPcmUs;
        } else if (pcmRate != 0) {
            segment++;
        }
        pcmRate = rate;
        lastPacketUs = packetUs;
        nextPcmUs = timeUs + frames * 1_000_000L / rate;
        int first = sampleIndex(decodeStartUs - timeUs, rate, frames);
        int last = sampleIndex(limitUs - timeUs, rate, frames);
        if (last <= first) return;
        for (int i = 0; i < first * channels; i++) samples.read();
        for (int from = first; from < last; ) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int count = Math.min(mono.length, last - from);
            for (int i = 0; i < count; i++) {
                int sum = 0;
                for (int channel = 0; channel < channels; channel++) sum += samples.read();
                mono[i] = (short) (sum / channels);
                long atUs = timeUs + (from + i) * 1_000_000L / rate;
                if (atUs >= startUs) {
                    int bin = (int) Math.min(PEAKS - 1, (atUs - startUs) * PEAKS / (limitUs - startUs));
                    peaks[bin] = Math.max(peaks[bin], Math.abs(mono[i]) / 32768f);
                    hasAudio = true;
                }
            }
            from += count;
            endUs = timeUs + from * 1_000_000L / rate;
            analyzer.accept(mono, count, rate, endUs / 1_000_000.0, segment, true);
        }
    }

    private static int sampleIndex(long deltaUs, int rate, int frames) {
        if (deltaUs <= 0) return 0;
        if (deltaUs >= (frames * 1_000_000L + rate - 1) / rate) return frames;
        return (int) ((deltaUs * rate + 999_999) / 1_000_000);
    }

    boolean hasAudio() { return hasAudio; }
    long limitUs() { return limitUs; }

    Result finish(long durationUs, boolean eof) {
        long end = eof ? Math.min(limitUs, endUs) : limitUs;
        long duration = eof ? end : durationUs;
        if (hasAudio) analyzer.finishShortFrame(Math.min(limitUs, endUs) / 1_000_000.0);
        // At EOF an audio track can end before its container's declared duration.
        // Keep the same axis used for the waveform bins.
        if (eof && end > startUs && end < limitUs) {
            int bins = Math.max(1, (int) Math.ceil((end - startUs) * PEAKS / (double) (limitUs - startUs)));
            return new Result(startUs, end, duration, java.util.Arrays.copyOf(peaks, bins), frames(), true);
        }
        return new Result(startUs, end, duration, peaks, frames(), eof);
    }

    private List<SoundFrame> frames() {
        List<SoundFrame> frames = new ArrayList<>(analyzer.history());
        frames.removeIf(frame -> frame.seconds < startUs / 1_000_000.0);
        return frames;
    }

    /** Chunks are ordered in file time. Resample their peak bins onto the visible axis. */
    static Result viewport(long startUs, long endUs, long durationUs, List<Result> chunks) {
        float[] peaks = new float[PEAKS];
        List<SoundFrame> frames = new ArrayList<>();
        long span = endUs - startUs;
        for (Result chunk : chunks) {
            for (int i = 0; i < chunk.peaks.length; i++) {
                long atUs = chunk.startUs + (chunk.endUs - chunk.startUs) * (2L * i + 1) / (2L * chunk.peaks.length);
                if (atUs < startUs || atUs >= endUs) continue;
                int bin = (int) ((atUs - startUs) * PEAKS / span);
                peaks[bin] = Math.max(peaks[bin], chunk.peaks[i]);
            }
            for (SoundFrame frame : chunk.frames) {
                // Keep a little edge context for the cursor and the spectrogram's columns.
                if (frame.seconds >= (startUs - 100_000) / 1_000_000.0
                        && frame.seconds <= (endUs + 100_000) / 1_000_000.0) frames.add(frame);
            }
        }
        return new Result(startUs, endUs, durationUs, peaks, frames, false);
    }

    static String time(double seconds) {
        long total = Math.max(0, Math.round(seconds * 10));
        long s = total / 10;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d.%d", s / 3600, s / 60 % 60, s % 60, total % 10)
                : String.format(Locale.ROOT, "%02d:%02d.%d", s / 60, s % 60, total % 10);
    }

    static final class Result {
        final long startUs, endUs, durationUs;
        final float[] peaks;
        final List<SoundFrame> frames;
        final boolean reachedEnd;

        Result(long startUs, long endUs, long durationUs, float[] peaks, List<SoundFrame> frames, boolean reachedEnd) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.durationUs = durationUs;
            this.peaks = peaks;
            this.frames = frames;
            this.reachedEnd = reachedEnd;
        }

        SoundFrame frameAt(double seconds) {
            SoundFrame best = null;
            double distance = .10;
            for (SoundFrame frame : frames) {
                double delta = Math.abs(frame.seconds - seconds);
                if (delta <= distance) {
                    best = frame;
                    distance = delta;
                }
            }
            return best;
        }

        double initialCursorSeconds() {
            double middle = (startUs + (endUs - startUs) / 2) / 1_000_000.0;
            SoundFrame voiced = null, loudest = null;
            for (SoundFrame frame : frames) {
                if (frame.pitchHz > 0 && (voiced == null || Math.abs(frame.seconds - middle)
                        < Math.abs(voiced.seconds - middle))) voiced = frame;
                if (loudest == null || frame.rmsDb > loudest.rmsDb) loudest = frame;
            }
            if (voiced != null) return voiced.seconds;
            return loudest != null && loudest.rmsDb > -60 ? loudest.seconds : middle;
        }
    }
}
