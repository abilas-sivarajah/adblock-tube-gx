# R8 im Release-Build: Ungenutztes fliegt raus (kleinere APK, schnellerer Start).
# Namen bleiben lesbar (wie bei NewPipe): Fehlermeldungen und Stacktraces aus der App bleiben verständlich,
# und nichts, was Klassen über ihren Namen findet, geht kaputt.
-dontobfuscate

# ---------------------------------------------------------------- NewPipe Extractor (wie in NewPipe selbst)
# "vor 3 Tagen" usw.: die Sprachmuster werden über ihren Klassennamen geladen
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
# Rhino führt das Player-Skript von YouTube aus (Signatur, n-Parameter) und arbeitet mit Reflexion
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.JavaToJSONConverters
-dontwarn org.mozilla.javascript.tools.**
-dontwarn javax.script.**
-dontwarn java.beans.**
-dontwarn jdk.dynalink.**
# Bot-Sperre mit Konto (PlayerFallback.keepForNewPipe): schon gelöste n-Parameter landen per Reflexion in NewPipes
# Zwischenspeicher, sonst verwirft NewPipe die Streams
-keepclassmembers class org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager {
    private static final java.util.Map CACHED_THROTTLING_PARAMETERS;
}
# Protobuf (Lite): Die Laufzeit findet die Felder der Nachrichten über ihren Namen (browseId_ usw.) – ohne diese
# Regel entfernt R8 sie, und es kommt "No field browseId_ in class …". Betroffen: jede Playlist (Fortsetzungs-Token)
# und die Tonspur-Art aus "xtags" (bei Videos mit mehreren Tonspuren fiel dann die ganze Tonliste aus →
# "Keine abspielbaren Streams gefunden")
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }

# ---------------------------------------------------------------- Allgemein
# Nur zur Übersetzungszeit gebraucht
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**

# Zeilennummern in Stacktraces
-keepattributes SourceFile,LineNumberTable
