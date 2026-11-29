package com.zec.qmix.player;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.zec.qmix.L;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 把缓存的 mp3 处理成 m4a：量首尾静音和响度（K 加权），算增益，逐样本乘增益，再编成 AAC 256k。
 * m4a 只含 [start, end] 之间的样本，文件末尾追加 16 字节 free 盒子记下 start（歌词时间 = 播放位置 + start）。
 * 在调用线程上同步做，线程被 interrupt 就中止。
 */
public class AudioAnalyzer {

    static final double SILENCE_DB = -45;
    static final int WIN_MS = 20;
    static final int PRE_MS = 150;   // 起点往前收
    static final int POST_MS = 300;  // 终点往后放
    static final double LOUD_PCT = 0.90;  // 整首响度 = 3 秒响度的第 90 百分位
    static final double GATE_DB = -72.5;  // 3 秒响度低于这个（约 -70 LUFS）的窗口不参与百分位
    static final int LUFS_WIN = 3000 / WIN_MS;

    // 响度目标；整首增益夹在 [MAX_CUT_DB, MAX_BOOST_DB]
    static final double TARGET_DB = -11.7;
    static final double MAX_BOOST_DB = 6;
    static final double MAX_CUT_DB = -12;
    // 软削波：超过 KNEE 的样本平滑压到 CEIL 以下（满幅 = 1）。留这么多余量是因为 AAC 编码会让真峰值
    // 比采样峰值高 1 到 3 dB（在削平的歌上最明显），要保证编码后真峰值不超过 0 dBFS
    static final double KNEE = 0.531;  // -5.5 dBFS
    static final double CEIL = 0.668;  // -3.5 dBFS
    static final int BITRATE = 256000;
    // 文件末尾的 free 盒子：大小 16、类型 free、魔数、start（毫秒，大端 int）
    static final int FREE = 0x66726565;
    static final int MAGIC = 0x514D5853;  // "QMXS"

    final File dir;

    AudioAnalyzer(File dir) {
        this.dir = dir;
    }

    /** 整首增益（dB）。 */
    static double gainDb(double loud) {
        return Math.max(MAX_CUT_DB, Math.min(MAX_BOOST_DB, TARGET_DB - loud));
    }

    /** 处理 dir/<mid>（mp3）成 dir/<mid>.m4a：去掉首尾静音，整首乘同一个增益。不删 mp3。失败抛异常，不留半个文件。 */
    void process(String mid) throws Exception {
        File f = new File(dir, mid);
        File out = new File(dir, mid + ".m4a");
        File part = new File(dir, mid + ".m4a.part");
        long t0 = System.currentTimeMillis();
        try {
            double[] ms = measure(f);
            double loud = loudOf(ms);
            double gA = gainDb(loud);
            int[] se = span(f, ms);
            long t1 = System.currentTimeMillis();
            encode(f, part, se[0], se[1], gA);
            try (FileOutputStream o = new FileOutputStream(part, true)) {
                o.write(ByteBuffer.allocate(16).putInt(16).putInt(FREE).putInt(MAGIC).putInt(se[0]).array());
            }
            if (!part.renameTo(out)) throw new Exception("rename");
            L.i("process done " + mid + " start=" + se[0] + " end=" + se[1] + " loud=" + String.format(Locale.US, "%.1f", loud)
                    + " gainDb=" + String.format(Locale.US, "%.1f", gA)
                    + " measureMs=" + (t1 - t0) + " encodeMs=" + (System.currentTimeMillis() - t1) + " size=" + out.length());
        } finally {
            part.delete();
        }
    }

    /** m4a 末尾 free 盒子里的 start（毫秒）。魔数不对（不是我们写的）按 0。 */
    static int startOf(File m4a) {
        try (RandomAccessFile r = new RandomAccessFile(m4a, "r")) {
            byte[] b = new byte[16];
            r.seek(r.length() - 16);
            r.readFully(b);
            ByteBuffer bb = ByteBuffer.wrap(b);
            return bb.getInt() == 16 && bb.getInt() == FREE && bb.getInt() == MAGIC ? bb.getInt() : 0;
        } catch (IOException e) {
            return 0;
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

    /** 整首响度（dB）：每个窗口为中心的 3 秒响度里，第 90 百分位（低于 GATE_DB 的不算）。 */
    static double loudOf(double[] ms) throws Exception {
        int n = ms.length;
        double[] cs = new double[n + 1];
        for (int i = 0; i < n; i++) cs[i + 1] = cs[i] + ms[i];
        double[] v = new double[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - LUFS_WIN / 2), b = Math.min(n, i + LUFS_WIN / 2 + 1);
            double db = 10 * Math.log10((cs[b] - cs[a]) / (b - a));
            if (db > GATE_DB) v[k++] = db;
        }
        if (k == 0) throw new Exception("all silent");
        Arrays.sort(v, 0, k);
        return v[Math.min(k - 1, (int) (k * LOUD_PCT))];
    }

    /** 首尾静音：{start, end}（毫秒）。高于 -45 dBFS 的第一个和最后一个 20ms 窗口，起点往前收 150ms，终点往后放 300ms。 */
    static int[] span(File f, double[] ms) throws Exception {
        double th = Math.pow(10, SILENCE_DB / 10);
        int first = -1, last = -1;
        for (int i = 0; i < ms.length; i++) {
            if (ms[i] <= th) continue;
            if (first < 0) first = i;
            last = i;
        }
        if (first < 0) throw new Exception("all silent");
        int total = ms.length * WIN_MS;
        int rawStart = first * WIN_MS;
        int rawEnd = (last + 1) * WIN_MS;
        L.i("analyze raw " + f.getName() + " start=" + rawStart + " end=" + rawEnd + " total=" + total);
        return new int[]{Math.max(0, rawStart - PRE_MS), Math.min(total, rawEnd + POST_MS)};
    }

    /** 再解码一遍，只留 [start, end] 毫秒之间的样本，整首乘同一个增益、软削波，边解码边编成 AAC 写进 out（m4a）。 */
    static void encode(File in, File out, int start, int end, double gainDb) throws Exception {
        double g = Math.pow(10, gainDb / 20);
        Aac[] aac = new Aac[1];
        long[] pos = new long[1];  // 已读的样本数（各声道合计）
        long[] clip = new long[1];
        try {
            decode(in, (s, rate, ch) -> {
                if (aac[0] == null) aac[0] = new Aac(out, rate, ch);
                long from = (long) start * rate / 1000, to = (long) end * rate / 1000;  // 帧
                short[] o = new short[s.remaining()];
                int n = 0;
                while (s.hasRemaining()) {
                    long frame = pos[0]++ / ch;
                    double x = s.get() / 32768.0 * g;
                    if (frame < from || frame >= to) continue;
                    double ax = Math.abs(x);
                    if (ax > KNEE) {
                        clip[0]++;
                        ax = KNEE + (CEIL - KNEE) * Math.tanh((ax - KNEE) / (CEIL - KNEE));
                        x = Math.copySign(ax, x);
                    }
                    o[n++] = (short) Math.max(-32768, Math.min(32767, Math.round(x * 32768)));
                }
                aac[0].write(Arrays.copyOf(o, n));
            });
            aac[0].finish();
        } finally {
            if (aac[0] != null) aac[0].close();
        }
        L.i("process softClipped=" + clip[0]);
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
