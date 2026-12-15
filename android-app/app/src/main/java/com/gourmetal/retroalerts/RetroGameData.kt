package com.gourmetal.retroalerts

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared identity and play-session storage used by ROM-hack recognition and Gaming Wrapped.
 * Session time is accumulated only while the foreground RetroArch poller is receiving updates;
 * long polling gaps are deliberately not counted as play time.
 */
internal object RetroGameData {
    private const val PREFS = "retro_alerts"
    private const val ALIASES_KEY = "game_title_aliases"
    private const val CURRENT_SESSION_KEY = "gaming_current_session"
    private const val SESSION_HISTORY_KEY = "gaming_session_history"
    private const val MAX_SESSIONS = 500
    private const val MAX_POLL_GAP_MS = 30_000L

    private val lock = Any()

    fun normalizeTitle(value: String): String {
        // Normalize accents and punctuation so "Pokémon", "Pokemon", and filename
        // variants resolve to the same identity without stripping meaningful version text.
        val ascii = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return ascii.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Remove known cartridge-dump tags without deleting meaningful parenthetical version labels.
     * For example, "Pokemon Journey (v1.0.4).gba" remains "Pokemon Journey (v1.0.4)".
     */
    fun cleanRomTitle(fileName: String): String {
        var title = fileName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.', fileName.substringAfterLast('/').substringAfterLast('\\'))
            .trim()
            .replace(Regex("^\\s*\\d+\\s*[-_]\\s*"), "")

        val dumpTag = Regex(
            """\s*[\(\[]\s*(?:U|USA|US|E|EUR|EUROPE|J|JAPAN|JP|W|WORLD|EN|FR|DE|ES|IT|KO|ZH|DCS|REV(?:ISION)?\s*\d*|PROTO|BETA\s*\d*|DEMO|SAMPLE|UNL|ALT)\s*[\)\]]\s*$""",
            RegexOption.IGNORE_CASE
        )
        while (dumpTag.containsMatchIn(title)) title = title.replace(dumpTag, "").trim()

        val smallWords = setOf("a", "an", "and", "as", "at", "but", "by", "for", "in", "of", "on", "or", "the", "to", "via")
        return title.replace('_', ' ').replace(Regex("\\s+"), " ")
            .trim().split(' ').filter { it.isNotBlank() }
            .mapIndexed { index, word ->
                val lower = word.lowercase()
                if (index > 0 && lower in smallWords) lower
                else lower.replaceFirstChar { it.uppercase() }
            }.joinToString(" ")
    }

    fun resolveTitle(context: Context, detectedTitle: String): String {
        val normalized = normalizeTitle(detectedTitle)
        if (normalized.isBlank()) return detectedTitle.trim()
        return try {
            val aliases = JSONObject(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(ALIASES_KEY, "{}") ?: "{}")
            aliases.optString(normalized).trim().takeIf { it.isNotBlank() } ?: detectedTitle.trim()
        } catch (_: Exception) {
            detectedTitle.trim()
        }
    }

    fun saveAlias(context: Context, detectedTitle: String, displayTitle: String) {
        val key = normalizeTitle(detectedTitle)
        require(key.isNotBlank()) { "Enter the detected game title" }
        require(displayTitle.trim().isNotBlank()) { "Enter the title you want displayed" }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val aliases = JSONObject(prefs.getString(ALIASES_KEY, "{}") ?: "{}")
        aliases.put(key, displayTitle.trim().take(100))
        prefs.edit().putString(ALIASES_KEY, aliases.toString()).apply()
    }

    fun removeAlias(context: Context, detectedTitle: String): Boolean {
        val key = normalizeTitle(detectedTitle)
        if (key.isBlank()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val aliases = JSONObject(prefs.getString(ALIASES_KEY, "{}") ?: "{}")
        val existed = aliases.has(key)
        aliases.remove(key)
        prefs.edit().putString(ALIASES_KEY, aliases.toString()).apply()
        return existed
    }

    fun aliasesJson(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(ALIASES_KEY, "{}") ?: "{}"

    /**
     * Feed each RetroArch poll result into the session ledger.
     * A polling gap over 30 seconds ends the previous session rather than inventing play time.
     */
    fun recordStatus(context: Context, gameStatus: String, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val parts = gameStatus.split(" • ")
            val state = parts.firstOrNull()?.uppercase().orEmpty()
            val title = parts.getOrNull(1)?.trim().orEmpty()
            val console = parts.getOrNull(2)?.trim().orEmpty()
            val current = runCatching {
                JSONObject(prefs.getString(CURRENT_SESSION_KEY, "{}") ?: "{}")
            }.getOrElse { JSONObject() }

            fun finishCurrent() {
                if (!current.optBoolean("active", false)) return
                val duration = current.optLong("durationMs", 0L).coerceAtLeast(0L)
                if (duration >= 10_000L) {
                    val history = runCatching {
                        JSONArray(prefs.getString(SESSION_HISTORY_KEY, "[]") ?: "[]")
                    }.getOrElse { JSONArray() }
                    history.put(JSONObject()
                        .put("id", current.optString("id"))
                        .put("gameKey", current.optString("gameKey"))
                        .put("title", current.optString("title"))
                        .put("console", current.optString("console"))
                        .put("startedAt", current.optLong("startedAt"))
                        .put("endedAt", current.optLong("lastSeen", now))
                        .put("durationMs", duration))
                    val trimmed = JSONArray()
                    val start = (history.length() - MAX_SESSIONS).coerceAtLeast(0)
                    for (i in start until history.length()) trimmed.put(history.getJSONObject(i))
                    prefs.edit().putString(SESSION_HISTORY_KEY, trimmed.toString()).apply()
                }
                current.put("active", false)
            }

            if ((state == "PLAYING" || state == "PAUSED") && title.isNotBlank()) {
                val resolvedTitle = resolveTitle(context, title)
                val gameKey = normalizeTitle(resolvedTitle) + "|" + normalizeTitle(console)
                val sameGame = current.optBoolean("active", false) &&
                    current.optString("gameKey") == gameKey
                val lastSeen = current.optLong("lastSeen", now)
                val pollGap = now - lastSeen
                if (sameGame && pollGap in 0L..MAX_POLL_GAP_MS) {
                    if (!current.optBoolean("paused", false) && state == "PLAYING") {
                        current.put("durationMs", current.optLong("durationMs", 0L) + pollGap)
                    }
                    current.put("lastSeen", now)
                    current.put("paused", state == "PAUSED")
                } else {
                    // A long gap means Retro Alerts was not watching; do not count it as playtime.
                    finishCurrent()
                    current.put("id", java.util.UUID.randomUUID().toString())
                        .put("gameKey", gameKey)
                        .put("title", resolvedTitle)
                        .put("console", console)
                        .put("startedAt", now)
                        .put("lastSeen", now)
                        .put("durationMs", 0L)
                        .put("paused", state == "PAUSED")
                        .put("active", true)
                }
            } else {
                finishCurrent()
            }
            prefs.edit().putString(CURRENT_SESSION_KEY, current.toString()).apply()
        }
    }

    fun sessionHistory(context: Context): JSONArray =
        runCatching {
            JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(SESSION_HISTORY_KEY, "[]") ?: "[]")
        }.getOrElse { JSONArray() }

    fun currentSession(context: Context): JSONObject =
        runCatching {
            JSONObject(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CURRENT_SESSION_KEY, "{}") ?: "{}")
        }.getOrElse { JSONObject() }

    fun totalRecordedMillis(context: Context): Long {
        val history = sessionHistory(context)
        var total = 0L
        for (i in 0 until history.length()) {
            total += history.optJSONObject(i)?.optLong("durationMs", 0L)?.coerceAtLeast(0L) ?: 0L
        }
        total += currentSession(context).optLong("durationMs", 0L).coerceAtLeast(0L)
        return total
    }

    /**
     * Export portable preferences and game history. AndroidKeyStore-encrypted credentials are
     * intentionally excluded because their device-bound keys cannot be restored on another phone.
     */
    fun createBackup(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val portable = JSONObject()
        val excluded = setOf("api_key", "steamgriddb_api_key", "artwork_cloudinary_upload_preset_encrypted")
        prefs.all.forEach { (key, value) ->
            if (key in excluded || value == null) return@forEach
            val item = JSONObject()
            when (value) {
                is String -> item.put("type", "string").put("value", value)
                is Boolean -> item.put("type", "boolean").put("value", value)
                is Int -> item.put("type", "int").put("value", value)
                is Long -> item.put("type", "long").put("value", value)
                is Float -> item.put("type", "float").put("value", value.toDouble())
                is Set<*> -> {
                    val values = JSONArray()
                    value.filterIsInstance<String>().forEach { values.put(it) }
                    item.put("type", "string_set").put("value", values)
                }
                else -> return@forEach
            }
            portable.put(key, item)
        }
        return JSONObject()
            .put("format", "retro-alerts-backup")
            .put("version", 1)
            .put("createdAt", System.currentTimeMillis())
            .put("preferences", portable)
            .toString()
    }

    fun restoreBackup(context: Context, raw: String): Int {
        val root = JSONObject(raw)
        require(root.optString("format") == "retro-alerts-backup" && root.optInt("version") == 1) {
            "This is not a supported Retro Alerts backup"
        }
        val portable = root.optJSONObject("preferences")
            ?: throw IllegalArgumentException("Backup does not contain preferences")
        val excluded = setOf("api_key", "steamgriddb_api_key", "artwork_cloudinary_upload_preset_encrypted")
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        var restored = 0
        val keys = portable.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in excluded) continue
            val item = portable.optJSONObject(key) ?: continue
            when (item.optString("type")) {
                "string" -> editor.putString(key, item.optString("value"))
                "boolean" -> editor.putBoolean(key, item.optBoolean("value"))
                "int" -> editor.putInt(key, item.optInt("value"))
                "long" -> editor.putLong(key, item.optLong("value"))
                "float" -> editor.putFloat(key, item.optDouble("value").toFloat())
                "string_set" -> {
                    val values = item.optJSONArray("value") ?: JSONArray()
                    val set = (0 until values.length()).map { values.optString(it) }.toSet()
                    editor.putStringSet(key, set)
                }
                else -> continue
            }
            restored++
        }
        editor.apply()
        return restored
    }

    fun topGames(context: Context, limit: Int = 5): List<Pair<String, Long>> {
        val totals = linkedMapOf<String, Long>()
        val history = sessionHistory(context)
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            val title = item.optString("title").ifBlank { "Unknown game" }
            totals[title] = (totals[title] ?: 0L) + item.optLong("durationMs", 0L).coerceAtLeast(0L)
        }
        val current = currentSession(context)
        if (current.optBoolean("active", false)) {
            val title = current.optString("title").ifBlank { "Unknown game" }
            totals[title] = (totals[title] ?: 0L) + current.optLong("durationMs", 0L).coerceAtLeast(0L)
        }
        return totals.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }
    }
}
