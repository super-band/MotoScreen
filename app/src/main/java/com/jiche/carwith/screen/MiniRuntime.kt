package com.jiche.carwith.screen

import com.jiche.carwith.screen.carplus.CarPlusVideoReceiver

/** Process-local handles shared by the foreground service and the control Activity. */
object MiniRuntime {
    @Volatile var pipeline: MiniVideoPipeline? = null
    @Volatile var receiver: CarPlusVideoReceiver? = null
}
