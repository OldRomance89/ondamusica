# L'app non usa reflection: le regole di Media3 e AndroidX arrivano dalle librerie.

# Nelle build release elimina ogni chiamata di log, cosi' nessun dato finisce in logcat.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

# jaudiotagger crea le classi dei tag per nome (reflection): vanno tenute.
-keep class org.jaudiotagger.** { *; }
# Parti di jaudiotagger per computer desktop, mai usate su Android
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn javax.swing.**
-dontwarn javax.xml.**
