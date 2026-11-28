package com.example.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.data.AppSettingsRepository
import com.example.util.AppLogger
import com.example.util.LocationHelper
import com.example.util.LogCategory
import com.example.widget.NextPrayerWidgetProvider
import com.example.widget.PrayerScheduleWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.TimeZone

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.d(TAG, "BootReceiver received action: $action")

        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        ) {
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val repo = AppSettingsRepository(context)
                    var settings = repo.settingsFlow.first()

                    if ((action == Intent.ACTION_TIMEZONE_CHANGED || action == Intent.ACTION_BOOT_COMPLETED) &&
                        settings.autoLocationEnabled &&
                        LocationHelper.hasLocationPermission(context)
                    ) {
                        val loc = LocationHelper.getLastKnownLocationOnly(context)
                        if (loc != null) {
                            val isAlberta = (loc.latitude in 48.99..60.01 && loc.longitude in -120.01..-109.99)
                            val resolvedTzId = if (isAlberta) "America/Edmonton" else TimeZone.getDefault().id
                            if (LocationHelper.shouldAutoUpdateLocation(
                                    currentCity = settings.city,
                                    newLat = loc.latitude,
                                    newLon = loc.longitude,
                                    newTimeZoneId = resolvedTzId,
                                    hasEverAutoLocated = settings.hasEverAutoLocated
                                )
                            ) {
                                val elevation = if (loc.hasAltitude()) loc.altitude else 0.0
                                val newCity = LocationHelper.resolveCityFromCoordinates(
                                    context,
                                    loc.latitude,
                                    loc.longitude,
                                    elevation
                                )
                                repo.updateCity(newCity, markAutoLocated = true)
                                settings = settings.copy(city = newCity, hasEverAutoLocated = true)
                                AppLogger.i(
                                    LogCategory.SYSTEM,
                                    TAG,
                                    "Auto-location updated on $action to ${newCity.displayName}"
                                )
                            }
                        }
                    }

                    AthanAlarmScheduler.scheduleNextAlarm(context, settings)
                    NextPrayerWidgetProvider.updateAllWidgets(context)
                    PrayerScheduleWidgetProvider.updateAllWidgets(context)
                    Log.d(TAG, "Successfully rescheduled alarms after $action")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to reschedule alarms: ${e.message}", e)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}
