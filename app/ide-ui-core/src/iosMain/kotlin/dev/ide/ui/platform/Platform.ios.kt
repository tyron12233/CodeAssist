package dev.ide.ui.platform

import dev.ide.platform.ioDispatcher as platformIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.timeZoneForSecondsFromGMT
import platform.Foundation.timeIntervalSince1970

actual val isMobilePlatform: Boolean = true

actual val supportsBlur: Boolean = true

// iOS has no system back; every way out of something is an affordance the app draws itself.
actual val hasSystemBack: Boolean = false

actual val usesCommandKey: Boolean = true

// `Dispatchers.IO` is internal on Native in coroutines 1.11.0, and Default is the CPU pool — the wrong
// place for work that blocks, now that this host has a backend that reads files and talks to the store.
// See `dev.ide.platform.ioDispatcher` for what replaced it and why; it is one pool for the whole app.
actual val ioDispatcher: CoroutineDispatcher = platformIoDispatcher

// Foundation rather than `kotlin.system.getTimeMillis()`: the same clock the rest of the iOS host reads,
// and it keeps the wall-clock source identical to the one `localHourOfDay` derives its calendar from.
actual fun nowMillis(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun localHourOfDay(): Int =
    NSCalendar.currentCalendar.component(NSCalendarUnitHour, fromDate = NSDate()).toInt()

actual fun localMonthDay(): Int {
    val calendar = NSCalendar.currentCalendar
    val now = NSDate()
    return calendar.component(NSCalendarUnitMonth, fromDate = now).toInt() * 100 +
        calendar.component(NSCalendarUnitDay, fromDate = now).toInt()
}

actual fun localYear(): Int =
    NSCalendar.currentCalendar.component(NSCalendarUnitYear, fromDate = NSDate()).toInt()

actual fun formatIsoDay(isoDate: String, short: Boolean): String {
    // Parsed and printed in UTC so the day cannot shift with the device's zone.
    val utc = NSTimeZone.timeZoneForSecondsFromGMT(0)
    val parser = NSDateFormatter().apply {
        locale = NSLocale("en_US_POSIX")
        timeZone = utc
        dateFormat = "yyyy-MM-dd"
    }
    val date = parser.dateFromString(isoDate) ?: return isoDate
    val printer = NSDateFormatter().apply {
        locale = NSLocale.currentLocale
        timeZone = utc
        setLocalizedDateFormatFromTemplate(if (short) "MMMd" else "EEEEMMMMd")
    }
    return printer.stringFromDate(date)
}
// UIKit's pasteboard belongs to the main thread.
actual val clipboardWritesOffMain: Boolean = false
