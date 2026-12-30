package com.example.motonav;

/** Map content policy, independent of Android so every style can be tested.
 *
 *  ui23: 与 iOS 端 Settings.themeOrder 对齐，开放全部 12 种风格（固件 THEME_N=12）。
 *  之前 Android 只放行 0/1/5/11 四种，iOS 早已是 [1,0,5,11,2,3,4,6,7,8,9,10]。
 */
public final class MapStylePolicy {
    public static final int ORIGINAL = 0, VICE_CITY = 1, MINIMAL = 5;
    public static final int DRAGON_RADAR = 11;
    public static final int THEME_N = 12;
    public static final int[] THEME_ORDER = {1, 0, 5, 11, 2, 3, 4, 6, 7, 8, 9, 10};
    private MapStylePolicy() {}
    /** 固件 #t,t 接受 0..11，这里不再只放行 4 种 */
    public static boolean isValid(int theme) { return theme >= 0 && theme < THEME_N; }
    public static int normalize(int theme) { return isValid(theme) ? theme : VICE_CITY; }
    /** 与 iOS AmapCapturePolicy.supportsBuildings 一致：1~3 支持楼块差分底图 */
    public static boolean supportsBuildings(int theme) { return theme >= 1 && theme <= 3; }
    /** 每种独立风格一张缓存目录，避免不同风格串用同一份离线底图 */
    public static String cacheKey(int theme, boolean buildings) {
        if(theme==ORIGINAL)return "amap-original-v1";
        if(theme==MINIMAL)return "amap-roads-only-v1";
        String base = buildings ? "amap-buildings-v1" : "amap-sdk-v3";
        return base + "-t" + theme;
    }
    public static boolean usesBasemap(int theme) { return theme != DRAGON_RADAR; }
    public static boolean usesAmapCapture(int theme) { return usesBasemap(theme); }

    public static String themeName(int theme) {
        switch (theme) {
            case 11: return "龙珠雷达";
            case 0: return "原版";
            case 2: return "GTA5";
            case 3: return "赛博朋克";
            case 4: return "复古纸地图";
            case 5: return "极简黑白";
            case 6: return "蓝图";
            case 7: return "掌机像素";
            case 8: return "雷达";
            case 9: return "寻宝罗盘";
            case 10: return "卫星图";
            default: return "罪恶都市";
        }
    }
    public static String themeDesc(int theme) {
        switch (theme) {
            case 11: return "绿色雷达、路线与目标；不下载底图";
            case 0: return "高德默认底图与标注，按圆屏16色传输";
            case 2: return "深色地面、浅色道路、紫色路线，可叠加建筑";
            case 3: return "深色地面、青色道路、淡黄点状路线，可叠加建筑";
            case 4: return "米黄纸色，白天太阳下最清楚；夜间配色时自动换成霓虹";
            case 5: return "独立黑白道路网和导航路线，不含建筑、绿地、水面和文字";
            case 6: return "深蓝底 + 跟着地图走的网格";
            case 7: return "老掌机的 4 色绿屏，大像素，帧率更高";
            case 8: return "墨绿单色 + 转动的扫描线和距离圈";
            case 9: return "六边形网格、罗盘刻度、目的地菱形脉冲";
            case 10: return "高德卫星照片（数据大，范围小一些；要填高德 key）";
            default: return "浅色街区、深色道路、粉紫路线，可叠加建筑（默认）";
        }
    }
}
