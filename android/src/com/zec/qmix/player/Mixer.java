package com.zec.qmix.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import com.zec.qmix.L;
import com.zec.qmix.model.Track;
import com.zec.qmix.net.Qq;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class Mixer {

    static final String[] PATTERN = {"fav", "radar", "fav", "fav", "radar"};

    final Context ctx;
    final SharedPreferences sp;
    final List<Track> favs = new ArrayList<>();
    final Set<String> favMids = new HashSet<>();
    final Set<String> favNames = new HashSet<>();
    final List<String> history = new ArrayList<>();
    int radarPage = 2;
    final List<Track> radarBuf = new ArrayList<>();
    int pos = 0;
    static final long FAV_REFRESH_MS = 24L * 3600 * 1000;  // 收藏每天重拉一次
    static final long FAV_RETRY_MS = 10L * 60 * 1000;      // 重拉失败后至少隔这么久再试
    long okAt;        // 上次成功拉收藏的时间（elapsedRealtime），0 = 还没成功过
    long tryAt;       // 上次重拉失败的时间，0 = 没失败过
    volatile boolean netFail;  // 上次选歌遇到网络错误：下次补歌前先看有没有网

    Mixer(Context c) {
        ctx = c;
        sp = c.getSharedPreferences("qmix", 0);
    }

    static String norm(String s) {
        if (s == null) return "";
        return s.replaceAll("[（(【\\[].*?[）)】\\]]", "")
                .replaceAll("[\\s\\-_·,.!?，。！？、'\"“”‘’:：]", "")
                .toLowerCase();
    }

    /** 和 avoid 里任何一首 mid 相同，或规范化歌名相同，就算重复。 */
    static boolean dup(Track t, List<Track> avoid) {
        String n = norm(t.name);
        for (Track x : avoid) {
            if (x.mid.equals(t.mid) || norm(x.name).equals(n)) return true;
        }
        return false;
    }

    synchronized void load() throws Exception {
        Qq.init(ctx);
        JSONArray h = new JSONArray(sp.getString("history", "[]"));
        history.clear();
        for (int i = 0; i < h.length(); i++) history.add(h.getString(i));

        int num = 500;
        int begin = 0;
        List<Track> nf = new ArrayList<>();  // 先拉到临时列表，中途失败不动旧列表
        while (true) {
            JSONObject p = new JSONObject();
            p.put("disstid", 0);
            p.put("dirid", 201);
            p.put("tag", true);
            p.put("song_begin", begin);
            p.put("song_num", num);
            p.put("userinfo", true);
            p.put("orderlist", true);
            JSONObject d = Qq.call("music.srfDissInfo.DissInfo", "CgiGetDiss", p);
            JSONArray list = d.optJSONArray("songlist");
            int len = list == null ? 0 : list.length();
            for (int i = 0; i < len; i++) nf.add(Track.from(list.getJSONObject(i)));
            if (len < num || nf.size() >= d.optInt("total_song_num", 0)) break;
            begin += num;
        }

        favs.clear();
        favs.addAll(nf);
        okAt = SystemClock.elapsedRealtime();
        favMids.clear();
        favNames.clear();
        for (Track f : favs) {
            favMids.add(f.mid);
            favNames.add(norm(f.name));
        }
    }

    /**
     * 距上次成功拉收藏满 24 小时就重拉一次（补歌前，在补歌线程里做）。失败保留旧列表，10 分钟后再试。
     * 新收藏不在 history 里，pickFav 给它的权重（history 长度 + 1）本来就最高，不用另外处理。
     */
    synchronized void refreshFavs() {
        long now = SystemClock.elapsedRealtime();
        if (okAt == 0 || now - okAt < FAV_REFRESH_MS) return;
        if (tryAt != 0 && now - tryAt < FAV_RETRY_MS) return;
        tryAt = now;
        int before = favs.size();
        try {
            load();
            tryAt = 0;
            L.i("favs refresh ok " + before + " -> " + favs.size());
        } catch (Exception e) {
            L.i("favs refresh fail " + e.getClass().getSimpleName() + ", keep " + before);
        }
    }

    Track pickFav() {
        int n = history.size();
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < n; i++) idx.put(history.get(i), i);

        double total = 0;
        double[] w = new double[favs.size()];
        for (int i = 0; i < favs.size(); i++) {
            Integer k = idx.get(favs.get(i).mid);
            w[i] = k == null ? n + 1 : k + 1;
            total += w[i];
        }
        double r = Math.random() * total;
        for (int i = 0; i < favs.size(); i++) {
            r -= w[i];
            if (r <= 0) return favs.get(i);
        }
        return favs.get(favs.size() - 1);
    }

    void fillRadar() throws Exception {
        JSONObject p = new JSONObject();
        p.put("Page", radarPage);
        p.put("Num", 20);
        JSONObject d = Qq.call("music.recommend.TrackRelationServer", "GetRadarSong", p);

        JSONArray arr = d.optJSONArray("VecSongs");
        if (arr == null) arr = d.optJSONArray("vecSong");
        radarBuf.clear();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                JSONObject t = o.optJSONObject("Track");
                radarBuf.add(Track.from(t == null ? o : t));
            }
        }
        radarPage++;
        if (d.optInt("HasMore", 1) == 0) radarPage = 2;
    }

    Track nextRadar() throws Exception {
        for (int i = 0; i < 30; i++) {
            if (radarBuf.isEmpty()) fillRadar();
            if (radarBuf.isEmpty()) return null;
            Track t = radarBuf.remove(0);
            if (favMids.contains(t.mid)) continue;
            if (favNames.contains(norm(t.name))) continue;
            return t;
        }
        return null;
    }

    void addHistory(String mid) {
        history.remove(mid);
        history.add(0, mid);
        sp.edit().putString("history", new JSONArray(history).toString()).apply();
    }

    /** avoid = 队列里已有的和最近播过的歌；抽到重复的就换一首同类型的。 */
    synchronized Track buildOne(List<Track> avoid) throws Exception {
        int k = pos;
        try {
            return buildOne(PATTERN[(pos++) % PATTERN.length], avoid);
        } catch (IOException e) {
            pos = k;  // 网络不通没补出歌：不白用顺序位置
            throw e;
        }
    }

    /** 指定类型：换掉没地址的歌时用，不动 pos，类型顺序不变。 */
    synchronized Track buildOne(String kind, List<Track> avoid) throws Exception {
        for (int i = 0; i < 6; i++) {
            Track t;
            try {
                t = "fav".equals(kind) ? pickFav() : nextRadar();
            } catch (IOException e) {
                netFail = true;  // 网络不通：别再试了，补歌到此为止
                throw e;
            } catch (Exception e) {
                continue;
            }
            if (t == null) continue;
            if (dup(t, avoid)) {
                L.i("refill skip dup " + kind + " " + t.mid + " " + t.name);
                continue;
            }

            String u;
            long t0 = SystemClock.elapsedRealtime();
            try {
                u = Qq.url(t.mid);
            } catch (Exception e) {
                continue;
            }
            if (u == null) {
                // 拖到超时才失败是网络不好：别再一首首试了（每首都要等 8 秒以上）
                if (SystemClock.elapsedRealtime() - t0 > 4000) {
                    netFail = true;
                    throw new IOException("url slow");
                }
                // 有网、还是没地址：当作这首歌的问题。收藏歌也记进 history，权重变最小，不会一直抽到它
                if ("fav".equals(kind) && Qq.online()) {
                    addHistory(t.mid);
                    L.i("history add nourl " + t.mid);
                }
                continue;
            }

            if ("fav".equals(kind)) addHistory(t.mid);
            t.url = u;
            t.kind = kind;
            L.i("refill add " + kind + " " + t.mid + " " + t.name);
            return t;
        }
        return null;
    }
}
