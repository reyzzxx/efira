package com.efira.app.core

import com.efira.app.core.SettingsFile.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsFileTest {
    private val file = """
        {
          "efira": "settings",
          "version": 1,
          "made": 1764340000000,
          "device": "Google Pixel 9",
          "app": "0.7-alpha (900)",
          "parts": {
            "customization": {
              "settings": {
                "pciFormat": {"string": "hex"},
                "modemRowsLte@sim2": {"int": 4},
                "modemChartSpan": {"long": 60000},
                "modemScale": {"float": 0.9},
                "modemSignallingHidden": {"strings": ["mac", "rlc"]}
              }
            },
            "settings": {"settings": {"glass": {"bool": false}}, "tdd_frames": {"n78": {"string": "dddsu"}}},
            "forcing": {"modem_forcing_presets": {"presets": {"string": "[{\"id\":\"a\"},{\"id\":\"b\"}]"}}},
            "scripts": {"scripts": {"scripts": {"string": "[{\"name\":\"x\",\"steps\":[]}]"}}},
            "unknown": {"x": {"y": {"int": 1}}}
          }
        }
    """.trimIndent()

    @Test
    fun readsEachPartWithItsTypes() {
        val parsed = SettingsFile.parse(file)!!
        assertEquals(setOf(Part.CUSTOMIZATION, Part.SETTINGS, Part.FORCING, Part.SCRIPTS), parsed.parts.keys)
        val custom = parsed.parts.getValue(Part.CUSTOMIZATION).getValue("settings")
        assertEquals("hex", custom["pciFormat"])
        assertEquals(4, custom["modemRowsLte@sim2"])
        assertEquals(60000L, custom["modemChartSpan"])
        assertEquals(0.9f, custom["modemScale"])
        assertEquals(setOf("mac", "rlc"), custom["modemSignallingHidden"])
        assertEquals(false, parsed.parts.getValue(Part.SETTINGS).getValue("settings")["glass"])
        assertEquals("Google Pixel 9", parsed.device)
        assertEquals(1764340000000L, parsed.made)
    }

    @Test
    fun countsTemplatesAndScripts() {
        val parsed = SettingsFile.parse(file)!!
        assertEquals(2, parsed.count(Part.FORCING))
        assertEquals(1, parsed.count(Part.SCRIPTS))
        assertEquals(0, parsed.count(Part.SPEEDTEST))
    }

    @Test
    fun takesNoOtherFile() {
        // Of the right names, but with lists and objects where words and numbers belong.
        assertNull(SettingsFile.parse("""{"efira":["settings"],"version":1,"parts":{}}"""))
        assertNull(SettingsFile.parse("""{"efira":{"settings":1}}"""))
        val strays = SettingsFile.parse("""{"efira":"settings","version":1,"made":[],"device":{},"app":[1],"parts":{"settings":{"settings":{"glass":{"bool":true}}}}}""")!!
        assertEquals(listOf(null, null, null), listOf(strays.made, strays.device, strays.app))
        assertNull(SettingsFile.parse("""{"efira":"scripts","version":1,"scripts":[]}"""))
        assertNull(SettingsFile.parse("""{"efira":"settings","version":2,"parts":{"settings":{"settings":{"glass":{"bool":true}}}}}"""))
        // A version that is no number may be any.
        for (version in listOf("[2]", "{}", "null", "\"new\"")) assertNull(SettingsFile.parse("""{"efira":"settings","version":$version,"parts":{"settings":{"settings":{"glass":{"bool":true}}}}}"""))
        assertNull(SettingsFile.parse("""{"efira":"settings","version":1,"parts":{}}"""))
        assertNull(SettingsFile.parse("not json"))
        // A value of a type the preferences have not is left out, the rest read.
        val odd = SettingsFile.parse("""{"efira":"settings","version":1,"parts":{"settings":{"settings":{"a":{"double":1},"b":{"bool":true}}}}}""")!!
        assertEquals(mapOf("b" to true), odd.parts.getValue(Part.SETTINGS).getValue("settings"))
        // So is a number no page can be drawn in the size of.
        val sizes = SettingsFile.parse("""{"efira":"settings","version":1,"parts":{"settings":{"settings":{"a":{"float":"NaN"},"b":{"float":1e100},"c":{"float":0.9}}}}}""")!!
        assertEquals(mapOf("c" to 0.9f), sizes.parts.getValue(Part.SETTINGS).getValue("settings"))
    }
}
