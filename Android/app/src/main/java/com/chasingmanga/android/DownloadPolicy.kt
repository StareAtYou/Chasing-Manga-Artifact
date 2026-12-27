package com.chasingmanga.android

/** Fair admission, independent of UI and transport. */
internal object DownloadPolicy {
    const val MAX_CHAPTERS = 4
    const val MAX_PER_WORK = 2
    const val BACKGROUND_IMAGES = 14
    const val IMAGES_PER_WORK = 4

    fun imagesPerWork(kind: String?) =
        when (kind) {
            "haokan-mccms" -> 12
            "guazi-html" -> 6
            else -> IMAGES_PER_WORK
        }

    fun next(queue: List<DownloadEntry>, active: List<DownloadEntry>): DownloadEntry? {
        if (active.size >= MAX_CHAPTERS) return null
        val counts = active.groupingBy { it.work.key }.eachCount()
        return queue
            .filter { it.state == "queued" && (counts[it.work.key] ?: 0) < MAX_PER_WORK }
            .minByOrNull { counts[it.work.key] ?: 0 }
    }

    fun restoredState(state: String) = if (state == "running") "queued" else state
}
