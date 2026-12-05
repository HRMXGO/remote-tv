# R8 keep rules for the release build (see build.gradle.kts).

# LiteRT-LM ships no consumer rules. Its JNI library looks up classes, fields, methods and
# constructors by name (InputData$Text, BenchmarkInfo, LiteRtLmJniException, ...), so keep the
# package whole (~100 classes). Without this the app crashed on the first model call
# (NoSuchMethodError SamplerConfig.getTopK() from nativeCreateConversation, SIGABRT).
-keep class com.google.ai.edge.litertlm.** { *; }
