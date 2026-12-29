package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.protocol.MachineFault

// Live A400 ErrorController.onAbnormalTrigger and build*ErrorMessage dispatch by owner, then code.
internal data class FaultCopy(val title: Int, val guidance: Int)

internal fun MachineFault.copyForDisplay(): FaultCopy? = faultCopy(owner, code)

// Native identifiers come from snapmaker/src/snapmaker.h. Code numbers are owner-specific.
internal fun faultCopy(owner: Int, code: Int): FaultCopy? = when (owner) {
    2050 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_controller_tool_head_not_detected_title,
            R.string.a400_error_controller_tool_head_not_detected_content)
        2 -> FaultCopy(R.string.fr_model, R.string.fr_model_help)
        4 -> FaultCopy(R.string.fr_settings, R.string.fr_settings_help)
        6 -> FaultCopy(R.string.fr_replace, R.string.fr_replace_help)
        9 -> FaultCopy(R.string.fr_power, R.string.fr_power_help)
        10 -> FaultCopy(R.string.fr_shaper, R.string.fr_unknown)
        3 -> FaultCopy(R.string.a400_error_controller_mainboard_overheated_title,
            R.string.a400_error_controller_mainboard_overheated_content)
        5 -> FaultCopy(R.string.a400_error_controller_failed_to_home_title,
            R.string.a400_error_controller_failed_to_home_content)
        7 -> FaultCopy(R.string.a400_error_controller_system_power_supply_abnormal_title,
            R.string.a400_error_controller_motion_power_supply_abnormal_content)
        8 -> FaultCopy(R.string.a400_error_controller_motion_power_supply_abnormal_title,
            R.string.a400_error_controller_motion_power_supply_abnormal_content)
        else -> null
    }
    516 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_linear_module_disconnected_title,
            R.string.a400_error_linear_module_disconnected_content)
        2 -> FaultCopy(R.string.a400_error_linear_module_all_not_detected_title,
            R.string.a400_error_linear_module_all_not_detected_content)
        3 -> FaultCopy(R.string.a400_error_linear_module_x_axis_not_detected_title,
            R.string.a400_error_linear_module_x_axis_not_detected_content)
        4 -> FaultCopy(R.string.a400_error_linear_module_y_axis_not_detected_title,
            R.string.a400_error_linear_module_y_axis_not_detected_content)
        5 -> FaultCopy(R.string.a400_error_linear_module_z_axis_not_detected_title,
            R.string.a400_error_linear_module_z_axis_not_detected_content)
        6 -> FaultCopy(R.string.a400_error_linear_module_z_axis_lowest_limit_title,
            R.string.a400_error_linear_module_z_axis_lowest_limit_content)
        else -> null
    }
    1 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_tool_head_50w_cnc_locked_protection_trigger_title,
            R.string.a400_error_tool_head_50w_cnc_locked_protection_trigger_content)
        7 -> FaultCopy(R.string.a400_error_tool_head_laser_wrong_socket_plugged_title,
            R.string.a400_error_tool_head_laser_wrong_socket_plugged_content)
        8 -> FaultCopy(R.string.a400_error_tool_head_laser_tool_head_disconnect_title,
            R.string.a400_error_tool_head_50w_cnc_head_disconnected_content)
        else -> null
    }
    15 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_tool_head_50w_cnc_locked_protection_trigger_title,
            R.string.a400_error_tool_head_50w_cnc_locked_protection_trigger_content)
        2 -> FaultCopy(R.string.a400_error_tool_head_200w_cnc_motor_driver_protection_triggered_title,
            R.string.a400_error_tool_head_200w_cnc_software_overcurrent_content)
        3 -> FaultCopy(R.string.a400_error_tool_head_200w_cnc_software_overcurrent_title,
            R.string.a400_error_tool_head_200w_cnc_software_overcurrent_content)
        4 -> FaultCopy(R.string.a400_error_tool_head_200w_cnc_drive_board_overheat_title,
            R.string.a400_error_tool_head_laser_pcba_overheat_content)
        5 -> FaultCopy(R.string.a400_error_tool_head_200w_cnc_spindle_overheat_title,
            R.string.a400_error_tool_head_200w_cnc_spindle_overheat_content)
        6 -> FaultCopy(R.string.a400_error_tool_head_200w_cnc_abnormal_spindle_voltage_title,
            R.string.a400_error_tool_head_200w_cnc_abnormal_spindle_voltage_content)
        7 -> FaultCopy(R.string.a400_error_tool_head_laser_wrong_socket_plugged_title,
            R.string.a400_error_tool_head_200w_cnc_wrong_socket_plugged_content)
        8 -> FaultCopy(R.string.a400_error_tool_head_laser_tool_head_disconnect_title,
            R.string.a400_error_tool_head_50w_cnc_head_disconnected_content)
        else -> null
    }
    6 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_rotary_module_wrong_socket_plugged_title,
            R.string.a400_error_rotary_module_wrong_socket_plugged_content)
        else -> null
    }
    // A400 LASER_EXCEP_STA differs from the APK, especially tilt (3) and board temperature (10).
    2, 14, 19, 20, 23 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_tool_head_laser_abnormal_orientation_detection_title,
            R.string.a400_error_tool_head_laser_emitter_abnormal_content)
        2 -> FaultCopy(R.string.a400_error_tool_head_laser_emitter_overheat_title,
            R.string.a400_error_tool_head_laser_emitter_overheat_content)
        3 -> FaultCopy(R.string.a400_error_tool_head_laser_slanting_toolhead_title,
            R.string.a400_error_tool_head_laser_slanting_toolhead_content)
        4 -> FaultCopy(R.string.a400_error_tool_head_laser_emitter_abnormal_title,
            R.string.a400_error_tool_head_laser_emitter_abnormal_content)
        5 -> FaultCopy(R.string.a400_error_tool_head_laser_abnormal_heat_dissipation_title,
            R.string.a400_error_tool_head_laser_emitter_abnormal_content)
        6 -> FaultCopy(R.string.a400_error_tool_head_laser_visible_flames_detected_title,
            R.string.a400_error_tool_head_laser_visible_flames_detected_content)
        9 -> FaultCopy(R.string.a400_error_tool_head_laser_low_temperature_title,
            R.string.a400_error_tool_head_laser_low_temperature_content)
        10 -> FaultCopy(R.string.a400_error_tool_head_laser_pcba_overheat_title,
            R.string.a400_error_tool_head_laser_pcba_overheat_content)
        11 -> FaultCopy(R.string.a400_error_tool_head_laser_wrong_socket_plugged_title,
            R.string.a400_error_tool_head_laser_wrong_socket_plugged_content)
        12 -> FaultCopy(R.string.a400_error_tool_head_laser_tool_head_disconnect_title,
            R.string.a400_error_tool_head_50w_cnc_head_disconnected_content)
        13 -> FaultCopy(R.string.a400_error_tool_head_laser_enclosure_not_detected_title,
            R.string.a400_error_tool_head_laser_enclosure_not_detected_content)
        else -> null
    }
    0, 13 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_left_extruder_abnormal_heating_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        2 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_right_extruder_abnormal_heating_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        3 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_left_extruder_abnormal_temp_control_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        4 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_right_extruder_abnormal_temp_control_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        5 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        6 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_right_extruder_low_temp_limit_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        7 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_left_extruder_high_temp_limit_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        8 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_right_extruder_high_temp_limit_title,
            R.string.a400_error_tool_head_dual_extruder_left_extruder_low_temp_limit_content)
        9 -> FaultCopy(R.string.a400_error_tool_head_laser_tool_head_disconnect_title,
            R.string.a400_error_tool_head_dual_extruder_tool_head_disconnected_content)
        10 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_abnormal_hot_end_title,
            R.string.a400_error_tool_head_dual_extruder_abnormal_hot_end_content)
        11 -> FaultCopy(R.string.issue_filament_runout, R.string.fr_filament)
        14 -> FaultCopy(R.string.a400_error_tool_head_laser_wrong_socket_plugged_title,
            R.string.a400_error_tool_head_laser_wrong_socket_plugged_content)
        12 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_calibrate_sensor_abnormally_triggered_title,
            R.string.a400_error_tool_head_dual_extruder_extruder_being_pull_up_constantly_content)
        13 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_calibration_failed_title,
            R.string.a400_error_tool_head_dual_extruder_calibration_failed_content)
        15 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_right_extruder_fail_to_home_title,
            R.string.a400_error_tool_head_dual_extruder_right_extruder_fail_to_home_content)
        16 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_abnormal_tool_head_communication_title,
            R.string.a400_error_tool_head_dual_extruder_abnormal_tool_head_communication_content)
        17, 18 -> FaultCopy(R.string.a400_error_tool_head_dual_extruder_extruder_being_pull_up_constantly_title,
            R.string.a400_error_tool_head_dual_extruder_extruder_being_pull_up_constantly_content)
        else -> null
    }
    515 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_title,
            R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_content)
        2 -> FaultCopy(R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_title,
            R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_content)
        3 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_abnormal_heated_bed_temp_control_title,
            R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_content)
        4 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_abnormal_heated_bed_temp_control_title,
            R.string.a400_error_artisan_heated_bed_abnormal_inner_bed_heating_content)
        5 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_heated_bed_underheat_title,
            R.string.a400_error_artisan_heated_bed_inner_heated_bed_underheat_content)
        6 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_heated_bed_underheat_title,
            R.string.a400_error_artisan_heated_bed_inner_heated_bed_underheat_content)
        7 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_heated_bed_overheat_title,
            R.string.a400_error_artisan_heated_bed_inner_heated_bed_overheat_content)
        8 -> FaultCopy(R.string.a400_error_artisan_heated_bed_inner_heated_bed_overheat_title,
            R.string.a400_error_artisan_heated_bed_inner_heated_bed_overheat_content)
        9 -> FaultCopy(R.string.a400_error_artisan_heated_bed_heated_bed_platform_mismatched_title,
            R.string.a400_error_artisan_heated_bed_heated_bed_platform_mismatched_content)
        10 -> FaultCopy(R.string.a400_error_artisan_heated_bed_not_detected_title,
            R.string.a400_error_artisan_heated_bed_not_detected_content)
        11 -> FaultCopy(R.string.a400_error_artisan_heated_bed_abnormal_bed_self_check_title,
            R.string.a400_error_artisan_heated_bed_abnormal_bed_self_check_content)
        else -> null
    }
    17 -> when (code) {
        1 -> FaultCopy(R.string.fr_dryer_hot, R.string.fr_dryer_help)
        2 -> FaultCopy(R.string.fr_dryer_pause, R.string.fr_dryer_help)
        3 -> FaultCopy(R.string.fr_dryer_offline, R.string.fr_dry_cable)
        else -> null
    }
    5, 16 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_add_on_artisan_enclosure_disconnect_title,
            R.string.a400_error_add_on_artisan_enclosure_disconnect_content)
        else -> null
    }
    7 -> when (code) {
        1 -> FaultCopy(R.string.a400_error_add_on_air_purifier_disconnect_title,
            R.string.a400_error_add_on_air_purifier_disconnect_content)
        else -> null
    }
    else -> null
}
