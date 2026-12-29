package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload

/** ID 2 only. The A400 burns 21 lines, then sends a separate A8:05 request. */
fun laserFocusSweep() = ControllerCommand(0xa8, 4, payload { i32(500) }, resultCompletion(0xa8, 5))
