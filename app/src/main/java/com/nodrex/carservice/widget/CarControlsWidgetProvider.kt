package com.nodrex.carservice.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.widget.RemoteViews
import com.nodrex.carservice.R
import com.nodrex.carservice.data.ObdSettings
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.services.CarAutomationService
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class CarControlsWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE_AUTO_APPS = "com.nodrex.carservice.widget.ACTION_TOGGLE_AUTO_APPS"
        const val ACTION_TOGGLE_OBD = "com.nodrex.carservice.widget.ACTION_TOGGLE_OBD"

        suspend fun updateAllWidgets(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, CarControlsWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
            if (appWidgetIds.isEmpty()) return

            val settings = ObdSettingsRepository(context.applicationContext).settingsFlow.first()
            for (appWidgetId in appWidgetIds) {
                val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
                val views = buildRemoteViews(context, settings, options)
                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }

        private fun buildRemoteViews(
            context: Context,
            settings: ObdSettings,
            options: Bundle?
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_car_controls)

            // Responsive scaling for tablets / resized widgets
            val minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160) ?: 160
            val minHeightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 70) ?: 70

            val scale = when {
                minWidthDp >= 320 || minHeightDp >= 140 -> 1.45f
                minWidthDp >= 240 || minHeightDp >= 100 -> 1.25f
                else -> 1.0f
            }

            val titleSp = 12f * scale
            val statusSp = 11f * scale

            views.setTextViewTextSize(R.id.widget_title_auto_apps, TypedValue.COMPLEX_UNIT_SP, titleSp)
            views.setTextViewTextSize(R.id.widget_status_auto_apps, TypedValue.COMPLEX_UNIT_SP, statusSp)
            views.setTextViewTextSize(R.id.widget_title_obd, TypedValue.COMPLEX_UNIT_SP, titleSp)
            views.setTextViewTextSize(R.id.widget_status_obd, TypedValue.COMPLEX_UNIT_SP, statusSp)

            // Tile 1: Music & Maps Auto-Open
            views.setInt(
                R.id.widget_tile_auto_apps,
                "setBackgroundResource",
                if (settings.isAutoOpenAppsEnabled) R.drawable.bg_widget_tile_active else R.drawable.bg_widget_tile_inactive
            )
            views.setTextViewText(
                R.id.widget_status_auto_apps,
                if (settings.isAutoOpenAppsEnabled) "ON" else "OFF"
            )
            views.setOnClickPendingIntent(
                R.id.widget_tile_auto_apps,
                createActionPendingIntent(context, ACTION_TOGGLE_AUTO_APPS, 101)
            )

            // Tile 2: OBD-II Auto Connect & Scan
            views.setInt(
                R.id.widget_tile_obd,
                "setBackgroundResource",
                if (settings.isObdEnabled) R.drawable.bg_widget_tile_active else R.drawable.bg_widget_tile_inactive
            )
            views.setTextViewText(
                R.id.widget_status_obd,
                if (settings.isObdEnabled) "ON • ${settings.effectiveIntervalDisplay}" else "OFF"
            )
            views.setOnClickPendingIntent(
                R.id.widget_tile_obd,
                createActionPendingIntent(context, ACTION_TOGGLE_OBD, 102)
            )

            return views
        }

        private fun createActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, CarControlsWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                updateAllWidgets(context.applicationContext)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settings = ObdSettingsRepository(context.applicationContext).settingsFlow.first()
                val views = buildRemoteViews(context.applicationContext, settings, newOptions)
                appWidgetManager.updateAppWidget(appWidgetId, views)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action != ACTION_TOGGLE_AUTO_APPS && action != ACTION_TOGGLE_OBD) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        AppLogger.init(appContext)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val repository = ObdSettingsRepository(appContext)
                val current = repository.settingsFlow.first()

                when (action) {
                    ACTION_TOGGLE_AUTO_APPS -> {
                        val next = !current.isAutoOpenAppsEnabled
                        AppLogger.log("Widget [Music & Maps]: Toggled to $next")
                        repository.setAutoOpenAppsEnabled(next)
                    }
                    ACTION_TOGGLE_OBD -> {
                        val next = !current.isObdEnabled
                        AppLogger.log("Widget [OBD-II Scan]: Toggled to $next")
                        repository.setObdEnabled(next)
                    }
                }

                val updated = repository.settingsFlow.first()
                if (!updated.isAnyFeatureEnabled && CarAutomationService.isRunning) {
                    AppLogger.log("Widget: Both Music/Maps and OBD are OFF -> stopping CarAutomationService")
                    appContext.stopService(Intent(appContext, CarAutomationService::class.java))
                }
            } catch (e: Throwable) {
                AppLogger.log("Widget: Error handling action '$action' -> ${e::class.simpleName}: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
