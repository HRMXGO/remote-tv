package app.remotetv.shared.ai

actual fun nfkc(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
