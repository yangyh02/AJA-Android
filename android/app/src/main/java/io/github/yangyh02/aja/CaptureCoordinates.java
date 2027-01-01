package io.github.yangyh02.aja;

/** Match the original projection size to an independently verified on-screen rectangle. */
final class CaptureCoordinates {
    static boolean map(float[] points, int screenW, int screenH, int sourceW, int sourceH,
                       boolean appSharing, int left, int top, int right, int bottom) {
        if (sourceW == screenW && sourceH == screenH) {
            left = top = 0;
        } else if (!appSharing || sourceW <= 0 || sourceH <= 0 ||
                left < 0 || top < 0 || right > screenW || bottom > screenH ||
                right - left != sourceW || bottom - top != sourceH) {
            return false;
        }
        for (int i = 0; i < points.length; i += 2) {
            points[i] = left + points[i] * sourceW;
            points[i + 1] = top + points[i + 1] * sourceH;
        }
        return true;
    }
}
