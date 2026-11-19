package com.zec.qmix.net;

import android.content.Context;
import android.content.SharedPreferences;

import com.zec.qmix.L;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

public class Qq {

    static volatile String COOKIE, UIN, SKEY;
    public static volatile boolean expired;  // 取地址时见过 result=104003（登录失效）；续期成功后清掉
    static volatile int GTK;
    static final String GUID = "10000";

    /** 先读 SharedPreferences 里用户输入的 cookie，没有再读 assets。都读不到返回 false。 */
    public static boolean init(Context c) {
        String s = c.getSharedPreferences("qmix", 0).getString("cookie", "");
        if (s.isEmpty()) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getAssets().open("cookie.txt"), StandardCharsets.UTF_8))) {
                s = r.readLine();
            } catch (Exception e) {
                return false;
            }
        }
        return use(s);
    }

    /** 换成这串 cookie。缺 uin 或 qm_keyst 就不换，返回 false。 */
    static boolean use(String s) {
        String u = field(s, "uin");
        String k = field(s, "qm_keyst");
        if (u.isEmpty() || k.isEmpty()) return false;
        COOKIE = s;
        UIN = u;
        SKEY = k;
        GTK = hash33(k);
        return true;
    }

    static String field(String s, String key) {
        for (String p : s.split(";")) {
            p = p.trim();
            if (p.startsWith(key + "=")) return p.substring(key.length() + 1);
        }
        return "";
    }

    /**
     * 临时换成新 cookie，拉收藏前 3 首，至少 1 首拿得到 320k 播放地址才算有效。
     * 有效就留着新的；无效换回旧的。要在后台线程调。
     */
    public static synchronized boolean check(String s) {
        String c0 = COOKIE, u0 = UIN, k0 = SKEY;
        int g0 = GTK;
        boolean ok = false;
        if (use(s)) {
            try {
                JSONObject p = new JSONObject();
                p.put("disstid", 0);
                p.put("dirid", 201);
                p.put("tag", true);
                p.put("song_begin", 0);
                p.put("song_num", 3);
                p.put("userinfo", true);
                p.put("orderlist", true);
                JSONArray list = call("music.srfDissInfo.DissInfo", "CgiGetDiss", p).optJSONArray("songlist");
                for (int i = 0; list != null && i < list.length() && !ok; i++) {
                    // 只认 320k：128k/96k 有的歌不登录也拿得到，验不出 cookie 坏没坏
                    String u = url(list.getJSONObject(i).optString("mid"));
                    ok = u != null && u.contains("/M800");
                }
            } catch (Exception ignored) {
            }
        }
        if (ok) {
            expired = false;  // 新登录有效：旧的「登录失效」标记作废
        } else {
            COOKIE = c0;
            UIN = u0;
            SKEY = k0;
            GTK = g0;
        }
        return ok;
    }

    static int hash33(String s) {
        int e = 0;
        for (int i = 0; i < s.length(); i++) e += (e << 5) + s.charAt(i);
        return 2147483647 & e;
    }

    public static JSONObject call(String module, String method, JSONObject param) throws Exception {
        return call(module, method, param, 5000, 20000);
    }

    static JSONObject call(String module, String method, JSONObject param, int connectMs, int readMs) throws Exception {
        return call(module, method, param, connectMs, readMs, null);
    }

    /** extra = 续期用：带 tmeLoginType 的公参，其他请求传 null。 */
    static JSONObject call(String module, String method, JSONObject param, int connectMs, int readMs, JSONObject extra)
            throws Exception {
        JSONObject comm = new JSONObject();
        comm.put("ct", 24);
        comm.put("cv", 4747474);
        comm.put("platform", "yqq.json");
        comm.put("uin", UIN);
        comm.put("g_tk", GTK);
        comm.put("g_tk_new_20200303", GTK);
        comm.put("format", "json");
        comm.put("inCharset", "utf-8");
        comm.put("outCharset", "utf-8");
        comm.put("notice", 0);
        comm.put("need_new_code", 1);
        comm.put("authst", SKEY);
        if (extra != null) comm.put("tmeLoginType", extra.get("tmeLoginType"));
        return post(comm, "req_0", module, method, param, COOKIE, connectMs, readMs);
    }

    /** 发一条 musicu.fcg 请求，返回里 key 对应那条的 data。code 不是 0 就抛异常（信息以 "QQ code N" 开头）。 */
    static JSONObject post(JSONObject comm, String key, String module, String method, JSONObject param, String cookie,
                           int connectMs, int readMs) throws Exception {
        JSONObject req = new JSONObject();
        req.put("module", module);
        req.put("method", method);
        req.put("param", param);

        JSONObject body = new JSONObject();
        body.put("comm", comm);
        body.put(key, req);

        HttpURLConnection c = (HttpURLConnection) new URL("https://u.y.qq.com/cgi-bin/musicu.fcg").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("Referer", "https://y.qq.com/");
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36");

        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        String s = new String(bo.toByteArray(), StandardCharsets.UTF_8);

        JSONObject r = new JSONObject(s).optJSONObject(key);
        if (r == null || r.optInt("code", -1) != 0) {
            throw new Exception("QQ code " + (r == null ? "none" : r.optInt("code")) + " "
                    + s.substring(0, Math.min(200, s.length())));
        }
        return r.getJSONObject("data");
    }

    // ---------- 登录令牌和续期 ----------

    /** 授权 code 换登录结果。请求和 y.qq.com/portal/wx_redirect.html 页面里的一样（QQConnectLogin.LoginServer / QQLogin）。失败抛异常。 */
    public static JSONObject qqLogin(String code) throws Exception {
        JSONObject comm = new JSONObject();
        comm.put("g_tk", 5381);
        comm.put("platform", "yqq");
        comm.put("ct", 24);
        comm.put("cv", 0);
        return post(comm, "req", "QQConnectLogin.LoginServer", "QQLogin", new JSONObject().put("code", code), null, 5000, 20000);
    }

    /** 登录结果 data -> cookie 串（字段和网页登录存下来的一样）。没有 musickey 返回 null。uin 缺就用 uin0。 */
    public static String cookieOf(JSONObject d, String uin0) {
        String k = d.optString("musickey");
        if (k.isEmpty()) return null;
        long id = d.optLong("musicid");
        StringBuilder b = new StringBuilder("uin=").append(id > 0 ? String.valueOf(id) : uin0);
        b.append("; qm_keyst=").append(k).append("; qqmusic_key=").append(k);
        // 创建时间：返回里没有就用现在，不然 24 小时的判断永远读不到
        long made = d.optLong("musickeyCreateTime") > 0 ? d.optLong("musickeyCreateTime") : System.currentTimeMillis() / 1000;
        b.append("; psrf_musickey_createtime=").append(made);
        if (d.optLong("expired_at") > 0) b.append("; psrf_access_token_expiresAt=").append(d.optLong("expired_at"));
        return b.toString();
    }

    /** musickey 创建到现在多少秒（cookie 里的 psrf_musickey_createtime）；cookie 里没有这一项返回 0（当作不老）。 */
    public static long keyAgeSec() {
        String c = COOKIE;
        try {
            long t = Long.parseLong(field(c == null ? "" : c, "psrf_musickey_createtime"));
            return System.currentTimeMillis() / 1000 - t;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static final String[] TOKEN_KEYS = {"refresh_key", "refresh_token", "access_token", "openid"};

    /** 把登录结果里的令牌存进 SharedPreferences（key "token"）；返回有没有存（至少要有 refresh_token）。新值是空的字段保留旧值。 */
    public static boolean saveToken(SharedPreferences sp, JSONObject d) {
        try {
            JSONObject t = new JSONObject(sp.getString("token", "{}"));
            for (String k : TOKEN_KEYS) {
                if (!d.optString(k).isEmpty()) t.put(k, d.getString(k));
            }
            if (d.optLong("musicid") > 0) t.put("musicid", d.getLong("musicid"));
            if (t.optString("refresh_token").isEmpty()) return false;
            sp.edit().putString("token", t.toString()).commit();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 用存下的令牌续期 musickey（music.login.LoginServer / Login，公参 tmeLoginType=2）。要在后台线程调。
     * 成功：新 cookie 和令牌写进 SharedPreferences，换上新 cookie，返回 null。
     * 失败：返回原因类别 "no token" / "net" / "token" / "other"（不含任何凭证）。
     */
    public static synchronized String renew(SharedPreferences sp) {
        try {
            JSONObject t = new JSONObject(sp.getString("token", "{}"));
            if (t.optString("refresh_token").isEmpty() || COOKIE == null) return "no token";
            JSONObject p = new JSONObject();
            p.put("musicid", t.optLong("musicid", Long.parseLong(UIN)));  // 必须是数字，字符串会返回 10006
            p.put("musickey", SKEY);
            for (String k : TOKEN_KEYS) p.put(k, t.optString(k));
            p.put("appid", 100497308);
            p.put("deviceName", "Android");
            p.put("deviceType", "Android");
            p.put("expired_in", 0);
            p.put("forceRefreshToken", 0);
            p.put("onlyNeedAccessToken", 0);
            JSONObject d = call("music.login.LoginServer", "Login", p, 5000, 20000, new JSONObject().put("tmeLoginType", "2"));
            String c = cookieOf(d, UIN);
            if (c == null || !use(c)) return "token";
            sp.edit().putString("cookie", c).commit();
            saveToken(sp, d);
            expired = false;
            return null;
        } catch (IOException e) {
            return "net";
        } catch (Exception e) {
            return String.valueOf(e.getMessage()).startsWith("QQ code 1000") ? "token" : "other";
        }
    }

    /** qq.com:443 任一地址能连上就算有网（TCP 连接，最多试 2 个地址，每个 3 秒超时）。只在歌放不了、要决定跳还是停时调；要在后台线程调。 */
    public static boolean online() {
        long t0 = System.currentTimeMillis();
        boolean ok = false;
        try {
            // 域名解析本身没有超时（不处理）。逐个地址试，最多 2 个：IPv6 不通但 IPv4 通，也算有网。
            InetAddress[] ips = InetAddress.getAllByName("qq.com");
            for (int i = 0; i < ips.length && i < 2 && !ok; i++) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(ips[i], 443), 3000);
                    ok = true;
                } catch (IOException ignored) {
                }
            }
        } catch (UnknownHostException ignored) {
        }
        L.i("net check " + (ok ? "online" : "offline") + " ms=" + (System.currentTimeMillis() - t0));
        return ok;
    }

    // 一首歌拿地址最多花这么久（含各档重试），超了就当没地址；每次请求的超时也不超过剩下的时间。
    // 连接超时是每个 IP 各算一次（v4、v6 都不通时翻倍），所以最坏会超出一点（约 10 秒）。
    static final int URL_BUDGET_MS = 8000;

    public static String url(String mid) throws Exception {
        long t0 = System.currentTimeMillis();
        long end = t0 + URL_BUDGET_MS;
        String u = one(mid, mid, "M800", ".mp3", t0, end);
        if (u != null) return u;

        // 有的歌 mid 和媒体文件名不一样，用 media_mid 再试一次。
        String mm = mediaMid(mid, end);
        if (!mm.isEmpty() && !mm.equals(mid)) {
            u = one(mid, mm, "M800", ".mp3", t0, end);
            if (u != null) return u;
        }

        String f = mm.isEmpty() ? mid : mm;
        u = one(mid, f, "M500", ".mp3", t0, end);
        if (u != null) return u;
        u = one(mid, f, "C400", ".m4a", t0, end);
        if (u == null) L.i("url none " + mid + " ms=" + (System.currentTimeMillis() - t0));
        return u;
    }

    static String mediaMid(String mid, long end) {
        int left = (int) (end - System.currentTimeMillis());
        if (left < 500) return "";
        try {
            JSONObject p = new JSONObject();
            p.put("song_type", 0);
            p.put("song_mid", mid);
            JSONObject d = call("music.pf_song_detail_svr", "get_song_detail_yqq", p, Math.min(3000, left), Math.min(4000, left));
            return d.getJSONObject("track_info").getJSONObject("file").optString("media_mid");
        } catch (Exception e) {
            L.i("url fail " + mid + " media_mid " + brief(e));
            return "";
        }
    }

    /** 换一档 vkey，并实际探测这个地址能不能下。每档失败都写一行日志（不含 cookie）。 */
    static String one(String mid, String fileMid, String prefix, String ext, long t0, long end) {
        int left = (int) (end - System.currentTimeMillis());
        if (left < 500) {
            L.i("url fail " + mid + " " + prefix + " budget used up");
            return null;
        }
        try {
            JSONObject p = new JSONObject();
            p.put("guid", GUID);
            p.put("filename", new JSONArray().put(prefix + fileMid + ext));
            p.put("songmid", new JSONArray().put(mid));
            p.put("songtype", new JSONArray().put(0));
            p.put("uin", UIN);
            p.put("loginflag", 1);
            p.put("platform", "20");
            JSONObject d = call("vkey.GetVkeyServer", "CgiGetVkey", p, Math.min(3000, left), Math.min(4000, left));

            JSONArray mi = d.optJSONArray("midurlinfo");
            if (mi == null || mi.length() == 0) {
                L.i("url fail " + mid + " " + prefix + " no midurlinfo");
                return null;
            }
            JSONObject m0 = mi.getJSONObject(0);
            String purl = m0.optString("purl");
            if (purl.isEmpty()) {
                int res = m0.optInt("result", -1);
                if (res == 104003) expired = true;  // 登录失效：让 MixService 续期
                L.i("url fail " + mid + " " + prefix + " purl empty result=" + res);
                return null;
            }
            String u = d.getJSONArray("sip").getString(0) + purl;
            String bad = probe(u, Math.min(3000, Math.max(500, (int) (end - System.currentTimeMillis()))));
            if (bad != null) {
                L.i("url fail " + mid + " " + prefix + " probe " + bad);
                return null;
            }
            L.i("url " + mid + " " + fileMid + " " + prefix + " ms=" + (System.currentTimeMillis() - t0));
            return u;
        } catch (Exception e) {
            L.i("url fail " + mid + " " + prefix + " " + brief(e));
            return null;
        }
    }

    static String brief(Exception e) {
        String s = e.toString();
        return s.substring(0, Math.min(120, s.length()));
    }

    /** 只要前 1KB，确认 CDN 真的能下，不整首下。能下返回 null，不能下返回原因。 */
    static String probe(String u, int ms) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(ms);
            c.setReadTimeout(ms);
            c.setRequestProperty("Range", "bytes=0-1023");
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return "http " + code;
            try (InputStream in = c.getInputStream()) {
                return in.read(new byte[1024]) > 0 ? null : "empty";
            }
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 写一条「最近播放」。失败抛异常，异常信息是原因。要在后台线程调。 */
    public static void report(String id, String albumId) throws Exception {
        JSONObject x = new JSONObject();
        x.put("id", id);
        x.put("type", 2);
        x.put("lastTime", System.currentTimeMillis() / 1000);
        x.put("listenCnt", 1);
        x.put("auxillaryID", albumId);
        JSONObject p = new JSONObject();
        p.put("data", new JSONArray().put(x));
        JSONObject d = call("music.musicasset.PlayRecentlyWrite", "ReportPlayRecentlyInfo", p);
        JSONArray tl = d.optJSONArray("timeList");
        if (d.optInt("ret", -1) != 0 || tl == null || tl.length() == 0) {
            throw new Exception("ret=" + d.optInt("ret", -1) + " timeList=" + tl);
        }
    }

    /** 拿 LRC 歌词原文。接口返回非 0 或没歌词就是 null。网络出错会抛。 */
    public static String lyric(String mid) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=" + mid + "&format=json&nobase64=1")
                .openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Referer", "https://y.qq.com/");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            }
            JSONObject j = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            String ly = j.optString("lyric");
            return j.optInt("code", -1) == 0 && !ly.isEmpty() ? ly : null;
        } finally {
            c.disconnect();
        }
    }
}
