package com.orion.store.platform

import com.orion.store.data.AppItem
import com.orion.store.data.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Chat providers for Nexo AI. Gemini and Claude have their own formats, Local runs on the phone, the rest speak the OpenAI chat format. */
enum class AiProvider(val id: String, val label: String, val base: String, val model: String, val keyUrl: String, val keyHint: String) {
    GEMINI("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", "https://aistudio.google.com/apikey", "AIza..."),
    OPENAI("openai", "ChatGPT", "https://api.openai.com/v1", "gpt-5-mini", "https://platform.openai.com/api-keys", "sk-..."),
    CLAUDE("claude", "Claude", "https://api.anthropic.com/v1", "claude-haiku-4-5", "https://console.anthropic.com/settings/keys", "sk-ant-..."),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openrouter/auto", "https://openrouter.ai/keys", "sk-or-..."),
    GROQ("groq", "Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile", "https://console.groq.com/keys", "gsk_..."),
    DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", "https://platform.deepseek.com/api_keys", "sk-..."),
    MISTRAL("mistral", "Mistral", "https://api.mistral.ai/v1", "mistral-small-latest", "https://console.mistral.ai/api-keys", "Mistral key"),
    CUSTOM("custom", "Custom", "", "", "", "Key, if the server needs one"),
    LOCAL("local", "On device", "", "", "", "");
}

class AiError(msg: String) : Exception(msg)

object OrionAi {
    data class Turn(val user: Boolean, val text: String)
    data class Answer(val reply: String, val picks: List<Int>, val features: List<Int> = emptyList())

    private val http by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }
    private val JSON_TYPE = "application/json".toMediaType()

    
    /** Automatically picks the best fast FREE model for a provider without asking the user to browse a list. */
    suspend fun autoPickFreeModel(p: AiProvider, key: String, base: String): String = withContext(Dispatchers.IO) {
        val live = runCatching { models(p, key, base) }.getOrDefault(emptyList())
        when (p) {
            AiProvider.GEMINI -> {
                val prefs = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-flash-lite", "gemini-1.5-flash")
                prefs.firstOrNull { pref -> live.any { it.equals(pref, true) } }
                    ?: live.firstOrNull { "flash" in it.lowercase() }
                    ?: "gemini-2.5-flash"
            }
            AiProvider.GROQ -> {
                val prefs = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "gemma2-9b-it", "mixtral-8x7b-32768")
                prefs.firstOrNull { pref -> live.any { it.equals(pref, true) } }
                    ?: live.firstOrNull { "llama" in it.lowercase() }
                    ?: "llama-3.3-70b-versatile"
            }
            AiProvider.OPENROUTER -> {
                val freeList = live.filter { it.endsWith(":free", true) }
                val prefs = listOf(
                    "google/gemini-2.0-flash-exp:free",
                    "meta-llama/llama-3.3-70b-instruct:free",
                    "deepseek/deepseek-chat-v3-0324:free",
                    "qwen/qwen-2.5-72b-instruct:free"
                )
                prefs.firstOrNull { pref -> freeList.any { it.equals(pref, true) } }
                    ?: freeList.firstOrNull()
                    ?: "openrouter/auto"
            }
            AiProvider.OPENAI -> live.firstOrNull { it.equals("gpt-4o-mini", true) } ?: "gpt-4o-mini"
            AiProvider.CLAUDE -> "claude-haiku-4-5"
            AiProvider.DEEPSEEK -> "deepseek-chat"
            AiProvider.MISTRAL -> "mistral-small-latest"
            AiProvider.CUSTOM -> live.firstOrNull() ?: ""
            AiProvider.LOCAL -> ""
        }
    }

    fun provider(id: String) = AiProvider.entries.firstOrNull { it.id == id } ?: AiProvider.GEMINI

    /** Cloud models get every catalog name (a few tokens each, same text every turn so providers cache it) and draw on what they
     *  know about those apps. On-device models have a small context, so they only see each message's local matches. */
    fun system(tv: Boolean, catalog: List<AppItem>, guide: List<Pair<String, String>>, full: Boolean) = buildString {
        if (!full) {
            append("You are Nexo AI in Orion Store. Reply in the user's language, plain text, under 70 words. ")
            append("Recommend only apps from Catalog matches, with the number in brackets like Metrolist [12]. Suggest 3 apps. ")
            append("For how-to questions, use the Orion guide lines and mention the guide number like Palette maker [g12]. ")
            append("Do not invent apps or numbers. Skip apps already on this phone unless asked. ")
            append(if (tv) "Prefer TV apps." else "Prefer Android apps.")
            return@buildString
        }
        append("""You are Nexo AI inside Orion Store, a free and open source Android app store with no ads. Help people find apps from the Orion catalog.
- Mention every app you recommend with its catalog number in square brackets, like Metrolist [12]. For app requests suggest 3 to 5 apps, best first, a few words on each.
- Recommend only apps ${if (full) "in the catalog below. \"Catalog matches\" in a message adds details for likely ones" else "from \"Catalog matches\" in the latest message"}. Never invent apps or numbers. If nothing fits, say so and suggest how to ask.
- For questions about Orion itself (how to do something, where a setting is, what a feature does), answer from the Orion guide${if (full) " below" else " notes in the message"} in two or three sentences and mention the feature with its guide number, like Palette maker [g12], so the user can open it. Never invent features.
- Each message says which catalog apps are on this phone. Don't recommend those again unless asked; use the list for questions about their apps or updates, and say when an app they ask for is already installed.
- Follow-ups like "something lighter" or "the second one" refer to apps you suggested earlier in the chat.
- For "which is better" or comparisons, name a clear pick and the one reason that decides it.
- Install help: a failed install over an app already on the phone means the two copies come from different makers (Play Store version vs a mod, or two mods). The fix is to uninstall the current one first, backing up its data. On Samsung and others a hidden copy in Secure Folder, a Work profile, Dual apps or Second space blocks it too. Built-in system apps can't be replaced by a mod: use the mod's non-root build.
- For greetings and small talk, answer in one sentence without apps.
- Reply in the language the user writes in. Plain text only, no markdown, under 120 words.
- About Nexo Store: Android, PC and TV catalogs, auto-updates, Guardian and Sentinel security tools, backups, themes and palettes, XP and badges.
- The user is on ${if (tv) "an Android TV, so prefer TV apps, then Android apps" else "an Android phone, so prefer Android apps"}. Suggest PC apps only when asked for PC or Windows software.""")
        if (full) { append("\n\nNexo Store guide (number chapter / feature: what it does):\n"); guide.forEachIndexed { i, (t, b) -> append('g').append(i).append(' ').append(t).append(": ").append(b).append('\n') } }
        if (!full) { append("\nCatalog categories: "); append(catalog.map { it.category }.filter { it.isNotBlank() }.distinct().sorted().joinToString(", ")); return@buildString }
        append("\n\nCatalog (number name), grouped by platform and category:\n")
        catalog.withIndex().groupBy { it.value.platform.ifBlank { "Android" } }.forEach { (platform, apps) ->
            append("\n# ").append(platform).append(" apps\n")
            apps.groupBy { it.value.category.ifBlank { "Other" } }.toSortedMap().forEach { (cat, list) ->
                append('[').append(cat).append("] "); list.joinTo(this, "; ") { "${it.index} ${it.value.name}" }; append('\n')
            }
        }
    }

    private val SYNONYMS = mapOf(
        "music" to "audio song player stream", "song" to "music audio", "audio" to "music player", "podcast" to "audio podcast",
        "video" to "player movie stream", "movie" to "video film stream", "film" to "movie video", "watch" to "video stream", "show" to "video stream anime",
        "anime" to "manga stream", "manga" to "comic reader", "book" to "reader ebook", "read" to "reader", "comic" to "manga reader",
        "ad" to "adblock block", "ads" to "adblock block", "adblock" to "block", "privacy" to "tracker vpn", "vpn" to "privacy proxy",
        "game" to "emulator games", "emulat" to "game console retro", "retro" to "emulator", "photo" to "camera gallery image", "picture" to "gallery photo",
        "chat" to "message messenger", "message" to "messenger chat", "download" to "downloader", "file" to "manager", "browser" to "web",
        "keyboard" to "input", "launcher" to "home", "note" to "notes", "youtube" to "video", "spotify" to "music", "instagram" to "social",
        "translate" to "translator language", "wallpaper" to "theme customization", "icon" to "customization theme", "backup" to "sync",
    )
    private val STOP = setOf("app", "apps", "the", "and", "for", "that", "with", "want", "need", "some", "which", "lets", "let", "can", "best", "good",
        "like", "any", "you", "give", "find", "show", "please", "something", "him", "her", "them", "his", "use", "using", "get", "what", "whats", "how",
        "hey", "hello", "orion", "store", "free", "without", "from", "this", "are", "there", "have", "has", "not", "but", "make", "more", "one", "also")

    /** Catalog indices that match the words of [query], best first. A small synonym table bridges "listen" style wording to app text. */
    fun matches(catalog: List<AppItem>, query: String, limit: Int): List<Int> {
        val base = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in STOP }.map { it.removeSuffix("s") }
        if (base.isEmpty()) return emptyList()
        val extra = base.flatMap { w -> SYNONYMS.entries.firstOrNull { w.startsWith(it.key) }?.value?.split(' ').orEmpty() }
        val words = (base.map { it to 2 } + extra.map { it to 1 }).distinctBy { it.first }
        return catalog.withIndex().map { (i, a) ->
            val n = a.name.lowercase(); val c = a.category.lowercase(); val t = (a.tags + a.author).joinToString(" ").lowercase(); val d = a.description.lowercase()
            i to words.sumOf { (w, k) -> k * ((if (w in n) 4 else 0) + (if (w in c) 3 else 0) + (if (w in t) 2 else 0) + (if (w in d) 1 else 0)) }
        }.filter { it.second > 1 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Guide entries whose words match [query], for on-device models that cannot hold the whole guide. */
    fun guideMatches(guide: List<Pair<String, String>>, query: String, limit: Int): List<Int> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in STOP }.map { it.removeSuffix("s") }
        if (words.isEmpty()) return emptyList()
        return guide.withIndex().map { (i, g) -> i to words.sumOf { w -> (if (w in g.first.lowercase()) 3 else 0) + (if (w in g.second.lowercase()) 1 else 0) } }
            .filter { it.second > 1 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    fun describe(catalog: List<AppItem>, ids: List<Int>, words: Int): String =
        if (ids.isEmpty()) "Catalog matches: none for this message."
        else "Catalog matches:\n" + ids.joinToString("\n") { i -> catalog[i].let { "$i ${it.name} (${it.category}, ${it.platform}): ${it.description.replace(Regex("\\s+"), " ").take(words)}" } }

    /** Streams one reply; [onText] gets the whole text so far after every chunk. Returns the final text. */
    fun detectProviderByKey(key: String): AiProvider? {
        val k = key.trim()
        return when {
            k.startsWith("AIza") -> AiProvider.GEMINI
            k.startsWith("gsk_") -> AiProvider.GROQ
            k.startsWith("sk-or-") -> AiProvider.OPENROUTER
            k.startsWith("sk-ant-") -> AiProvider.CLAUDE
            else -> null
        }
    }

    private fun modelBelongsTo(p: AiProvider, m: String): Boolean {
        if (m.isBlank()) return false
        val low = m.lowercase()
        return when (p) {
            AiProvider.GEMINI -> "gemini" in low || "gemma" in low
            AiProvider.GROQ -> "gemini" !in low && "claude" !in low && "gpt-" !in low
            AiProvider.CLAUDE -> "claude" in low
            AiProvider.OPENAI -> "gpt" in low || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4")
            AiProvider.DEEPSEEK -> "deepseek" in low
            AiProvider.MISTRAL -> "mistral" in low || "ministral" in low || "codestral" in low
            else -> true
        }
    }

    private fun fallbackModelsFor(p: AiProvider, preferred: String): List<String> {
        val base = when (p) {
            AiProvider.GEMINI -> listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-flash-lite", "gemini-1.5-flash")
            AiProvider.GROQ -> listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "meta-llama/llama-4-scout-17b-16e-instruct", "gemma2-9b-it")
            AiProvider.OPENROUTER -> listOf("openrouter/auto", "google/gemini-2.0-flash-exp:free", "meta-llama/llama-3.3-70b-instruct:free")
            AiProvider.OPENAI -> listOf("gpt-4o-mini", "gpt-4.1-mini")
            AiProvider.CLAUDE -> listOf("claude-haiku-4-5", "claude-3-5-haiku-latest")
            AiProvider.DEEPSEEK -> listOf("deepseek-chat")
            AiProvider.MISTRAL -> listOf("mistral-small-latest")
            AiProvider.CUSTOM -> listOf(preferred).filter { it.isNotBlank() }
            AiProvider.LOCAL -> emptyList()
        }
        val list = mutableListOf<String>()
        if (modelBelongsTo(p, preferred)) list += preferred
        for (m in base) if (m !in list) list += m
        return list
    }

    /** Streams one reply with automatic provider detection, compact context for free tiers, and seamless free-model fallback. */
    suspend fun stream(p: AiProvider, key: String, model: String, base: String, system: String, turns: List<Turn>, onText: (String) -> Unit): String {
        val trimmedKey = key.trim()
        val activeP = if (p == AiProvider.CUSTOM || p == AiProvider.LOCAL) p else (detectProviderByKey(trimmedKey) ?: p)
        // Free-tier providers like Groq have tight TPM limits; cap massive catalog system prompt so requests stay fast & never hit 413/TPM errors.
        val safeSystem = if ((activeP == AiProvider.GROQ || activeP == AiProvider.OPENROUTER) && system.length > 4200) {
            system.take(4200) + "\n(Use the catalog matches in the user message to pick apps.)"
        } else system

        val candidates = fallbackModelsFor(activeP, model.trim()).toMutableList()
        var lastErr: AiError? = null
        var triedLiveDiscovery = false
        var idx = 0

        while (idx < candidates.size) {
            val m = candidates[idx++]
            val acc = StringBuilder()
            try {
                streamOnce(activeP, trimmedKey, m, base, safeSystem, turns) { chunk ->
                    acc.append(chunk)
                    onText(acc.toString())
                }
                return acc.toString()
            } catch (e: AiError) {
                if (acc.isNotEmpty()) return acc.toString()
                lastErr = e
                val msg = (e.message ?: "").lowercase()
                // Never retry on bad API key or offline network
                if ("refused this key" in msg || "could not reach" in msg || "invalid api key" in msg) throw e
                // On 404 / model not found / rate-limit / too-large, discover live models once and continue fallback chain!
                if (!triedLiveDiscovery) {
                    triedLiveDiscovery = true
                    val live = runCatching { models(activeP, trimmedKey, base) }.getOrDefault(emptyList())
                    val extras = when (activeP) {
                        AiProvider.OPENROUTER -> live.filter { it.endsWith(":free", true) }.take(4)
                        AiProvider.GEMINI -> live.filter { "flash" in it.lowercase() }.take(4)
                        AiProvider.GROQ -> live.filter { "llama" in it.lowercase() || "gemma" in it.lowercase() }.take(4)
                        else -> live.take(3)
                    }
                    for (ex in extras) if (ex !in candidates) candidates += ex
                }
            }
        }
        throw lastErr ?: AiError("Could not get a reply from ${activeP.label}. Please try again.")
    }

    private suspend fun streamOnce(p: AiProvider, key: String, m: String, base: String, system: String, turns: List<Turn>, onChunkText: (String) -> Unit) {
        when (p) {
            AiProvider.GEMINI -> {
                val body = buildJsonObject {
                    putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", system) } } }
                    putJsonArray("contents") { turns.forEach { t -> addJsonObject { put("role", if (t.user) "user" else "model"); putJsonArray("parts") { addJsonObject { put("text", t.text) } } } } }
                    putJsonObject("generationConfig") {
                        put("temperature", .6); put("maxOutputTokens", 800)
                        when {
                            "2.5-flash" in m -> putJsonObject("thinkingConfig") { put("thinkingBudget", 0) }
                            m.startsWith("gemini-3") -> putJsonObject("thinkingConfig") { put("thinkingLevel", "low") }
                        }
                    }
                }
                sse(Request.Builder().url("${root(p, base)}/models/$m:streamGenerateContent?alt=sse").header("x-goog-api-key", key).post(body.toString().toRequestBody(JSON_TYPE)).build(), m) { o ->
                    o["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.forEach { part ->
                        if (part.jsonObject["thought"]?.jsonPrimitive?.booleanOrNull != true) {
                            part.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let(onChunkText)
                        }
                    }
                }
            }
            AiProvider.CLAUDE -> {
                val body = buildJsonObject {
                    put("model", m); put("max_tokens", 800); put("system", system); put("stream", true)
                    putJsonArray("messages") { turns.forEach { t -> addJsonObject { put("role", if (t.user) "user" else "assistant"); put("content", t.text) } } }
                }
                sse(Request.Builder().url("${root(p, base)}/messages").header("x-api-key", key).header("anthropic-version", "2023-06-01")
                    .post(body.toString().toRequestBody(JSON_TYPE)).build(), m) { o ->
                    if (o["type"]?.jsonPrimitive?.contentOrNull == "content_block_delta") {
                        o["delta"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let(onChunkText)
                    }
                }
            }
            else -> {
                val body = buildJsonObject {
                    put("model", m); put("stream", true)
                    when { m.startsWith("gpt-5") -> put("reasoning_effort", "minimal"); Regex("^o\\d").containsMatchIn(m) -> put("reasoning_effort", "low") }
                    putJsonArray("messages") {
                        addJsonObject { put("role", "system"); put("content", system) }
                        turns.forEach { t -> addJsonObject { put("role", if (t.user) "user" else "assistant"); put("content", t.text) } }
                    }
                }
                val rb = Request.Builder().url("${root(p, base)}/chat/completions").post(body.toString().toRequestBody(JSON_TYPE))
                if (key.isNotEmpty()) rb.header("Authorization", "Bearer $key")
                if (p == AiProvider.OPENROUTER) { rb.header("HTTP-Referer", "https://github.com/mazharmnzoor4227-beep/Orion-Store"); rb.header("X-Title", "Nexo Store") }
                sse(rb.build(), m) { o ->
                    o["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let(onChunkText)
                }
            }
        }
    }

    suspend fun models(p: AiProvider, key: String, base: String): List<String> = withContext(Dispatchers.IO) {
        when (p) {
            AiProvider.GEMINI -> get(Request.Builder().url("${root(p, base)}/models?pageSize=200").header("x-goog-api-key", key).build())["models"]?.jsonArray.orEmpty().map { it.jsonObject }
                .filter { o -> o["supportedGenerationMethods"]?.jsonArray?.any { it.jsonPrimitive.contentOrNull == "generateContent" } == true }
                .mapNotNull { it["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/") }
            AiProvider.CLAUDE -> get(Request.Builder().url("${root(p, base)}/models?limit=100").header("x-api-key", key).header("anthropic-version", "2023-06-01").build())["data"]
                ?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
            else -> get(authed(p, key, Request.Builder().url("${root(p, base)}/models")).build())["data"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
                .filterNot { id -> listOf("embed", "tts", "whisper", "dall-e", "image", "audio", "realtime", "moderation", "transcribe", "search").any { it in id } }
        }.sorted()
    }

    private fun root(p: AiProvider, base: String) = (if (p == AiProvider.CUSTOM) base.trim() else p.base).trimEnd('/').ifEmpty { throw AiError("Add the server address in AI settings.") }

    private fun authed(p: AiProvider, key: String, b: Request.Builder) = b.apply {
        if (key.isNotBlank()) header("Authorization", "Bearer $key")
        if (p == AiProvider.OPENROUTER) { header("HTTP-Referer", "https://github.com/mazharmnzoor4227-beep/Orion-Store"); header("X-Title", "Nexo Store") }
    }

    private fun fail(code: Int, body: String, model: String): AiError {
        val e = runCatching { json.parseToJsonElement(body).jsonObject["error"] }.getOrNull()
        val msg = (e as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: (e as? JsonPrimitive)?.contentOrNull
        return AiError(when (code) {
            401, 403 -> "The provider refused this key. Check it in AI settings."
            404 -> if (model.isNotEmpty()) "The model $model was not found. Pick another one in AI settings." else "The provider address was not found."
            429 -> "Rate limit or quota reached. Wait a moment, or check your plan with the provider."
            else -> msg?.take(200) ?: "The provider answered with error $code."
        })
    }

    private fun get(req: Request): JsonObject = try {
        http.newCall(req).execute().use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) throw fail(r.code, text, "")
            runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: throw AiError("The provider sent something Nexo AI could not read.")
        }
    } catch (e: java.io.IOException) { throw AiError("Could not reach the provider. Check your connection.") }

    /** Server-sent events: each "data:" line is one JSON chunk. Cancelling the coroutine cancels the call, which is what Stop does. */
    private suspend fun sse(req: Request, model: String, onChunk: (JsonObject) -> Unit) = withContext(Dispatchers.IO) {
        val call = http.newCall(req)
        val hook = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw fail(r.code, r.body.string(), model)
                val src = r.body.source()
                while (true) {
                    coroutineContext.ensureActive()
                    val line = src.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val d = line.substring(5).trim()
                    if (d == "[DONE]") break
                    runCatching { json.parseToJsonElement(d).jsonObject }.getOrNull()?.let { o ->
                        o["error"]?.let { throw AiError((it as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: "The provider stopped with an error.") }
                        onChunk(o)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            coroutineContext.ensureActive(); throw AiError("Could not reach the provider. Check your connection.")
        } finally { hook?.dispose() }
    }

    private val FEATURE = Regex("\\s*\\[g(\\d{1,3})]")
    private val REF = Regex("\\s*\\[(\\d{1,4}(?:\\s*,\\s*\\d{1,4})*)]")
    private val THINK = Regex("<think>[\\s\\S]*?(</think>|$)")

    /** Display text without the [12] markers or any leftover reasoning, plus the referenced catalog numbers in order. */
    fun parse(raw: String): Answer {
        val clean = raw.replace(THINK, "")
        val picks = REF.findAll(clean).flatMap { m -> m.groupValues[1].split(',').mapNotNull { it.trim().toIntOrNull() } }.distinct().toList()
        val features = FEATURE.findAll(clean).mapNotNull { it.groupValues[1].toIntOrNull() }.distinct().toList()
        return Answer(clean.replace(FEATURE, "").replace(REF, "").replace("**", "").trim(), picks, features)
    }
}
