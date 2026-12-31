package com.sony.scalar.hardware;
public class CameraSequence {
    public static final class Options {
        public void setOption(String k, int v) {}
        public void setOption(String k, boolean v) {}
        public void setOption(String k, String v) {}
    }
    public static final CameraSequence open(CameraEx c) { return null; }
    public final void startPreviewSequence(Options o) {}
    public final void stopPreviewSequence() {}
    public final DeviceMemory[] getPreviewSequenceFrames(int n) { return null; }
    public final void release() {}
}
