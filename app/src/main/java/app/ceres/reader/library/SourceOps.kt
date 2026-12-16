package app.ceres.reader.library

import app.ceres.reader.AppGraph

/** Source mutations that also append library ops so sync can replay them. */
object SourceOps {
    suspend fun import(block: suspend () -> Int): Int {
        val before = AppGraph.sources.allEntities().map { it.url }.toSet()
        val n = block()
        val added = AppGraph.sources.allEntities().filter { it.url !in before }
        if (added.isNotEmpty()) {
            AppGraph.library.append(
                Op(
                    time = System.currentTimeMillis(),
                    type = Ops.IMPORT_SOURCE,
                    sources = added.map { it.toRec() },
                ),
            )
        }
        return n
    }

    suspend fun setEnabled(url: String, enabled: Boolean) {
        AppGraph.sources.setEnabled(url, enabled)
        AppGraph.library.append(
            Op(time = System.currentTimeMillis(), type = Ops.SET_SOURCE, sourceUrl = url, enabled = enabled),
        )
    }

    suspend fun setAllEnabled(enabled: Boolean) {
        AppGraph.sources.setAllEnabled(enabled)
        AppGraph.library.append(
            Op(time = System.currentTimeMillis(), type = Ops.SET_ALL_SOURCES, enabled = enabled),
        )
    }

    suspend fun delete(url: String) {
        AppGraph.sources.delete(url)
        AppGraph.library.append(
            Op(time = System.currentTimeMillis(), type = Ops.DELETE_SOURCE, sourceUrl = url),
        )
    }
}
