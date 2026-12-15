package io.openshm.patcher.device.guide

/**
 * Compiled into every build except the guide build (`-Pguide`), which binds its accessibility guide in
 * `src/guide` under the same name instead.
 */
internal val installedGuide: GuideHost get() = NoGuide
