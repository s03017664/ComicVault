package com.s03017664.comicvault.data

import android.content.Context
import android.webkit.CookieManager
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class LocalStore(context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val dataDir = File(context.filesDir, "comicvault_data").apply { mkdirs() }
    private val settingsFile = File(dataDir, "settings.json")
    private val historyFile = File(dataDir, "history.json")
    private val cookiesFile = File(dataDir, "manual_cookies.json")

    fun loadSettings(): AppSettings {
        if (!settingsFile.exists()) return AppSettings()
        return runCatching {
            json.decodeFromString<AppSettings>(settingsFile.readText())
        }.getOrDefault(AppSettings())
    }

    fun saveSettings(settings: AppSettings) {
        settingsFile.writeText(json.encodeToString(settings))
    }

    fun loadHistory(): List<HistoryRecord> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<HistoryRecord>>(historyFile.readText())
        }.getOrDefault(emptyList())
    }

    fun saveHistory(records: List<HistoryRecord>) {
        historyFile.writeText(json.encodeToString(records.take(2000)))
    }

    fun addHistory(record: HistoryRecord): List<HistoryRecord> {
        val updated = listOf(record) + loadHistory().filterNot { it.url == record.url }
        saveHistory(updated)
        return updated
    }

    fun loadManualCookies(): Map<String, String> {
        if (!cookiesFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, String>>(cookiesFile.readText())
        }.getOrDefault(emptyMap())
    }

    fun saveManualCookie(domain: String, cookieStr: String): Map<String, String> {
        val cleanDomain = normalizeDomain(domain)
        val current = loadManualCookies().toMutableMap()
        if (cookieStr.isBlank()) {
            current.remove(cleanDomain)
        } else {
            current[cleanDomain] = cookieStr.trim()
            syncToWebViewCookieManager(cleanDomain, cookieStr.trim())
        }
        cookiesFile.writeText(json.encodeToString(current))
        return current
    }

    fun deleteManualCookie(domain: String): Map<String, String> {
        val cleanDomain = normalizeDomain(domain)
        val current = loadManualCookies().toMutableMap()
        current.remove(cleanDomain)
        cookiesFile.writeText(json.encodeToString(current))
        return current
    }

    private fun syncToWebViewCookieManager(domain: String, cookieStr: String) {
        runCatching {
            val cm = CookieManager.getInstance()
            val url = "https://$domain"
            cookieStr.split(";").forEach { pair ->
                val trimmed = pair.trim()
                if (trimmed.contains("=")) {
                    cm.setCookie(url, "$trimmed; Domain=.$domain; Path=/")
                }
            }
            cm.flush()
        }
    }

    fun exportBackupJson(includeCookies: Boolean): String {
        val payload = BackupPayload(
            settings = loadSettings(),
            history = loadHistory(),
            manualCookies = if (includeCookies) loadManualCookies() else null
        )
        return json.encodeToString(payload)
    }

    fun importBackupJson(rawJson: String): Triple<Boolean, Int, Int> {
        val payload = json.decodeFromString<BackupPayload>(rawJson)
        saveSettings(payload.settings)

        val existing = loadHistory().toMutableList()
        val existingUrls = existing.map { it.url }.toMutableSet()
        var addedHistory = 0
        payload.history.forEach { rec ->
            if (existingUrls.add(rec.url)) {
                existing.add(rec)
                addedHistory++
            }
        }
        saveHistory(existing)

        var addedCookies = 0
        payload.manualCookies?.forEach { (domain, cookie) ->
            saveManualCookie(domain, cookie)
            addedCookies++
        }
        return Triple(true, addedHistory, addedCookies)
    }

    companion object {
        fun normalizeDomain(input: String): String {
            var s = input.trim().lowercase()
            if (s.contains("://")) {
                s = s.substringAfter("://").substringBefore("/")
            }
            return s.trimStart('.')
        }
    }
}
