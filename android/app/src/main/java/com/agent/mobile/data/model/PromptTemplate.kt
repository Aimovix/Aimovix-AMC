package com.agent.mobile.data.model

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A prompt the user saved to use again. */
data class PromptTemplate(val name: String, val prompt: String) {
    companion object {
        const val MAX_COUNT = 40
        const val MAX_NAME_CHARS = 30
        const val MAX_PROMPT_CHARS = 8_000

        fun toJson(list: List<PromptTemplate>): JSONArray =
            JSONArray().apply { list.forEach { put(JSONObject().put("name", it.name).put("prompt", it.prompt)) } }

        /** Reads what [toJson] wrote; anything unusable is left out. */
        fun fromJson(array: JSONArray?): List<PromptTemplate> {
            array ?: return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim().take(MAX_NAME_CHARS)
                val prompt = o.optString("prompt").trim().take(MAX_PROMPT_CHARS)
                if (name.isEmpty() || prompt.isEmpty()) null else PromptTemplate(name, prompt)
            }.distinctBy { it.name }.take(MAX_COUNT)
        }

        fun parse(raw: String?): List<PromptTemplate> = try {
            if (raw.isNullOrBlank()) emptyList() else fromJson(JSONArray(raw))
        } catch (e: JSONException) {
            emptyList()
        }
    }
}
