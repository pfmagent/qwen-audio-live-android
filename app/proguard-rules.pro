# OkHttp / kotlinx.serialization ship their own consumer rules.

# WebRTC Java/native bindings are accessed through JNI and reflection.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# AOQ SDK: the AAR carries its own proguard.txt; keep explicit belt-and-braces.
-keep class com.alibaba.aoq.** { *; }
-keep class com.aoq.** { *; }
-keep class org.webrtc.aoq.** { *; }
-dontwarn com.alibaba.aoq.**
-dontwarn org.webrtc.aoq.**

# Keep line numbers for diagnostics; hide original source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
