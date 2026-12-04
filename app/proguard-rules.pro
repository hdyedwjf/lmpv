-dontobfuscate

# for JNI interfacing
-keep class is.xyz.mpv.MPVLib {
	*;
}
-keep class is.xyz.mpv.AdrenoToolsBridge {
	*;
}

# OkHttp optional TLS providers / integrations that are not packaged on Android
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
