package com.example.motonav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Log
import org.json.JSONArray

/**
 * 红绿灯读秒转发（Android 定制版 v1.0）
 *
 * 参照 Navi-Link（github.com/shuhao1022/Navi-Link）对高德标准广播的解析，
 * 把高德 App 发出的红绿灯信息翻译成 MotoNav 圆屏固件原生支持的 #TL / #TLS 指令，
 * 经 BleLink 的 NUS 通道发给圆屏，在表盘页右侧竖排显示三灯倒计时。
 *
 * 数据链路：
 *   高德 App --AUTONAVI_STANDARD_BROADCAST_SEND(KEY_TYPE=60073)--> 本模块
 *   --#TL / #TLS--> BleLink --BLE NUS--> 圆屏 CommandReceiver -> TrafficLightLab -> drawTrafficLightLab()
 *
 * 高德协议（来自 Navi-Link 源码实测）：
 *   导航单灯：trafficLightStatus(1红/4绿/其他黄)、dir(1左/2右/3掉头/4直)、redLightCountDownSeconds(秒)
 *   巡航多灯：lightsData JSON 数组，每项 status(0红/1绿/其他黄)、dir(1左/2直/3右)、countdown(秒)
 *   结束信号：KEY_TYPE=10019, EXTRA_STATE=9(导航结束)/25(巡航结束)
 *
 * 固件协议（TrafficLightLab.h）：
 *   #TL,src,status,ms,dir,wait,show,life    src=1/2, status 1红/4绿/-1黄, dir 1左/4直/2右/0其他
 *   #TLS,src,n,dir,status,ms,wait,show,life...  src=1, n 1..4, 每项6个整数, dir 不可重复
 *   #TL,0   清空
 *   ms = 倒计时毫秒；life = TTL 毫秒(必须 <=3000)，超时后固件自动清除
 */
object TrafficLightForwarder {
    private const val TAG = "MotoNavTL"
    private const val ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND"
    private const val KEY_LIGHT = 60073
    private const val KEY_STATUS = 10019
    private const val LIFE_MS = 2500          // 高德约 1 秒一帧，留 2.5 秒容错；固件上限 3000
    private const val PREF = "motonav"
    private const val K_ENABLE = "tl_forward_enabled"

    private var ctx: Context? = null
    private var receiver: BroadcastReceiver? = null

    @Volatile var enabled = false; private set
    @Volatile var status = "未启动"; private set
    @Volatile var receivedCount = 0; private set
    @Volatile var lastCommand = ""; private set

    /** 供调试页/日志查看的最近一帧摘要 */
    fun debugInfo(): String =
        "红绿灯转发：${if (enabled) "开启" else "关闭"} · 收到 $receivedCount 帧\n最后指令：$lastCommand\n状态：$status"

    fun init(context: Context) {
        if (ctx != null) return
        ctx = context.applicationContext
        enabled = ctx!!.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_ENABLE, true)
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { onBroadcast(i) }
        }
        val f = IntentFilter(ACTION)
        try {
            if (Build.VERSION.SDK_INT >= 33) ctx!!.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
            else ctx!!.registerReceiver(r, f)
            receiver = r
            status = if (enabled) "监听高德红绿灯广播中" else "已关闭（设置里可开启）"
            Log.i(TAG, status)
        } catch (e: Exception) {
            status = "注册广播失败：${e.message}"
            Log.e(TAG, status, e)
        }
    }

    /** 开关（供将来的设置页调用；默认开） */
    fun setEnabled(on: Boolean) {
        enabled = on
        ctx?.getSharedPreferences(PREF, Context.MODE_PRIVATE)?.edit()?.putBoolean(K_ENABLE, on)?.apply()
        status = if (on) "监听高德红绿灯广播中" else "已关闭"
        if (!on) send("#TL,0")
        Log.i(TAG, "setEnabled=$on")
    }

    private fun onBroadcast(i: Intent) {
        if (ACTION != i.action) return
        val ex = i.extras ?: return
        when (getInt(ex, "KEY_TYPE", -1)) {
            KEY_LIGHT -> {
                receivedCount++
                if (!enabled) return
                // 巡航多灯优先（带 lightsData）；否则按导航单灯处理
                val lights = ex.getString("lightsData")
                if (!lights.isNullOrBlank()) handleCruise(lights) else handleSingle(ex)
            }
            KEY_STATUS -> {
                // 导航/巡航结束：主动清屏，固件 TTL 也会兜底清除
                when (getInt(ex, "EXTRA_STATE", -1)) {
                    9, 25 -> if (enabled) send("#TL,0")
                }
            }
        }
    }

    /** 导航单灯：高德 1红/4绿/其他黄，dir 1左/2右/4直/3掉头 */
    private fun handleSingle(ex: Bundle) {
        val st = getInt(ex, "trafficLightStatus", Int.MIN_VALUE)
        if (st == Int.MIN_VALUE) return          // 这一帧没有灯状态
        val dir = getInt(ex, "dir", 4)
        val sec = getInt(ex, "redLightCountDownSeconds", 0)
        val fwStatus = navStatus(st)
        val fwDir = navDir(dir)
        val ms = (sec * 1000).coerceIn(0, 999000)
        send("#TL,1,$fwStatus,$ms,$fwDir,0,0,$LIFE_MS")
        status = "导航单灯 ${colorName(fwStatus)} dir=$fwDir ${sec}s"
    }

    /** 巡航多灯：lightsData JSON 数组，每项 status(0红/1绿)、dir(1左/2直/3右)、countdown */
    private fun handleCruise(lights: String) {
        val arr = try { JSONArray(lights) } catch (e: Exception) {
            Log.w(TAG, "lightsData 解析失败：${e.message}"); return
        }
        // 固件要求 dir 不重复、n 1..4；用 LinkedHashMap 按方向去重
        val rows = LinkedHashMap<Int, String>()
        for (k in 0 until arr.length()) {
            val o = try { arr.getJSONObject(k) } catch (_: Exception) { continue }
            val sec = o.optInt("countdown", 0)
            if (sec <= 0) continue                 // 倒计时为 0 的灯不显示（与 Navi-Link 一致）
            val fwDir = cruiseDir(o.optInt("dir", -1))
            if (fwDir == -1 || rows.containsKey(fwDir)) continue
            val fwStatus = cruiseStatus(o.optInt("status", -1))
            val ms = (sec * 1000).coerceIn(0, 999000)
            rows[fwDir] = "$fwDir,$fwStatus,$ms,0,0,$LIFE_MS"
            if (rows.size >= 4) break
        }
        if (rows.isEmpty()) { send("#TL,0"); status = "巡航：无有效灯，已清除"; return }
        val body = rows.values.joinToString(",")
        send("#TLS,1,${rows.size},$body")
        status = "巡航多灯 ${rows.size} 组"
    }

    private fun send(cmd: String) {
        lastCommand = cmd
        BleLink.sendOnce(cmd)                     // 同类只保留最新一条，不进重连补发
        Log.i(TAG, "-> $cmd")
    }

    private fun getInt(b: Bundle, key: String, def: Int): Int {
        val v = b.get(key) ?: return def
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toFloatOrNull()?.toInt() ?: def
            else -> def
        }
    }

    // 高德导航态 -> 固件：固件 1红 / 4绿 / -1黄
    private fun navStatus(s: Int): Int = when (s) { 1 -> 1; 4 -> 4; else -> -1 }
    // 高德巡航态 -> 固件：高德 0红 / 1绿
    private fun cruiseStatus(s: Int): Int = when (s) { 0 -> 1; 1 -> 4; else -> -1 }
    // 高德导航 dir：1左 2右 4直 3掉头 -> 固件 1左 2右 4直 0其他
    private fun navDir(d: Int): Int = when (d) { 1 -> 1; 2 -> 2; 4 -> 4; else -> 0 }
    // 高德巡航 dir：1左 2直 3右 -> 固件 1左 4直 2右
    private fun cruiseDir(d: Int): Int = when (d) { 1 -> 1; 2 -> 4; 3 -> 2; else -> -1 }

    private fun colorName(s: Int): String = when (s) { 1 -> "红"; 4 -> "绿"; -1 -> "黄"; else -> "?" }
}
