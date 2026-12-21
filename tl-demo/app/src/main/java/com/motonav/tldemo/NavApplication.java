package com.motonav.tldemo;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import com.tencent.navix.api.NavigatorConfig;
import com.tencent.navix.api.NavigatorZygote;
import com.tencent.tencentmap.mapsdk.maps.TencentMapInitializer;

/**
 * 全局初始化：隐私同意 + 腾讯地图 Key（运行时可改）+ 导航 SDK。
 */
public class NavApplication extends Application {

    public static final String PREF = "tl_demo";
    public static final String KEY_MAP_KEY = "tencent_key";

    public static String getMapKey(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREF, MODE_PRIVATE);
        return p.getString(KEY_MAP_KEY, "");
    }

    public static void saveMapKey(Context c, String key) {
        c.getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(KEY_MAP_KEY, key.trim()).apply();
    }

    @Override
    public void onCreate() {
        super.onCreate();

        // 1. 隐私合规（必须最先）
        try {
            TencentMapInitializer.setAgreePrivacy(getApplicationContext(), true);
            TencentMapInitializer.start(getApplicationContext());
        } catch (Throwable t) {
            android.util.Log.e("TLDEMO", "privacy init err", t);
        }

        // 2. 运行时 Key：若用户已输入，则覆盖 Manifest 占位符
        String key = getMapKey(this);
        if (key != null && !key.isEmpty()) {
            // 反射尝试多种腾讯 Key 动态设置 API，避免编译期依赖具体签名
            String[] clsNames = {"com.tencent.tencentmap.mapsdk.maps.TencentMapInitializer"};
            String[][] methods = {
                    {"setApiKey", "setKey", "setMapKey"}
            };
            boolean applied = false;
            for (String cn : clsNames) {
                for (String mn : methods[0]) {
                    try {
                        Class<?> c = Class.forName(cn);
                        Method m = null;
                        for (Method mm : c.getDeclaredMethods()) {
                            if (mm.getName().equals(mn) && Modifier.isStatic(mm.getModifiers())
                                    && mm.getParameterTypes().length == 1
                                    && mm.getParameterTypes()[0] == String.class) {
                                m = mm; break;
                            }
                        }
                        if (m != null) {
                            m.setAccessible(true);
                            m.invoke(null, key);
                            applied = true;
                            android.util.Log.i("TLDEMO", "map key applied via " + cn + "." + mn);
                            break;
                        }
                    } catch (Throwable ignored) { }
                }
                if (applied) break;
            }
            if (!applied) {
                android.util.Log.w("TLDEMO", "无法动态设置 Key（反射未命中），将使用 Manifest 占位 key；请把 Key 发给开发者编译进包");
            }
        }

        // 3. 导航 SDK 初始化
        try {
            NavigatorZygote.with(getApplicationContext()).init(
                    NavigatorConfig.builder()
                            .setUserAgreedPrivacy(true)
                            .setDeviceId("tldemo_device_001")
                            .build()
            );
            NavigatorZygote.with(getApplicationContext()).start();
            android.util.Log.i("TLDEMO", "navigator sdk started");
        } catch (Throwable t) {
            android.util.Log.e("TLDEMO", "nav sdk init err", t);
        }
    }
}
