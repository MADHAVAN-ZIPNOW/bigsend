package com.bigsend.app.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide scope for transfers: it outlives the screen, so closing the app or locking the phone does not cancel a send. The foreground service keeps the process alive. */
object AppScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default)
