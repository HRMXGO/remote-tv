package app.remotetv.shared

actual fun monoMs(): Long = System.nanoTime() / 1_000_000
actual fun wallMs(): Long = System.currentTimeMillis()
