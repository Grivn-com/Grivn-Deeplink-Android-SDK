# WF-2 #14: keep Gson-serialized model classes + their fields so R8/ProGuard
# minification in a consuming app's release build doesn't rename them and break
# JSON (de)serialization. Gson matches by field name / @SerializedName, which
# minification would otherwise mangle.
#
# Gson reads and writes only the classes in network/, which the rule below keeps
# whole, plus ExchangeLinkResponse. Put any new request or response type in
# network/; a class elsewhere needs its own line, and so does each class nested
# in it ("-keep class X" does not cover X$Y).
-keepclassmembers,allowobfuscation class com.osdl.dynamiclinks.network.** {
    <fields>;
}
-keep class com.osdl.dynamiclinks.network.** { *; }
-keep class com.osdl.dynamiclinks.ExchangeLinkResponse { *; }

# Gson's own generic-type machinery (TypeToken) under R8.
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepattributes Signature, *Annotation*
