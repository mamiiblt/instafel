package instafel.app.voice;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java PCM helpers (no Android dependencies) so they can be unit tested on a JVM.
 */
public final class PcmUtils {

    private PcmUtils() {}

    /** Downmixes interleaved 16-bit PCM to mono. Returns the number of mono samples written to out. */
    public static int downmixToMono(short[] in, int inShorts, int channels, short[] out) {
        if (channels <= 1) {
            System.arraycopy(in, 0, out, 0, inShorts);
            return inShorts;
        }
        int frames = inShorts / channels;
        for (int f = 0; f < frames; f++) {
            int sum = 0;
            int base = f * channels;
            for (int c = 0; c < channels; c++) sum += in[base + c];
            out[f] = (short) (sum / channels);
        }
        return frames;
    }

    /** Streaming linear resampler for mono 16-bit PCM. Keeps state between calls. */
    public static final class Resampler {
        private final double step; // input samples consumed per output sample
        private double pos = 0.0;  // position inside the current input chunk (may carry over, negative = use prev)
        private short prev = 0;

        public Resampler(int inRate, int outRate) {
            if (inRate <= 0 || outRate <= 0) throw new IllegalArgumentException("bad sample rate");
            this.step = (double) inRate / (double) outRate;
        }

        /** @return number of output samples written to out; out must hold at least (n / step) + 2 samples. */
        public int process(short[] in, int n, short[] out) {
            if (n <= 0) return 0;
            int o = 0;
            while (true) {
                int i0 = (int) Math.floor(pos);
                if (i0 + 1 >= n) break;
                short a = i0 < 0 ? prev : in[i0];
                short b = in[i0 + 1];
                double frac = pos - Math.floor(pos);
                out[o++] = (short) Math.round(a + (b - a) * frac);
                pos += step;
            }
            prev = in[n - 1];
            pos -= n;
            return o;
        }

        public static int maxOutputSamples(int inSamples, int inRate, int outRate) {
            return (int) Math.ceil(inSamples * (double) outRate / inRate) + 4;
        }
    }

    /** Collects peak amplitude per ~100 ms window, then reduces it to N bars scaled 0..100. */
    public static final class WaveformBuilder {
        private final int windowSamples;
        private final List<Integer> peaks = new ArrayList<>();
        private int inWindow = 0;
        private int curPeak = 0;

        public WaveformBuilder(int sampleRate) {
            this.windowSamples = Math.max(1, sampleRate / 10);
        }

        public void add(short[] mono, int n) {
            for (int i = 0; i < n; i++) {
                int v = Math.abs((int) mono[i]);
                if (v > curPeak) curPeak = v;
                if (++inWindow >= windowSamples) {
                    peaks.add(curPeak);
                    inWindow = 0;
                    curPeak = 0;
                }
            }
        }

        public int[] build(int bars) {
            if (inWindow > 0) {
                peaks.add(curPeak);
                inWindow = 0;
                curPeak = 0;
            }
            int[] out = new int[bars];
            if (peaks.isEmpty() || bars <= 0) return out;
            int max = 1;
            for (int p : peaks) if (p > max) max = p;
            int size = peaks.size();
            for (int b = 0; b < bars; b++) {
                int from = (int) ((long) b * size / bars);
                int to = Math.max(from + 1, (int) ((long) (b + 1) * size / bars));
                int m = 0;
                for (int i = from; i < to && i < size; i++) m = Math.max(m, peaks.get(i));
                out[b] = (int) Math.round(m * 100.0 / max);
            }
            return out;
        }
    }
}
