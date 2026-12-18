package io.openshm.patcher.build

import android.content.Context
import java.io.File

/** Where builds live: finished APKs and their record are durable, the work directory is scratch. */
class BuildStorage(context: Context) {
    private val context = context.applicationContext
    val outputsDir: File get() = File(context.filesDir, "outputs")
    val workDir: File get() = File(context.cacheDir, "build")
    /** Dex indexes, kept between builds; not under [workDir], which each run deletes. The system may evict the cache directory. */
    val indexCacheDir: File get() = File(context.cacheDir, "dex-index")
    val record: BuiltOutputs get() = BuiltOutputs(File(context.filesDir, "built-outputs.properties"))

    /** Forgets the finished builds: the record and the signed APKs. The signing key and the downloaded inputs are not touched. */
    fun clearBuilds() {
        record.clear()
        outputsDir.listFiles()?.forEach { it.deleteRecursively() }
    }
}