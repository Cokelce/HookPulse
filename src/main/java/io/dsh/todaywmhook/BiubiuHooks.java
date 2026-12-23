package io.dsh.todaywmhook;

import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * biubiu加速器 (com.njh.biubiu) 的 hook 实现（libxposed API 102）。
 *
 * 判定链（来自 5.11.1 逆向）：
 *  - 启动加速：CheckSpeedupResult.canSpeedup / needCheckByLeftTime / leftSpeedUpSec
 *    （消费点 PingDetailPresenter$g.a、SpeedupInterceptor$h.a）
 *  - 引擎轮询：GameSpeedupCheckInfo（magarpc DTO，writeToParcel 后进引擎）
 *  - 会员卡显示：MineUserInfoController.r(UserInfoDTO)，按 memberCards 的
 *    BannerCardDTO.content 分发 mobileMember / pcMember
 *  - 插屏广告开关：ic/a.j()（AdShowRuleResolver.n 场景闸门）
 *  - 免广告领时长 / 去开屏(isVip) / Root 绕过：由 HookVip 模块负责，本模块不再重复实现
 *  - 开屏广告：GMSplashFragment.closeSplash -> closeSplash(true)
 */
public final class BiubiuHooks {

    static final String TARGET = "com.njh.biubiu";
    static final String TAG = "[HookPulse] ";

    static final String K_DURATION = "bb_duration_unlock";
    static final String K_ADS = "bb_block_ads";
    static final String K_VIP_UI = "bb_vip_ui";
    static final String K_H5_FREE = "bb_h5_free_time";
    static final String K_NATIVE_CLAIM = "bb_native_claim";
    static final String K_FASTJSON_VIP = "bb_fastjson_vip";
    static final String K_ROOT = "bb_root_bypass";

    /** 会员卡到期时间戳：2099-09-09 00:00:00 UTC+8。 */
    static final long VIP_EXPIRE_2099 = 4092566400000L;

    private static volatile XposedInterface sXi;

    private BiubiuHooks() {}

    public static void install(final XposedInterface xi, final ClassLoader cl) {
        sXi = xi;
        log(xi, "loaded into " + TARGET + " (pid " + android.os.Process.myPid() + ")");
        installDurationUnlock(xi, cl);
        installAdBlocking(xi, cl);
        installVipUi(xi, cl);
        installH5FreeTime(xi, cl);
        installNativeClaim(xi, cl);
        installFastjsonVip(xi, cl);
        installRootBypass(xi, cl);
    }

    // ---------------- 加速时长解锁 ----------------

    private static void installDurationUnlock(final XposedInterface xi, final ClassLoader cl) {
        // CheckSpeedupResult 两个构造：非会员/时长为 0 的结果一律改写为可加速 + 30 万秒余量
        final String RES = "com.njh.ping.speedup.check.CheckSpeedupResult";
        hookAllConstructors(xi, cl, RES, chain -> {
            Object self = chain.getThisObject();
            if (!Config.on(TARGET, K_DURATION, true)) return chain.proceed();
            try {
                setBool(self, "canSpeedup", true);
                setBool(self, "needCheckByLeftTime", false);
                setLong(self, "leftSpeedUpSec", 300000L);
            } catch (Throwable t) {
                log(xi, "CheckSpeedupResult patch: " + t);
            }
            return chain.proceed();
        });

        // 引擎轮询 DTO（跨进程传递，构造后立即补字段）
        hookAllConstructors(xi, cl,
                "com.njh.ping.awdoor.service.magarpc.dto.GameSpeedupCheckInfo", chain -> {
            Object self = chain.getThisObject();
            if (!Config.on(TARGET, K_DURATION, true)) return chain.proceed();
            try {
                setInt(self, "canSpeedup", 1);
                setInt(self, "needCheckByLeftTime", 0);
                setLong(self, "leftSpeedUpSec", 300000L);
            } catch (Throwable t) {
                log(xi, "GameSpeedupCheckInfo patch: " + t);
            }
            return chain.proceed();
        });

        // 低时长弹窗：无条件隐藏
        hookVoid(xi, cl, "com.njh.ping.speedup.detail.fragment.PingDetailPresenter",
                "checkPingDurationTips", chain -> {
            if (Config.on(TARGET, K_DURATION, true)) {
                try {
                    callHide(chain.getThisObject());
                } catch (Throwable t) {
                    log(xi, "hide tips: " + t);
                }
                return null;
            }
            return chain.proceed();
        });
    }

    private static void callHide(Object presenter) throws Exception {
        Class<?> view = presenter.getClass().getMethod("getDurationInfo").getReturnType() == null
                ? null : null;
        // 直接找 mView 上的 hidePingLeftDurationTips
        Object mView = getField(presenter, "mView");
        if (mView == null) return;
        for (Method m : mView.getClass().getMethods()) {
            if (m.getName().equals("hidePingLeftDurationTips")) {
                m.setAccessible(true);
                m.invoke(mView);
                return;
            }
        }
    }

    // ---------------- 广告屏蔽 ----------------

    private static void installAdBlocking(final XposedInterface xi, final ClassLoader cl) {
        // 插屏/信息流场景开关：ic/a.j() 恒 false（AdShowRuleResolver.n 直接判 scene_switch 拒绝）
        hookAll(xi, cl, "ic.a", "j", K_ADS, Boolean.FALSE);

        // 开屏：initView 直接关门跳主页
        try {
            Class<?> splash = Class.forName(
                    "com.njh.ping.ad.splash.GMSplashFragment", false, cl);
            Method m = splash.getDeclaredMethod("initView");
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_ADS, true)) return chain.proceed();
                try {
                    Method close = splash.getDeclaredMethod("closeSplash", boolean.class);
                    close.setAccessible(true);
                    close.invoke(chain.getThisObject(), Boolean.TRUE);
                } catch (Throwable t) {
                    log(xi, "splash close: " + t);
                }
                return null;
            });
        } catch (Throwable t) {
            log(xi, "skip splash hook : " + t);
        }
    }

    // ================= 以下为 HookVip 4.1.7 对 biubiu 的实现（移植） =================

    // ---------- 1. 免广告领时长：H5 注入 ----------
    // HookVip 挂点：DiabloUCWebViewClient.onPageFinished(UC WebView, String)
    // 命中 m.biubiu001.com/speedup/* 页即注入 JS：倒计时清零 + x_white_uid 白名单 cookie
    // 页面逻辑（speedup/myV3 实际加载 MyV4 bundle）：
    //   点领取 -> refresh() 重新拉配置 -> openBackupAd ? (备用页 + videoReport 领奖) : 原生广告
    //   openBackupAd 由服务端按 x_white_uid cookie 判定；接口在 member.biubiu001.com，
    //   所以 cookie 必须带 domain=.biubiu001.com 才能随请求发出去。
    //   页面在 onBiubiuIdChange 时会把 cookie 重写成 notuid，这里持续重设 3 分钟兜底。
    private static final String H5_JS = "(function(){" +
            "if(window.__hookpulse_free_time)return;window.__hookpulse_free_time=1;" +
            "function setCookie(v){try{var d=new Date();d.setDate(d.getDate()+365);" +
            "document.cookie='x_white_uid=uid_'+v+'; expires='+d.toUTCString()+'; path=/; domain=.biubiu001.com';" +
            "document.cookie='x_white_uid=uid_'+v+'; expires='+d.toUTCString()+'; path=/';}catch(e){}}" +
            "function findVue(){var el=document.querySelector('.speedupVideoBox');if(el&&el.__vue__)return el.__vue__;" +
            "var all=document.querySelectorAll('*');for(var i=0;i<all.length;i++){if(all[i].__vue__&&('videoDuractionCDTime' in all[i].__vue__))return all[i].__vue__;}return null;}" +
            "var uid='';var tries=0;var t=setInterval(function(){tries++;var v=findVue();" +
            "if(v){try{if(!uid&&v.author&&v.author.biubiuId)uid=String(v.author.biubiuId);}catch(e){}" +
            "try{Object.defineProperty(v.constructor.prototype,'videoDuractionCDTime'," +
            "{get:function(){return [0,0,0,0,0,0,0,0,0];},enumerable:false,configurable:true});v.$forceUpdate();}catch(e){}}" +
            "if(!uid&&v&&v.biubiuId)uid=String(v.biubiuId);" +
            "if(uid){setCookie(uid);clearInterval(t);" +
            "try{NativeApp.callNative('msg_common_toast',{message:'HookPulse 已解锁领时长',type:1},function(){});}catch(e){}" +
            "var n=0;var k=setInterval(function(){n++;setCookie(uid);if(n>600)clearInterval(k);},300);" +
            "return;}" +
            "if(tries>120)clearInterval(t);},500);" +
            "document.addEventListener('click',function(){if(uid)setCookie(uid);},true);" +
            "})();";

    private static void installH5FreeTime(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> client = Class.forName("com.r2.diablo.base.webview.DiabloUCWebViewClient", false, cl);
            Class<?> ucWv = Class.forName("com.uc.webview.export.WebView", false, cl);
            Method m = client.getDeclaredMethod("onPageFinished", ucWv, String.class);
            xi.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                Object wv = chain.getArg(0);
                Object url = chain.getArg(1);
                if (wv != null && url instanceof String && ((String) url).contains("biubiu001.com/speedup")) {
                    sSpeedupWebView = new java.lang.ref.WeakReference<>(wv);
                }
                injectIfSpeedupPage(wv, url);
                return r;
            });
        } catch (Throwable t) {
            log(xi, "skip DiabloUCWebViewClient.onPageFinished : " + t);
        }
        // 兜底：直接走 loadUrl 的路径
        hookLoadUrl(xi, cl, "com.uc.webview.export.WebView");
    }

    private static void hookLoadUrl(XposedInterface xi, ClassLoader cl, String cls) {
        try {
            Class<?> wv = Class.forName(cls, false, cl);
            for (Method m : new Method[]{
                    wv.getMethod("loadUrl", String.class),
                    wv.getMethod("loadUrl", String.class, java.util.Map.class)}) {
                xi.hook(m).intercept(chain -> {
                    Object r = chain.proceed();
                    injectIfSpeedupPage(chain.getThisObject(), chain.getArg(0));
                    return r;
                });
            }
        } catch (Throwable t) {
            log(xi, "skip loadUrl hook " + cls + " : " + t);
        }
    }

    private static void injectIfSpeedupPage(final Object webView, Object urlObj) {
        try {
            if (!Config.on(TARGET, K_H5_FREE, true)) return;
            if (webView == null || !(urlObj instanceof String)) return;
            String url = (String) urlObj;
            if (!url.contains("biubiu001.com") || !url.contains("speedup")) return;
            final Method eval = webView.getClass().getMethod("evaluateJavascript",
                    String.class, android.webkit.ValueCallback.class);
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            for (long d : new long[]{300L, 1500L, 3500L, 6000L}) {
                h.postDelayed(() -> {
                    try { eval.invoke(webView, H5_JS, (Object) null); } catch (Throwable ignored) {}
                }, d);
            }
            log(null, "H5 injected: " + url);
        } catch (Throwable t) {
            log(null, "H5 inject failed: " + t);
        }
    }

    // ---------- 2. 免广告领时长：原生半截（对应 HookVip 的 auto_handler_reward_ad_video） ----------
    // 实际链路：a$b.success()（延迟回调，TopOn 广告尚未创建）→ a.l() → rb/d.H() 创建并加载
    //   ATRewardVideoAd → 加载完成 → show → controlShow。
    // 所以：success 时只记下加载器并放行；controlShow 时拦截播放，
    //   用 checkAdStatus().getATTopAdInfo().getShowId() 取真实 showId，
    //   调 i.c(showId)（= App 在 onReward 里做的事）→ videoReport → i$b → 给 H5 发 state=1。
    private static java.lang.ref.WeakReference<Object> sPendingLoader = new java.lang.ref.WeakReference<>(null);
    private static volatile java.lang.ref.WeakReference<Object> sSpeedupWebView = new java.lang.ref.WeakReference<>(null);
    private static volatile long sFakeAt = 0L;

    private static void installNativeClaim(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> cb = Class.forName("com.njh.ping.ad.rewardvideo.a$b", false, cl);
            Method m = cb.getDeclaredMethod("success");
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_NATIVE_CLAIM, true)) return chain.proceed();
                Object loader = getField(chain.getThisObject(), "b");
                if (loader != null && loader.getClass().getName().equals("rb.d")) {
                    sPendingLoader = new java.lang.ref.WeakReference<>(loader);
                    toast("[HP] TopOn 加载器就绪，等待广告对象…");
                    return chain.proceed();          // 放行：让它去创建/加载 TopOn 广告
                }
                toast("[HP] 广告已加载，拦截起播→上报领奖");
                claimAndClose(xi, loader, null);
                return null;
            });
            Method fail = cb.getDeclaredMethod("fail", int.class, String.class);
            xi.hook(fail).intercept(chain -> {
                if (Config.on(TARGET, K_NATIVE_CLAIM, true)) {
                    toast("[HP] 广告加载失败 code=" + chain.getArg(0) + " msg=" + chain.getArg(1));
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(xi, "skip a$b.success : " + t);
        }
        // controlShow：TopOn 广告已加载、即将展示 —— 在这里拦
        try {
            Class<?> at = Class.forName("com.anythink.rewardvideo.api.ATRewardVideoAd", false, cl);
            Class<?> cfg = Class.forName("com.anythink.core.api.ATShowConfig", false, cl);
            Method m = at.getDeclaredMethod("controlShow", android.app.Activity.class, cfg);
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_NATIVE_CLAIM, true)) return chain.proceed();
                Object ad = chain.getThisObject();
                Object info = null;
                try {
                    Object status = ad.getClass().getMethod("checkAdStatus").invoke(ad);
                    if (status != null) info = status.getClass().getMethod("getATTopAdInfo").invoke(status);
                } catch (Throwable t) {
                    toast("[HP] 取 AdInfo 失败: " + t);
                }
                // 对方做法：取广告对象上的 mListener（App 自己注册的 ATRewardVideoListener），
                // 伪造 SDK 回调顺序 PlayStart -> onReward -> PlayEnd -> Closed，
                // App 的 onReward 会用真实 showId 做 videoReport + 曝光上报。
                Object listener = null;
                try { listener = ad.getClass().getField("mListener").get(ad); } catch (Throwable ignored) {}
                if (listener != null && info != null) {
                    try {
                        call(listener, "onRewardedVideoAdPlayStart", info);
                        call(listener, "onReward", info);
                        call(listener, "onRewardedVideoAdPlayEnd", info);
                        toast("[HP] 已为你跳过广告");
                        sFakeAt = System.currentTimeMillis();
                        // 对方做法：伪造回调后再让 H5 走一遍桥接回调
                        final Object wv = sSpeedupWebView.get();
                        if (wv != null) {
                            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                                try {
                                    wv.getClass().getMethod("evaluateJavascript", String.class,
                                            android.webkit.ValueCallback.class).invoke(wv,
                                            "NativeApp.callNative(\"msg_play_ad_video\");", (Object) null);
                                } catch (Throwable ignored) {}
                            }, 500L);
                        }
                        final Object lf = listener; final Object inf = info;
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                                () -> { try { call(lf, "onRewardedVideoAdClosed", inf); } catch (Throwable ignored) {} }, 2500L);
                        return null;   // 不播
                    } catch (Throwable t) {
                        toast("[HP] 伪造回调失败: " + t);
                    }
                }
                toast("[HP] listener/info 缺失，退回直报 (showId=" + (info == null ? null : showIdOf(info)) + ")");
                claimAndClose(xi, sPendingLoader.get(), info == null ? null : showIdOf(info));
                return null;
            });
        } catch (Throwable t) {
            log(xi, "skip controlShow : " + t);
        }
        // 防循环：callJS 触发的二次 msg_play_ad_video 在 15s 内直接吞掉（回占位符，不起新广告）
        try {
            Class<?> jsif = Class.forName("com.r2.diablo.arch.componnent.hybird.windvane.WVUCNativeWebView$WVJSInterface", false, cl);
            Method pm = jsif.getDeclaredMethod("prompt", String.class);
            xi.hook(pm).intercept(chain -> {
                if (Config.on(TARGET, K_NATIVE_CLAIM, true)) {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof String && ((String) a0).contains("msg_play_ad_video")
                            && System.currentTimeMillis() - sFakeAt < 15000L) {
                        toast("[HP] 已拦截二次拉起广告");
                        return "[{}]";
                    }
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(xi, "skip prompt guard : " + t);
        }
        // 对方做法：拦掉 App 的几条提示（今日已完成 / 操作太快 / 视频未准备好）
        try {
            Class<?> toastCls = Class.forName("com.aligame.uikit.widget.toast.NGToast", false, cl);
            java.lang.reflect.Field fld = toastCls.getDeclaredField("l");
            fld.setAccessible(true);
            Method show = toastCls.getDeclaredMethod("v");
            xi.hook(show).intercept(chain -> {
                if (Config.on(TARGET, K_NATIVE_CLAIM, true)) {
                    try {
                        Object txt = fld.get(chain.getThisObject());
                        if (txt instanceof String && (txt.equals("今日视频任务已完成，请明日再来")
                                || txt.equals("操作太快啦，稍等一下下~") || txt.equals("视频还没准备好，请稍后再来~"))) {
                            return null;   // 不显示
                        }
                    } catch (Throwable ignored) {}
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(xi, "skip toast guard : " + t);
        }
        // 诊断：state 通知 / 上报响应 / 上报失败
        try {
            Class<?> imp = Class.forName("com.njh.ping.ad.rewardvideo.i", false, cl);
            Method q = imp.getDeclaredMethod("q", int.class, Object.class);
            xi.hook(q).intercept(chain -> {
                toast("[HP] 通知页面 state=" + chain.getArg(0));
                return chain.proceed();
            });
            Class<?> cb2 = Class.forName("com.njh.ping.ad.rewardvideo.i$b", false, cl);
            for (Method md : cb2.getDeclaredMethods()) {
                if (md.getName().equals("a")) {
                    xi.hook(md).intercept(chain -> {
                        Object r = chain.proceed();
                        try { String t = String.valueOf(chain.getArg(0)); toast("[HP] 上报响应: " + t.substring(0, Math.min(160, t.length()))); } catch (Throwable ignored) {}
                        return r;
                    });
                } else if (md.getName().equals("onError")) {
                    xi.hook(md).intercept(chain -> {
                        toast("[HP] 上报失败 code=" + chain.getArg(0) + " msg=" + chain.getArg(1));
                        return chain.proceed();
                    });
                }
            }
        } catch (Throwable t) {
            log(xi, "skip claim diagnostics : " + t);
        }
    }

    private static void call(Object target, String name, Object arg) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != 1) continue;
            m.setAccessible(true);
            m.invoke(target, arg);
            return;
        }
        throw new NoSuchMethodException(name);
    }

    private static String showIdOf(Object adInfo) {
        try { Object v = adInfo.getClass().getMethod("getShowId").invoke(adInfo); return v instanceof String ? (String) v : null; }
        catch (Throwable t) { return null; }
    }

    /** showId 非空走 App 原生的 i.c(showId)；否则退回 i.v 强制发奖分支。 */
    private static void claimAndClose(XposedInterface xi, Object loader, String showId) {
        try {
            Object imp = (loader == null) ? null : getField(loader, "g");
            if (imp == null) { toast("[HP] 找不到任务对象 i (loader=" + loader + ")"); return; }
            Class<?> ic = imp.getClass();
            StringBuilder found = new StringBuilder();
            for (Method md : ic.getDeclaredMethods()) {
                if (md.getName().equals("c") || md.getName().equals("v") || md.getName().equals("r")) {
                    found.append(md.getName()).append('/').append(md.getParameterTypes().length).append(' ');
                }
            }
            boolean sent = false;
            if (showId != null && !showId.isEmpty()) {
                // App 在 onReward 里就是 i.c(adInfo.getShowId())
                for (Method m : ic.getDeclaredMethods()) {
                    if (!m.getName().equals("c") || m.getParameterTypes().length != 1) continue;
                    m.setAccessible(true); m.invoke(imp, showId); sent = true; break;
                }
                if (!sent) {
                    for (Method m : ic.getDeclaredMethods()) {
                        if (!m.getName().equals("r") || m.getParameterTypes().length != 2) continue;
                        m.setAccessible(true); m.invoke(imp, showId, 0); sent = true; break;
                    }
                }
            }
            if (!sent) {
                // 退回 v()：按名字+参数个数定位，避开参数类型反射加载问题
                Object bizKey = showId;
                if (bizKey == null) {
                    try {
                        Object adInfo = getField(loader, "f");
                        if (adInfo != null) { Object v = adInfo.getClass().getMethod("j").invoke(adInfo); if (v instanceof String && !((String) v).isEmpty()) bizKey = v; }
                    } catch (Throwable ignored) {}
                }
                if (bizKey == null) bizKey = getField(imp, "b");
                Object scene = getField(imp, "c");
                if (!(scene instanceof String) || (!((String) scene).isEmpty() && !"reward_video".equals(scene))) scene = "";
                for (Method m : ic.getDeclaredMethods()) {
                    if (!m.getName().equals("v") || m.getParameterTypes().length != 5) continue;
                    m.setAccessible(true);
                    m.invoke(imp, scene, bizKey, Integer.valueOf(1), null, null); sent = true; break;
                }
            }
            if (!sent) { toast("[HP] 上报方法未找到，i=" + ic.getName() + " 方法: " + found); return; }
            final Object impF = imp;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                try {
                    java.lang.reflect.Field f = impF.getClass().getDeclaredField("i"); f.setAccessible(true); f.setBoolean(impF, true);
                    for (Method m : impF.getClass().getDeclaredMethods()) {
                        if (m.getName().equals("b") && m.getParameterTypes().length == 1 && m.getParameterTypes()[0] == Boolean.TYPE) {
                            m.setAccessible(true); m.invoke(impF, Boolean.FALSE); break;
                        }
                    }
                } catch (Throwable ignored) {}
            }, 2500L);
            toast("[HP] 已上报 showId=" + showId);
        } catch (Throwable t) {
            toast("[HP] 上报异常: " + t);
        }
    }

    // ---------- 3. 去开屏广告：fastjson isVip 文本替换 ----------
    private static void installFastjsonVip(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> json = Class.forName("com.alibaba.fastjson.JSON", false, cl);
            Method m = json.getDeclaredMethod("parseObject", String.class, Class.class);
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_FASTJSON_VIP, true)) return chain.proceed();
                Object a0 = chain.getArg(0);
                if (!(a0 instanceof String)) return chain.proceed();
                String s0 = (String) a0;
                String s1 = s0.replace("\"isVip\":0", "\"isVip\":1").replace("\"isVip\": 0", "\"isVip\": 1");
                if (s1.equals(s0)) return chain.proceed();
                Object[] args = chain.getArgs().toArray();
                args[0] = s1;
                return chain.proceed(args);
            });
        } catch (Throwable t) {
            log(xi, "skip fastjson vip : " + t);
        }
    }

    // ---------- 4. 去除 Root 检测 ----------
    private static boolean isSuPath(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.equals("su") || t.endsWith("/su") || t.contains("which su")
                || t.contains("busybox") || t.contains("/magisk") || t.contains("superuser");
    }

    private static void installRootBypass(final XposedInterface xi, final ClassLoader cl) {
        try {
            Method exists = java.io.File.class.getDeclaredMethod("exists");
            xi.hook(exists).intercept(chain -> {
                if (Config.on(TARGET, K_ROOT, true)
                        && isSuPath(((java.io.File) chain.getThisObject()).getAbsolutePath())) return Boolean.FALSE;
                return chain.proceed();
            });
            for (Method m : new Method[]{
                    java.lang.Runtime.class.getDeclaredMethod("exec", String.class),
                    java.lang.Runtime.class.getDeclaredMethod("exec", String[].class)}) {
                xi.hook(m).intercept(chain -> {
                    if (Config.on(TARGET, K_ROOT, true)) {
                        StringBuilder sb = new StringBuilder();
                        for (Object a : chain.getArgs()) {
                            if (a instanceof String[]) { for (String x : (String[]) a) sb.append(x).append(' '); }
                            else if (a != null) sb.append(a).append(' ');
                        }
                        if (isSuPath(sb.toString())) throw new java.io.IOException("Permission denied");
                    }
                    return chain.proceed();
                });
            }
            Method start = java.lang.ProcessBuilder.class.getDeclaredMethod("start");
            xi.hook(start).intercept(chain -> {
                if (Config.on(TARGET, K_ROOT, true)) {
                    java.util.List<String> cmd = ((java.lang.ProcessBuilder) chain.getThisObject()).command();
                    StringBuilder sb = new StringBuilder();
                    if (cmd != null) for (String x : cmd) sb.append(x).append(' ');
                    if (isSuPath(sb.toString())) throw new java.io.IOException("Permission denied");
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(xi, "skip root bypass : " + t);
        }
    }

    // ---------------- 会员卡 UI ----------------

    private static void installVipUi(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> ctrl = Class.forName(
                    "com.njh.ping.mine.controller.MineUserInfoController", false, cl);
            Class<?> userDto = Class.forName(
                    "com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$UserInfoDTO", false, cl);
            Method r = ctrl.getDeclaredMethod("r", userDto);
            xi.hook(r).intercept(chain -> {
                Object ret = chain.proceed();
                if (!Config.on(TARGET, K_VIP_UI, true)) return ret;
                Object dto = chain.getArgs().isEmpty() ? null : chain.getArg(0);
                if (dto == null) return ret;
                try {
                    // 会员标识（图标）：memberTag.memberType = 2 (TYPE_MEMBER_ALL，最高)
                    try {
                        Object tag = dto.getClass().getField("memberTag").get(dto);
                        if (tag == null) {
                            tag = userDto.getClass()
                                    .getClassLoader()
                                    .loadClass("com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$MemberInfoDTO")
                                    .getConstructor().newInstance();
                            dto.getClass().getField("memberTag").set(dto, tag);
                        }
                        tag.getClass().getField("memberType").setLong(tag, 2L);
                    } catch (Throwable t) {
                        log(xi, "memberTag patch: " + t);
                    }
                    Object cards = dto.getClass().getField("memberCards").get(dto);
                    if (cards instanceof List && !((List<?>) cards).isEmpty()) {
                        // 已有会员卡：把有效时间统一改到 2099
                        for (Object card : (List<?>) cards) {
                            try {
                                card.getClass().getField("validTime").setLong(card, VIP_EXPIRE_2099);
                            } catch (Throwable ignored) {
                            }
                        }
                        return ret;
                    }
                    // 没有会员卡：注入一张假的 mobileMember 卡
                    Object banner = userDto.getClass()
                            .getClassLoader()
                            .loadClass("com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$BannerCardDTO")
                            .getConstructor().newInstance();
                    banner.getClass().getField("content").set(banner, "mobileMember");
                    banner.getClass().getField("validTime").setLong(banner, VIP_EXPIRE_2099);
                    banner.getClass().getField("needLogin").setBoolean(banner, false);
                    java.util.ArrayList<Object> list = new java.util.ArrayList<>(1);
                    list.add(banner);
                    dto.getClass().getField("memberCards").set(dto, list);
                } catch (Throwable t) {
                    log(xi, "vip ui patch: " + t);
                }
                return ret;
            });
        } catch (Throwable t) {
            log(xi, "skip vip ui : " + t);
        }
    }

    // ---------------- 通用 helper（与 XcameraHooks 相同风格） ----------------

    private interface CtorVisitor {
        Object accept(XposedInterface.Chain chain) throws Throwable;
    }

    private static void hookAllConstructors(XposedInterface xi, ClassLoader cl, String cls,
                                            final CtorVisitor visitor) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            for (java.lang.reflect.Constructor<?> ctor : c.getDeclaredConstructors()) {
                try {
                    xi.hook(ctor).intercept(chain -> visitor.accept(chain));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log(xi, "skip ctors " + cls + " : " + t);
        }
    }

    private interface MethodVisitor {
        Object accept(XposedInterface.Chain chain) throws Throwable;
    }

    private static void hookVoid(XposedInterface xi, ClassLoader cl, String cls, String name,
                                 final MethodVisitor visitor) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            boolean found = false;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                found = true;
                xi.hook(m).intercept(chain -> visitor.accept(chain));
            }
            if (!found) throw new NoSuchMethodError(name);
        } catch (Throwable t) {
            log(xi, "skip " + cls + "." + name + " : " + t);
        }
    }

    private static void hookAll(XposedInterface xi, ClassLoader cl, String cls, String name,
                                final String key, final Object value) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            boolean found = false;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                found = true;
                final Object v = value;
                xi.hook(m).intercept(chain -> {
                    if (!Config.on(TARGET, key, true)) return chain.proceed();
                    return v;
                });
            }
            if (!found) throw new NoSuchMethodError(name);
        } catch (Throwable t) {
            log(xi, "skip " + cls + "." + name + " : " + t);
        }
    }

    private static Object getField(Object obj, String name) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void setBool(Object o, String f, boolean v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setBoolean(o, v);
    }

    private static void setInt(Object o, String f, int v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setInt(o, v);
    }

    private static void setLong(Object o, String f, long v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setLong(o, v);
    }

    private static void toast(final String msg) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    android.widget.Toast.makeText(
                            (android.content.Context) currentApp(), msg, android.widget.Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    private static Object currentApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            return at.getMethod("currentApplication").invoke(thread);
        } catch (Throwable t) { return null; }
    }

    private static void log(XposedInterface xi, String msg) {
        try {
            xi.log(android.util.Log.INFO, TAG.trim(), msg);
        } catch (Throwable ignored) {
        }
    }

    /** 设置页展示用。 */
    static final List<HookFeature> FEATURES = Arrays.asList(
            new HookFeature(K_DURATION, "加速时长解锁",
                    "时长校验全部通过（canSpeedup=true、余量 30 万秒），低时长弹窗隐藏，游客可用", "加速", false, false),
            new HookFeature(K_ADS, "屏蔽广告",
                    "开屏直接跳主页、插屏/信息流场景关闭", "广告", false, false),
            new HookFeature(K_H5_FREE, "免广告领时长（H5 注入）",
                    "我的加速时长页倒计时清零并写白名单 cookie（移植 HookVip）", "加速", false, false),
            new HookFeature(K_NATIVE_CLAIM, "免广告领时长（原生拦截）",
                    "页面仍调起广告时不播放，直接按看完上报领奖并通知页面刷新（移植 HookVip auto_handler_reward_ad_video）", "加速", false, false),
            new HookFeature(K_FASTJSON_VIP, "去开屏广告（isVip）",
                    "接口返回 isVip:0 改为 1，App 按 VIP 不加载开屏（移植 HookVip）", "广告", false, false),
            new HookFeature(K_ROOT, "绕过 Root 检测",
                    "su / magisk 探测返回不存在，su 命令抛权限错误（移植 HookVip）", "高级", false, false),
            new HookFeature(K_VIP_UI, "会员卡显示",
                    "我的页显示手机端 VIP 卡，到期 2099-09-09；已有卡则统一到期时间（仅显示，不影响服务端）", "显示", false, false)
    );
}
