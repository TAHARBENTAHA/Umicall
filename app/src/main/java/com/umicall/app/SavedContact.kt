package com.umicall.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SavedContact(
    val id: String,
    val name: String,
    val phone: String,
    val voicePaths: List<String>,
    val photoPath: String = "",
    val spokenName: String = "",
    val colorHex: String = "#1F7A5A",
    val callCount: Int = 0
) {
    fun effectiveTtsName(): String = spokenName.trim().ifEmpty { name.trim() }
}

object ContactStore {
    private const val PREF_NAME = "umi_call_v3_prefs"
    private const val KEY_CONTACTS = "saved_contacts_v3"

    private val PALETTE = listOf("#1F7A5A", "#2B6CB0", "#9C4278", "#B45309", "#0F766E", "#6D28D9")

    fun nextColor(context: Context): String {
        val count = loadAll(context).size
        return PALETTE[count % PALETTE.size]
    }

    fun loadAll(context: Context): MutableList<SavedContact> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CONTACTS, "[]") ?: "[]"
        val list = mutableListOf<SavedContact>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val vpArr = obj.optJSONArray("voicePaths")
                val paths = mutableListOf<String>()
                if (vpArr != null) {
                    for (j in 0 until vpArr.length()) {
                        val p = vpArr.optString(j)
                        if (p.isNotBlank()) paths.add(p)
                    }
                }
                list.add(
                    SavedContact(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        phone = obj.optString("phone"),
                        voicePaths = paths,
                        photoPath = obj.optString("photoPath", ""),
                        spokenName = obj.optString("spokenName", ""),
                        colorHex = obj.optString("colorHex", "#1F7A5A"),
                        callCount = obj.optInt("callCount", 0)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list.sortedByDescending { it.callCount }.toMutableList()
    }

    fun saveAll(context: Context, list: List<SavedContact>) {
        val arr = JSONArray()
        for (c in list) {
            val obj = JSONObject()
            obj.put("id", c.id)
            obj.put("name", c.name)
            obj.put("phone", c.phone)
            obj.put("photoPath", c.photoPath)
            obj.put("spokenName", c.spokenName)
            obj.put("colorHex", c.colorHex)
            obj.put("callCount", c.callCount)
            val vpArr = JSONArray()
            c.voicePaths.forEach { vpArr.put(it) }
            obj.put("voicePaths", vpArr)
            arr.put(obj)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTACTS, arr.toString())
            .apply()
    }

    fun addOrUpdate(context: Context, contact: SavedContact) {
        val list = loadAll(context)
        list.removeAll { it.id == contact.id || it.phone == contact.phone }
        list.add(0, contact)
        saveAll(context, list)
    }

    fun incrementCallCount(context: Context, id: String) {
        val list = loadAll(context).map {
            if (it.id == id) it.copy(callCount = it.callCount + 1) else it
        }
        saveAll(context, list)
    }

    fun deleteById(context: Context, id: String) {
        val list = loadAll(context)
        val target = list.firstOrNull { it.id == id }
        target?.voicePaths?.forEach { File(it).delete() }
        if (!target?.photoPath.isNullOrBlank()) {
            File(target!!.photoPath).delete()
        }
        list.removeAll { it.id == id }
        saveAll(context, list)
    }

    fun hasDuplicateName(context: Context, name: String): Boolean {
        val norm = name.trim().lowercase()
        return loadAll(context).any { it.name.trim().lowercase() == norm }
    }

    fun findByPhone(context: Context, incomingNumber: String): SavedContact? {
        val cleanIncoming = incomingNumber.filter { it.isDigit() }
        if (cleanIncoming.length < 6) return null
        val tail = cleanIncoming.takeLast(8)
        return loadAll(context).firstOrNull { c ->
            val cleanSaved = c.phone.filter { it.isDigit() }
            cleanSaved.length >= 6 && (cleanSaved.endsWith(tail) || cleanIncoming.endsWith(cleanSaved.takeLast(8)))
        }
    }
}
