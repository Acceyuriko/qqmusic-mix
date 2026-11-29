package com.zec.qmix.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.zec.qmix.L;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 把缓存的 mp3 处理成 m4a：量首尾静音和响度（K 加权），算增益，逐样本乘增益，再编成 AAC 256k。
 * 首尾静音和响度存 SharedPreferences "analyze2"，key 是 mid，值 "start,end,loudness"（毫秒，m4a 的时间轴）。
 * 在调用线程上同步做，线程被 interrupt 就中止。
 */
public class AudioAnalyzer {

    static final double SILENCE_DB = -45;
    static final int WIN_MS = 20;
    static final int PRE_MS = 150;   // 起点往前收
    static final int POST_MS = 300;  // 终点往后放
    static final double LOUD_TOP = 0.3;  // 取最响的 30% 窗口算响度

    // 响度目标（K 加权最响 30% 窗口）；整首增益夹在 [MAX_CUT_DB, MAX_BOOST_DB]
    static final double TARGET_DB = -10.6;
    static final double MAX_BOOST_DB = 6;
    static final double MAX_CUT_DB = -12;
    // 每 3 秒响度（LUFS）超过 MAX_LUFS 的地方往下压，最多压 MAX_DUCK_DB，增益变化不超过 SLOPE_DB_S
    static final double MAX_LUFS = -9.0;
    static final double MAX_DUCK_DB = 6;
    static final double SLOPE_DB_S = 1.5;
    static final double LUFS_OFFSET = 2.56;  // 每窗口 K 加权均方（各声道平均）换成 LUFS 要加的值，立体声实测
    static final int LUFS_WIN = 3000 / WIN_MS;
    // 软削波：超过 KNEE 的样本平滑压到 CEIL 以下（满幅 = 1）。留这么多余量是因为 AAC 编码会让真峰值
    // 比采样峰值高 1 到 3 dB（在削平的歌上最明显），要保证编码后真峰值不超过 0 dBFS
    static final double KNEE = 0.531;  // -5.5 dBFS
    static final double CEIL = 0.668;  // -3.5 dBFS
    static final int BITRATE = 256000;

    final SharedPreferences sp;
    final File dir;

    AudioAnalyzer(Context c, File dir) {
        sp = c.getSharedPreferences("analyze2", 0);
        this.dir = dir;
    }

    /** 整首增益（dB）。 */
    static double gainDb(double loud) {
        return Math.max(MAX_CUT_DB, Math.min(MAX_BOOST_DB, TARGET_DB - loud));
    }

    /** 处理 dir/<mid>（mp3）成 dir/<mid>.m4a，并存首尾静音和响度。不删 mp3。失败抛异常，不留半个文件。 */
    void process(String mid) throws Exception {
        File f = new File(dir, mid);
        File out = new File(dir, mid + ".m4a");
        File part = new File(dir, mid + ".m4a.part");
        long t0 = System.currentTimeMillis();
        try {
            double[] ms = measure(f);
            double loud = loudOf(ms);
            double gA = gainDb(loud);
            sp.edit().putString(mid, summary(f, ms, loud)).apply();
            long t1 = System.currentTimeMillis();
            double[] curve = curveDb(ms, gA);
            encode(f, part, ms.length, curve);
            if (!part.renameTo(out)) throw new Exception("rename");
            L.i("process done " + mid + " " + sp.getString(mid, "") + " gainDb=" + String.format(Locale.US, "%.1f", gA)
                    + " measureMs=" + (t1 - t0) + " encodeMs=" + (System.currentTimeMillis() - t1) + " size=" + out.length());
        } finally {
            part.delete();
        }
    }

    /** 逐个解码出来的 PCM 缓冲。rate、ch 是当前输出格式。 */
    interface Pcm {
        void on(ShortBuffer s, int rate, int ch) throws Exception;
    }

    static void decode(File f, Pcm sink) throws Exception {
        MediaExtractor me = new MediaExtractor();
        MediaCodec codec = null;
        try {
            me.setDataSource(f.getPath());
            MediaFormat fmt = null;
            for (int i = 0; i < me.getTrackCount(); i++) {
                MediaFormat m = me.getTrackFormat(i);
                if (m.getString(MediaFormat.KEY_MIME).startsWith("audio/")) {
                    me.selectTrack(i);
                    fmt = m;
                    break;
                }
            }
            if (fmt == null) throw new Exception("no audio track");
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();

            int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            boolean inEnd = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new Exception("stop");
                if (!inEnd) {
                    int i = codec.dequeueInputBuffer(10000);
                    if (i >= 0) {
                        int n = me.readSampleData(codec.getInputBuffer(i), 0);
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inEnd = true;
                        } else {
                            codec.queueInputBuffer(i, 0, n, me.getSampleTime(), 0);
                            me.advance();
                        }
                    }
                }
                int o = codec.dequeueOutputBuffer(info, 10000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (o >= 0) {
                    ByteBuffer b = codec.getOutputBuffer(o);
                    b.position(info.offset).limit(info.offset + info.size);
                    sink.on(b.order(ByteOrder.nativeOrder()).asShortBuffer(), rate, ch);
                    codec.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                codec.release();
            }
            me.release();
        }
    }

    /** BS.1770 的 K 加权：一级高架 + 一级高通，系数按采样率算。每个声道一个。 */
    static class KFilter {
        final double[] b = new double[6], a = new double[4];  // 两级，每级 b0 b1 b2 / a1 a2
        final double[] z = new double[4];

        KFilter(int rate) {
            double k = Math.tan(Math.PI * 1681.974450955533 / rate);
            double q = 0.7071752369554196;
            double vh = Math.pow(10, 3.999843853973347 / 20);
            double vb = Math.pow(vh, 0.4996667741545416);
            double a0 = 1 + k / q + k * k;
            b[0] = (vh + vb * k / q + k * k) / a0;
            b[1] = 2 * (k * k - vh) / a0;
            b[2] = (vh - vb * k / q + k * k) / a0;
            a[0] = 2 * (k * k - 1) / a0;
            a[1] = (1 - k / q + k * k) / a0;
            k = Math.tan(Math.PI * 38.13547087602444 / rate);
            q = 0.5003270373238773;
            a0 = 1 + k / q + k * k;
            b[3] = 1;
            b[4] = -2;
            b[5] = 1;
            a[2] = 2 * (k * k - 1) / a0;
            a[3] = (1 - k / q + k * k) / a0;
        }

        double f(double x) {
            double y = b[0] * x + z[0];
            z[0] = b[1] * x - a[0] * y + z[1];
            z[1] = b[2] * x - a[1] * y;
            double w = b[3] * y + z[2];
            z[2] = b[4] * y - a[2] * w + z[3];
            z[3] = b[5] * y - a[3] * w;
            return w;
        }
    }

    /** 解码整首，每 20ms 算一次 K 加权均方（各声道平均，满幅 = 1）。 */
    static double[] measure(File f) throws Exception {
        List<Double> ms = new ArrayList<>();
        KFilter[][] k = new KFilter[1][];
        double[] sum = new double[1];
        int[] cnt = new int[1];
        decode(f, (s, rate, ch) -> {
            if (k[0] == null) {
                k[0] = new KFilter[ch];
                for (int c = 0; c < ch; c++) k[0][c] = new KFilter(rate);
            }
            int win = rate * WIN_MS / 1000 * ch;
            while (s.hasRemaining()) {
                double x = k[0][cnt[0] % ch].f(s.get() / 32768.0);
                sum[0] += x * x;
                if (++cnt[0] == win) {
                    ms.add(sum[0] / win);
                    sum[0] = 0;
                    cnt[0] = 0;
                }
            }
        });
        double[] r = new double[ms.size()];
        for (int i = 0; i < r.length; i++) r[i] = ms.get(i);
        return r;
    }

    /** 高于 -45 dBFS 的窗口里，最响的 30% 的平均响度（dB）。 */
    static double loudOf(double[] ms) throws Exception {
        double th = Math.pow(10, SILENCE_DB / 10);
        double[] p = Arrays.stream(ms).filter(x -> x > th).sorted().toArray();
        if (p.length == 0) throw new Exception("all silent");
        int n = Math.max(1, (int) (p.length * LOUD_TOP));
        double sum = 0;
        for (int i = p.length - n; i < p.length; i++) sum += p[i];
        return 10 * Math.log10(sum / n);
    }

    static String summary(File f, double[] ms, double loud) {
        double th = Math.pow(10, SILENCE_DB / 10);
        int first = -1, last = -1;
        for (int i = 0; i < ms.length; i++) {
            if (ms[i] <= th) continue;
            if (first < 0) first = i;
            last = i;
        }
        int total = ms.length * WIN_MS;
        int rawStart = first * WIN_MS;
        int rawEnd = (last + 1) * WIN_MS;
        int start = Math.max(0, rawStart - PRE_MS);
        int end = Math.min(total, rawEnd + POST_MS);
        L.i("analyze raw " + f.getName() + " start=" + rawStart + " end=" + rawEnd + " total=" + total);
        return start + "," + end + "," + String.format(Locale.US, "%.1f", loud);
    }

    /**
     * 每个 20ms 窗口一个增益（dB，含整首增益 gA）：以窗口为中心的 3 秒响度超过 MAX_LUFS 才往下压，
     * 前后各限一次变化速度再取较小值，所以压之前就开始渐变。
     */
    static double[] curveDb(double[] ms, double gA) {
        int n = ms.length;
        double[] cs = new double[n + 1];
        for (int i = 0; i < n; i++) cs[i + 1] = cs[i] + ms[i];
        double[] t = new double[n];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - LUFS_WIN / 2), b = Math.min(n, i + LUFS_WIN / 2 + 1);
            double lufs = 10 * Math.log10((cs[b] - cs[a]) / (b - a)) + LUFS_OFFSET + gA;
            t[i] = lufs > MAX_LUFS ? Math.max(MAX_LUFS - lufs, -MAX_DUCK_DB) : 0;
        }
        double step = SLOPE_DB_S * WIN_MS / 1000;
        double[] fw = new double[n], g = new double[n];
        double v = 0;
        for (int i = 0; i < n; i++) fw[i] = v = Math.max(v - step, Math.min(v + step, t[i]));
        v = 0;
        for (int i = n - 1; i >= 0; i--) {
            v = Math.max(v - step, Math.min(v + step, t[i]));
            g[i] = gA + Math.min(fw[i], v);
        }
        return g;
    }

    /** 再解码一遍，逐样本乘增益（相邻窗口中心之间线性插值）、软削波，边解码边编成 AAC 写进 out（m4a）。 */
    static void encode(File in, File out, int wins, double[] curve) throws Exception {
        double[] lin = new double[wins];
        double slope = 0, min = 0;
        for (int i = 0; i < wins; i++) {
            lin[i] = Math.pow(10, curve[i] / 20);
            min = Math.min(min, curve[i]);
            if (i > 0) slope = Math.max(slope, Math.abs(curve[i] - curve[i - 1]));
        }
        Aac[] aac = new Aac[1];
        long[] pos = new long[1];  // 已处理的样本数（各声道合计）
        long[] clip = new long[1];
        try {
            decode(in, (s, rate, ch) -> {
                if (aac[0] == null) aac[0] = new Aac(out, rate, ch);
                int wf = rate * WIN_MS / 1000;  // 每窗口帧数
                short[] o = new short[s.remaining()];
                double g = 0;
                for (int i = 0; i < o.length; i++, pos[0]++) {
                    if (pos[0] % ch == 0) {
                        double u = ((pos[0] / ch) + 0.5) / wf - 0.5;
                        int i0 = (int) Math.floor(u);
                        double fr = u - i0;
                        g = lin[Math.max(0, Math.min(wins - 1, i0))] * (1 - fr)
                                + lin[Math.max(0, Math.min(wins - 1, i0 + 1))] * fr;
                    }
                    double x = s.get() / 32768.0 * g;
                    double ax = Math.abs(x);
                    if (ax > KNEE) {
                        clip[0]++;
                        ax = KNEE + (CEIL - KNEE) * Math.tanh((ax - KNEE) / (CEIL - KNEE));
                        x = Math.copySign(ax, x);
                    }
                    o[i] = (short) Math.max(-32768, Math.min(32767, Math.round(x * 32768)));
                }
                aac[0].write(o);
            });
            aac[0].finish();
        } finally {
            if (aac[0] != null) aac[0].close();
        }
        L.i("process curve minDb=" + String.format(Locale.US, "%.2f", min) + " maxSlopeDbPerS="
                + String.format(Locale.US, "%.2f", slope * 1000 / WIN_MS) + " softClipped=" + clip[0]);
    }

    /** PCM 编成 AAC LC，写 m4a。 */
    static class Aac {
        final MediaCodec enc;
        final File out;
        MediaMuxer mux;  // 拿到编码器输出格式时才建，构造函数里只有编码器一个句柄
        final MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        final int rate, ch;
        long frames;
        int track;
        boolean started, eos;

        Aac(File out, int rate, int ch) throws Exception {
            this.out = out;
            this.rate = rate;
            this.ch = ch;
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
            } catch (Exception e) {
                enc.release();  // 构造失败时外层拿不到 Aac，没人调 close
                throw e;
            }
        }

        void write(short[] a) throws Exception {
            int p = 0;
            while (p < a.length) {
                if (Thread.currentThread().isInterrupted()) throw new Exception("stop");
                int i = enc.dequeueInputBuffer(10000);
                if (i < 0) {
                    drain(0);
                    continue;
                }
                ByteBuffer b = enc.getInputBuffer(i);
                int n = Math.min(a.length - p, b.capacity() / 2);
                n -= n % ch;
                b.clear();
                b.order(ByteOrder.nativeOrder()).asShortBuffer().put(a, p, n);
                enc.queueInputBuffer(i, 0, n * 2, frames * 1000000L / rate, 0);
                frames += n / ch;
                p += n;
                drain(0);
            }
        }

        void finish() throws Exception {
            write(new short[2048 * ch]);  // 补一段静音：编码器和解码器共延迟 2048 帧，不补的话结尾最后约 50 ms 会被吃掉
            int i;
            while ((i = enc.dequeueInputBuffer(10000)) < 0) {
                if (Thread.currentThread().isInterrupted()) throw new Exception("stop");
                drain(0);
            }
            enc.queueInputBuffer(i, 0, 0, frames * 1000000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            while (!eos) {
                if (Thread.currentThread().isInterrupted()) throw new Exception("stop");
                drain(10000);
            }
            mux.stop();  // 失败要抛出去：没写完的 m4a 不能改名成正式文件
            started = false;
        }

        void drain(long timeoutUs) throws Exception {
            while (true) {
                int o = enc.dequeueOutputBuffer(bi, timeoutUs);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    mux = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    track = mux.addTrack(enc.getOutputFormat());
                    mux.start();
                    started = true;
                } else if (o >= 0) {
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bi.size > 0) {
                        mux.writeSampleData(track, enc.getOutputBuffer(o), bi);
                    }
                    enc.releaseOutputBuffer(o, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        eos = true;
                        return;
                    }
                } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    return;
                }
            }
        }

        void close() {
            try { enc.stop(); } catch (Exception ignored) { }
            enc.release();
            if (mux != null) {
                if (started) {
                    try { mux.stop(); } catch (Exception ignored) { }
                }
                mux.release();
            }
        }
    }
}
