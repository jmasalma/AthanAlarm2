package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AlarmMode
import com.example.model.CalculationMethod
import com.example.model.City
import com.example.model.HighLatitudeRule
import com.example.model.JuristicMethod
import com.example.model.PrayerType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "athan_settings")

enum class RamadanMode {
    OFF,
    AUTO,
    FASTING_DAYS
}

data class AppSettings(
    val city: City = City.DEFAULT,
    val calculationMethod: CalculationMethod = CalculationMethod.ISNA,
    val juristicMethod: JuristicMethod = JuristicMethod.STANDARD,
    val highLatitudeRule: HighLatitudeRule = HighLatitudeRule.MIDDLE_OF_NIGHT,
    val is24HourFormat: Boolean = false,
    val alarmModes: Map<PrayerType, AlarmMode> = mapOf(
        PrayerType.FAJR to AlarmMode.ATHAN,
        PrayerType.SUNRISE to AlarmMode.MUTED,
        PrayerType.DHUHR to AlarmMode.ATHAN,
        PrayerType.ASR to AlarmMode.ATHAN,
        PrayerType.MAGHRIB to AlarmMode.ATHAN,
        PrayerType.ISHA to AlarmMode.ATHAN
    ),
    val offsets: Map<PrayerType, Int> = mapOf(
        PrayerType.FAJR to 0,
        PrayerType.SUNRISE to 0,
        PrayerType.DHUHR to 0,
        PrayerType.ASR to 0,
        PrayerType.MAGHRIB to 0,
        PrayerType.ISHA to 0
    ),
    val athanSound: String = "chime", // "chime" (default ding/ping), "adhan", "system_notification", "system_alarm", or ringtone URI
    val prePrayerReminderEnabled: Boolean = false,
    val prePrayerReminderMinutes: Int = 20,
    val prePrayerReminderSound: String = "chime", // "chime", "system_notification", "system_alarm", "silent", or ringtone/MP3 URI
    val hijriDayOffset: Int = 0,
    val ramadanMode: RamadanMode = RamadanMode.OFF,
    val castEnabled: Boolean = false,
    val castDeviceId: String? = null,
    val castDeviceName: String? = null,
    val castAlertSound: String = "athan",
    val autoLocationEnabled: Boolean = true,
    val hasPromptedLocationPermission: Boolean = false,
    val hasEverAutoLocated: Boolean = false
)

class AppSettingsRepository(private val context: Context) {

    private object PreferencesKeys {
        val CITY_NAME = stringPreferencesKey("city_name")
        val CITY_COUNTRY = stringPreferencesKey("city_country")
        val LATITUDE = doublePreferencesKey("latitude")
        val LONGITUDE = doublePreferencesKey("longitude")
        val TIMEZONE = doublePreferencesKey("timezone")
        val TIMEZONE_ID = stringPreferencesKey("timezone_id")
        val ELEVATION = doublePreferencesKey("elevation")
        val CALC_METHOD = stringPreferencesKey("calc_method")
        val JURISTIC_METHOD = stringPreferencesKey("juristic_method")
        val HIGH_LAT_RULE = stringPreferencesKey("high_lat_rule")
        val IS_24_HOUR = booleanPreferencesKey("is_24_hour")
        val ATHAN_SOUND = stringPreferencesKey("athan_sound")
        val PRE_REMINDER_ENABLED = booleanPreferencesKey("pre_reminder_enabled")
        val PRE_REMINDER_MINUTES = intPreferencesKey("pre_reminder_minutes")
        val PRE_REMINDER_SOUND = stringPreferencesKey("pre_reminder_sound")
        val HIJRI_DAY_OFFSET = intPreferencesKey("hijri_day_offset")
        val RAMADAN_MODE = stringPreferencesKey("ramadan_mode")
        val CAST_ENABLED = booleanPreferencesKey("cast_enabled")
        val CAST_DEVICE_ID = stringPreferencesKey("cast_device_id")
        val CAST_DEVICE_NAME = stringPreferencesKey("cast_device_name")
        val CAST_ALERT_SOUND = stringPreferencesKey("cast_alert_sound")
        val AUTO_LOCATION_ENABLED = booleanPreferencesKey("auto_location_enabled")
        val HAS_PROMPTED_LOCATION_PERMISSION = booleanPreferencesKey("has_prompted_location_permission")
        val HAS_EVER_AUTO_LOCATED = booleanPreferencesKey("has_ever_auto_located")

        fun alarmKey(type: PrayerType) = stringPreferencesKey("alarm_${type.name}")
        fun offsetKey(type: PrayerType) = intPreferencesKey("offset_${type.name}")
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { pref ->
        val cityName = pref[PreferencesKeys.CITY_NAME] ?: City.DEFAULT.name
        val country = pref[PreferencesKeys.CITY_COUNTRY] ?: City.DEFAULT.country
        val lat = pref[PreferencesKeys.LATITUDE] ?: City.DEFAULT.latitude
        val lon = pref[PreferencesKeys.LONGITUDE] ?: City.DEFAULT.longitude
        val rawTz = pref[PreferencesKeys.TIMEZONE] ?: City.DEFAULT.timezone
        val isStoredAlberta = (cityName.equals("Calgary", ignoreCase = true) ||
                cityName.equals("Edmonton", ignoreCase = true) ||
                country.contains("Alberta", ignoreCase = true) ||
                (lat in 48.99..60.01 && lon in -120.01..-109.99))
        val tz = if (isStoredAlberta && rawTz == -7.0) -6.0 else rawTz
        val elev = pref[PreferencesKeys.ELEVATION] ?: City.DEFAULT.elevation

        val calcMethod = CalculationMethod.entries.firstOrNull {
            it.name == pref[PreferencesKeys.CALC_METHOD]
        } ?: CalculationMethod.ISNA

        val juristicMethod = JuristicMethod.entries.firstOrNull {
            it.name == pref[PreferencesKeys.JURISTIC_METHOD]
        } ?: JuristicMethod.STANDARD

        val highLat = HighLatitudeRule.entries.firstOrNull {
            it.name == pref[PreferencesKeys.HIGH_LAT_RULE]
        } ?: HighLatitudeRule.MIDDLE_OF_NIGHT

        val is24 = pref[PreferencesKeys.IS_24_HOUR] ?: false
        val sound = pref[PreferencesKeys.ATHAN_SOUND] ?: "chime"
        val preReminder = pref[PreferencesKeys.PRE_REMINDER_ENABLED] ?: false
        val preMinutes = pref[PreferencesKeys.PRE_REMINDER_MINUTES] ?: 20
        val preSound = pref[PreferencesKeys.PRE_REMINDER_SOUND] ?: "chime"
        val hijriOffset = pref[PreferencesKeys.HIJRI_DAY_OFFSET] ?: 0
        val ramadanModeStr = pref[PreferencesKeys.RAMADAN_MODE]
        val ramadanMode = RamadanMode.entries.firstOrNull { it.name == ramadanModeStr } ?: RamadanMode.OFF

        val alarmModes = PrayerType.entries.associateWith { type ->
            val modeStr = pref[PreferencesKeys.alarmKey(type)]
            if (modeStr != null) {
                AlarmMode.entries.firstOrNull { it.name == modeStr } ?: AlarmMode.ATHAN
            } else {
                if (type == PrayerType.SUNRISE) AlarmMode.MUTED else AlarmMode.ATHAN
            }
        }

        val offsets = PrayerType.entries.associateWith { type ->
            pref[PreferencesKeys.offsetKey(type)] ?: 0
        }

        val tzId = pref[PreferencesKeys.TIMEZONE_ID] ?: (
            City.CITIES.firstOrNull { it.name.equals(cityName, ignoreCase = true) }?.timeZoneId ?: City.DEFAULT.timeZoneId
        )

        val castEnabled = pref[PreferencesKeys.CAST_ENABLED] ?: false
        val castDeviceId = pref[PreferencesKeys.CAST_DEVICE_ID]
        val castDeviceName = pref[PreferencesKeys.CAST_DEVICE_NAME]
        val castAlertSound = pref[PreferencesKeys.CAST_ALERT_SOUND] ?: "athan"
        val autoLocationEnabled = pref[PreferencesKeys.AUTO_LOCATION_ENABLED] ?: true
        val hasPromptedLocationPermission = pref[PreferencesKeys.HAS_PROMPTED_LOCATION_PERMISSION] ?: false
        val hasEverAutoLocated = pref[PreferencesKeys.HAS_EVER_AUTO_LOCATED] ?: false

        AppSettings(
            city = City(cityName, country, lat, lon, tz, elev, tzId),
            calculationMethod = calcMethod,
            juristicMethod = juristicMethod,
            highLatitudeRule = highLat,
            is24HourFormat = is24,
            alarmModes = alarmModes,
            offsets = offsets,
            athanSound = sound,
            prePrayerReminderEnabled = preReminder,
            prePrayerReminderMinutes = preMinutes,
            prePrayerReminderSound = preSound,
            hijriDayOffset = hijriOffset,
            ramadanMode = ramadanMode,
            castEnabled = castEnabled,
            castDeviceId = castDeviceId,
            castDeviceName = castDeviceName,
            castAlertSound = castAlertSound,
            autoLocationEnabled = autoLocationEnabled,
            hasPromptedLocationPermission = hasPromptedLocationPermission,
            hasEverAutoLocated = hasEverAutoLocated
        )
    }

    suspend fun updateCity(city: City, markAutoLocated: Boolean = false) {
        context.dataStore.edit { pref ->
            pref[PreferencesKeys.CITY_NAME] = city.name
            pref[PreferencesKeys.CITY_COUNTRY] = city.country
            pref[PreferencesKeys.LATITUDE] = city.latitude
            pref[PreferencesKeys.LONGITUDE] = city.longitude
            pref[PreferencesKeys.TIMEZONE] = city.timezone
            pref[PreferencesKeys.TIMEZONE_ID] = city.timeZoneId
            pref[PreferencesKeys.ELEVATION] = city.elevation
            if (markAutoLocated) {
                pref[PreferencesKeys.HAS_EVER_AUTO_LOCATED] = true
            }
        }
    }

    suspend fun updateAutoLocationEnabled(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.AUTO_LOCATION_ENABLED] = enabled }
    }

    suspend fun markLocationPermissionPrompted() {
        context.dataStore.edit { it[PreferencesKeys.HAS_PROMPTED_LOCATION_PERMISSION] = true }
    }

    suspend fun markAutoLocated() {
        context.dataStore.edit { it[PreferencesKeys.HAS_EVER_AUTO_LOCATED] = true }
    }

    suspend fun updateCalculationMethod(method: CalculationMethod) {
        context.dataStore.edit { it[PreferencesKeys.CALC_METHOD] = method.name }
    }

    suspend fun updateJuristicMethod(method: JuristicMethod) {
        context.dataStore.edit { it[PreferencesKeys.JURISTIC_METHOD] = method.name }
    }

    suspend fun updateHighLatitudeRule(rule: HighLatitudeRule) {
        context.dataStore.edit { it[PreferencesKeys.HIGH_LAT_RULE] = rule.name }
    }

    suspend fun update24HourFormat(is24: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.IS_24_HOUR] = is24 }
    }

    suspend fun updateAlarmMode(type: PrayerType, mode: AlarmMode) {
        context.dataStore.edit { it[PreferencesKeys.alarmKey(type)] = mode.name }
    }

    suspend fun updateOffset(type: PrayerType, offsetMinutes: Int) {
        context.dataStore.edit { it[PreferencesKeys.offsetKey(type)] = offsetMinutes }
    }

    suspend fun updateAthanSound(sound: String) {
        context.dataStore.edit { it[PreferencesKeys.ATHAN_SOUND] = sound }
    }

    suspend fun updatePreReminder(enabled: Boolean, minutes: Int) {
        context.dataStore.edit {
            it[PreferencesKeys.PRE_REMINDER_ENABLED] = enabled
            it[PreferencesKeys.PRE_REMINDER_MINUTES] = minutes
        }
    }

    suspend fun updatePreReminderSound(sound: String) {
        context.dataStore.edit {
            it[PreferencesKeys.PRE_REMINDER_SOUND] = sound
        }
    }

    suspend fun updateHijriOffset(offset: Int) {
        context.dataStore.edit { it[PreferencesKeys.HIJRI_DAY_OFFSET] = offset }
    }

    suspend fun updateRamadanMode(mode: RamadanMode) {
        context.dataStore.edit { it[PreferencesKeys.RAMADAN_MODE] = mode.name }
    }

    suspend fun updateCastEnabled(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.CAST_ENABLED] = enabled }
    }

    suspend fun updateCastDevice(deviceId: String?, deviceName: String?) {
        context.dataStore.edit {
            if (deviceId != null) {
                it[PreferencesKeys.CAST_DEVICE_ID] = deviceId
            } else {
                it.remove(PreferencesKeys.CAST_DEVICE_ID)
            }
            if (deviceName != null) {
                it[PreferencesKeys.CAST_DEVICE_NAME] = deviceName
            } else {
                it.remove(PreferencesKeys.CAST_DEVICE_NAME)
            }
        }
    }

    suspend fun updateCastAlertSound(sound: String) {
        context.dataStore.edit { it[PreferencesKeys.CAST_ALERT_SOUND] = sound }
    }
}
