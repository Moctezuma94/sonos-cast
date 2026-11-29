package com.sonoscast.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object Prefs {
    private fun p(c: Context) = c.applicationContext.getSharedPreferences("sonoscast", Context.MODE_PRIVATE)

    fun loadDevices(c: Context): MutableList<SonosDevice> {
        val out = mutableListOf<SonosDevice>()
        try {
            val arr = JSONArray(p(c).getString("devices", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(SonosDevice(o.getString("name"), o.getString("model"), o.getString("uuid"), o.getString("ip")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveDevices(c: Context, devices: List<SonosDevice>) {
        val arr = JSONArray()
        devices.forEach {
            arr.put(JSONObject().put("name", it.name).put("model", it.model).put("uuid", it.uuid).put("ip", it.ip))
        }
        p(c).edit().putString("devices", arr.toString()).apply()
    }

    fun loadSelected(c: Context): MutableSet<String> =
        HashSet(p(c).getStringSet("selected", emptySet()) ?: emptySet())

    fun saveSelected(c: Context, sel: Set<String>) {
        p(c).edit().putStringSet("selected", HashSet(sel)).apply()
    }

    fun loadMode(c: Context): UriMode = try {
        UriMode.valueOf(p(c).getString("mode", "") ?: "")
    } catch (_: Exception) {
        UriMode.HTTP_WAV
    }

    fun saveMode(c: Context, m: UriMode) {
        p(c).edit().putString("mode", m.name).apply()
    }

    fun mutePhone(c: Context) = p(c).getBoolean("mute_phone", true)

    fun saveMutePhone(c: Context, v: Boolean) {
        p(c).edit().putBoolean("mute_phone", v).apply()
    }
}
