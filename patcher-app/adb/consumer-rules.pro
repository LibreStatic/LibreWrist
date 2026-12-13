# libadb-android loads the Conscrypt provider reflectively.
-keep class org.conscrypt.OpenSSLProvider { *; }
-keep class io.github.muntashirakon.adb.** { *; }
-keep class io.github.muntashirakon.spake2.** { *; }
# LibAdbTlsGate clears SslUtils.sslContext by name (covered by the rule above; kept explicit).
-keepclassmembers class io.github.muntashirakon.adb.SslUtils { private static javax.net.ssl.SSLContext sslContext; }
