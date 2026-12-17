package com.example.batterywidget

import android.app.Activity
import android.app.ActivityManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.widget.Button
import android.widget.RemoteViews
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

data class Snapshot(
    val percent: Int,
    val status: Int,
    val tempC: Double?,
    val voltageMv: Int,
    val currentMa: Long?,
    val ramFree: Long,
    val storageFree: Long
) {
    val isCharging get() = status == BatteryManager.BATTERY_STATUS_CHARGING
    val isFull get() = status == BatteryManager.BATTERY_STATUS_FULL

    val statusText: String
        get() = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Заряжается"
            BatteryManager.BATTERY_STATUS_FULL -> "Заряжено"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Не заряжается"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Разряжается"
            else -> "Нет данных"
        }

    val powerText: String
        get() {
            val ma = currentMa
            if (ma == null) return if (isCharging) "Скорость недоступна" else ""
            val w = if (voltageMv > 0) ma * voltageMv / 1_000_000.0 else null
            val parts = buildList {
                if (w != null) add(String.format(Locale.US, "%.1f W", w))
                add("$ma mA")
            }
            val prefix = when {
                isCharging -> "⚡ "
                isFull -> ""
                else -> "Расход: "
            }
            return prefix + parts.joinToString(" · ")
        }

    val tempText get() = tempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "—"
}

object DeviceStats {
    fun read(ctx: Context): Snapshot {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val rawTemp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val temp = if (rawTemp == Int.MIN_VALUE) null else rawTemp / 10.0
        val voltage = i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val raw = try {
            bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        } catch (e: Exception) {
            Long.MIN_VALUE
        }
        val ma = if (raw == Long.MIN_VALUE || raw == 0L) null
        else abs(raw).let { if (it < 10_000) it else it / 1000 }

        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val storage = try {
            StatFs(Environment.getDataDirectory().path).availableBytes
        } catch (e: Exception) {
            0L
        }
        return Snapshot(percent, status, temp, voltage, ma, mi.availMem, storage)
    }

    fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(Locale.US, "%.1f ГБ", gb)
        else "${bytes / (1024 * 1024)} МБ"
    }
}

object SettingsLauncher {
    fun open(ctx: Context) {
        val candidates = listOf(
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            try {
                ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
            } catch (e: SecurityException) {
            }
        }
    }
}

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsLauncher.open(this)
        finish()
    }
}

class BatteryJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        BatteryWidgetProvider.updateAll(applicationContext)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

class BatteryWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, buildViews(context)) }
        scheduleJob(context)
    }

    override fun onEnabled(context: Context) = scheduleJob(context)

    override fun onDisabled(context: Context) {
        (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancel(JOB_ID)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH,
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_POWER_DISCONNECTED,
            Intent.ACTION_BATTERY_LOW,
            Intent.ACTION_BATTERY_OKAY,
            Intent.ACTION_BATTERY_CHANGED -> updateAll(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.example.batterywidget.ACTION_REFRESH"
        private const val JOB_ID = 4201

        fun updateAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BatteryWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildViews(context)
            ids.forEach { mgr.updateAppWidget(it, views) }
        }

        fun scheduleJob(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, BatteryJobService::class.java))
                .setPeriodic(15 * 60 * 1000L)
                .build()
            js.schedule(info)
        }

        private fun buildViews(context: Context): RemoteViews {
            val s = DeviceStats.read(context)
            val v = RemoteViews(context.packageName, R.layout.widget_battery)

            v.setTextViewText(R.id.tv_percent, "${s.percent}%")
            v.setTextViewText(R.id.tv_status, s.statusText)
            v.setTextViewText(R.id.tv_power, s.powerText)
            v.setProgressBar(R.id.pb_level, 100, s.percent, false)
            v.setTextViewText(R.id.tv_temp, "Темп.\n${s.tempText}")
            v.setTextViewText(R.id.tv_ram, "ОЗУ\n${DeviceStats.formatBytes(s.ramFree)}")
            v.setTextViewText(R.id.tv_storage, "Память\n${DeviceStats.formatBytes(s.storageFree)}")

            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

            val refresh = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, BatteryWidgetProvider::class.java).setAction(ACTION_REFRESH),
                flags
            )
            v.setOnClickPendingIntent(R.id.widget_root, refresh)

            val settings = PendingIntent.getActivity(
                context, 1,
                Intent(context, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                flags
            )
            v.setOnClickPendingIntent(R.id.btn_battery, settings)
            return v
        }
    }
}

class MainActivity : Activity() {

    private lateinit var info: TextView

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        info = findViewById(R.id.tv_info)
        findViewById<Button>(R.id.btn_settings).setOnClickListener { SettingsLauncher.open(this) }
        findViewById<Button>(R.id.btn_optimization).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                SettingsLauncher.open(this)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, f)
        render()
        BatteryWidgetProvider.updateAll(this)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(receiver)
    }

    private fun render() {
        val s = DeviceStats.read(this)
        info.text = buildString {
            appendLine("Заряд: ${s.percent}%")
            appendLine("Статус: ${s.statusText}")
            if (s.powerText.isNotEmpty()) appendLine(s.powerText)
            appendLine("Температура: ${s.tempText}")
            appendLine("Свободная ОЗУ: ${DeviceStats.formatBytes(s.ramFree)}")
            append("Свободно в хранилище: ${DeviceStats.formatBytes(s.storageFree)}")
        }
    }
}
