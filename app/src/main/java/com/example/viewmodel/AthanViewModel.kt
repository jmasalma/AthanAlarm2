package com.example.viewmodel

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.alarm.AthanAlarmScheduler
import com.example.alarm.AthanAudioService
import com.example.data.AppSettings
import com.example.data.AppSettingsRepository
import com.example.data.RamadanMode
import com.example.engine.FastingHelper
import com.example.engine.FastingStatus
import com.example.engine.HijriCalendarHelper
import com.example.engine.HijriDate
import com.example.engine.PrayerCalculationEngine
import com.example.engine.QiblaHelper
import com.example.model.AlarmMode
import com.example.model.CalculationMethod
import com.example.model.City
import com.example.model.HighLatitudeRule
import com.example.model.JuristicMethod
import com.example.model.PrayerTimeItem
import com.example.model.PrayerType
import com.example.util.AppLogger
import com.example.util.LocationHelper
import com.example.util.LogCategory
import com.example.widget.NextPrayerWidgetProvider
import com.example.widget.PrayerScheduleWidgetProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class AthanUiState(
    val settings: AppSettings = AppSettings(),
    val isSettingsLoaded: Boolean = false,
    val prayerTimes: List<PrayerTimeItem> = emptyList(),
    val nextPrayer: PrayerTimeItem? = null,
    val countdownFormatted: String = "--:--:--",
    val countdownProgress: Float = 0f,
    val fastingStatus: FastingStatus? = null,
    val hijriDate: HijriDate = HijriCalendarHelper.getTodayHijri(),
    val qiblaAngle: Double = 0.0,
    val distanceToKaabaKm: Double = 0.0,
    val nextAlarmInfo: AthanAlarmScheduler.ScheduledAlarmInfo? = null,
    val isLocating: Boolean = false,
    val isTestingAlarm: Boolean = false,
    val isTestingCast: Boolean = false
)

class AthanViewModel(private val repository: AppSettingsRepository) : ViewModel() {

    companion object {
        private const val TAG = "AthanViewModel"
        private const val AUTO_CHECK_COOLDOWN_MS = 10 * 60 * 1000L
    }

    private val _uiState = MutableStateFlow(AthanUiState())
    val uiState: StateFlow<AthanUiState> = _uiState.asStateFlow()

    private val _locationEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val locationEvents: SharedFlow<String> = _locationEvents.asSharedFlow()

    private var countdownJob: Job? = null
    private var autoLocationJob: Job? = null
    private var lastAutoLocationCheckMillis: Long = 0L
    private var lastAutoLocationTimeZoneId: String = ""
    private var lastCalculatedDay: Int = -1
    private var cachedTodayFajr: Pair<Int, Int>? = null
    private var cachedTodayMaghrib: Pair<Int, Int>? = null
    private var cachedTomorrowFajr: Pair<Int, Int>? = null

    init {
        viewModelScope.launch {
            repository.settingsFlow.collectLatest { settings ->
                recalculatePrayers(settings)
            }
        }
        startCountdownTimer()
    }

    private fun recalculatePrayers(settings: AppSettings) {
        val now = Calendar.getInstance()
        lastCalculatedDay = now.get(Calendar.DAY_OF_YEAR)
        val year = now.get(Calendar.YEAR)
        val month = now.get(Calendar.MONTH) + 1
        val day = now.get(Calendar.DAY_OF_MONTH)
        val currentMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val currentSeconds = currentMinutes * 60 + now.get(Calendar.SECOND)

        val result = PrayerCalculationEngine.calculate(
            date = now,
            city = settings.city,
            method = settings.calculationMethod,
            juristic = settings.juristicMethod,
            highLatRule = settings.highLatitudeRule,
            offsets = settings.offsets
        )

        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 1) }
        val tomorrowResult = PrayerCalculationEngine.calculate(
            date = tomorrow,
            city = settings.city,
            method = settings.calculationMethod,
            juristic = settings.juristicMethod,
            highLatRule = settings.highLatitudeRule,
            offsets = settings.offsets
        )

        val pairs = listOf(
            PrayerType.FAJR to result.fajr,
            PrayerType.SUNRISE to result.sunrise,
            PrayerType.DHUHR to result.dhuhr,
            PrayerType.ASR to result.asr,
            PrayerType.MAGHRIB to result.maghrib,
            PrayerType.ISHA to result.isha
        )

        // Find next prayer today
        var nextType: PrayerType? = null
        for ((type, time) in pairs) {
            val prayerMin = time.first * 60 + time.second
            if (prayerMin > currentMinutes) {
                nextType = type
                break
            }
        }

        // If all prayers passed today, next is tomorrow's Fajr
        val isTomorrowFajr = nextType == null
        if (isTomorrowFajr) {
            nextType = PrayerType.FAJR
        }

        val prayerItems = pairs.map { (type, time) ->
            val totalMin = time.first * 60 + time.second
            PrayerTimeItem(
                type = type,
                hour = time.first,
                minute = time.second,
                alarmMode = settings.alarmModes[type] ?: AlarmMode.ATHAN,
                isNext = (type == nextType && !isTomorrowFajr),
                isPassed = if (isTomorrowFajr) true else totalMin <= currentMinutes
            )
        }.toMutableList()

        // Append Next Fajr (tomorrow's Fajr) to bottom of prayers list
        val nextFajrItem = PrayerTimeItem(
            type = PrayerType.NEXT_FAJR,
            hour = tomorrowResult.fajr.first,
            minute = tomorrowResult.fajr.second,
            alarmMode = settings.alarmModes[PrayerType.FAJR] ?: AlarmMode.ATHAN,
            isNext = isTomorrowFajr,
            isPassed = false
        )
        prayerItems.add(nextFajrItem)

        val nextItem = if (isTomorrowFajr) nextFajrItem else prayerItems.firstOrNull { it.isNext }

        val qibla = QiblaHelper.calculateQiblaDirection(settings.city.latitude, settings.city.longitude)
        val distKm = QiblaHelper.calculateDistanceToKaaba(settings.city.latitude, settings.city.longitude)
        val hijri = HijriCalendarHelper.getTodayHijri(settings.hijriDayOffset)

        cachedTodayFajr = result.fajr
        cachedTodayMaghrib = result.maghrib
        cachedTomorrowFajr = tomorrowResult.fajr

        val fasting = FastingHelper.calculateFastingStatus(
            settings = settings,
            todayFajr = result.fajr,
            todayMaghrib = result.maghrib,
            tomorrowFajr = tomorrowResult.fajr,
            now = now
        )

        _uiState.value = _uiState.value.copy(
            settings = settings,
            isSettingsLoaded = true,
            prayerTimes = prayerItems,
            nextPrayer = nextItem,
            fastingStatus = fasting,
            hijriDate = hijri,
            qiblaAngle = qibla,
            distanceToKaabaKm = distKm
        )
    }

    private fun startCountdownTimer() {
        countdownJob?.cancel()
        countdownJob = viewModelScope.launch {
            while (true) {
                updateCountdown()
                delay(1000L)
            }
        }
    }

    private fun updateCountdown() {
        val state = _uiState.value
        val now = Calendar.getInstance()
        val currentDay = now.get(Calendar.DAY_OF_YEAR)

        // Day changed (midnight roll-over) or prayers not yet initialized
        if (currentDay != lastCalculatedDay || state.nextPrayer == null) {
            recalculatePrayers(state.settings)
            return
        }

        val next = state.nextPrayer ?: return
        val nowSec = now.get(Calendar.HOUR_OF_DAY) * 3600 +
                now.get(Calendar.MINUTE) * 60 +
                now.get(Calendar.SECOND)

        val targetSec = next.hour * 3600 + next.minute * 60

        // If today's scheduled prayer time has arrived/passed, advance to next prayer immediately!
        if (next.type != PrayerType.NEXT_FAJR && targetSec <= nowSec) {
            recalculatePrayers(state.settings)
            return
        }

        val diffSec = if (targetSec >= nowSec) {
            targetSec - nowSec
        } else {
            // Target is tomorrow (e.g. NEXT_FAJR in late evening before midnight)
            (86400 - nowSec) + targetSec
        }

        val hours = diffSec / 3600
        val mins = (diffSec % 3600) / 60
        val secs = diffSec % 60

        val formatted = "%02d:%02d:%02d".format(hours, mins, secs)

        // Progress estimate over roughly 3-4 hours interval
        val intervalEstimateSec = 4 * 3600
        val progress = (1.0f - (diffSec.toFloat() / intervalEstimateSec.toFloat())).coerceIn(0f, 1f)

        val fasting = if (cachedTodayFajr != null && cachedTodayMaghrib != null && cachedTomorrowFajr != null) {
            FastingHelper.calculateFastingStatus(
                settings = state.settings,
                todayFajr = cachedTodayFajr!!,
                todayMaghrib = cachedTodayMaghrib!!,
                tomorrowFajr = cachedTomorrowFajr!!,
                now = now
            )
        } else null

        _uiState.value = _uiState.value.copy(
            countdownFormatted = formatted,
            countdownProgress = progress,
            fastingStatus = fasting
        )
    }

    fun refreshPrayers() {
        recalculatePrayers(_uiState.value.settings)
    }

    fun toggleAlarmMode(context: Context, type: PrayerType): AlarmMode {
        val currentMode = _uiState.value.settings.alarmModes[type] ?: AlarmMode.ATHAN
        val nextMode = currentMode.next()
        viewModelScope.launch {
            repository.updateAlarmMode(type, nextMode)
            val updatedSettings = _uiState.value.settings.copy(
                alarmModes = _uiState.value.settings.alarmModes.toMutableMap().apply {
                    put(type, nextMode)
                }
            )
            AthanAlarmScheduler.scheduleNextAlarm(context, updatedSettings)
        }
        return nextMode
    }

    fun setCity(context: Context, city: City, isManualSelection: Boolean = true) {
        viewModelScope.launch {
            val wasAutoEnabled = _uiState.value.settings.autoLocationEnabled
            repository.updateCity(city)
            if (isManualSelection && wasAutoEnabled) {
                repository.updateAutoLocationEnabled(false)
                _locationEvents.tryEmit("Location set to ${city.displayName} (Auto-update paused)")
            }
            val updated = _uiState.value.settings.copy(
                city = city,
                autoLocationEnabled = if (isManualSelection) false else wasAutoEnabled
            )
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
            NextPrayerWidgetProvider.updateAllWidgets(context)
            PrayerScheduleWidgetProvider.updateAllWidgets(context)
        }
    }

    fun updateAutoLocationEnabled(context: Context, enabled: Boolean) {
        viewModelScope.launch {
            repository.updateAutoLocationEnabled(enabled)
            if (enabled) {
                checkAndAutoUpdateLocation(context, force = true)
            }
        }
    }

    fun markLocationPermissionPrompted() {
        viewModelScope.launch {
            repository.markLocationPermissionPrompted()
        }
    }

    fun checkAndAutoUpdateLocation(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (!LocationHelper.hasLocationPermission(appContext)) return

        val nowMs = System.currentTimeMillis()
        val currentTzId = TimeZone.getDefault().id
        val tzChanged = lastAutoLocationTimeZoneId.isNotEmpty() && lastAutoLocationTimeZoneId != currentTzId
        if (!force && !tzChanged && (nowMs - lastAutoLocationCheckMillis) < AUTO_CHECK_COOLDOWN_MS) {
            return
        }
        if (autoLocationJob?.isActive == true) return

        autoLocationJob = viewModelScope.launch {
            try {
                val settings = repository.settingsFlow.first()
                if (!settings.autoLocationEnabled) return@launch

                lastAutoLocationCheckMillis = System.currentTimeMillis()
                lastAutoLocationTimeZoneId = currentTzId
                _uiState.value = _uiState.value.copy(isLocating = true)

                val loc = LocationHelper.getCurrentLocation(appContext)
                if (loc != null) {
                    val isAlberta = (loc.latitude in 48.99..60.01 && loc.longitude in -120.01..-109.99)
                    val resolvedTzId = if (isAlberta) "America/Edmonton" else currentTzId
                    val movedKm = LocationHelper.distanceKm(
                        settings.city.latitude,
                        settings.city.longitude,
                        loc.latitude,
                        loc.longitude
                    )

                    if (LocationHelper.shouldAutoUpdateLocation(
                            currentCity = settings.city,
                            newLat = loc.latitude,
                            newLon = loc.longitude,
                            newTimeZoneId = resolvedTzId,
                            hasEverAutoLocated = settings.hasEverAutoLocated,
                            force = force
                        )
                    ) {
                        val elevation = if (loc.hasAltitude()) loc.altitude else 0.0
                        val newCity = LocationHelper.resolveCityFromCoordinates(
                            appContext,
                            loc.latitude,
                            loc.longitude,
                            elevation
                        )
                        val oldDisplay = settings.city.displayName
                        repository.updateCity(newCity, markAutoLocated = true)
                        val updatedSettings = settings.copy(city = newCity, hasEverAutoLocated = true)
                        AthanAlarmScheduler.scheduleNextAlarm(appContext, updatedSettings)
                        NextPrayerWidgetProvider.updateAllWidgets(appContext)
                        PrayerScheduleWidgetProvider.updateAllWidgets(appContext)
                        AppLogger.i(
                            LogCategory.SYSTEM,
                            TAG,
                            "Auto-location switched from '$oldDisplay' to '${newCity.displayName}' " +
                                "(moved ${String.format(Locale.US, "%.1f", movedKm)} km, tz=$resolvedTzId)"
                        )
                        if (!oldDisplay.equals(newCity.displayName, ignoreCase = true) ||
                            movedKm >= LocationHelper.AUTO_LOCATION_THRESHOLD_KM
                        ) {
                            _locationEvents.tryEmit("Location updated to ${newCity.displayName}")
                        }
                    } else {
                        if (!settings.hasEverAutoLocated) {
                            repository.markAutoLocated()
                        }
                        AppLogger.i(
                            LogCategory.SYSTEM,
                            TAG,
                            "Auto-location check skipped update: within threshold " +
                                "(${String.format(Locale.US, "%.1f", movedKm)} km from '${settings.city.name}')"
                        )
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(LogCategory.SYSTEM, TAG, "Auto-location check failed: ${e.message}")
            } finally {
                _uiState.value = _uiState.value.copy(isLocating = false)
            }
        }
    }

    fun refreshLocation(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLocating = true)
            try {
                val loc = LocationHelper.getCurrentLocation(appContext)
                if (loc != null) {
                    val elevation = if (loc.hasAltitude()) loc.altitude else 0.0
                    val gpsCity = LocationHelper.resolveCityFromCoordinates(
                        appContext,
                        loc.latitude,
                        loc.longitude,
                        elevation
                    )
                    repository.updateCity(gpsCity, markAutoLocated = true)
                    val updated = _uiState.value.settings.copy(city = gpsCity, hasEverAutoLocated = true)
                    AthanAlarmScheduler.scheduleNextAlarm(appContext, updated)
                    NextPrayerWidgetProvider.updateAllWidgets(appContext)
                    PrayerScheduleWidgetProvider.updateAllWidgets(appContext)
                    lastAutoLocationCheckMillis = System.currentTimeMillis()
                    lastAutoLocationTimeZoneId = TimeZone.getDefault().id
                    _locationEvents.tryEmit("Location updated to ${gpsCity.displayName}")
                } else {
                    _locationEvents.tryEmit("Could not detect current location. Check location services & permissions.")
                }
            } finally {
                _uiState.value = _uiState.value.copy(isLocating = false)
            }
        }
    }

    fun updateCalculationMethod(context: Context, method: CalculationMethod) {
        viewModelScope.launch {
            repository.updateCalculationMethod(method)
            val updated = _uiState.value.settings.copy(calculationMethod = method)
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun updateJuristicMethod(context: Context, juristic: JuristicMethod) {
        viewModelScope.launch {
            repository.updateJuristicMethod(juristic)
            val updated = _uiState.value.settings.copy(juristicMethod = juristic)
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun updateHighLatitudeRule(context: Context, rule: HighLatitudeRule) {
        viewModelScope.launch {
            repository.updateHighLatitudeRule(rule)
            val updated = _uiState.value.settings.copy(highLatitudeRule = rule)
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun update24HourFormat(is24: Boolean) {
        viewModelScope.launch {
            repository.update24HourFormat(is24)
        }
    }

    fun updateOffset(context: Context, type: PrayerType, offset: Int) {
        viewModelScope.launch {
            repository.updateOffset(type, offset)
            val updatedOffsets = _uiState.value.settings.offsets.toMutableMap().apply {
                put(type, offset)
            }
            val updated = _uiState.value.settings.copy(offsets = updatedOffsets)
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun updateAthanSound(sound: String) {
        viewModelScope.launch {
            repository.updateAthanSound(sound)
        }
    }

    fun updateHijriOffset(offset: Int) {
        viewModelScope.launch {
            repository.updateHijriOffset(offset)
        }
    }

    fun updateRamadanMode(context: Context, mode: RamadanMode) {
        viewModelScope.launch {
            repository.updateRamadanMode(mode)
            recalculatePrayers(_uiState.value.settings.copy(ramadanMode = mode))
            NextPrayerWidgetProvider.updateAllWidgets(context)
            PrayerScheduleWidgetProvider.updateAllWidgets(context)
        }
    }

    fun testAlarm(context: Context) {
        _uiState.value = _uiState.value.copy(isTestingAlarm = true)
        val serviceIntent = Intent(context, AthanAudioService::class.java).apply {
            action = AthanAudioService.ACTION_START_ALARM
            putExtra(AthanAudioService.EXTRA_PRAYER, PrayerType.FAJR.name)
            putExtra(AthanAudioService.EXTRA_MODE, AlarmMode.ATHAN.name)
            putExtra(AthanAudioService.EXTRA_SOUND, _uiState.value.settings.athanSound)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }

    fun stopTestAlarm(context: Context) {
        _uiState.value = _uiState.value.copy(isTestingAlarm = false)
        val stopIntent = Intent(context, AthanAudioService::class.java).apply {
            action = AthanAudioService.ACTION_STOP_SERVICE
        }
        context.startService(stopIntent)
    }

    fun setManualLocation(
        context: Context,
        name: String,
        country: String,
        latitude: Double,
        longitude: Double,
        timezone: Double,
        elevation: Double
    ) {
        viewModelScope.launch {
            val wasAutoEnabled = _uiState.value.settings.autoLocationEnabled
            val customCity = City(
                name = name,
                country = country,
                latitude = latitude,
                longitude = longitude,
                timezone = timezone,
                elevation = elevation
            )
            repository.updateCity(customCity)
            if (wasAutoEnabled) {
                repository.updateAutoLocationEnabled(false)
                _locationEvents.tryEmit("Location set to ${customCity.displayName} (Auto-update paused)")
            }
            val updated = _uiState.value.settings.copy(city = customCity, autoLocationEnabled = false)
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
            NextPrayerWidgetProvider.updateAllWidgets(context)
            PrayerScheduleWidgetProvider.updateAllWidgets(context)
        }
    }

    fun updatePrePrayerAlert(context: Context, enabled: Boolean, minutes: Int) {
        viewModelScope.launch {
            repository.updatePreReminder(enabled, minutes)
            val updated = _uiState.value.settings.copy(
                prePrayerReminderEnabled = enabled,
                prePrayerReminderMinutes = minutes
            )
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun updatePrePrayerSound(context: Context, sound: String) {
        viewModelScope.launch {
            repository.updatePreReminderSound(sound)
            val updated = _uiState.value.settings.copy(
                prePrayerReminderSound = sound
            )
            AthanAlarmScheduler.scheduleNextAlarm(context, updated)
        }
    }

    fun updateCastEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCastEnabled(enabled)
        }
    }

    fun setSelectedCastDevice(deviceId: String, deviceName: String) {
        viewModelScope.launch {
            repository.updateCastDevice(deviceId, deviceName)
        }
    }

    fun updateCastAlertSound(sound: String) {
        viewModelScope.launch {
            repository.updateCastAlertSound(sound)
        }
    }

    private var testCastObserverJob: Job? = null

    fun testCastPlayback(context: Context) {
        testCastObserverJob?.cancel()
        _uiState.value = _uiState.value.copy(isTestingCast = true)
        val castSound = _uiState.value.settings.castAlertSound
        val targetDeviceId = _uiState.value.settings.castDeviceId
        val targetDeviceName = _uiState.value.settings.castDeviceName

        testCastObserverJob = viewModelScope.launch {
            var hasSeenActive = false
            com.example.cast.CastMediaManager.isCastingFlow.collect { isCasting ->
                if (isCasting) {
                    hasSeenActive = true
                } else if (hasSeenActive) {
                    _uiState.value = _uiState.value.copy(isTestingCast = false)
                    testCastObserverJob?.cancel()
                }
            }
        }

        // Only test on Google/Chromecast (no local phone playback during this test)
        com.example.cast.CastMediaManager.playOnCast(
            context = context,
            soundChoice = castSound,
            prayerType = PrayerType.DHUHR,
            targetDeviceId = targetDeviceId,
            targetDeviceName = targetDeviceName,
            onStarted = {
                _uiState.value = _uiState.value.copy(isTestingCast = true)
            },
            onError = { errorMsg ->
                testCastObserverJob?.cancel()
                _uiState.value = _uiState.value.copy(isTestingCast = false)
                android.widget.Toast.makeText(context, errorMsg, android.widget.Toast.LENGTH_LONG).show()
            }
        )
    }

    fun stopTestCastPlayback(context: Context) {
        testCastObserverJob?.cancel()
        _uiState.value = _uiState.value.copy(isTestingCast = false)
        com.example.cast.CastMediaManager.stopCast(context)
    }

    override fun onCleared() {
        countdownJob?.cancel()
        super.onCleared()
    }
}
