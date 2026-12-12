-keep class com.tytalk.sdk.** { *; }
-keep class org.webrtc.** { *; }
-keepclassmembers class org.webrtc.audio.WebRtcAudioRecord {
    long nativeAudioRecord;
    java.nio.ByteBuffer byteBuffer;
    android.media.AudioRecord audioRecord;
    org.webrtc.audio.WebRtcAudioRecord$AudioRecordThread audioThread;
    java.util.concurrent.ScheduledFuture future;
    void nativeDataIsRecorded(long, int, long);
}
-keepclassmembers class org.webrtc.audio.WebRtcAudioRecord$AudioRecordThread {
    void stopThread();
}
-dontwarn org.webrtc.**
