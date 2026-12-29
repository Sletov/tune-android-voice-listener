# Keep ONNX Runtime native bindings (loaded via JNI from Kotlin/Java)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
