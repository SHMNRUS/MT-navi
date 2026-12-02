package dev.mtnaviogon

/** Область захвата в долях экрана и параметры кадра. */
object Settings {
    @Volatile var cropX = 0f
    @Volatile var cropY = 0.25f
    @Volatile var cropW = 1f
    @Volatile var cropH = 0.5f
    @Volatile var jpegQuality = 55
    @Volatile var minFrameGapMs = 80L
}
