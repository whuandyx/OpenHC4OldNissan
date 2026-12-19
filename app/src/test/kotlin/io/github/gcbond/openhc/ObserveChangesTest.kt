package io.github.gcbond.openhc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class ObserveChangesTest {
    @Test fun initialSnapshotIsSharedAndImmediateChangesAreNotLost() = runBlocking {
        val sources = List(7) { MutableStateFlow(0) }
        var renders = 0
        val jobs = sources.map { observeChanges(it) { renders++ } }
        renders++ // 主动首绘
        sources.first().value = 1
        yield()
        assertEquals(2, renders)
        sources.last().value = 2
        yield()
        assertEquals(3, renders)
        jobs.forEach { it.cancel() }
        sources.first().value = 3
        yield()
        assertEquals(3, renders)
    }
}
