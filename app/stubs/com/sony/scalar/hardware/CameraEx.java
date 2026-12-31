package com.sony.scalar.hardware;
public class CameraEx {
    public static class OpenOptions {}
    public static CameraEx open(int id, OpenOptions o) { return null; }
    public android.hardware.Camera getNormalCamera() { return null; }
    public void release() {}
    public final void adjustShutterSpeed(int value) { throw new RuntimeException(); }
    public final void adjustAperture(int value) { throw new RuntimeException(); }
    public final void setDigitalZoom(int value) { throw new RuntimeException(); }
    public final void resetDigitalZoom() { throw new RuntimeException(); }
    public final void startFaceDetection(int n) { throw new RuntimeException(); }
    public final void stopFaceDetection() { throw new RuntimeException(); }
    public interface AutoISOSensitivityListener { void onChanged(int iso, CameraEx camera); }
    public final void setAutoISOSensitivityListener(AutoISOSensitivityListener l) { throw new RuntimeException(); }
    public static class ApertureInfo { public int currentAperture, currentAvailableMax, currentAvailableMin; }
    public interface ApertureChangeListener { void onApertureChange(ApertureInfo info, CameraEx camera); }
    public final void setApertureChangeListener(ApertureChangeListener l) { throw new RuntimeException(); }
    public static class ShutterSpeedInfo { public int currentShutterSpeed_n, currentShutterSpeed_d; }
    public interface ShutterSpeedChangeListener { void onShutterSpeedChange(ShutterSpeedInfo info, CameraEx camera); }
    public final void setShutterSpeedChangeListener(ShutterSpeedChangeListener l) { throw new RuntimeException(); }
}
