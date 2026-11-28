package dev.pocketworkbench.data

import org.json.JSONArray
import org.json.JSONObject

data class ReasoningOption(val id: String, val description: String)
data class AvailableModel(
    val id: String,
    val displayName: String,
    val description: String,
    val defaultEffort: String?,
    val reasoningOptions: List<ReasoningOption>,
    val isDefault: Boolean
)
data class ModelPreference(val modelId: String? = null, val effortId: String? = null)

internal fun JSONObject.optionalString(key: String): String? =
    when (val value = opt(key)) {
        null, JSONObject.NULL -> null
        else -> value.toString().takeIf { it.isNotBlank() && it != "null" }
    }

object ModelCatalogCodec {
    fun decode(result: JSONObject): List<AvailableModel> {
        val entries = result.getJSONArray("data")
        val models = ArrayList<AvailableModel>(entries.length())
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            if (entry.optBoolean("hidden")) continue
            val id = entry.optionalString("model") ?: entry.optionalString("id") ?: ""
            if (id.isBlank()) continue
            val efforts = entry.optJSONArray("supportedReasoningEfforts") ?: JSONArray()
            val options = buildList {
                for (effortIndex in 0 until efforts.length()) {
                    val effort = efforts.getJSONObject(effortIndex)
                    val effortId = effort.optionalString("reasoningEffort") ?: continue
                    add(ReasoningOption(effortId, effort.optionalString("description").orEmpty()))
                }
            }
            models += AvailableModel(
                id = id,
                displayName = entry.optionalString("displayName") ?: id,
                description = entry.optionalString("description").orEmpty(),
                defaultEffort = entry.optionalString("defaultReasoningEffort"),
                reasoningOptions = options,
                isDefault = entry.optBoolean("isDefault")
            )
        }
        return models
    }
}

fun resolveModelPreference(models: List<AvailableModel>, saved: ModelPreference): ModelPreference {
    val model = models.firstOrNull { it.id == saved.modelId }
        ?: models.firstOrNull { it.isDefault }
        ?: models.firstOrNull()
        ?: return ModelPreference()
    val effort = model.reasoningOptions.firstOrNull { it.id == saved.effortId }
        ?: model.reasoningOptions.firstOrNull { it.id == model.defaultEffort }
        ?: model.reasoningOptions.firstOrNull()
    return ModelPreference(model.id, effort?.id)
}

fun modelTurnParameters(model: AvailableModel?, effortId: String?): JSONObject = JSONObject().apply {
    if (model != null) {
        put("model", model.id)
        if (effortId != null) {
            require(model.reasoningOptions.any { it.id == effortId }) { "This reasoning level is not supported by the selected model." }
            put("effort", effortId)
        }
    } else {
        require(effortId == null) { "A reasoning level requires a selected model." }
    }
}
