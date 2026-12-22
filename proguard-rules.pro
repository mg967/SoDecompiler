# --- JNI：libtermux.so 按类名+方法名找符号，必须原样保留 ---
-keep class com.termux.terminal.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# --- 数据模型 / JSON ---
-keep class com.sodecompiler.app.nbt.** { *; }
-keep class com.sodecompiler.app.elf.** { *; }
-keep class com.sodecompiler.app.ai.** { *; }
-keep class org.json.** { *; }

# 保留行号，方便崩溃定位
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
