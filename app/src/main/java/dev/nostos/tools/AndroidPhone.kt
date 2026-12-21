package dev.nostos.tools

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.BatteryManager
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import dev.nostos.core.obj
import dev.nostos.net.Problem
import dev.nostos.net.requireSafe
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject

/** Confined to the main thread. A fix or handoff is valid only for the same foreground activity. */
internal class AndroidPhone : Phone {
    private var foreground: Activity? = null
    private var pending: CompletableDeferred<Location?>? = null

    fun resume(activity: Activity) { foreground = activity }
    fun pause(activity: Activity) {
        if (activity !== foreground) return
        foreground = null
        pending?.complete(null)
        pending = null
    }

    private fun activity(): Activity {
        val owner = foreground ?: throw Problem("Open Nostos to use this phone action.")
        requireSafe(!owner.isFinishing && !owner.isDestroyed &&
            owner.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            owner.getSystemService(PowerManager::class.java)?.isInteractive == true,
            "Unlock the phone and open Nostos to continue.")
        return owner
    }

    override suspend fun battery(): JSONObject = withContext(Dispatchers.Main.immediate) {
        val battery = activity().getSystemService(BatteryManager::class.java)
            ?: throw Problem("Battery information is unavailable.")
        val percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        requireSafe(percent in 0..100, "Battery level is unavailable.")
        obj("percent" to percent, "charging" to battery.isCharging)
    }

    private fun checkPermission(owner: Activity) {
        requireSafe(owner.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED, "Approximate location is off. Enable it in Tools & MCP or name a town.")
    }

    @SuppressLint("MissingPermission") // Verified at both ends of this cancellable foreground-only request.
    override suspend fun position(): ApproximatePosition = withContext(Dispatchers.Main.immediate) {
        val owner = activity()
        checkPermission(owner)
        val manager = owner.getSystemService(LocationManager::class.java)
            ?: throw Problem("This phone has no location provider. Ask for a town.")
        requireSafe(manager.isLocationEnabled, "Device location is switched off. Name a town or enable location.")
        val sources = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { manager.hasProvider(it) && manager.isProviderEnabled(it) }
        requireSafe(sources.isNotEmpty(), "No location provider is available. Ask for a town.")
        val signals = mutableListOf<CancellationSignal>()
        requireSafe(pending == null, "A location request is already in progress.")
        val result = CompletableDeferred<Location?>()
        pending = result
        try {
            // Coarse providers can throttle fresh callbacks for minutes. A recent fix from an
            // enabled source is sufficient for the same approximate, foreground-only request.
            fun usable(location: Location?) =
                location != null && fresh(location.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos())
            val previous = sources.mapNotNull { provider ->
                try { manager.getLastKnownLocation(provider) } catch (_: IllegalArgumentException) { null }
            }.filter { usable(it) }.maxByOrNull { it.elapsedRealtimeNanos }
            if (previous == null) {
                var remaining = sources.size
                for (provider in sources) {
                    val signal = CancellationSignal()
                    signals.add(signal)
                    try {
                        manager.getCurrentLocation(provider, signal, owner.mainExecutor) { location ->
                            --remaining
                            if (usable(location)) result.complete(location)
                            else if (remaining == 0) result.complete(null)
                        }
                    } catch (_: IllegalArgumentException) {
                        if (--remaining == 0) result.complete(null)
                    }
                }
            }
            val fix = previous ?: withTimeoutOrNull(9_000) { result.await() }
            requireSafe(foreground === owner && activity() === owner && pending === result,
                "Location request ended. Ask for a town.")
            checkPermission(owner)
            requireSafe(manager.isLocationEnabled, "Device location is switched off. Name a town or enable location.")
            val current = fix ?: throw Problem("Couldn’t get a current location. Ask for a town or postcode.")
            requireSafe(fresh(current.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos()),
                "The last location is too old. Ask for a town.")
            ApproximatePosition.of(current.latitude, current.longitude)
        } catch (_: SecurityException) {
            throw Problem("Location permission is unavailable. Ask for a town.")
        } finally {
            signals.forEach { it.cancel() }
            result.cancel()
            if (pending === result) pending = null
        }
    }

    override suspend fun agenda(range: AgendaRange): JSONObject = withContext(Dispatchers.Main.immediate) {
        val owner = activity()
        val data = try { Agenda.read(owner, range) }
        catch (_: SecurityException) { throw Problem("Android blocked calendar access. Review permissions.") }
        requireSafe(foreground === owner && activity() === owner, "Calendar request ended.")
        Agenda.permission(owner)
        data
    }

    @Suppress("DEPRECATION")
    internal suspend fun launchIntent(owner: Activity, name: String): Intent = withContext(Dispatchers.IO) {
        val manager = owner.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = manager.queryIntentActivities(launcher, 0).mapNotNull { app ->
            val info = app.activityInfo ?: return@mapNotNull null
            if (!info.exported || !info.enabled || info.packageName == owner.packageName ||
                !app.loadLabel(manager).toString().trim().equals(name, ignoreCase = true)) return@mapNotNull null
            ComponentName(info.packageName, info.name)
        }.distinct()
        requireSafe(matches.isNotEmpty(), "No launcher app matches that name. Ask for the name shown on the phone.")
        requireSafe(matches.size == 1, "More than one app has that name. Open it manually.")
        Intent.makeMainActivity(matches.single()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    override suspend fun open(action: PhoneAction) = withContext(Dispatchers.Main.immediate) {
        try {
            val owner = activity()
            val target = if (action is PhoneAction.Launch) launchIntent(owner, action.name) else intent(action)
            requireSafe(foreground === owner && activity() === owner, "Phone action ended.")
            owner.startActivity(target)
        } catch (_: ActivityNotFoundException) {
            throw Problem("No installed app can handle this request.")
        } catch (_: SecurityException) {
            throw Problem("Android blocked the request. Check the destination app.")
        }
    }

    companion object {
        fun fresh(fix: Long, now: Long) = fix > 0L && now - fix in 0L..TimeUnit.MINUTES.toNanos(10)

        fun intent(action: PhoneAction): Intent = when (action) {
            is PhoneAction.Launch -> throw Problem("Choose a verified launcher app first.")
            is PhoneAction.Settings -> Intent(when (action.screen) {
                SettingScreen.General -> Settings.ACTION_SETTINGS
                SettingScreen.Bluetooth -> Settings.ACTION_BLUETOOTH_SETTINGS
                SettingScreen.WiFi -> Settings.ACTION_WIFI_SETTINGS
                SettingScreen.Location -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                SettingScreen.Sound -> Settings.ACTION_SOUND_SETTINGS
                SettingScreen.Display -> Settings.ACTION_DISPLAY_SETTINGS
                SettingScreen.Battery -> Settings.ACTION_BATTERY_SAVER_SETTINGS
                SettingScreen.Notifications -> Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            })
            is PhoneAction.Timer -> Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, action.seconds)
                .putExtra(AlarmClock.EXTRA_MESSAGE, action.label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            is PhoneAction.Alarm -> Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, action.hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, action.minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, action.label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            is PhoneAction.Event -> Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, action.title)
                .putExtra(CalendarContract.Events.EVENT_LOCATION, action.place)
                .putExtra(CalendarContract.Events.DESCRIPTION, action.details)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, action.start)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, action.end)
            is PhoneAction.Map -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(action.query)}"))
            is PhoneAction.Dial -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", action.number, null))
            is PhoneAction.Text -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", action.number, null))
                .putExtra("sms_body", action.body)
            is PhoneAction.Mail -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", action.to, null))
                .putExtra(Intent.EXTRA_EMAIL, arrayOf(action.to))
                .putExtra(Intent.EXTRA_SUBJECT, action.subject)
                .putExtra(Intent.EXTRA_TEXT, action.body)
        }
    }
}
