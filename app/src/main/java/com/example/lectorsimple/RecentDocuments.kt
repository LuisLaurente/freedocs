package com.example.lectorsimple

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class RecentDocument(val uri: String, val name: String, val page: Int, val pageCount: Int)

/** Last opened documents with their reading position. Only references (URIs) are stored, never content. */
internal class RecentStore(context: Context, private val onEvicted: (String) -> Unit) {
    private val prefs = context.getSharedPreferences("recents", Context.MODE_PRIVATE)

    fun load(): List<RecentDocument> = try {
        val array = JSONArray(prefs.getString("items", "[]"))
        (0 until array.length()).map {
            val item = array.getJSONObject(it)
            RecentDocument(item.getString("uri"), item.getString("name"), item.optInt("page", 0), item.optInt("count", 0))
        }
    } catch (_: Exception) { emptyList() }

    fun remember(doc: RecentDocument) {
        val items = load().filter { it.uri != doc.uri }.toMutableList()
        items.add(0, doc)
        while (items.size > MAX) onEvicted(items.removeAt(items.lastIndex).uri)
        save(items)
    }

    fun updatePage(uri: String, page: Int) {
        val items = load()
        if (items.none { it.uri == uri }) return
        save(items.map { if (it.uri == uri) it.copy(page = page) else it })
    }

    fun remove(uri: String) {
        val items = load()
        if (items.any { it.uri == uri }) { onEvicted(uri); save(items.filter { it.uri != uri }) }
    }

    private fun save(items: List<RecentDocument>) {
        val array = JSONArray()
        items.forEach {
            array.put(JSONObject().put("uri", it.uri).put("name", it.name).put("page", it.page).put("count", it.pageCount))
        }
        prefs.edit().putString("items", array.toString()).apply()
    }

    private companion object { const val MAX = 6 }
}
