package app.remotetv.shared.ai

import platform.Foundation.NSString
import platform.Foundation.precomposedStringWithCompatibilityMapping

@Suppress("CAST_NEVER_SUCCEEDS")
actual fun nfkc(s: String): String = (s as NSString).precomposedStringWithCompatibilityMapping
