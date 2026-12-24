# Preserve Shizuku UserService entry point and its reflection constructors
-keep class com.example.routing.PrivilegedAudioUserService {
    public <init>();
    public <init>(android.content.Context);
    *;
}
