-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.baqian.jmcomic.data.model.** { *; }
-keep class com.baqian.jmcomic.data.local.** { *; }
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keep class com.baqian.jmcomic.api.** { *; }

# Gson 泛型 TypeToken 需要 Signature 属性
-keepattributes Signature
-keepattributes *Annotation*
# 备份/导入导出数据类（PrefEntry/ImportResult/ZipEntryInfo 等，位于 data 包）
-keep class com.baqian.jmcomic.data.** { *; }
