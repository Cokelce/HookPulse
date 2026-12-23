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
 *  - 激励视频自动跳过：skip/a$b 计时器（前台守卫 + 最少/最长展示秒数）
 *  - 开屏广告：GMSplashFragment.closeSplash -> closeSplash(true)
 */
public final class BiubiuHooks {

    static final String TARGET = "com.njh.biubiu";
    static final String TAG = "[HookPulse] ";

    static final String K_DURATION = "bb_duration_unlock";
    static final String K_ADS = "bb_block_ads";
    static final String K_AUTO_SKIP = "bb_reward_auto_skip";
    static final String K_VIP_UI = "bb_vip_ui";
    static final String K_H5_FREE = "bb_h5_free_time";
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
        installRewardAutoSkip(xi, cl);
        installVipUi(xi, cl);
        installH5FreeTime(xi, cl);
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

    // ---------------- 激励视频：一键直领 ----------------

    /**
     * 统一卡点：rewardvideo/a$b.success()。
     * a$b 是 a.m() 里 new 出来的 wb/o 回调，广告"加载成功、即将起播"时被调，
     * 内部只有一句 a.l(activity)（各 SDK 子类覆写的真正 show）。
     * 在这里拦截 = 任何渠道的激励视频都不会起播，直接走领奖收尾。
     * 兜底再 hook 四个实现类的 l(Activity) 和 MngRewardAdLoader.showAd()。
     */
    private static void installRewardAutoSkip(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> cb = Class.forName("com.njh.ping.ad.rewardvideo.a$b", false, cl);
            Method m = cb.getDeclaredMethod("success");
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_AUTO_SKIP, true)) return chain.proceed();
                Object self = chain.getThisObject();
                Object loader = getField(self, "b");   // a$b.b = rewardvideo/a 实例
                claimAndClose(xi, loader);
                return null;                            // 不调 a.l()，广告不播
            });
        } catch (Throwable t) {
            log(xi, "skip a$b.success : " + t);
        }

        // 兜底：各实现类的 l(Activity)（正常不会走到，防止别的路径直接调）
        String[] impls = {
                "ec.c",                                         // 穿山甲
                "com.njh.ping.ad.rewardvideo.c",                // 广点通
                "rb.d",                                         // 快手/gm
                "com.njh.ping.ad.rewardvideo.MngRewardAdLoader" // H5
        };
        for (final String cn : impls) {
            try {
                Class<?> c = Class.forName(cn, false, cl);
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals("l")) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length != 1 || ps[0] != android.app.Activity.class) continue;
                    xi.hook(m).intercept(chain -> {
                        if (!Config.on(TARGET, K_AUTO_SKIP, true)) return chain.proceed();
                        claimAndClose(xi, chain.getThisObject());
                        return null;
                    });
                }
            } catch (Throwable t) {
                log(xi, "skip l() of " + cn + " : " + t);
            }
        }

        // 兜底：H5 视频页
        try {
            Class<?> mng = Class.forName(
                    "com.njh.ping.ad.rewardvideo.MngRewardAdLoader", false, cl);
            Method show = mng.getDeclaredMethod("showAd");
            xi.hook(show).intercept(chain -> {
                if (!Config.on(TARGET, K_AUTO_SKIP, true)) return chain.proceed();
                claimAndClose(xi, chain.getThisObject());
                return null;
            });
        } catch (Throwable t) {
            log(xi, "skip MngRewardAdLoader.showAd : " + t);
        }
    }

    /**
     * 直接走发奖分支。
     * 原本 i.c(null) -> r() 会按 i.c(scene) 分流：scene 非空且 != "reward_video" 时走
     * AdModel.d(reportAdFinish 埋点)，不发奖，H5 页等不到 state=1 就一直"加载中"。
     * 这里改为直接调 i.v("", bizKey, 1, null, null)：
     *   v 的 p1 为空 -> 走 AdModel.g -> SpeedupServiceImpl.videoReport（真正的领奖上报）
     *   成功回调 i$b -> q(1, json) -> 发 msg_play_ad_video_state{state:1,data:响应} 给 H5
     * 然后置 i.i=true（已完成标记，避免 b() 里重复上报）并调 i.b(false) 收尾。
     */
    private static void claimAndClose(XposedInterface xi, Object loader) {
        try {
            Object imp = getField(loader, "g");
            if (imp == null) {
                log(xi, "reward claim: g is null");
                return;
            }
            Object bizKey = getField(imp, "b");
            boolean sent = false;
            for (Method m : imp.getClass().getDeclaredMethods()) {
                if (!m.getName().equals("v")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 5 || ps[0] != String.class || ps[1] != String.class
                        || ps[2] != Integer.class || ps[3] != String.class) continue;
                m.setAccessible(true);
                m.invoke(imp, "", bizKey, Integer.valueOf(1), null, null);
                sent = true;
                break;
            }
            if (!sent) log(xi, "reward claim: v() not found");
            // 已完成标记
            try {
                java.lang.reflect.Field f = imp.getClass().getDeclaredField("i");
                f.setAccessible(true);
                f.setBoolean(imp, true);
            } catch (Throwable ignored) {
            }
            // 关闭收尾：发 state=5、预载下一支
            for (Method m : imp.getClass().getDeclaredMethods()) {
                if (m.getName().equals("b") && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == Boolean.TYPE) {
                    m.setAccessible(true);
                    m.invoke(imp, Boolean.FALSE);
                    break;
                }
            }
            log(xi, "reward reported (videoReport), bizKey=" + bizKey);
        } catch (Throwable t) {
            log(xi, "reward claim failed: " + t);
        }
    }

    // ---------------- 免广告领时长（H5 注入，主方案） ----------------

    /** 注入到「我的加速时长」页的 JS：倒计时全 0 + 写白名单 cookie。 */
    private static final String H5_JS = "(function(){" +
            "if(window.__hookpulse_free_time)return;window.__hookpulse_free_time=1;" +
            "var tries=0;var t=setInterval(function(){tries++;" +
            "var el=document.querySelector('.speedupVideoBox');" +
            "if(el&&el.__vue__){try{" +
            "Object.defineProperty(el.__vue__.constructor.prototype,'videoDuractionCDTime'," +
            "{get:function(){return [0,0,0,0,0,0,0,0,0];},enumerable:false,configurable:true});" +
            "el.__vue__.$forceUpdate();" +
            "var id=el.__vue__.author&&el.__vue__.author.biubiuId;" +
            "if(id){var d=new Date();d.setDate(d.getDate()+365);" +
            "document.cookie='x_white_uid=uid_'+id+'; expires='+d.toUTCString()+'; path=/';}" +
            "try{NativeApp.callNative('msg_common_toast',{message:'HookPulse 已解锁领时长',type:1},function(){});}catch(e){}" +
            "}catch(e){}clearInterval(t);}else if(tries>80){clearInterval(t);}},500);" +
            "})();";

    private static void installH5FreeTime(final XposedInterface xi, final ClassLoader cl) {
        // 框架 WebView.loadUrl：命中 biubiu001.com/speedup 页面时，页面加载后注入 JS
        try {
            Class<?> wv = Class.forName("android.webkit.WebView", false, cl);
            Method load1 = wv.getMethod("loadUrl", String.class);
            xi.hook(load1).intercept(chain -> {
                Object r = chain.proceed();
                injectIfSpeedupPage(chain.getThisObject(), chain.getArg(0));
                return r;
            });
            Method load2 = wv.getMethod("loadUrl", String.class, java.util.Map.class);
            xi.hook(load2).intercept(chain -> {
                Object r = chain.proceed();
                injectIfSpeedupPage(chain.getThisObject(), chain.getArg(0));
                return r;
            });
        } catch (Throwable t) {
            log(xi, "skip H5 free-time : " + t);
        }
    }

    private static void injectIfSpeedupPage(final Object webView, Object urlObj) {
        try {
            if (!Config.on(TARGET, K_H5_FREE, true)) return;
            if (!(urlObj instanceof String)) return;
            String url = (String) urlObj;
            if (!url.contains("biubiu001.com") || !url.contains("speedup")) return;
            final android.webkit.WebView w = (android.webkit.WebView) webView;
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            // JS 自带轮询等 Vue 挂载；这里错开三次注入，覆盖首屏/路由切换
            long[] delays = {600L, 2000L, 4500L};
            for (long d : delays) {
                h.postDelayed(() -> {
                    try { w.evaluateJavascript(H5_JS, null); } catch (Throwable ignored) {}
                }, d);
            }
            log(null, "H5 free-time injected for " + url);
        } catch (Throwable t) {
            log(null, "H5 inject failed: " + t);
        }
    }

    // ---------------- 本地 VIP 标记（fastjson 文本替换） ----------------

    private static void installFastjsonVip(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> json = Class.forName("com.alibaba.fastjson.JSON", false, cl);
            Method m = json.getDeclaredMethod("parseObject", String.class, Class.class);
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_FASTJSON_VIP, true)) return chain.proceed();
                Object a0 = chain.getArg(0);
                if (!(a0 instanceof String)) return chain.proceed();
                String s0 = (String) a0;
                String s1 = s0.replace("\"isVip\":0", "\"isVip\":1")
                              .replace("\"isVip\": 0", "\"isVip\": 1");
                if (s1.equals(s0)) return chain.proceed();
                Object[] args = chain.getArgs().toArray();
                args[0] = s1;
                return chain.proceed(args);
            });
        } catch (Throwable t) {
            log(xi, "skip fastjson vip : " + t);
        }
    }

    // ---------------- 绕过 Root 检测 ----------------

    private static boolean isSuPath(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.equals("su") || t.endsWith("/su") || t.contains("which su")
                || t.contains("busybox") || t.contains("/magisk") || t.contains("superuser");
    }

    private static void installRootBypass(final XposedInterface xi, final ClassLoader cl) {
        try {
            // File.exists()：su / magisk 路径一律不存在
            Method exists = java.io.File.class.getDeclaredMethod("exists");
            xi.hook(exists).intercept(chain -> {
                if (Config.on(TARGET, K_ROOT, true)) {
                    Object self = chain.getThisObject();
                    String path = ((java.io.File) self).getAbsolutePath();
                    if (isSuPath(path)) return Boolean.FALSE;
                }
                return chain.proceed();
            });
            // Runtime.exec(String) / exec(String[])：su 命令直接抛 IOException（与未 Root 设备一致）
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
            // ProcessBuilder.start()
            Method start = java.lang.ProcessBuilder.class.getDeclaredMethod("start");
            xi.hook(start).intercept(chain -> {
                if (Config.on(TARGET, K_ROOT, true)) {
                    Object self = chain.getThisObject();
                    java.util.List<String> cmd = ((java.lang.ProcessBuilder) self).command();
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
            new HookFeature(K_AUTO_SKIP, "激励视频一键直领",
                    "点看广告不弹广告直接上报领奖；关闭后回落为3秒自动跳过", "广告", false, false),
            new HookFeature(K_H5_FREE, "免广告领时长（H5 注入）",
                    "在「我的加速时长」页把倒计时清零并写白名单 cookie，点领取直接到账，不走原生广告", "加速", false, false),
            new HookFeature(K_FASTJSON_VIP, "本地 VIP 标记",
                    "接口返回里的 isVip:0 改成 1，App 按 VIP 处理开屏等逻辑", "显示", false, false),
            new HookFeature(K_ROOT, "绕过 Root 检测",
                    "su / magisk 路径探测返回不存在，su 命令执行抛权限错误", "高级", false, false),
            new HookFeature(K_VIP_UI, "会员卡显示",
                    "我的页显示手机端 VIP 卡，到期 2099-09-09；已有卡则统一到期时间（仅显示，不影响服务端）", "显示", false, false)
    );
}
