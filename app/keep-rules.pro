# The wake word's engine (sherpa-onnx) fills in and reads its Kotlin classes from native code, by the names of their
# fields and methods. Nothing in Kotlin names them, so the minifier would rename them and the engine would not find them.
-keep class com.k2fsa.sherpa.onnx.** { *; }
