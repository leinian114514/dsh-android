package com.nian.dshshell;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 悬浮球 + 小窗。
 *
 * 为什么要有：手机上玩游戏（单机）时，想让我看屏幕里的东西、改个存档数值、翻译一段外文，
 * 又不想切出游戏。切出去再切回来，很多游戏会掉线或者暂停。
 *
 * 形态（按用户定的「轻量版」）：一个可以拖到屏幕边缘的小球，点一下展开成小窗，
 * 小窗里直接跑 DSH 的网页界面（能聊、能切会话），再点收起。
 *
 * 几个必须踩准的点：
 *  · **必须前台 Service**：Android 8 起后台服务会被系统杀掉，悬浮球就消失了。
 *    Android 14 起还要求声明 foregroundServiceType，否则 startForeground 直接抛。
 *  · **窗口类型必须 TYPE_APPLICATION_OVERLAY**（Android 8+），老的类型已经拿不到权限了。
 *  · **小窗里的 WebView 和主界面的 WebView 是两个实例**，但它们共用同一个 CookieStore，
 *    所以主界面完成过 token 交换之后，这里直接访问 http://127.0.0.1:3080/ 就能进，
 *    不用再拿一次 token。
 *  · **输入法**：overlay 窗口默认不接管 IME，所以给面板加 FLAG_ALT_FOCUSABLE_IM，
 *    否则点输入框弹不出键盘。
 */
public class FloatingService extends Service {

    private static final String TAG = "DSHFLOAT";
    private static final String CHANNEL = "dsh_floating";
    private static final int NOTI_ID = 4101;

    public static boolean alive = false;

    private WindowManager wm;
    private View ball;
    private View panel;
    private WebView web;
    private WindowManager.LayoutParams ballLp;
    private WindowManager.LayoutParams panelLp;
    private float downX, downY;
    private int startX, startY;
    private boolean moved;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        alive = true;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        startForegroundNotice();
        addBall();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "hide".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        alive = false;
        try { if (panel != null) wm.removeView(panel); } catch (Exception ignored) {}
        try { if (web != null) { web.destroy(); web = null; } } catch (Exception ignored) {}
        try { if (ball != null) wm.removeView(ball); } catch (Exception ignored) {}
        super.onDestroy();
    }

    // ── 前台通知（不是给用户看的入口，是保命的） ─────────────

    private void startForegroundNotice() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "悬浮助手", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle("悬浮助手在运行")
                .setContentText("点这里回到 DSH")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentIntent(pi)
                .setOngoing(true);

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTI_ID, b.build(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTI_ID, b.build());
        }
    }

    // ── 悬浮球 ──────────────────────────────

    private void addBall() {
        final int size = (int) (getResources().getDisplayMetrics().density * 52);

        TextView v = new TextView(this);
        v.setText("AI");
        v.setTextColor(Color.WHITE);
        v.setTextSize(15);
        v.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE64A6FD8);              // 半透明蓝
        bg.setStroke((int) (getResources().getDisplayMetrics().density * 2), 0x99FFFFFF);
        v.setBackground(bg);
        v.setAlpha(0.88f);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        ballLp = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        ballLp.gravity = Gravity.TOP | Gravity.START;
        ballLp.x = getResources().getDisplayMetrics().widthPixels - size - dp(12);
        ballLp.y = getResources().getDisplayMetrics().heightPixels / 3;

        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY();
                        startX = ballLp.x; startY = ballLp.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
                        ballLp.x = startX + (int) dx;
                        ballLp.y = startY + (int) dy;
                        try { wm.updateViewLayout(view, ballLp); } catch (Exception ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            // 松手时贴到最近的边，省得挡住游戏按钮
                            int w = getResources().getDisplayMetrics().widthPixels;
                            ballLp.x = (ballLp.x + size / 2 < w / 2) ? dp(6) : w - size - dp(6);
                            try { wm.updateViewLayout(view, ballLp); } catch (Exception ignored) {}
                            togglePanel();
                        }
                        return true;
                }
                return false;
            }
        });

        ball = v;
        try { wm.addView(ball, ballLp); }
        catch (Exception ex) { Log.e(TAG, "addBall failed: " + ex); stopSelf(); }
    }

    // ── 小窗面板 ────────────────────────────

    private void togglePanel() {
        if (panel != null) { hidePanel(); return; }
        showPanel();
    }

    private void showPanel() {
        int sw = getResources().getDisplayMetrics().widthPixels;
        int sh = getResources().getDisplayMetrics().heightPixels;

        FrameLayout root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF151517);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0xFF3A5BB8);
        root.setBackground(bg);
        root.setClipToOutline(true);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        panelLp = new WindowManager.LayoutParams(
                (int) (sw * 0.94f), (int) (sh * 0.66f), type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.TOP | Gravity.START;
        panelLp.x = (int) (sw * 0.03f);
        panelLp.y = (int) (sh * 0.12f);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 🛑 审计 P1-3：和主界面一样收紧。这里原来连 setAllowFileAccess 都没设，
        //    targetSdk 28 下默认就是 true，加上 new WebViewClient() 默认放行一切导航，
        //    等于「小窗里出现 file:// 链接就能显示本机文件」。
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // 🛑 2026-12-13 审计 P1-10：这两项必须和主界面一致，**都关**。
        //    主界面（MainActivity 第 292-299 行）为这里写过一大段坑：
        //    开了之后 WebView 会把页面缩放去适应宽度，而前端用 `position:fixed` +
        //    `getBoundingClientRect()` 算浮层坐标时拿到的是 CSS 像素、实际渲染是缩放后的像素，
        //    两者一错位，点「更多」菜单就跑到屏幕角落。
        //    小窗这里是**第二份** WebSettings，当初漏改了 —— 同一件事配两遍就是这个下场。
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // 🛑 审计 P1-9：小窗这个 WebView **原来完全没注入 polyfill**。
        //    它和主界面是同一份前端，而目标机型里有的 WebView 只有 114
        //    （缺 AbortSignal.any 要 116、Promise.withResolvers 要 119）⇒
        //    前端抛 TypeError，小窗永远停在「选择一个工作区」，100% 失效。
        //    主界面靠 onPageStarted/onPageFinished 注入才活下来的，小窗必须一样。
        web.setWebViewClient(new WebViewClient() {
            private void inject(WebView v, String url) {
                if (MainActivity.isLocalDshUrl(url)) {
                    v.evaluateJavascript(MainActivity.JS_POLYFILL, null);
                }
            }

            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                inject(v, url);
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                // 补一次：onPageStarted 可能赶在 document 建好之前，前端也可能已经崩过一轮
                inject(v, url);
            }

            /**
             * 🛑 2026-12-13 审计 P1-4：这里原来没有这个方法。
             *
             * 不处理并返回 true 的话，Android 会直接把**整个进程**干掉 ——
             * 表现就是「打开就闪退」。主界面那份 WebViewClient 早就踩过这个坑并写了
             * 一大段注释（MainActivity.onRenderProcessGone），但小窗这是**第二份**
             * WebViewClient，漏了。两个 WebView 还共用同一个渲染进程，一个崩另一个也得兜。
             *
             * 返回 true = 「我自己处理了，别杀我进程」。
             */
            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                android.util.Log.w("DSHSHELL", "小窗 WebView 渲染进程挂了（crash="
                        + (detail != null && detail.didCrash()) + "），关掉小窗");
                try {
                    hidePanel();
                } catch (Throwable ignored) {
                    // destroy 一个已经崩掉的 WebView 可能抛，不能再往下炸
                }
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                // 只放行本机地址；其余（外链 / file: / javascript:）一律挡掉，
                // 不给小窗任何导航到别处的机会
                return !MainActivity.isLocalDshUrl(url);
            }
        });
        web.setBackgroundColor(0xFF151517);
        // 小窗和主界面是同一个服务、同一个 CookieStore，token 已经换过了，直接进
        web.loadUrl("http://127.0.0.1:" + DshRuntime.PORT + "/");

        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 右上角关闭（做成一个不显眼的小圆，别挡内容）
        TextView close = new TextView(this);
        close.setText("×");
        close.setTextColor(0xFFCCCCCC);
        close.setTextSize(18);
        close.setGravity(Gravity.CENTER);
        GradientDrawable cb = new GradientDrawable();
        cb.setShape(GradientDrawable.OVAL);
        cb.setColor(0x88000000);
        close.setBackground(cb);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(30), dp(30));
        clp.gravity = Gravity.TOP | Gravity.END;
        clp.topMargin = dp(6);
        clp.rightMargin = dp(6);
        close.setOnClickListener(v -> hidePanel());
        root.addView(close, clp);

        panel = root;
        try { wm.addView(panel, panelLp); }
        catch (Exception ex) {
            Log.e(TAG, "addPanel failed: " + ex);
            panel = null;
            if (web != null) { web.destroy(); web = null; }
        }
    }

    private void hidePanel() {
        if (panel == null) return;
        try { wm.removeView(panel); } catch (Exception ignored) {}
        panel = null;
        if (web != null) {
            try { web.loadUrl("about:blank"); web.destroy(); } catch (Exception ignored) {}
            web = null;
        }
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v);
    }
}
