package instafel.app.voice;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;

/**
 * Converts any audio file the device can decode (mp3, ogg, wav, m4a, opus, flac...) into a
 * mono 44.1 kHz AAC-LC .m4a file, plus a waveform and duration, i.e. the data a voice
 * message needs. Pure Android framework APIs, no external libraries.
 *
 * Call {@link #convert} from a background thread, or use {@link #convertAsync}.
 */
public final class VoiceMessageConverter {

    public static final String OUT_MIME = "audio/mp4";
    public static final int OUT_SAMPLE_RATE = 44100;
    public static final int OUT_BITRATE = 64000;
    public static final int DEFAULT_WAVEFORM_BARS = 64;
    public static final long DEFAULT_MAX_DURATION_MS = 5L * 60L * 1000L;

    private static final String AAC = MediaFormat.MIMETYPE_AUDIO_AAC;
    private static final long TIMEOUT_US = 10_000L;

    private VoiceMessageConverter() {}

    public static final class Result {
        public final File file;
        public final long durationMs;
        public final int[] waveform; // values 0..100
        public final String mimeType = OUT_MIME;

        Result(File file, long durationMs, int[] waveform) {
            this.file = file;
            this.durationMs = durationMs;
            this.waveform = waveform;
        }
    }

    public interface Callback {
        void onSuccess(Result result);
        void onError(Exception error);
    }

    /** Runs the conversion on a worker thread and reports back on the main thread. */
    public static void convertAsync(final Context context, final Uri source, final long maxDurationMs,
                                    final Callback callback) {
        final Context appContext = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final Result r = convert(appContext, source, maxDurationMs, DEFAULT_WAVEFORM_BARS);
                    main.post(new Runnable() {
                        @Override public void run() { callback.onSuccess(r); }
                    });
                } catch (final Exception e) {
                    main.post(new Runnable() {
                        @Override public void run() { callback.onError(e); }
                    });
                }
            }
        }, "ifl-voice-convert").start();
    }

    public static Result convert(Context context, Uri source, long maxDurationMs, int waveformBars)
            throws IOException {
        File outDir = new File(context.getCacheDir(), "ifl_voice");
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IOException("Cannot create " + outDir);
        }
        File outFile = new File(outDir, "ifl_voice_" + System.currentTimeMillis() + ".m4a");

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        boolean success = false;

        try {
            extractor.setDataSource(context, source, null);

            int trackIndex = -1;
            MediaFormat inFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    inFormat = f;
                    break;
                }
            }
            if (trackIndex < 0) throw new IOException("No audio track found in file");
            extractor.selectTrack(trackIndex);

            decoder = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME));
            decoder.configure(inFormat, null, null, 0);
            decoder.start();

            MediaFormat encFormat = MediaFormat.createAudioFormat(AAC, OUT_SAMPLE_RATE, 1);
            encFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encFormat.setInteger(MediaFormat.KEY_BIT_RATE, OUT_BITRATE);
            encFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            encoder = MediaCodec.createEncoderByType(AAC);
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxTrack = -1;

            int inRate = inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : OUT_SAMPLE_RATE;
            int channels = inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            PcmUtils.Resampler resampler = new PcmUtils.Resampler(inRate, OUT_SAMPLE_RATE);
            PcmUtils.WaveformBuilder waveform = new PcmUtils.WaveformBuilder(OUT_SAMPLE_RATE);

            final long maxSamples = maxDurationMs <= 0 ? Long.MAX_VALUE : maxDurationMs * OUT_SAMPLE_RATE / 1000L;
            long samplesProduced = 0;   // mono output samples queued for the encoder
            long samplesToEncoder = 0;  // mono output samples already handed to the encoder

            ArrayDeque<short[]> pending = new ArrayDeque<>();
            int pendingOffset = 0;

            MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();

            boolean extractorDone = false;
            boolean decoderDone = false;
            boolean encoderInputDone = false;
            boolean encoderDone = false;

            while (!encoderDone) {
                // 1) extractor -> decoder
                if (!extractorDone) {
                    int inIdx = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer buf = decoder.getInputBuffer(inIdx);
                        int n = extractor.readSampleData(buf, 0);
                        if (n < 0 || samplesProduced >= maxSamples) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            extractorDone = true;
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, n, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                // 2) decoder -> pending mono 44.1k PCM (only while the backlog is small)
                if (!decoderDone && pending.size() < 8) {
                    int outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = decoder.getOutputFormat();
                        int newRate = of.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                                ? of.getInteger(MediaFormat.KEY_SAMPLE_RATE) : inRate;
                        int newCh = of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                                ? of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
                        if (newRate != inRate) {
                            inRate = newRate;
                            resampler = new PcmUtils.Resampler(inRate, OUT_SAMPLE_RATE);
                        }
                        channels = newCh;
                    } else if (outIdx >= 0) {
                        if (decInfo.size > 0) {
                            ByteBuffer ob = decoder.getOutputBuffer(outIdx);
                            ob.position(decInfo.offset);
                            ob.limit(decInfo.offset + decInfo.size);
                            ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                            short[] interleaved = new short[sb.remaining()];
                            sb.get(interleaved);

                            short[] mono = new short[interleaved.length];
                            int monoN = PcmUtils.downmixToMono(interleaved, interleaved.length, channels, mono);
                            short[] res = new short[PcmUtils.Resampler.maxOutputSamples(monoN, inRate, OUT_SAMPLE_RATE)];
                            int resN = resampler.process(mono, monoN, res);

                            long room = maxSamples - samplesProduced;
                            if (resN > room) resN = (int) Math.max(0, room);
                            if (resN > 0) {
                                short[] chunk = new short[resN];
                                System.arraycopy(res, 0, chunk, 0, resN);
                                waveform.add(chunk, resN);
                                pending.add(chunk);
                                samplesProduced += resN;
                            }
                        }
                        boolean eos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        decoder.releaseOutputBuffer(outIdx, false);
                        if (eos) decoderDone = true;
                    }
                }

                // 3) pending PCM -> encoder
                if (!encoderInputDone && (!pending.isEmpty() || decoderDone)) {
                    int inIdx = encoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer eb = encoder.getInputBuffer(inIdx);
                        eb.clear();
                        eb.order(ByteOrder.nativeOrder());
                        int capShorts = eb.capacity() / 2;
                        int written = 0;
                        while (written < capShorts && !pending.isEmpty()) {
                            short[] head = pending.peek();
                            int take = Math.min(head.length - pendingOffset, capShorts - written);
                            ShortBuffer view = eb.asShortBuffer();
                            view.position(written);
                            view.put(head, pendingOffset, take);
                            written += take;
                            pendingOffset += take;
                            if (pendingOffset >= head.length) {
                                pending.poll();
                                pendingOffset = 0;
                            }
                        }
                        long ptsUs = samplesToEncoder * 1_000_000L / OUT_SAMPLE_RATE;
                        if (written > 0) {
                            encoder.queueInputBuffer(inIdx, 0, written * 2, ptsUs, 0);
                            samplesToEncoder += written;
                        } else {
                            // guarded above: we only get here when the decoder is done and nothing is pending
                            encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encoderInputDone = true;
                        }
                    }
                }

                // 4) encoder -> muxer
                int encIdx = encoder.dequeueOutputBuffer(encInfo, TIMEOUT_US);
                if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerStarted) throw new IOException("Encoder format changed twice");
                    muxTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                } else if (encIdx >= 0) {
                    ByteBuffer data = encoder.getOutputBuffer(encIdx);
                    if ((encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        encInfo.size = 0;
                    }
                    if (encInfo.size > 0 && muxerStarted) {
                        data.position(encInfo.offset);
                        data.limit(encInfo.offset + encInfo.size);
                        muxer.writeSampleData(muxTrack, data, encInfo);
                    }
                    boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(encIdx, false);
                    if (eos) encoderDone = true;
                }
            }

            if (!muxerStarted || samplesToEncoder == 0) {
                throw new IOException("Nothing was encoded");
            }

            long durationMs = samplesToEncoder * 1000L / OUT_SAMPLE_RATE;
            Result result = new Result(outFile, durationMs, waveform.build(waveformBars));
            success = true;
            return result;
        } finally {
            try { if (decoder != null) { decoder.stop(); } } catch (Exception ignored) { }
            try { if (decoder != null) { decoder.release(); } } catch (Exception ignored) { }
            try { if (encoder != null) { encoder.stop(); } } catch (Exception ignored) { }
            try { if (encoder != null) { encoder.release(); } } catch (Exception ignored) { }
            try { if (muxer != null && muxerStarted) { muxer.stop(); } } catch (Exception ignored) { }
            try { if (muxer != null) { muxer.release(); } } catch (Exception ignored) { }
            try { extractor.release(); } catch (Exception ignored) { }
            if (!success && outFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
        }
    }
}
