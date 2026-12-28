package com.nuvio.app.features.addons

import kotlin.test.Test
import kotlin.test.assertEquals

class AddonManifestParserBehaviorHintsTest {

    private fun parseWith(behaviorHints: String): AddonBehaviorHints =
        AddonManifestParser.parse(
            manifestUrl = "https://example.test/manifest.json",
            payload = """
                {
                  "id": "test.addon", "name": "Test", "version": "1.0.0",
                  "resources": ["stream"], "types": ["movie"], "behaviorHints": $behaviorHints
                }
            """.trimIndent(),
        ).behaviorHints

    @Test
    fun behaviorHintsThatAreNotAnObjectAreIgnored() {
        listOf("null", "[]", "\"yes\"", "1").forEach { behaviorHints ->
            assertEquals(AddonBehaviorHints(), parseWith(behaviorHints), behaviorHints)
        }
    }

    @Test
    fun behaviorHintsObjectIsStillRead() {
        assertEquals(
            AddonBehaviorHints(configurable = true, p2p = true),
            parseWith("""{ "configurable": true, "p2p": true }"""),
        )
    }
}
