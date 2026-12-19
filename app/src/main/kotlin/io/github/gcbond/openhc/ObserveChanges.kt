package io.github.gcbond.openhc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** 仅用于订阅后马上主动读取快照的页面。同步消费 StateFlow 首值，避免异步启动时跳过真正的更新。 */
internal fun CoroutineScope.observeChanges(source: StateFlow<*>, changed: () -> Unit) =
    launch(start = CoroutineStart.UNDISPATCHED) {
        source.drop(1).collect { changed() }
    }
