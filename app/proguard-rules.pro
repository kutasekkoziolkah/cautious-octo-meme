# Reguły R8 są wyłączone w tej wersji (isMinifyEnabled = false).
# Gdy włączysz minifikację, zachowaj klasę mostu JNI i interfejs callbacku:
-keep class com.localllm.llm.LlamaBridge { *; }
-keep class com.localllm.llm.TokenCallback { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
