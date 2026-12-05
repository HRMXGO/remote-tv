package app.remotetv.shared

import kotlin.time.TimeSource
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

private val origin = TimeSource.Monotonic.markNow()
actual fun monoMs(): Long = origin.elapsedNow().inWholeMilliseconds
actual fun wallMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
