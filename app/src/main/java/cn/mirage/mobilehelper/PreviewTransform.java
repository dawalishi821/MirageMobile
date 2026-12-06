package cn.mirage.mobilehelper;

/** Aspect-preserving fit inside a visible preview rectangle. */
record PreviewTransform(float scale, float x, float y) {
    record VideoTransform(float scaleX, float scaleY, float tx, float ty) {}

    static PreviewTransform fit(int sourceWidth, int sourceHeight, int width, int height) {
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Preview dimensions must be positive");
        }
        float scale = Math.min((float) width / sourceWidth, (float) height / sourceHeight);
        return new PreviewTransform(scale, (width - sourceWidth * scale) / 2f,
                (height - sourceHeight * scale) / 2f);
    }

    static VideoTransform fitVideo(
            int viewWidth, int viewHeight,
            int videoWidth, int videoHeight,
            boolean crop,
            int vpLeft, int vpTop, int vpRight, int vpBottom) {
        if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            return null;
        }
        if (crop) {
            float aspect = (float) videoWidth * viewHeight / ((float) videoHeight * viewWidth);
            float scaleX = Math.max(1f, aspect);
            float scaleY = Math.max(1f, 1f / aspect);
            return new VideoTransform(
                    scaleX,
                    scaleY,
                    (viewWidth - viewWidth * scaleX) / 2f,
                    (viewHeight - viewHeight * scaleY) / 2f);
        }
        int left = vpRight > vpLeft ? vpLeft : 0;
        int top = vpBottom > vpTop ? vpTop : 0;
        int right = vpRight > vpLeft ? vpRight : viewWidth;
        int bottom = vpBottom > vpTop ? vpBottom : viewHeight;
        PreviewTransform geom = fit(videoWidth, videoHeight, right - left, bottom - top);
        float targetW = videoWidth * geom.scale();
        float targetH = videoHeight * geom.scale();
        return new VideoTransform(
                targetW / viewWidth,
                targetH / viewHeight,
                left + geom.x(),
                top + geom.y());
    }
}
