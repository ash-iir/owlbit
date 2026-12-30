package dev.pocketcode.studio;

/** JNI bridge to tinyasr (on-device speech recognition, Apache-2.0, github.com/dkaraush/tinyasr). */
final class Asr {
    static boolean ok;
    static String loadError = "";
    static {
        try {
            System.loadLibrary("owlasr");
            ok = true;
        } catch (Throwable t) {
            loadError = String.valueOf(t.getMessage());
        }
    }
    static native int version();
    static native String lastError();
    static native long load(String asrPath, String vadPath, String parPath);
    static native int pinAndThreads(long models);
    static native String langs(long models);
    static native void free(long models);
    static native long session(long models, String lang);
    static native String push(long session, float[] pcm, int n);
    static native String finish(long session);
    static native void freeSession(long session);
    static native long lidLoad(String lidPath, String vadPath);
    /** "code|p", or "" when no speech. */
    static native String lidDetect(long lid, float[] pcm, int n, String candidates);
    private Asr() {}
}
