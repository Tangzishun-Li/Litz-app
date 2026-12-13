package site.litzs.pulse

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import site.litzs.pulse.widget.*
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetChoicesTest {
    @Test
    fun styleChoicesStayLocalAndOldCardsKeepTheirNames() {
        val saved = androidx.datastore.preferences.core.mutablePreferencesOf()
        val other = emptyPreferences()
        for(face in Face.entries) {
            assertEquals(face.title, PlateStyle.read(other).title(face))
            val custom = PlateStyle(false, "我的服务器", false)
            custom.save(saved)
            assertEquals(custom, PlateStyle.read(saved))
            assertEquals("", PlateStyle.read(saved).title(face))
            assertEquals("我的服务器", PlateStyle.read(saved).copy(showTitle=true).title(face))
            assertEquals(face.title, PlateStyle(caption="   ").title(face))
        }
    }

    @Test fun freshProfileAndLegacyCardAreIndependent() {
        val fresh=site.litzs.pulse.data.SettingsState(loaded=true,localOnly=true)
        assertEquals(listOf(Device.SEOUL),devicesOf(emptyPreferences(),fresh))
        assertEquals(listOf(Device.PC),devicesOf(preferencesOf(devicesKey to setOf("PC")),fresh))
    }

    @Test
    fun everyDeviceCombinationCanUseEachFace() {
        val all = Device.entries
        for (mask in 1 until (1 shl all.size)) {
            val chosen = all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            for (face in Face.entries) {
                val prefs = preferencesOf(devicesKey to chosen.map { it.name }.toSet(), faceKey to face.name)
                assertEquals(chosen, devicesOf(prefs))
                assertEquals(face, faceOf(prefs))
            }
        }
    }

    @Test
    fun unconfiguredAndObsoleteChoicesHaveUsableDefaults() {
        val obsolete = preferencesOf(devicesKey to setOf("retired"), faceKey to "retired")
        listOf(emptyPreferences(), obsolete).forEach {
            assertEquals(Device.entries, devicesOf(it))
            assertEquals(Face.ORBIT, faceOf(it))
        }
    }
}
