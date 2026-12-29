package dev.snapmaker.reloaded.touchscreen

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeContentTestRule

/** Shared navigation for workflow tests; action/state assertions remain in each test. */
internal fun ComposeContentTestRule.pumpUi() { onAllNodes(isRoot()).fetchSemanticsNodes() }

internal fun ComposeContentTestRule.clickStock(text: String) {
    val match = hasText(text) and hasClickAction()
    waitUntil(10000) { onAllNodes(match and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    val dialog = match and hasAnyAncestor(isDialog())
    val node = if (onAllNodes(dialog).fetchSemanticsNodes().isNotEmpty()) onNode(dialog) else onNode(match)
    runCatching { node.performScrollTo() }
    node.performClick()
}

internal fun ComposeContentTestRule.stockHome() {
    val control = hasText("Control")
    val homeTile = control and hasClickAction()
    repeat(4) {
        if (onAllNodes(homeTile).fetchSemanticsNodes().isNotEmpty()) return
        // Control releases its lease after heater readback. Send Back only once.
        if (onAllNodes(control and !hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
            onNodeWithContentDescription("Back").performClick()
            waitUntil(10000) { onAllNodes(homeTile).fetchSemanticsNodes().isNotEmpty() }
            return
        }
        val home = (hasContentDescription("Home Screen") or hasText("Home Screen")) and hasClickAction()
        if (onAllNodes(home).fetchSemanticsNodes().isNotEmpty()) onNode(home).performClick()
        else onNodeWithContentDescription("Back").performClick()
    }
    error("Home was not reachable through page Back controls")
}
internal fun ComposeContentTestRule.stockFiles() {
    stockHome()
    val action = (hasText("Start") or hasText("View") or hasText("Continue")) and hasClickAction()
    onNode(action).performClick()
}
internal fun ComposeContentTestRule.stockControl(filament: Boolean = true) {
    stockHome(); clickStock("Control")
    if (filament) clickStock("Filament")
}
internal fun ComposeContentTestRule.stockSettings() { stockHome(); clickStock("Settings") }
internal fun ComposeContentTestRule.stockOverview() { stockSettings(); clickStock("About Machine"); onNodeWithContentDescription("More").performClick(); clickStock("Overview") }
internal fun ComposeContentTestRule.stockDiagnostics() { stockSettings(); clickStock("About Machine"); onNodeWithContentDescription("More").performClick(); clickStock("Diagnostics") }
internal fun ComposeContentTestRule.stockCalibration(kind: String, grid: Int = 3, temperature: Int = 70, zProcedure: String = "Auto Mode") {
    stockHome(); clickStock("Calibration")
    if (onAllNodes(hasText("Heated Bed Leveling") and hasClickAction()).fetchSemanticsNodes().isEmpty()) return
    when (kind) {
        "automatic", "manual" -> {
            clickStock("Heated Bed Leveling")
            onNodeWithContentDescription("Calibration Mode").performClick()
            onNode(hasText(if (kind == "manual") "Manual Mode" else "Auto Mode") and hasClickAction()).performClick()
            onNodeWithContentDescription("Calibration Points").performClick()
            onNode(hasText("$grid × $grid") and hasAnyAncestor(isPopup())).performClick()
            if (kind == "automatic") {
                onNodeWithContentDescription("Heated Bed Temp.").performClick()
                repeat(2) { onNodeWithContentDescription("⌫").performClick() }
                temperature.toString().forEach { onNode(hasText(it.toString()) and SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).performClick() }
                clickStock("Done")
            }
            clickStock("Confirm")
        }
        "z" -> {
            clickStock("Z Offset Calibration")
            onNodeWithContentDescription("Calibration Mode").performClick()
            clickStock(zProcedure)
        }
        "xy" -> clickStock("XY Offset Calibration")
    }
    clickStock("Start")
}
internal fun ComposeContentTestRule.stockAssistant(title: String) {
    stockSettings()
    clickStock(if (title == "Replace Hot End") "Module Assistant" else "Maintenance")
    if (title != "Replace Hot End") onNodeWithContentDescription("More").performClick()
    clickStock(title)
}
internal fun ComposeContentTestRule.stockParameters() {
    stockSettings(); clickStock("Maintenance"); clickStock("3D Printing Calibration Parameters")
}
internal fun ComposeContentTestRule.stockBackToFiles() {
    stockHome()
    stockFiles()
}
