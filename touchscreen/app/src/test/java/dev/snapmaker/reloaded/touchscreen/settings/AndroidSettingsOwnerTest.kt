package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Activity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidSettingsOwnerTest {
    @Test fun machineNameSurvivesRecreationAndRespectsLengthLimit() {
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        val owner = AndroidSettingsOwner(first.get())
        owner.setMachineName("Werkstatt 左")
        first.pause().stop().destroy()

        val replacement = Robolectric.buildActivity(Activity::class.java).setup()
        val next = AndroidSettingsOwner(replacement.get())
        assertEquals("Werkstatt 左", next.state.value.machineName)
        assertEquals("Werkstatt 左", MachineName.read(replacement.get()))
        next.setMachineName("A".repeat(40))
        assertEquals("A".repeat(32), MachineName.read(replacement.get()))
        replacement.pause().stop().destroy()
    }

}
