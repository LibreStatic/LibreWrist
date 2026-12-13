package io.openshm.patcher.device.guide

/** Compiled only into the guide build (`-Pguide`); every other build binds [NoGuide] in `src/guideOff`. */
internal val installedGuide: GuideHost get() = AccessibilityGuide
