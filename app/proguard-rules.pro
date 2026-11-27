-dontobfuscate

# for JNI interfacing
-keep class is.xyz.mpv.MPVLib {
	*;
}

# Preference fragments instantiated reflectively by PreferenceActivity
-keep class is.xyz.mpv.browser.prefs.** { *; }

# SMBJ, DCE-RPC, and BouncyCastle
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class com.rapid7.** { *; }
-keep class org.bouncycastle.** { *; }

-dontwarn java.rmi.**
-dontwarn javax.el.**
-dontwarn javax.security.auth.kerberos.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn com.sun.**
-dontwarn org.slf4j.**
-dontwarn com.google.errorprone.**
-dontwarn org.checkerframework.**
-dontwarn org.codehaus.mojo.**
-dontwarn javax.annotation.**
