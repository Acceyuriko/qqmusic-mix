package com.zec.qmix.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.audiofx.DynamicsProcessing;
import android.os.Build;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.zec.qmix.L;
import com.zec.qmix.model.Track;
import com.zec.qmix.net.Qq;
import com.zec.qmix.ui.MainActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MixService extends Service {

    public static MixService inst;

    static final String CH = "qmix";
    static final String ACT_TOGGLE = "com.zec.qmix.TOGGLE";
    static final String ACT_NEXT = "com.zec.qmix.NEXT";
    static final String ACT_PREV = "com.zec.qmix.PREV";

    final List<Track> queue = Collections.synchronizedList(new ArrayList<Track>());
    final List<Track> stack = Collections.synchronizedList(new ArrayList<Track>());
    public volatile Track cur;
    public volatile List<Track> up = new ArrayList<>();
    public volatile String status = "加载中...";
    public volatile boolean playing;
    volatile boolean ready;
    volatile boolean loading;  // 正在换地址 / prepare，还没好
    volatile boolean loaded;   // 收藏歌单加载成功过
    volatile String loadErr = "";
    volatile String why = "恢复";  // 下一次开播的原因，写进播放记录
    volatile int pos0;   // 恢复出来的进度，没 prepare 时给界面用
    volatile int dur0;   // 恢复出来的时长，没 prepare 时给界面用
    int pendSeek;        // prepare 完成后先跳到这
    double[] pendLevel;  // 这首歌的分析结果 {start, end, loudness}，没有就是 null
    int endMs;           // 播到这里就切下一首，0 = 不管
    DynamicsProcessing dp;  // 提升音量用：输入增益 + 限幅器（API 28+）
    long[] lrcT;         // 当前歌每行歌词的时间（毫秒），没歌词是 null
    String[] lrcL;       // 每行歌词的文字，和 lrcT 一一对应
    int lrcIdx = -1;     // 当前显示的是第几行，-1 = 还没唱到 / 没歌词

    // 响度目标（我们的测量值，约等于 -11 LUFS）；增益夹在 [MAX_CUT_DB, MAX_BOOST_DB]
    static final double TARGET_DB = -13.5;
    static final double MAX_BOOST_DB = 6;
    static final double MAX_CUT_DB = -12;
    // 提升时的限幅器（参考 Spotify 大声档）：-1 dBFS 开始压，attack 5ms，release 100ms
    static final float LIMIT_DB = -1f;
    static final float LIMIT_ATTACK_MS = 5f;
    static final float LIMIT_RELEASE_MS = 100f;
    static final float LIMIT_RATIO = 10f;

    MediaPlayer player;
    MediaSession session;
    Mixer mixer;
    SharedPreferences sp;
    public volatile Bitmap cover;
    public volatile String coverKey = "";
    String coverMissKey = "";  // 已经写过「封面缺失」日志的歌（主线程用）

    final ExecutorService ex = Executors.newSingleThreadExecutor();
    final ExecutorService imgEx = Executors.newSingleThreadExecutor();
    final ExecutorService dlEx = Executors.newSingleThreadExecutor();  // 预下载，同一时间只下一首
    final ExecutorService lrcEx = Executors.newSingleThreadExecutor();  // 拿歌词
    final ExecutorService repEx = Executors.newSingleThreadExecutor();  // 上报最近播放
    final ExecutorService fillEx = Executors.newSingleThreadExecutor();  // 补歌、换歌：网络慢时要等很久，不能挡住 ex 上的切歌
    final Map<String, Long> reportedAt = new HashMap<>();  // mid -> 上次上报时间，只在主线程用
    int playedMs;        // 这首歌实际播了多久（每 200ms 加一次），到 30 秒上报
    boolean reportedThis;  // 这次播放已经调过上报（长歌 30 秒报过，放完就不再报）
    volatile int report1000;  // 连续几次上报返回 code 1000（repEx 线程用；续期成功时 fillEx 线程清零）
    public volatile boolean loginBad;  // 连续 3 次 code 1000：登录失效，不再上报，界面提示重新登录
    static final int REPORT_AFTER_MS = 30000;
    static final long REPORT_GAP_MS = 5 * 60 * 1000;
    static final int LOGIN_BAD_AFTER = 3;
    File audioDir;
    AudioAnalyzer analyzer;

    static final int NO_REPEAT = 20;  // 最近播过的这么多首（含正在播的）不重复
    static final long KEEP_MS = 360L * 24 * 3600 * 1000;
    static final long MIN_FREE = 500L * 1024 * 1024;
    final Handler main = new Handler(Looper.getMainLooper());

    // 每 200ms 看一次是否到了尾静音
    final Runnable endTick = new Runnable() {
        @Override public void run() {
            if (ready && playing) {
                playedMs += 200;
                if (playedMs == REPORT_AFTER_MS) report(cur);
            }
            if (ready && playing && endMs > 0) {
                int p = player.getCurrentPosition();
                if (p >= endMs) {
                    L.i("trim end " + (cur == null ? "" : cur.mid) + " pos=" + p + " end=" + endMs);
                    endMs = 0;
                    player.pause();  // 先停，不然放到文件真结尾时 onCompletion 会再切一次
                    why = "结尾裁剪";
                    report(cur);
                    next(false);
                }
            }
            main.postDelayed(this, 200);
        }
    };

    // 车机歌词提前这么多毫秒显示：每 200ms 查一次，车机刷新也慢，不提前的话总是唱完了才看到
    static final int LYRIC_AHEAD_MS = 1500;

    // 每 200ms 对一次歌词行，行变了才更新 metadata（车机靠它显示歌词）
    final Runnable lyricTick = new Runnable() {
        @Override public void run() {
            if (ready && lrcT != null) {
                int p = player.getCurrentPosition();
                long q = p + LYRIC_AHEAD_MS;
                int i = lrcT.length - 1;
                while (i >= 0 && lrcT[i] > q) i--;
                if (i != lrcIdx) {
                    lrcIdx = i;
                    if (i >= 0) L.i("lyric " + cur.mid + " line=" + i + " t=" + lrcT[i] + " pos=" + p + " " + lrcL[i]);
                    updateSession();
                }
            }
            main.postDelayed(this, 200);
        }
    };

    // 蓝牙耳机 / 车机断开（声音要从手机外放出来）时暂停
    final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            L.i("audio becoming noisy -> pause");
            pause("noisy");
        }
    };

    final Runnable saveTick = new Runnable() {
        @Override public void run() {
            if (playing) writeState(false);  // 每 2 秒一次，用 apply，不卡主线程
            main.postDelayed(this, 2000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        L.init(this);
        L.i("service create pid=" + android.os.Process.myPid());
        logExitReasons();
        sp = getSharedPreferences("qmix", 0);
        inst = this;
        audioDir = new File(getFilesDir(), "audio");
        audioDir.mkdirs();
        dlEx.execute(this::dropExpired);
        analyzer = new AudioAnalyzer(this, audioDir);

        NotificationChannel ch = new NotificationChannel(CH, "播放", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);

        player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        player.setOnPreparedListener(mp -> {
            ready = true;
            boolean resumed = pendSeek > 0;
            if (pendSeek > 0) {
                mp.seekTo(pendSeek);
                pendSeek = 0;
            } else {
                writeState(true);
            }
            applyLevel(mp, resumed);
            playedMs = 0;
            reportedThis = false;
            loading = false;
            status = "";  // 「加载中...」等提示到真正能播时才清
            if (playing) mp.start();  // 加载中点了暂停就不开播
            notifyUpdate();
            prefetch();
        });
        player.setOnCompletionListener(mp -> {
            // 尾裁剪已经切歌（next 里 ready=false）时，文件又刚好放完：不要再切一次，不然新歌被跳过
            if (!ready) return;
            endMs = 0;  // 先清掉，免得 endTick 在 next() 生效前再切一次
            why = "播完";
            report(cur);
            next(false);
        });
        player.setOnErrorListener((mp, what, extra) -> {
            // 坏的缓存文件删掉，下次重新下载。播的是流时这个文件不存在，delete 无副作用。
            Track t = cur;
            if (t != null) new File(audioDir, t.mid).delete();
            playFailed();
            return true;
        });

        session = new MediaSession(this, "qmix");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume("session " + who()); }
            @Override public void onPause() { pause("session " + who()); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
        });
        // 先读存档并写好 metadata，再激活 session：车机一连上就能读到歌名，不会是 Not Provided
        mixer = new Mixer(this);
        final boolean restored = restore();
        updateSession();
        session.setActive(true);

        startForeground(1, buildNotification());

        ex.execute(() -> {
            if (restored) notifyUpdate();
            if (!loadFavs()) return;
            if (restored) {
                status = "";  // 等用户点播放；清掉 loadFavs 的「加载中...」
                notifyUpdate();
            } else {
                refill();
                save();
                notifyUpdate();
            }
        });
        // 服务启动时看一眼（满足条件才试）。Qq.init 不在 Mixer 构造里，在 loadFavs 里的 Mixer.load；
        // 这里可能比它先跑：没有 cookie 时 COOKIE 是 null，keyAgeSec 返回 0，不续。靠第一次 refill 开头的 renewCheck 兜底
        fillEx.execute(this::renewCheck);
        main.postDelayed(saveTick, 2000);
        main.post(endTick);
        registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        main.post(lyricTick);
    }

    static final long RENEW_KEY_AGE_SEC = 24L * 3600;  // musickey 创建满这么久才续
    static final long RENEW_GAP_MS = 3600L * 1000;     // 每次尝试（成功或失败）后至少隔这么久
    long renewTry;  // 上次尝试续期的时间（elapsedRealtime）；0 = 本次进程还没试过

    /**
     * 登录续期。在 fillEx 上调（服务启动时、refill 开头）。只有登录失效（上报连续 code 1000，
     * 或取地址见到 result=104003），或 musickey 创建已满 24 小时才试；其余情况（包括刚启动）不试。
     * 尝试后至少隔 1 小时。成功后 loginBad 清零，新 cookie 的创建时间更新，24 小时后才再试。
     * synchronized：和 refill 同一把锁，不会两个续期同时跑。
     */
    synchronized void renewCheck() {
        long now = SystemClock.elapsedRealtime();
        if (renewTry != 0 && now - renewTry < RENEW_GAP_MS) return;
        if (!(loginBad || Qq.expired) && Qq.keyAgeSec() < RENEW_KEY_AGE_SEC) return;
        renewTry = now;
        String why = Qq.renew(sp);
        if (why == null) {
            L.i("renew ok");
            loginBad = false;
            report1000 = 0;
        } else {
            L.i("renew fail " + why);
        }
    }

    /** 上次进程为什么没了（系统记录，API 30+）：只记没记过的，查「恢复」是崩溃还是被系统杀。 */
    void logExitReasons() {
        if (Build.VERSION.SDK_INT < 30) return;
        SharedPreferences ps = getSharedPreferences("qmix", 0);
        long seen = ps.getLong("exitSeen", 0);
        long max = seen;
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US);
        for (android.app.ApplicationExitInfo i : ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE))
                .getHistoricalProcessExitReasons(null, 0, 5)) {
            if (i.getTimestamp() <= seen) continue;
            max = Math.max(max, i.getTimestamp());
            L.i("last exit " + f.format(new java.util.Date(i.getTimestamp())) + " reason=" + i.getReason()
                    + " status=" + i.getStatus() + " importance=" + i.getImportance() + " " + i.getDescription());
        }
        if (max > seen) ps.edit().putLong("exitSeen", max).apply();
    }

    // ---------- 歌单 ----------

    /** 加载收藏歌单（ex 线程）。失败时分清是没网还是 cookie 不行，提示不一样。 */
    boolean loadFavs() {
        status = "加载中...";  // 重试时先盖掉上次的失败提示
        notifyUpdate();
        try {
            mixer.load();
            loaded = true;
            return true;
        } catch (Exception e) {
            // 没网是 IOException（解析不了域名、连不上、超时）；别的（接口报错）当 cookie / 登录问题
            loadErr = e instanceof IOException ? OFFLINE : "加载收藏失败，请重新登录（长按歌名）";
            L.i("load favs fail " + e.getClass().getSimpleName());
        }
        status = loadErr;
        notifyUpdate();
        return false;
    }

    /** 补歌要避开的歌：队列里的 + 最近播过的 NO_REPEAT-1 首（队首正在播的算 1 首）。在 queue 锁里一次拷 queue 和 stack，再取，别的线程同时改也不会出错。 */
    List<Track> avoidList() {
        List<Track> a, s;
        synchronized (queue) {
            a = new ArrayList<>(queue);
            s = new ArrayList<>(stack);
        }
        a.addAll(s.subList(Math.max(0, s.size() - (NO_REPEAT - 1)), s.size()));
        return a;
    }

    /** 同一时间只有一个补歌或换歌在跑：refill 和 replaceNoUrl 共用 this 这把锁（网络慢时后来的要等）；avoid 和队列长度拿到锁后才读。 */
    synchronized void refill() {
        renewCheck();  // 登录续期（有条件才真的试）
        mixer.refreshFavs();  // 每天一次
        if (mixer.netFail) {
            // 上次补歌遇到网络错误：先看有没有网，没网就不补（不然每首歌都等一次超时）
            if (!Qq.online()) {
                L.i("refill skip: offline");
                showQueue();
                return;
            }
            mixer.netFail = false;
        }
        List<Track> add = new ArrayList<>();
        List<Track> avoid = avoidList();
        while (queue.size() + add.size() < 7) {
            Track t;
            try {
                t = mixer.buildOne(avoid);
            } catch (Exception e) {
                break;
            }
            if (t == null) break;
            add.add(t);
            avoid.add(t);
        }
        synchronized (queue) {
            queue.addAll(add);
            showQueue();
        }
    }

    /** 队列变了：更新 cur、up、status。 */
    void showQueue() {
        synchronized (queue) {
            if (queue.isEmpty()) {
                status = !loaded ? loadErr : mixer.netFail ? OFFLINE : "没歌了";
                return;
            }
            cur = queue.get(0);
            up = new ArrayList<>(queue.subList(1, Math.min(6, queue.size())));
            if (!offlineStop) status = "";  // 断网停下的提示留着，按播放/下一首才清
        }
    }

    void playFirst() {
        playFirst(0);
    }

    /** 返回 true = 已开始准备这首；false = 没歌可放，或这首没地址已排了跳过（next(true)）。 */
    boolean playFirst(int seek) {
        Track t;
        synchronized (queue) {
            t = queue.isEmpty() ? null : queue.get(0);
        }
        if (t == null) {
            showQueue();  // 队列空时设状态（没歌了 / 没网 / 加载失败）
            loading = false;  // 上一首失败跳过来时 loading 还是 true，不清掉的话点播放会卡在「在播」
            playing = false;  // 没歌可放，显示「播放」、状态 PAUSED
            main.post(() -> player.reset());  // 停掉上一首，不然它会接着放完
            notifyUpdate();
            return false;
        }
        ready = false;
        loading = true;
        final int s0 = seq;
        pos0 = seek;
        if (seek == 0) dur0 = 0;
        final Track ft = t;
        // 本地有缓存就直接播文件，不用再换地址
        final File local = new File(audioDir, ft.mid);
        final boolean hit = local.exists();
        if (!hit && ft.url.isEmpty()) {
            String u = null;
            try {
                u = Qq.url(ft.mid);
            } catch (Exception ignored) {
            }
            if (u != null) ft.url = u;
        }
        boolean off = !hit && ft.url.isEmpty() && !Qq.online();
        if (seq != s0) return false;  // 检查期间用户已经切歌：这次作废
        if (off) {
            stopOffline();
            return false;
        }
        if (!hit && ft.url.isEmpty()) {
            L.i("play fail " + ft.mid);
            status = "播放失败";
            why = "失败跳过";
            next(true);
            return false;
        }
        final String src = hit ? local.getPath() : ft.url;
        L.i((hit ? "play local " : "play stream ") + ft.mid);
        L.i("play why=" + why + " " + ft.mid + " " + ft.name + " - " + ft.singer);  // 播放记录
        if (hit) analyzer.analyze(ft.mid);
        final double[] lv = hit ? levelOf(ft.mid, local) : null;
        final int at = seek;
        main.post(() -> {
            try {
                pendSeek = at;
                pendLevel = lv;
                loadLyric(ft.mid);
                endMs = 0;
                if (dp != null) {
                    dp.release();
                    dp = null;
                }
                player.reset();
                player.setDataSource(src);
                player.prepareAsync();
                // 丢包型断网时播放器会一直等（实测 3 分钟没报错）：流 15 秒还没准备好就当放不了
                if (!hit) main.postDelayed(() -> {
                    if (seq == s0 && cur == ft && loading && !ready) playFailed();
                }, 15000);
            } catch (Exception e) {
                status = "播放失败";
                why = "失败跳过";
                next(true);
            }
        });
        return true;
    }

    // ---------- 歌词 ----------

    static final Pattern LRC_TAG = Pattern.compile("^\\[(\\d+):(\\d+)(?:\\.(\\d+))?\\]");

    /** 主线程调：先清掉上一首的歌词，再到后台拿这首的。拿不到就当没歌词。 */
    void loadLyric(String mid) {
        lrcT = null;
        lrcL = null;
        lrcIdx = -1;
        lrcEx.execute(() -> {
            List<long[]> ts = new ArrayList<>();   // {时间, 行号}
            List<String> ls = new ArrayList<>();
            try {
                String raw = Qq.lyric(mid);
                if (raw != null) {
                    for (String line : raw.split("\n")) {
                        String text = line;
                        List<Long> times = new ArrayList<>();
                        Matcher m;
                        while ((m = LRC_TAG.matcher(text)).find()) {
                            String frac = m.group(3) == null ? "0" : (m.group(3) + "00").substring(0, 3);
                            times.add(Long.parseLong(m.group(1)) * 60000 + Long.parseLong(m.group(2)) * 1000 + Long.parseLong(frac));
                            text = text.substring(m.end());
                        }
                        text = text.trim();
                        if (times.isEmpty() || text.isEmpty()) continue;
                        for (long tm : times) ts.add(new long[]{tm, ls.size()});
                        ls.add(text);
                    }
                }
            } catch (Exception e) {
                L.i("lyric fail " + mid + " " + e);
            }
            Collections.sort(ts, (a, b) -> Long.compare(a[0], b[0]));
            long[] t = new long[ts.size()];
            String[] l = new String[ts.size()];
            for (int i = 0; i < t.length; i++) {
                t[i] = ts.get(i)[0];
                l[i] = ls.get((int) ts.get(i)[1]);
            }
            L.i("lyric " + mid + " lines=" + t.length);
            main.post(() -> {
                if (cur == null || !cur.mid.equals(mid) || t.length == 0) return;
                lrcT = t;
                lrcL = l;
                lrcIdx = -1;
            });
        });
    }

    // ---------- 掐头去尾、音量均衡 ----------

    /** 读分析结果。文件大小对不上、fail、start >= end、响度不是有限数，都当没有。 */
    double[] levelOf(String mid, File f) {
        String[] v = getSharedPreferences("analyze", 0).getString(mid, "").split(",");
        if (v.length != 4 || !v[3].equals(String.valueOf(f.length()))) return null;
        try {
            double start = Double.parseDouble(v[0]);
            double end = Double.parseDouble(v[1]);
            double loud = Double.parseDouble(v[2]);
            if (start >= end || Double.isNaN(loud) || Double.isInfinite(loud)) return null;
            return new double[]{start, end, loud};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** prepare 完成后调：从头播时跳过开头静音，设好结束点和音量。 */
    void applyLevel(MediaPlayer mp, boolean resumed) {
        String mid = cur == null ? "" : cur.mid;
        double[] lv = pendLevel;
        if (lv == null) {
            mp.setVolume(1f, 1f);
            L.i("level " + mid + " none");
            return;
        }
        if (!resumed && lv[0] > 0) mp.seekTo((int) lv[0]);
        endMs = (int) lv[1];
        double gainDb = Math.max(MAX_CUT_DB, Math.min(MAX_BOOST_DB, TARGET_DB - lv[2]));
        String how;
        if (gainDb > 0 && Build.VERSION.SDK_INT < 28) {
            // DynamicsProcessing 要 API 28；更老的系统只降不升
            mp.setVolume(1f, 1f);
            how = "no boost (API " + Build.VERSION.SDK_INT + ")";
        } else if (gainDb > 0) {
            mp.setVolume(1f, 1f);
            try {
                DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                        false, 0, false, 0, false, 0, true).build();
                dp = new DynamicsProcessing(0, mp.getAudioSessionId(), cfg);
                dp.setInputGainAllChannelsTo((float) gainDb);
                dp.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(true, true, 0,
                        LIMIT_ATTACK_MS, LIMIT_RELEASE_MS, LIMIT_RATIO, LIMIT_DB, 0f));
                dp.setEnabled(true);
                how = "DynamicsProcessing inGain=" + String.format(java.util.Locale.US, "%.1f", gainDb) + "dB limiter="
                        + LIMIT_DB + "dB/" + LIMIT_ATTACK_MS + "ms/" + LIMIT_RELEASE_MS + "ms";
            } catch (RuntimeException e) {
                // 设备不支持或资源不够时构造会抛，不加增益照常播
                L.i("level " + mid + " dynamics fail " + e);
                how = "no gain";
            }
        } else {
            float vol = (float) Math.pow(10, gainDb / 20);
            mp.setVolume(vol, vol);
            how = "setVolume " + String.format(java.util.Locale.US, "%.3f", vol);
        }
        L.i("level " + mid + " start=" + (resumed ? "skip(resume)" : String.valueOf((int) lv[0]))
                + " end=" + endMs + " loud=" + lv[2] + " gainDb=" + String.format(java.util.Locale.US, "%.1f", gainDb) + " " + how);
    }

    // ---------- 本地缓存 ----------

    /** 下载完成满 360 天的文件和上次没下完的 .part 删掉。App 启动时跑一次。 */
    void dropExpired() {
        File[] fs = audioDir.listFiles();
        if (fs == null) return;
        long now = System.currentTimeMillis();
        for (File f : fs) {
            if ((f.getName().endsWith(".part") || now - f.lastModified() >= KEEP_MS) && f.delete()) L.i("cache expired " + f.getName());
        }
    }

    /** 后台下载队列里的下一首。已有文件、空间不足、拿不到地址都直接跳过。 */
    void prefetch() {
        Track t;
        synchronized (queue) {
            t = queue.size() < 2 ? null : queue.get(1);
        }
        if (t == null) return;
        final String mid = t.mid;
        final String url0 = t.url;
        dlEx.execute(() -> {
            File f = new File(audioDir, mid);
            if (f.exists()) {
                analyzer.analyze(mid);  // 已缓存但可能还没分析，轮到前算好；分析过的会自己跳过
                return;
            }
            if (audioDir.getUsableSpace() < MIN_FREE) {
                L.i("cache skip low space " + mid);
                return;
            }
            File part = new File(audioDir, mid + ".part");
            HttpURLConnection c = null;
            try {
                long t0 = SystemClock.elapsedRealtime();
                String u = url0.isEmpty() ? Qq.url(mid) : url0;
                if (u == null) {
                    // 服务器很快答「没有」才是这首没地址；拖到超时是网络不好，换歌也没用
                    if (SystemClock.elapsedRealtime() - t0 > 4000) throw new Exception("no url (slow)");
                    if (!Qq.online()) throw new Exception("no url (offline)");
                    L.i("cache no url " + mid + " -> replace");
                    replaceNoUrl(mid);
                    return;
                }
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                    byte[] b = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        if (Thread.currentThread().isInterrupted()) throw new Exception("stop");
                        out.write(b, 0, n);
                    }
                }
                if (!part.renameTo(f)) throw new Exception("rename");
                L.i("cache saved " + mid + " " + f.length());
                analyzer.analyze(mid);
            } catch (Exception e) {
                part.delete();
                L.i("cache fail " + mid + " " + e);
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    static final String OFFLINE = "网络不通，联网后按播放重试";
    volatile int seq;  // next/prev/重新加载时加 1，让旧的失败检查和旧的 15 秒定时器作废
    volatile boolean offlineStop;  // 断网停下后为 true：补歌结束的 showQueue 不能把提示清掉

    /** 这首放不了（播放器出错，或流 15 秒还没准备好）：有网就跳过，没网停在这首。 */
    void playFailed() {
        why = "失败跳过";
        // 同 next()：马上标成换歌中（出错后的 player 不能再读进度）
        ready = false;
        loading = true;
        final int s = seq;
        ex.execute(() -> {
            boolean on = Qq.online();
            if (seq != s) return;  // 检查期间用户已经切歌/上一首/重新播放：这个结果作废
            if (on) next(true);
            else stopOffline();
        });
    }

    /** 断网：停在这首（队列不动），状态行提示。联网后按播放就从这首继续。 */
    void stopOffline() {
        L.i("offline: stop at " + (cur == null ? "" : cur.mid));
        playing = false;
        loading = false;
        ready = false;
        offlineStop = true;
        if (cur != null) cur.url = "";  // 联网后按播放重新取地址，不用过期的旧地址
        status = OFFLINE;
        main.post(() -> player.reset());  // 停掉还没放完的旧流
        notifyUpdate();
    }

    /** 预下载发现队里第 2 首没地址：换成同类型的另一首（避开队里和最近 19 首），队列还是 7 首、类型顺序不变。 */
    void replaceNoUrl(String mid) {
        fillEx.execute(() -> {
            Track bad;
            synchronized (queue) {
                if (queue.size() < 2 || !queue.get(1).mid.equals(mid)) return;  // 已经切走了
                bad = queue.get(1);
            }
            Track n = null;
            synchronized (MixService.this) {  // 和 refill 同一把锁：不会同时补歌和换歌
                List<Track> avoid = avoidList();
                try {
                    n = mixer.buildOne(bad.kind, avoid);
                } catch (Exception ignored) {
                }
            }
            if (n == null) {
                L.i("replace fail " + mid);  // 留着它，轮到时放不了会快速跳过
                return;
            }
            synchronized (queue) {
                if (queue.size() < 2 || queue.get(1) != bad) return;  // 补歌期间用户切歌了
                queue.set(1, n);
                showQueue();
            }
            L.i("replace " + mid + " -> " + n.mid + " " + n.kind);
            prefetch();
            save();
        });
    }

    // ---------- 状态存取 ----------

    /** 读上次存的状态（不联网，主线程调）。数据坏了就清掉，返回 false。 */
    boolean restore() {
        String raw = sp.getString("state", "");
        if (raw.isEmpty()) return false;

        List<Track> list = new ArrayList<>();
        int pos, dur, pat;
        try {
            JSONObject o = new JSONObject(raw);
            JSONArray a = o.getJSONArray("q");
            for (int i = 0; i < a.length() && i < 7; i++) {
                JSONObject j = a.getJSONObject(i);
                Track t = new Track();
                t.mid = j.getString("mid");
                t.name = j.getString("name");
                t.singer = j.getString("singer");
                t.cover = j.optString("cover");
                t.kind = j.getString("kind");
                t.id = j.optString("id");
                t.albumId = j.optString("albumId");
                if (t.mid.isEmpty()) throw new Exception();
                if (!"fav".equals(t.kind) && !"radar".equals(t.kind)) throw new Exception();
                list.add(t);
            }
            if (list.isEmpty()) throw new Exception();
            pos = Math.max(0, o.optInt("pos"));
            dur = Math.max(0, o.optInt("dur"));
            pat = Math.max(0, o.optInt("pat"));
        } catch (Exception e) {
            dropSaved();
            return false;
        }

        // 不在这里换地址：开机联网很慢，期间 cur 是空的，车机读到的是 Not Provided；
        // 也不能因为暂时拿不到地址就丢掉存档。点播放时 playFirst 会自己换地址。
        synchronized (queue) {
            queue.addAll(list);
            cur = queue.get(0);
            up = new ArrayList<>(queue.subList(1, Math.min(6, queue.size())));
            status = "";
        }
        pos0 = pos;
        dur0 = dur;
        mixer.pos = pat;
        L.i("restore " + digest() + " pos=" + pos);
        lastDigest = digest();
        return true;
    }

    void dropSaved() {
        sp.edit().remove("state").apply();
    }

    String lastDigest = "";  // 上次写进日志的队列摘要，变了才再写一行

    /** sync = true 用 commit（马上落盘，换歌、暂停时用，进程马上被杀也不丢）；false 用 apply。 */
    void writeState(boolean sync) {
        if (queue.isEmpty()) return;
        try {
            JSONArray a = new JSONArray();
            synchronized (queue) {
                for (int i = 0; i < queue.size() && i < 7; i++) {
                    Track t = queue.get(i);
                    JSONObject j = new JSONObject();
                    j.put("mid", t.mid);
                    j.put("name", t.name);
                    j.put("singer", t.singer);
                    j.put("cover", t.cover);
                    j.put("kind", t.kind);
                    j.put("id", t.id);
                    j.put("albumId", t.albumId);
                    a.put(j);
                }
            }
            JSONObject o = new JSONObject();
            o.put("q", a);
            o.put("pos", position());
            o.put("dur", duration());
            o.put("pat", mixer.pos);
            SharedPreferences.Editor e = sp.edit().putString("state", o.toString());
            if (sync) e.commit();
            else e.apply();
            String dg = digest();
            if (!dg.equals(lastDigest)) {
                lastDigest = dg;
                L.i("state saved " + dg);
            }
        } catch (Exception ignored) {
        }
    }

    /** 队列 mid 前 4 位的短摘要，查「恢复后列表对不对」用。 */
    String digest() {
        StringBuilder b = new StringBuilder();
        synchronized (queue) {
            for (int i = 0; i < queue.size() && i < 7; i++) b.append(i == 0 ? "" : ",").append(queue.get(i).mid, 0, 4);
        }
        return b.toString();
    }

    public void save() {
        main.post(() -> writeState(false));
    }

    /** 用户按的下一首（界面、通知栏、车机/蓝牙按键）。 */
    public void next() {
        why = "用户下一首";
        next(false);
    }

    /** failed = 这首放不了：不进历史栈（不然按上一首又落到它），也不改用户的播放/暂停选择。 */
    void next(boolean failed) {
        seq++;
        offlineStop = false;
        if (!failed) playing = true;
        // 马上标成「换歌中」：不然切歌后台还在补歌时来一个「播放」（车机常发），
        // resume() 会对播完的旧歌 start()（旧歌从头再放）或再排一次 playFirst（新歌从头再放）
        ready = false;
        loading = true;
        ex.execute(() -> {
            if (!loaded) loadFavs();  // 开机没网时歌单没加载，按下一首再试
            ready = false;
            pos0 = 0;
            dur0 = 0;
            synchronized (queue) {
                if (!queue.isEmpty()) {
                    Track t = queue.remove(0);
                    if (!failed) stack.add(t);
                }
            }
            // 先放再补歌：补歌要连着调很多次网络，可能很慢，不能让下一首等它
            if (queue.isEmpty()) refill();
            else showQueue();
            main.post(() -> writeState(true));  // 队列刚变就落盘：这时被杀，重启后是新歌，不是刚放完的旧歌
            if (playFirst(0)) {
                fillEx.execute(() -> {
                    refill();
                    save();
                });
            }
            save();
        });
    }

    public void prev() {
        offlineStop = false;
        ex.execute(() -> {
            if (stack.isEmpty()) return;
            playing = true;
            synchronized (queue) {
                if (queue.isEmpty()) return;
                Track old = queue.get(0);
                Track back = stack.remove(stack.size() - 1);
                queue.set(0, back);
                queue.add(1, old);
            }
            seq++;  // 真正换歌了才作废旧的失败检查
            ready = false;
            loading = true;
            why = "上一首";
            pos0 = 0;
            dur0 = 0;
            fillEx.execute(() -> {
                refill();
                save();
            });
            playFirst();
            save();
        });
    }

    // ---------- 播放控制 ----------

    /** 谁在控制我（媒体按键 / 车机 / 系统界面的包名），只在 MediaSession 回调里有效；日志用。 */
    String who() {
        if (Build.VERSION.SDK_INT < 28) return "";
        try {
            return "pkg=" + session.getCurrentControllerInfo().getPackageName();
        } catch (IllegalStateException e) {  // 不在回调里调会抛；日志辅助不能影响暂停/继续
            return "";
        }
    }

    void resume(String by) {
        L.i("resume why=" + by);
        if (!ready) {
            if (cur == null && loaded) return;
            offlineStop = false;
            playing = true;
            notifyUpdate();
            // 正在加载就等它加载完自己开播；没在加载（刚恢复出来）才开始加载
            if (!loading) {
                seq++;  // 作废旧的失败检查（只在要重新加载时加；加载中按播放不能作废，不然流卡住没人管）
                final int at = pos0;
                why = "恢复";
                ex.execute(() -> {
                    // 开机没网时歌单没加载，按播放再试；队列空（断网时被放空）要补；队列里还有歌（恢复出来的）就先放，不等补满
                    if ((loaded || loadFavs()) && queue.isEmpty()) refill();
                    playFirst(at);
                });
            }
            return;
        }
        main.post(() -> {
            player.start();
            playing = true;
            notifyUpdate();
        });
    }

    void pause(String by) {
        L.i("pause why=" + by);
        main.post(() -> {
            playing = false;  // 加载中也记下，加载完不开播
            if (ready) {
                player.pause();
                writeState(true);
            } else if (player.isPlaying()) {
                player.pause();  // 换歌中（补歌、准备新歌）旧歌还在响，也停掉
            }
            notifyUpdate();
        });
    }

    public void toggle(String by) {
        if (playing) pause(by);
        else resume(by);
    }

    public int position() {
        try {
            return ready ? player.getCurrentPosition() : pos0;
        } catch (Exception e) {
            return 0;
        }
    }

    public int duration() {
        try {
            return ready ? player.getDuration() : dur0;
        } catch (Exception e) {
            return 0;
        }
    }

    public void seekTo(int ms) {
        pos0 = ms;
        main.post(() -> {
            if (ready) player.seekTo(ms);
        });
    }

    // ---------- 通知 ----------

    PendingIntent act(String a) {
        return PendingIntent.getService(this, a.hashCode(),
                new Intent(this, MixService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
    }

    Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "上一首", act(ACT_PREV)).build())
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "暂停" : "播放", act(ACT_TOGGLE)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "下一首", act(ACT_NEXT)).build());

        Track t = cur;
        if (t != null) {
            b.setContentTitle(t.name);
            b.setContentText(t.singer);
            b.setLargeIcon(cover);
        } else {
            b.setContentTitle("串串");
            b.setContentText(status);
        }
        return b.build();
    }

    void notifyUpdate() {
        main.post(() -> {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(1, buildNotification());
            updateSession();
            loadCover();
        });
    }

    void updateSession() {
        Track t = cur;
        PlaybackState.Builder sb = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO);
        sb.setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                position(), playing ? 1f : 0f);
        session.setPlaybackState(sb.build());

        if (t != null) {
            // 车机标题行字大：有歌词时标题放当前歌词整行，艺术家放「歌名 - 歌手」；
            // 没歌词（或还没唱到）时标题放「歌名 - 歌手」，艺术家放歌手
            boolean ly = lrcL != null && lrcIdx >= 0;
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, ly ? lrcL[lrcIdx] : t.name + " - " + t.singer)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, ly ? t.name + " - " + t.singer : t.singer);
            int d = duration();
            if (d > 0) mb.putLong(MediaMetadata.METADATA_KEY_DURATION, d);  // 车机进度条要用
            if (cover != null) {
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover);
            } else if (!t.mid.equals(coverMissKey)) {
                coverMissKey = t.mid;  // 同一首只写一次，不然每次歌词换行都写
                L.i("cover missing at update " + t.mid);
            }
            session.setMetadata(mb.build());
        } else {
            // 还没有歌时也要给车机非空的标题，不然显示 Not Provided
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "串串")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, status.isEmpty() ? "加载中..." : status)
                    .build());
        }
    }

    void loadCover() {
        Track t = cur;
        if (t == null) return;
        String key = t.mid;
        if (key.equals(coverKey)) return;
        coverKey = key;
        cover = null;
        if (t.cover.isEmpty()) {
            L.i("cover none " + key);
            return;
        }
        final String u = t.cover;
        final long queued = SystemClock.elapsedRealtime();
        imgEx.execute(() -> {
            long t0 = SystemClock.elapsedRealtime();
            long wait = t0 - queued;  // 在 imgEx 里排了多久（前面有下载卡住时会很大）
            L.i("cover start " + key + " wait=" + wait);
            try (InputStream in = (InputStream) new URL(u).openStream()) {
                Bitmap bm = BitmapFactory.decodeStream(in);
                if (bm == null) {
                    L.i("cover fail " + key + " decode ms=" + (SystemClock.elapsedRealtime() - t0));
                    return;
                }
                L.i("cover ok " + key + " ms=" + (SystemClock.elapsedRealtime() - t0));
                // 检查 key 和写 cover 都在主线程做，中间切歌也不会写进旧图
                main.post(() -> {
                    if (!key.equals(coverKey)) return;
                    cover = bm;
                    updateSession();
                    ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                            .notify(1, buildNotification());
                });
            } catch (Exception e) {
                L.i("cover fail " + key + " " + e.getClass().getSimpleName() + " ms=" + (SystemClock.elapsedRealtime() - t0));
            }
        });
    }

    // ---------- 生命周期 ----------

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACT_TOGGLE.equals(a)) toggle("notif");
        else if (ACT_NEXT.equals(a)) next();
        else if (ACT_PREV.equals(a)) prev();
        notifyUpdate();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 播满 30 秒或播完时调：写一条 QQ 音乐「最近播放」。同一首 5 分钟内只报 1 次，失败不重试。 */
    void report(Track t) {
        if (t == null) return;
        if (reportedThis) {
            L.i("report skip " + t.mid + " already");
            return;
        }
        reportedThis = true;
        if (loginBad) {
            L.i("report skip " + t.mid + " login bad");
            return;
        }
        if (t.id.isEmpty() || t.albumId.isEmpty() || t.id.equals("0") || t.albumId.equals("0")) {
            L.i("report skip " + t.mid + " no id");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Long last = reportedAt.get(t.mid);
        if (last != null && now - last < REPORT_GAP_MS) {
            L.i("report dup " + t.mid + " " + (now - last) / 1000 + "s ago");
            return;
        }
        reportedAt.put(t.mid, now);
        repEx.execute(() -> {
            try {
                Qq.report(t.id, t.albumId);
                report1000 = 0;
                L.i("report ok " + t.mid + " id=" + t.id + " album=" + t.albumId);
            } catch (Exception e) {
                L.i("report fail " + t.mid + " " + e.getMessage());
                if (String.valueOf(e.getMessage()).startsWith("QQ code 1000")) {
                    if (++report1000 >= LOGIN_BAD_AFTER) {
                        loginBad = true;
                        L.i("report off: code 1000 x" + report1000 + ", login expired");
                    }
                } else {
                    report1000 = 0;
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        L.i("service destroy");
        writeState(true);
        main.removeCallbacksAndMessages(null);
        inst = null;
        try { player.release(); } catch (Exception ignored) { }
        session.release();
        ex.shutdownNow();
        imgEx.shutdownNow();
        lrcEx.shutdownNow();
        repEx.shutdownNow();
        dlEx.shutdownNow();
        fillEx.shutdownNow();
        analyzer.stop();
        if (dp != null) dp.release();
        unregisterReceiver(noisy);
        super.onDestroy();
    }
}
