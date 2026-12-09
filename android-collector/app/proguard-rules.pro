# ---- kotlinx.serialization ----
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.lifeassistant.collector.**$$serializer { *; }
-keepclassmembers class com.lifeassistant.collector.** {
    *** Companion;
}
-keepclasseswithmembers class com.lifeassistant.collector.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- Room 实体与生成类 ----
-keep class com.lifeassistant.collector.data.db.** { *; }

# ---- 枚举与数据类字段名（JSON 契约） ----
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
