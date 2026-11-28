package dev.pocketworkbench.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelOptionsTest {
    private val catalog = ModelCatalogCodec.decode(JSONObject(
        """{"data":[
          {"model":"model-fast","displayName":"Fast","description":"Quick work","isDefault":true,"defaultReasoningEffort":"low",
           "supportedReasoningEfforts":[{"reasoningEffort":"low","description":"Fast"},{"reasoningEffort":"high","description":"Deep"}]},
          {"model":"model-hidden","displayName":"Hidden","hidden":true,"supportedReasoningEfforts":[]},
          {"model":"model-deep","displayName":"Deep","defaultReasoningEffort":"high",
           "supportedReasoningEfforts":[{"reasoningEffort":"medium","description":"Balanced"},{"reasoningEffort":"high","description":"Deep"}]}
        ]}"""
    ))

    @Test fun parsesOnlyVisibleAdvertisedModelsAndEfforts() {
        assertEquals(listOf("model-fast", "model-deep"), catalog.map { it.id })
        assertEquals(listOf("low", "high"), catalog.first().reasoningOptions.map { it.id })
        assertFalse(catalog.any { it.id == "model-hidden" })
    }

    @Test fun keepsValidPreferenceAndFallsBackToAdvertisedDefault() {
        assertEquals(
            ModelPreference("model-deep", "medium"),
            resolveModelPreference(catalog, ModelPreference("model-deep", "medium"))
        )
        assertEquals(
            ModelPreference("model-fast", "low"),
            resolveModelPreference(catalog, ModelPreference("not-advertised", "ultra"))
        )
    }

    @Test fun emitsSupportedAppServerTurnStartFieldNamesOnly() {
        val params = modelTurnParameters(catalog.first(), "high")
        assertEquals("model-fast", params.getString("model"))
        assertEquals("high", params.getString("effort"))
        assertFalse(params.has("reasoningEffort"))
        assertTrue(modelTurnParameters(null, null).length() == 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEffortNotAdvertisedForSelectedModel() {
        modelTurnParameters(catalog.first(), "medium")
    }
}
