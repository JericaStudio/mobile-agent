package com.jerica.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionObservationParserTest {

    @Test
    fun parsesVisibleControlsAndPixelCenters() {
        val parsed = VisionObservationParser.parse(
            """
            {
              "screen_summary": "设置页面",
              "has_scrollable": true,
              "visible_texts": ["设置", "Wi-Fi"],
              "elements": [
                {"id": 0, "role": "按钮", "text": "Wi-Fi", "center_x": 180, "center_y": 260, "clickable": true},
                {"id": 1, "role": "输入框", "text": "搜索", "center_x": 300, "center_y": 420, "editable": true}
              ]
            }
            """.trimIndent(),
            width = 1080,
            height = 2400,
        )

        assertEquals("设置页面", parsed.summary)
        assertTrue(parsed.hasScrollable)
        assertEquals(listOf("设置", "Wi-Fi"), parsed.visibleTexts)
        assertEquals(2, parsed.elements.size)
        assertEquals(180, parsed.elements[0].cx)
        assertEquals(260, parsed.elements[0].cy)
        assertTrue(parsed.elements[0].clickable)
        assertTrue(parsed.elements[1].editable)
    }

    @Test
    fun rejectsOutOfScreenCoordinatesAndRepairsDuplicateIds() {
        val parsed = VisionObservationParser.parse(
            """
            {"elements":[
              {"id":2,"role":"按钮","text":"有效","center_x":100,"center_y":100,"clickable":true},
              {"id":2,"role":"按钮","text":"重复","center_x":200,"center_y":200,"clickable":true},
              {"id":3,"role":"按钮","text":"越界","center_x":1200,"center_y":100,"clickable":true}
            ]}
            """.trimIndent(),
            width = 1080,
            height = 2400,
        )

        assertEquals(2, parsed.elements.size)
        assertEquals("有效", parsed.elements[0].text)
        assertEquals("重复", parsed.elements[1].text)
        assertTrue(parsed.elements[0].id != parsed.elements[1].id)
        assertFalse(parsed.elements.any { it.text == "越界" })
    }
    @Test
    fun recoversCompleteElementsWhenVisionOutputIsCutOffMidString() {
        val parsed = VisionObservationParser.parse(
            """{"screen_summary":"设置页面","visible_texts":["Wi-Fi"],"elements":[{"id":0,"role":"按钮","text":"Wi-Fi","cx":180,"cy":260,"clickable":true},{"id":1,"role":"按""",
            width = 1080,
            height = 2400,
        )

        assertEquals(1, parsed.elements.size)
        assertEquals("Wi-Fi", parsed.elements.single().text)
        assertTrue(parsed.visibleTexts.contains("Wi-Fi"))
    }

    @Test
    fun acceptsCompactCoordinateAliasesAndDerivesVisibleText() {
        val parsed = VisionObservationParser.parse(
            """{"elements":[{"id":0,"role":"输入框","text":"搜索","x":300,"y":420}]}""",
            width = 1080,
            height = 2400,
        )

        assertEquals(300, parsed.elements.single().cx)
        assertEquals(420, parsed.elements.single().cy)
        assertTrue(parsed.elements.single().editable)
        assertEquals(listOf("搜索"), parsed.visibleTexts)
    }


    @Test
    fun parsesArrayCentersAndDecimalCoordinates() {
        val parsed = VisionObservationParser.parse(
            """{"elements":[
              {"id":0,"role":"按钮","text":"继续","center":[180.4,260.6],"clickable":true},
              {"id":1,"role":"输入框","text":"搜索","x":300.5,"y":420.2,"editable":true}
            ]}""",
            width = 1080,
            height = 2400,
        )

        assertEquals(2, parsed.elements.size)
        assertEquals(180, parsed.elements[0].cx)
        assertEquals(261, parsed.elements[0].cy)
        assertEquals(301, parsed.elements[1].cx)
        assertEquals(420, parsed.elements[1].cy)
    }

}
