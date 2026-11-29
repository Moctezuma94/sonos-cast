package com.sonoscast.app

import kotlinx.coroutines.flow.MutableStateFlow

object CastState {
    val status = MutableStateFlow("Listo")
    val running = MutableStateFlow(false)
    val phoneIp = MutableStateFlow<String?>(null)
    val clients = MutableStateFlow(0)
}
