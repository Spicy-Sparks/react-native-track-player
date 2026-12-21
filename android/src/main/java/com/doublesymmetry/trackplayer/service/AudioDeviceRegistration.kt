package com.doublesymmetry.trackplayer.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

// AudioManager can synchronously enumerate ports over Binder, even with a main
// Handler for delivery. Pair setup and cleanup on the worker: destruction may
// arrive while register is blocked, before the callback has been installed.
internal fun CoroutineScope.watchAudioDevices(
    register: () -> Unit,
    unregister: () -> Unit,
    onFailure: (Exception) -> Unit
): Job = launch(Dispatchers.IO) {
    try {
        register()
        awaitCancellation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onFailure(error)
    } finally {
        // Registration may have inserted the callback before enumeration failed.
        try {
            unregister()
        } catch (error: Exception) {
            onFailure(error)
        }
    }
}
