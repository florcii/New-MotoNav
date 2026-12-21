package com.motonav.tldemo;

import static com.tencent.navix.api.config.SimulatorConfig.Type.SIMULATE_LOCATIONS_ALONG_ROUTE;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.tencent.navix.api.NavigatorZygote;
import com.tencent.navix.api.config.SimulatorConfig;
import com.tencent.navix.api.layer.NavigatorViewStub;
import com.tencent.navix.api.model.NavError;
import com.tencent.navix.api.model.NavTrafficLightCountdownInfo;
import com.tencent.navix.api.model.NavNonMotorRoute;
import com.tencent.navix.api.model.NavRoutePlan;
import com.tencent.navix.api.model.NavRouteReqParam;
import com.tencent.navix.api.model.NavSearchPoint;
import com.tencent.navix.api.navigator.NavigatorRide;
import com.tencent.navix.api.observer.SimpleNavigatorRideObserver;
import com.tencent.navix.api.plan.RoutePlanRequestCallback;
import com.tencent.navix.api.plan.RoutePlanRequester;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 骑行模拟导航 + 红绿灯读秒回调验证。
 * 目标：确认 NavigatorRideObserver.onTrafficLightCountdownUpdate 能否被触发、字段是否有值。
 */
public class TlSimNavActivity extends AppCompatActivity {

    private static final String TAG = "TLDEMO";
    private NavigatorRide navigatorRide;
    private TextView logView;
    private ScrollView scrollView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private int tlCount = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_sim_nav);

        logView = findViewById(R.id.log_view);
        scrollView = findViewById(R.id.scroll_view);

        log("启动骑行模拟导航（官方 Demo 北京路线）...");
        log("等待红绿灯读秒回调 onTrafficLightCountdownUpdate");
        log("日志标签：adb logcat -s TLDEMO");
        log("----------------------------------------");

        try {
            navigatorRide = NavigatorZygote.with(getApplicationContext()).navigator(NavigatorRide.class);

            NavigatorViewStub stub = findViewById(R.id.view_stub);
            stub.setTravelMode(NavRouteReqParam.TravelMode.TravelModeRiding);
            stub.inflate();

            navigatorRide.bindView(stub.getNavigatorView());
            navigatorRide.registerObserver(observer);

            // 北京路线：官方 Demo 验证过的含信号灯路段，模拟速度 15km/h
            navigatorRide.searchRoute(
                    RoutePlanRequester.Companion.newBuilder(NavRouteReqParam.TravelMode.TravelModeRiding)
                            .start(new NavSearchPoint(40.007056, 116.389895))
                            .end(new NavSearchPoint(39.513005, 116.416642))
                            .build(),
                    new RoutePlanRequestCallback<NavNonMotorRoute>() {
                        @Override
                        public void onResultCallback(NavRoutePlan<NavNonMotorRoute> plan, NavError err) {
                            if (err != null || plan == null || plan.getRouteDatas() == null || plan.getRouteDatas().isEmpty()) {
                                log("算路失败: " + (err == null ? "no route" : err.toString()));
                                return;
                            }
                            List<NavNonMotorRoute> routes = plan.getRouteDatas();
                            log("算路成功，路线数=" + routes.size());
                            String routeId = routes.get(0).getRouteId();
                            try {
                                navigatorRide.simulator().setEnable(true)
                                        .setConfig(SimulatorConfig.builder(SIMULATE_LOCATIONS_ALONG_ROUTE)
                                                .setSimulateSpeed(15).build());
                                navigatorRide.startNavigation(routeId);
                                log("模拟导航已开始，等待读秒回调...");
                            } catch (Throwable t) {
                                log("开始导航异常: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            log("初始化异常: " + t);
            android.util.Log.e(TAG, "init err", t);
        }
    }

    /** 读秒回调：反射 dump info 的全部 getter，确保不漏字段。 */
    private final SimpleNavigatorRideObserver observer = new SimpleNavigatorRideObserver() {
        @Override
        public void onTrafficLightCountdownUpdate(NavTrafficLightCountdownInfo info) {
            tlCount++;
            android.util.Log.i(TAG, "=== TL CALLBACK #" + tlCount + " ===");
            String detail;
            if (info != null) {
                detail = "state=" + info.getState()
                        + " countdown=" + info.getCountdown()
                        + " distance=" + info.getDistance()
                        + " latlng=" + info.getLatLng()
                        + "  | all: " + dumpInfo(info);
            } else {
                detail = "info=null";
            }
            log("[读秒 #" + tlCount + "] " + detail);
        }
    };

    /** 反射打印对象所有无参 getter 的返回值。 */
    private String dumpInfo(Object info) {
        if (info == null) return "info=null";
        StringBuilder sb = new StringBuilder();
        Method[] ms = info.getClass().getDeclaredMethods();
        for (Method m : ms) {
            String n = m.getName();
            if (!n.startsWith("get") && !n.startsWith("is")) continue;
            if (m.getParameterTypes().length != 0) continue;
            try {
                m.setAccessible(true);
                Object v = m.invoke(info);
                sb.append(n.substring(n.startsWith("is") ? 2 : 3))
                  .append("=").append(v).append("  ");
            } catch (Throwable ignored) { }
        }
        if (sb.length() == 0) sb.append("(无getter) toString=").append(info.toString());
        return sb.toString();
    }

    private void log(String s) {
        android.util.Log.i(TAG, s);
        ui.post(() -> {
            logView.append(fmt.format(new Date()) + " " + s + "\n");
            scrollView.post(() -> scrollView.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            if (navigatorRide != null) {
                navigatorRide.unregisterObserver(observer);
                navigatorRide.stopNavigation();
            }
        } catch (Throwable ignored) { }
    }
}
