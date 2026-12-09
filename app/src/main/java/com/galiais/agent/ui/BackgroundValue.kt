package com.galiais.agent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A new input gets its own state; cancelled work cannot publish a previous document. */
@Composable
internal fun <T> rememberBackgroundValue(
    initialValue: T,
    vararg keys: Any?,
    calculate: suspend () -> T,
): State<T> {
    val result = remember(*keys) { mutableStateOf(initialValue) }
    LaunchedEffect(result) { result.value = withContext(Dispatchers.Default) { calculate() } }
    return result
}

/** Streaming views keep their last complete frame while conflating rapid updates without starving in-flight work. */
@Composable
internal fun <T> rememberRetainedBackgroundValue(
    initialValue: T,
    identity: Any?,
    vararg keys: Any?,
    calculate: suspend () -> T,
): State<T> {
    val result = remember(identity) { mutableStateOf(initialValue) }
    val requests = remember(identity) { Channel<suspend () -> T>(Channel.CONFLATED) }
    val revision = remember(*keys) { Any() }
    LaunchedEffect(result, revision) {
        requests.trySend(calculate)
    }
    LaunchedEffect(result) {
        for (work in requests) {
            val next = withContext(Dispatchers.Default) { work() }
            if (result.value !== next) result.value = next
        }
    }
    return result
}
