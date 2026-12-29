package com.anima.npu

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueTextTest {
    private fun job(state: JobState, error: String? = null) =
        Job("j1", 1, "anima", "qwen", "safe, 1girl", 42, 8, 0, 0, 1f, 0.5f, null, "create", state = state, error = error)

    @Test fun failedShowsReason() =
        assertEquals("失敗 · Out of memory", stateText(job(JobState.FAILED, error = "Out of memory"), "" to ""))

    @Test fun failedWithoutReason() = assertEquals("失敗", stateText(job(JobState.FAILED, error = null), "" to ""))

    @Test fun failedBlankReason() = assertEquals("失敗", stateText(job(JobState.FAILED, error = "  "), "" to ""))

    @Test fun waitingUnchanged() = assertEquals("待機中", stateText(job(JobState.WAITING), "" to ""))
}

class QueuePagingTest {
    @Test fun fewJobsNoButton() = assertEquals(null, moreLabel(total = 12, shown = 30))
    @Test fun manyJobsNextPage() = assertEquals("さらに 30 件表示", moreLabel(total = 200, shown = 30))
    @Test fun lastPageIsSmaller() = assertEquals("さらに 5 件表示", moreLabel(total = 65, shown = 60))
    @Test fun drawingShowsProgressAlone() = assertEquals("プロンプトを読み込み中", drawingLine("プロンプトを読み込み中"))
    @Test fun drawingWithoutProgress() = assertEquals("生成中…", drawingLine(""))
}
