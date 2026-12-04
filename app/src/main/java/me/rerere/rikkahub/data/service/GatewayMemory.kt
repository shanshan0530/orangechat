package me.rerere.rikkahub.data.service

import org.json.JSONArray
import org.json.JSONObject

internal class GatewayMemory(private val grant: String, private val localConversation: String?) {
    private fun items(path: String, query: JSONObject, all: Boolean = false): List<JSONObject> {
        if (localConversation != null) query.put("reader_ref", PairedGateway.conversation(grant, localConversation))
        val result = mutableListOf<JSONObject>()
        val endpoint = PairedGateway.profile(grant) + path
        do {
            val page = PairedGateway.request(grant, endpoint, query)
            val rows = page.getJSONArray("items")
            for (i in 0 until rows.length()) result.add(rows.getJSONObject(i))
            if (!all || page.isNull("next_cursor")) break
            query.put("cursor", page.getString("next_cursor"))
        } while (true)
        return result
    }

    fun messages(mode: String, limit: Int, keyword: String? = null, day: String? = null): List<ExternalMemoryMessage> {
        val body = JSONObject().put("mode", mode).put("limit", limit.coerceIn(1, 50))
        if (keyword != null) body.put("keyword", keyword)
        if (day != null) body.put("day", day)
        if (localConversation != null && "cross-read" !in PairedGateway.scopes(PairedGateway.read(grant)))
            body.put("conversation_ref", PairedGateway.conversation(grant, localConversation))
        return items("/messages/query", body, day != null).map {
            ExternalMemoryMessage(id = it.getInt("id"), conversationId = it.getString("conversation_ref"),
                role = it.getString("role"), content = it.getString("text"), createdAt = it.getString("created_at"))
        }
    }

    private fun summaries(rows: List<JSONObject>) = rows.map {
        ExternalMemorySummary(id = it.getInt("id"), content = it.getString("text"), createdAt = it.getString("day"))
    }

    fun diaries(day: String?, limit: Int, all: Boolean = false): List<ExternalMemorySummary> {
        val body = JSONObject().put("mode", if (day == null) "recent" else "day").put("limit", limit.coerceIn(1, 50))
        if (day != null) body.put("day", day)
        return summaries(items("/diaries/query", body, all))
    }

    fun recall(model: String, embedding: List<Float>, count: Int) = summaries(items("/diaries/recall",
        JSONObject().put("model_ref", model).put("embedding", JSONArray(embedding)).put("limit", count.coerceIn(1, 10))))
}
