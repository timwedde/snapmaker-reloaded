package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.simulator.Scenario

object Connections {
    const val simulated = true
    data class Profile(val title: Int, val scenario: Scenario? = null, val head: Int? = null, val rotary: Boolean = false)

    val profiles = listOf(
        Profile(R.string.scenario_fdm, Scenario.DUAL_EXTRUDER),
        Profile(R.string.scenario_printing, Scenario.PRINTING),
        Profile(R.string.scenario_laser, head = 20),
        Profile(R.string.scenario_cnc, head = 15),
        Profile(R.string.scenario_offline, Scenario.OFFLINE_MODULE),
        Profile(R.string.scenario_unknown, Scenario.UNKNOWN_MODULE),
        Profile(R.string.scenario_fault, Scenario.CONTROLLER_FAULT),
        Profile(R.string.scenario_rejected, Scenario.REJECTED_QUERY),
        Profile(R.string.scenario_timeout, Scenario.SILENT_CONTROLLER),
        Profile(R.string.scenario_cnc_standard, head = 1),
        Profile(R.string.module_laser_1_6, head = 2),
        Profile(R.string.module_laser_10, head = 14),
        Profile(R.string.module_laser_20, head = 19),
        Profile(R.string.module_laser_2, head = 23),
        Profile(R.string.scenario_rotary_cnc, head = 15, rotary = true),
        Profile(R.string.scenario_rotary_cnc_standard, head = 1, rotary = true),
        Profile(R.string.scenario_rotary_laser_1_6, head = 2, rotary = true),
        Profile(R.string.scenario_rotary_laser_10, head = 14, rotary = true),
        Profile(R.string.scenario_rotary_laser_20, head = 19, rotary = true),
        Profile(R.string.scenario_rotary_laser_40, head = 20, rotary = true),
        Profile(R.string.scenario_rotary_laser_2, head = 23, rotary = true),
    )
}
