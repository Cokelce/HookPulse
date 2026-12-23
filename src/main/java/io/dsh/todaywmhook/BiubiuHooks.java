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
                injectIfSpeedupPage(chain.getArg(0), chain.getArg(1));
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
    // HookVip 拦 ATRewardVideoAd.controlShow 不播广告；这里拦更上游的 a$b.success()（所有渠道共用，
    // 广告加载完即将起播），等效且覆盖穿山甲/广点通/快手/H5 全部渠道；另保留 controlShow 拦截兜底。
    // 看完上报：i.v(scene, bizKey, 1, null, null) -> AdModel.g -> videoReport -> i$b -> q(1, json)
    //   -> 给 H5 发 msg_play_ad_video_state{state:1}，页面才会结束"加载中"并刷新时长。
    //   bizKey 必须取广告对象 wb/i.j()（真实流程如此），取不到再退回 i.b。
    private static void installNativeClaim(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> cb = Class.forName("com.njh.ping.ad.rewardvideo.a$b", false, cl);
            Method m = cb.getDeclaredMethod("success");
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_NATIVE_CLAIM, true)) return chain.proceed();
                toast("[HP] 广告已加载，拦截起播→上报领奖");
                claimAndClose(xi, getField(chain.getThisObject(), "b"));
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
                        try { toast("[HP] 上报响应: " + String.valueOf(chain.getArg(0)).substring(0, Math.min(160, String.valueOf(chain.getArg(0)).length()))); } catch (Throwable ignored) {}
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
        try {
            Class<?> at = Class.forName("com.anythink.rewardvideo.api.ATRewardVideoAd", false, cl);
            Class<?> cfg = Class.forName("com.anythink.core.api.ATShowConfig", false, cl);
            Method m = at.getDeclaredMethod("controlShow", android.app.Activity.class, cfg);
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_NATIVE_CLAIM, true)) return chain.proceed();
                return null;   // 不播
            });
        } catch (Throwable t) {
            log(xi, "skip controlShow : " + t);
        }
    }

    private static void claimAndClose(XposedInterface xi, Object loader) {
        try {
            Object imp = (loader == null) ? null : getField(loader, "g");
            if (imp == null) { log(xi, "claim: g is null"); return; }
            // bizKey：广告对象 wb/i.j()，退回 i.b
            Object bizKey = null;
            try {
                Object adInfo = getField(loader, "f");            // wb/a.f : Lwb/i;
                if (adInfo != null) {
                    Method j = adInfo.getClass().getMethod("j");
                    Object v = j.invoke(adInfo);
                    if (v instanceof String && !((String) v).isEmpty()) bizKey = v;
                }
            } catch (Throwable ignored) {}
            if (bizKey == null) bizKey = getField(imp, "b");
            // scene：只有空或 "reward_video" 才走 videoReport 分支
            Object scene = getField(imp, "c");
            if (!(scene instanceof String) || (!((String) scene).isEmpty() && !"reward_video".equals(scene))) {
                scene = "";
            }
            boolean sent = false;
            for (Method m : imp.getClass().getDeclaredMethods()) {
                if (!m.getName().equals("v")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 5 || ps[0] != String.class || ps[1] != String.class
                        || ps[2] != Integer.class || ps[3] != String.class) continue;
                m.setAccessible(true);
                m.invoke(imp, scene, bizKey, Integer.valueOf(1), null, null);
                sent = true;
                break;
            }
            if (!sent) log(xi, "claim: v() not found");
            try {
                java.lang.reflect.Field f = imp.getClass().getDeclaredField("i");
                f.setAccessible(true); f.setBoolean(imp, true);
            } catch (Throwable ignored) {}
            for (Method m : imp.getClass().getDeclaredMethods()) {
                if (m.getName().equals("b") && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == Boolean.TYPE) {
                    m.setAccessible(true); m.invoke(imp, Boolean.FALSE); break;
                }
            }
            log(xi, "claim sent: bizKey=" + bizKey + " scene=" + scene);
            toast("[HP] 已上报 bizKey=" + bizKey);
        } catch (Throwable t) {
            log(xi, "claim failed: " + t);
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
