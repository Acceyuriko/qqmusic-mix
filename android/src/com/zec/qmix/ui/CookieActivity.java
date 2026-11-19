package com.zec.qmix.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;
import android.widget.Toast;

import com.zec.qmix.L;
import com.zec.qmix.R;
import com.zec.qmix.net.Qq;
import com.zec.qmix.player.MixService;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内嵌 QQ 音乐网页登录（QQ 互联）。登录完成后从 CookieManager 读 cookie，
 * 验证通过才存进 SharedPreferences，然后重启 MixService。WebView 里的 cookie 读完就清。
 */
public class CookieActivity extends Activity {

    // QQ 音乐网页版的 QQ 登录（电脑版页面）：授权后跳 wx_redirect.html，它用 code 换 qm_keyst 等 cookie，再跳回 y.qq.com
    // 手机版页面只有「一键登录」（要拉起 QQ App，WebView 里用不了），所以用电脑版
    static final String LOGIN = "https://graph.qq.com/oauth2.0/authorize?response_type=code&client_id=100497308"
            + "&redirect_uri=https%3A%2F%2Fy.qq.com%2Fportal%2Fwx_redirect.html%3Flogin_type%3D1%26surl%3Dhttps%253A%252F%252Fy.qq.com%252F"
            + "&state=state&display=pc";

    WebView web;
    TextView msg;
    final AtomicBoolean checking = new AtomicBoolean();  // 正在验证登录：两个拦截回调和页面登录只会有一个进来
    volatile boolean grabFailed;  // 自己登录失败过一次：以后不再拦 code，让页面自己登录（旧的、验证过的路）

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        L.init(this);  // 系统可能单独恢复这个页面，这时 MainActivity / MixService 还没初始化 L
        setContentView(R.layout.activity_cookie);
        web = findViewById(R.id.web);
        msg = findViewById(R.id.msg);

        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setUserAgentString(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36");
        // 电脑版页面在手机上太小，允许双指缩放
        web.getSettings().setUseWideViewPort(true);
        web.getSettings().setLoadWithOverviewMode(true);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                readCookie();
            }

            // 授权完成后会跳到 wx_redirect.html?code=...。我们自己拿 code 去登录，这样才拿得到续期令牌；页面不用再加载。
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return grabCode(r.getUrl());
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return r.isForMainFrame() && grabCode(r.getUrl())
                        ? new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(new byte[0])) : null;
            }
        });
        web.loadUrl(LOGIN);
    }

    /** 是授权跳转（y.qq.com/portal/wx_redirect.html?code=...）就开始登录，返回 true（不让页面加载）。 */
    boolean grabCode(Uri u) {
        if (grabFailed || !"y.qq.com".equals(u.getHost()) || !"/portal/wx_redirect.html".equals(u.getPath())) {
            return false;
        }
        String code = u.getQueryParameter("code");
        if (code == null) return false;
        if (!checking.compareAndSet(false, true)) return true;  // 这个 code 已经有人在处理
        runOnUiThread(() -> msg.setText("验证中..."));
        new Thread(() -> {
            String c = null;
            JSONObject d = null;
            String why = "";  // 失败类别
            int sc = 0;       // 服务器返回的 code（只写数字）
            try {
                d = Qq.qqLogin(code);
                c = Qq.cookieOf(d, "");
                if (c == null) why = "cookie";
            } catch (Exception e) {
                String m = String.valueOf(e.getMessage());
                why = e instanceof IOException ? "net" : "token";
                String[] p = m.split(" ");
                if (p.length > 2 && p[2].matches("-?\\d+")) sc = Integer.parseInt(p[2]);
            }
            boolean ok = c != null && Qq.check(c);
            if (c != null && !ok) why = "check";
            if (ok) {
                SharedPreferences sp = getSharedPreferences("qmix", 0);
                sp.edit().putString("cookie", c).remove("token").commit();  // 旧令牌属于旧会话
                L.i("token saved " + (Qq.saveToken(sp, d) ? "yes" : "no"));
            } else {
                L.i("login fail " + why + " code=" + sc);
                grabFailed = true;  // 这个 code 已经用掉了；退回页面自己登录，登录入口不能被新路径堵死
            }
            finishLogin(ok);
        }).start();
        return true;
    }

    /** 页面加载完就看一眼：有 qqmusic_key 或 qm_keyst 才算登录完成，去验证。 */
    void readCookie() {
        CookieManager cm = CookieManager.getInstance();
        String c = cm.getCookie("https://y.qq.com");
        if (c == null || !(c.contains("qqmusic_key=") || c.contains("qm_keyst="))) return;
        if (!checking.compareAndSet(false, true)) return;
        cm.removeAllCookies(v -> cm.flush());
        L.i("login cookie has=true len=" + c.length());
        msg.setText("验证中...");
        new Thread(() -> {
            boolean ok = Qq.check(c);
            if (ok) {
                // 这条路（页面自己登录）拿不到令牌；旧令牌属于旧会话，一起清掉
                getSharedPreferences("qmix", 0).edit().putString("cookie", c).remove("token").commit();
                L.i("token saved no");
            }
            finishLogin(ok);
        }).start();
    }

    /** 登录验证完：成功就重启服务并关页面，失败回到登录页。后台线程调。 */
    void finishLogin(boolean ok) {
        runOnUiThread(() -> {
            checking.set(false);
            if (!ok) {
                msg.setText("登录无效");
                web.loadUrl(LOGIN);
                return;
            }
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(v -> cm.flush());
            Toast.makeText(this, "登录成功", Toast.LENGTH_LONG).show();
            stopService(new Intent(this, MixService.class));
            startForegroundService(new Intent(this, MixService.class));
            finish();
        });
    }

    @Override
    protected void onDestroy() {
        // 没登录完就退出时，也不留下 QQ 登录态
        CookieManager cm = CookieManager.getInstance();
        cm.removeAllCookies(v -> cm.flush());
        web.destroy();
        super.onDestroy();
    }
}
