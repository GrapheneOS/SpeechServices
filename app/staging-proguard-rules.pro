# Required when running minified androidTest (-PtestBuildType=staging) because
# androidx.test references kotlin-stdlib runtime types stripped from the app APK,
# and the tests use the service's load counters and other internal classes.
-keep class app.grapheneos.speechservices.tts.TextToSpeechServiceImpl$Companion { *; }
-keep class app.grapheneos.speechservices.tts.TextToSpeechServiceImpl {
    public static final app.grapheneos.speechservices.tts.TextToSpeechServiceImpl$Companion Companion;
    private static final java.util.concurrent.atomic.AtomicInteger loadCount;
    private static final java.util.concurrent.atomic.AtomicInteger unloadCount;
}
-keep enum app.grapheneos.speechservices.tts.RuneVoxVoice { *; }
-keep class app.grapheneos.speechservices.tts.LanguageAvailability { *; }
-keep class app.grapheneos.speechservices.tts.DateOrderKt { *; }
-keep class app.grapheneos.speechservices.tts.LocaleConversionKt { *; }
-keep class app.grapheneos.speechservices.tts.NativeVoice { *; }
-keep class app.grapheneos.speechservices.tts.SpokenText { *; }
-keep class app.grapheneos.speechservices.tts.SpokenText$Companion { *; }
-keep class app.grapheneos.speechservices.tts.VoicesKt { *; }
-keep class app.grapheneos.speechservices.tts.VoicePreferences { *; }
-keep class app.grapheneos.speechservices.tts.PreviewControls { *; }
-keep class app.grapheneos.speechservices.tts.VoicePreviewPlayer { *; }
-keep enum app.grapheneos.speechservices.tts.VoicePreviewPlayer$Outcome { *; }
-keep class androidx.tracing.** { *; }
-keep class kotlin.Lazy { *; }
-keep class kotlin.LazyKt** { *; }
-keep class kotlin.Pair { *; }
-keep class kotlin.SynchronizedLazyImpl { *; }
-keep class kotlin.TuplesKt { *; }
-keep class kotlin.jvm.** { *; }
-keep class kotlin.collections.** { *; }
-keep class kotlin.math.** { *; }
-keep class kotlin.text.** { *; }
-keep class kotlin.io.** { *; }
-keep class kotlin.ranges.** { *; }
