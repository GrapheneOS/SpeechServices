# RuneVox finds this callback by name.
-keep interface app.grapheneos.speechservices.tts.NativeVoice$SynthesisSink { *; }
-keepclassmembers class * implements app.grapheneos.speechservices.tts.NativeVoice$SynthesisSink {
    public boolean onChunk(int, int);
}
