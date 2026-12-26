package com.shittim.arona

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object LlamaEngine {
    init { System.loadLibrary("arona_llama") }
    external fun nativeLoad(path: String, context: Int, layers: Int, flash: Boolean): Boolean
    external fun nativeIsLoaded(): Boolean
    external fun nativeGenerate(prompt: ByteArray, limit: Int, temperature: Float, topK: Int, topP: Float): ByteArray
    external fun nativeAbortGeneration()
    external fun nativeUnload()
    external fun nativeDebugStats(): ByteArray
    var loadedConfig = ""
}

data class Turn(val question: String, val answer: String)

class Chat(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("companion2", 0)
    private val file = File(app.filesDir, "companion.gguf")
    val profile = Profile(app)
    var image: String? = null
    private val regular = mutableListOf<Turn>()
    private val temporary = mutableListOf<Turn>()
    var incognito = false
        private set
    val turns get() = if (incognito) temporary else regular

    fun switchSession() {
        check(!busy)
        engine.close()
        temporary.clear()
        incognito = !incognito
        draft = ""
        image = null
        pending = ""
        status.value = ""
    }

    val stars = mutableListOf<Turn>()
    fun star(turn: Turn) {
        if (incognito) return
        if (!stars.remove(turn)) stars.add(0, turn)
        if (stars.size > 100) stars.removeAt(stars.lastIndex)
        profile.set("stars", encode(stars))
    }

    private fun encode(items: List<Turn>): String {
        val array = JSONArray()
        items.forEach { array.put(JSONArray().put(it.question).put(it.answer)) }
        return array.toString()
    }
    val status = MutableStateFlow("")
    var busy = false
        private set
    var voice = prefs.getBoolean("voice", false)
        set(value) {
            field = value
            prefs.edit().putBoolean("voice", value).apply()
        }
    var pending = ""
    var draft = ""
    var lastSpoken = ""
    private var cancelled = false
    private var job: Job? = null
    private val engine = InferenceClient(app)
    private var completion = ""
    var stats = "Генерация ещё не запускалась"
        private set
    @Volatile private var connection: HttpURLConnection? = null

    init {
        // 3.0 could dispatch GPU work even at zero layers. Start upgraded
        // installations on a clean CPU baseline until Vulkan is explicitly selected.
        if (!prefs.getBoolean("backend31", false)) {
            prefs.edit().putString("gpu","0").putString("flash","false")
                .putString("fallback","false").putBoolean("backend31",true).apply()
        }
        val saved = JSONArray(profile.value("stars", "[]"))
        for (i in 0 until saved.length()) {
            val pair = saved.getJSONArray(i)
            stars.add(Turn(pair.getString(0), pair.getString(1)))
        }
        val history = JSONArray(prefs.getString("history", "[]"))
        for (i in 0 until history.length()) {
            val pair = history.getJSONArray(i)
            turns.add(Turn(pair.getString(0), pair.getString(1)))
        }
    }

    fun ready() = file.isFile
    fun cloud() = prefs.getBoolean("cloud", false)
    fun setting(key: String) = prefs.getString(key, "").orEmpty()
    fun configure(cloud: Boolean, url: String, model: String, key: String, memory: String) {
        prefs.edit().putBoolean("cloud", cloud).putString("url", url.trimEnd('/'))
            .putString("model", model).putString("key", key).putString("memory", memory).apply()
        status.value = ""
    }

    fun saveHistory() {
        if (!incognito) prefs.edit().putString("history", encode(regular)).apply()
    }

    private fun task(label: String, work: suspend () -> Unit) {
        if (busy) return
        busy = true
        completion = ""
        cancelled = false
        status.value = label
        job = viewModelScope.launch {
            var result = ""
            try {
                work()
            } catch (e: Throwable) {
                result = if (cancelled || e is CancellationException) "Остановлено"
                         else e.message ?: "Не удалось выполнить запрос"
            } finally {
                if (pending.isNotEmpty()) draft = pending
                pending = ""
                busy = false
                status.value = result.ifBlank { completion }
            }
        }
    }

    fun stop() {
        cancelled = true
        job?.cancel()
        val active = connection
        viewModelScope.launch(Dispatchers.IO) { active?.disconnect() }
    }

    override fun onCleared() {
        stop()
        engine.close()
    }

    fun install(uri: Uri?) = task("Подготовка модели…") {
        withContext(Dispatchers.IO) {
            val temp = File(app.filesDir, "import.part")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val stream = if (uri != null) app.contentResolver.openInputStream(uri) else {
                    val url = URL("https://huggingface.co/bartowski/gemma-2-2b-it-GGUF/resolve/main/gemma-2-2b-it-Q4_K_M.gguf")
                    val http = open(url)
                    check(http.responseCode == 200) { "Загрузка прервана, HTTP ${http.responseCode}" }
                    http.inputStream
                }
                checkNotNull(stream) { "Файл недоступен" }.use { input ->
                    temp.outputStream().use { out ->
                        val buffer = ByteArray(131072)
                        var total = 0L
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            total += count
                            status.value = "Получено ${total / 1000000} МБ"
                        }
                    }
                }
                val header = temp.inputStream().use { it.readBytesHeader() }
                check(header == "GGUF") { "Выбери модель в формате GGUF" }
                if (uri == null) {
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    check(hash == "e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787") {
                        "Контрольная сумма Gemma не совпала"
                    }
                }
                status.value = "Проверяю модель…"
                ensureActive()
                engine.run(Bundle().apply { putBoolean("validate", true) })
                ensureActive()
                check(temp.renameTo(file)) { "Ошибка сохранения модели" }
            } finally {
                temp.delete()
                connection?.disconnect()
                connection = null
            }
        }
    }

    private fun java.io.InputStream.readBytesHeader(): String {
        val bytes = ByteArray(4)
        return if (read(bytes) == 4) String(bytes) else ""
    }

    private fun open(url: URL): HttpURLConnection {
        require(url.protocol == "https") { "Укажи адрес HTTPS" }
        return (url.openConnection() as HttpURLConnection).apply {
            connection = this
            connectTimeout = 20000
            readTimeout = 90000
        }
    }

    fun send(text: String) {
        if (busy || text.isBlank()) return
        pending = text.trim()
        draft = ""
        val question = pending
        val photo = image
        val system = if (incognito) "Ты Арона. Отвечай кратко по-русски." else profile.prepare(question,photo!=null)
        val context = turns.takeLast(8)
        task("Арона думает…") {
            val answer = withContext(Dispatchers.IO) {
                when {
                    incognito -> local(system, context, question)
                    photo != null -> {
                        check(cloud()) { "Для фото нужен выбранный Vision API" }
                        remote(system, context, question)
                    }
                    !cloud() -> local(system, context, question)
                    else -> try {
                        remote(system, context, question)
                    } catch (e: Exception) {
                        ensureActive()
                        if (!profile.flag("hybrid") || !ready()) throw e
                        status.value = "Облако недоступно · локальная модель"
                        local(system, context, question)
                    }
                }
            }.trim()
            check(answer.isNotEmpty()) { "Пустой ответ. Попробуй более короткий вопрос." }
            image = null
            turns.add(Turn(question, answer))
            if (!incognito) profile.remember(turns.last())
            if (turns.size > 100) turns.removeAt(0)
            pending = ""
            saveHistory()
        }
    }

    fun tuneVulkan() = task("Подготовка Vulkan…") {
        check(ready()) { "Сначала установи GGUF" }
        val prompts = listOf(
            "Сколько будет два плюс два? Ответь цифрой.",
            "Составь подробный план прогулки весной из пяти пунктов. Начни с 1.",
            "Прочитай заметки о поездке. " + (1..10).joinToString(" ") { "День $it. Утром мы шли вдоль реки, а вечером читали книги в парке." } +
                " Перечисли три занятия из заметок и объясни, чем каждое интересно."
        )
        var stable = 0
        var fastest = 0.0
        val reference = mutableMapOf<Int,String>()
        val report = mutableListOf<String>()
        profile.set("gpu",0)
        profile.set("flash",false)
        profile.set("gpuReport","")
        for (layers in listOf(0,4,12,99)) {
            val label = when(layers) { 0 -> "CPU"; 99 -> "Все слои"; else -> "GPU · $layers сл." }
            val speeds = mutableListOf<Double>()
            try {
                for ((i, prompt) in prompts.withIndex()) {
                    status.value = "$label · ${i+1}/3"
                    val answer = local("Отвечай по-русски.", emptyList(), prompt, 64, layers)
                    val data = JSONObject(stats)
                    check(data.getString("backend").startsWith(if(layers==0) "CPU" else "Vulkan") &&
                        data.getInt("tokens")>0 && data.getString("stop_reason") in listOf("eog","max_tokens","end_of_turn","eos","user_turn")
                        && answer.isNotBlank() && !answer.contains('\uFFFD')) { "Неполный ответ" }
                    val normalized = answer.trim().lowercase()
                    val prefix = normalized.take(16)
                    if(layers==0) reference[i] = prefix
                    val matchesCpu = reference[i] == prefix
                    android.util.Log.i("AronaTest","check $layers/$i prefixMatch=$matchesCpu tokens=${data.getInt("tokens")}")
                    when (i) {
                        0 -> check(normalized.length < 60 && Regex("""\b(4|четыре)\b""").containsMatchIn(normalized))
                        1 -> check(data.getInt("tokens") >= 16 && (matchesCpu || listOf("прогул", "парк", "весн", "утр", "маршрут").any { it in normalized }))
                        2 -> check(data.getInt("tokens") >= 16 && (matchesCpu || listOf("рек", "книг", "парк", "чтен", "чита").any { it in normalized }))
                    }
                    speeds.add(data.getDouble("tok_per_sec"))
                    android.util.Log.i("AronaTest","$label pass ${i+1}: ${stats.substringBefore(", \"logs\"")}")
                }
                val median = speeds.sorted()[1]
                if (median > fastest) {
                    stable = layers
                    fastest = median
                    profile.set("gpu", stable)
                }
                report.add("$label · %.1f ток/с".format(median))
                profile.set("gpuReport",report.joinToString("\n"))
                if (layers > 0 && median < 2.0) break
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                android.util.Log.w("AronaTest","Test failed at $layers: ${e.javaClass.simpleName}")
                report.add("$label · ошибка")
                engine.close()
                if(layers!=0) break
            }
        }
        profile.set("gpuReport",report.joinToString("\n"))
        if (fastest == 0.0) error("Тесты не пройдены. Проверь модель и контекст.")
        completion = "Тест завершён · " + if (stable==0) "выбран CPU" else if(stable==99) "все слои на GPU" else "GPU · $stable сл."
    }

    fun testModel() = task("Проверяю локальную генерацию…") {
        val answer = local("Отвечай кратко по-русски.", emptyList(), "Скажи привет.", 24)
        check(answer.isNotBlank()) { "Модель вернула пустой ответ" }
        completion = "Тест пройден · " + answer.trim().take(80)
        android.util.Log.i("AronaTest", "Local generation OK: " + stats.take(200))
    }

    private suspend fun local(system: String, context: List<Turn>, question: String, limit: Int = 384, testLayers: Int? = null): String {
        check(ready()) { "Выбери модель в настройках" }
        val size = profile.number("ctx",4096).coerceIn(2048,8192)
        val layers = testLayers ?: profile.number("gpu").coerceIn(0,99)
        val flash = layers == 0 && profile.flag("flash")
        currentCoroutineContext().ensureActive()
        val prompt = if (profile.flag("qwen")) buildString {
            append("<|im_start|>system\n$system /no_think<|im_end|>\n")
            var room = size - question.length - 900
            context.asReversed().takeWhile {
                room -= it.question.length + it.answer.length
                room >= 0
            }.asReversed().forEach {
                append("<|im_start|>user\n${it.question}<|im_end|>\n<|im_start|>assistant\n${it.answer}<|im_end|>\n")
            }
            append("<|im_start|>user\n$question<|im_end|>\n<|im_start|>assistant\n")
        } else buildString {
            append("<start_of_turn>user\n").append(system).append("\n\n")
            var room = size - question.length - 900
            val recent = context.asReversed().takeWhile {
                room -= it.question.length + it.answer.length
                room >= 0
            }
            for (turn in recent.asReversed()) {
                append(turn.question).append("<end_of_turn>\n<start_of_turn>model\n")
                append(turn.answer).append("<end_of_turn>\n<start_of_turn>user\n")
            }
            append(question).append("<end_of_turn>\n<start_of_turn>model\n")
        }
        val request = Bundle().apply {
            putByteArray("prompt", prompt.toByteArray())
            putInt("size", size)
            putInt("layers", layers)
            putBoolean("flash", flash)
            putInt("limit", limit)
            putFloat("temp", profile.number("temp",100).coerceIn(1,200)/100f)
            putInt("topK", if(testLayers != null) 1 else profile.number("topK",64).coerceIn(1,200))
            putFloat("topP", profile.number("topP",95).coerceIn(1,100)/100f)
        }
        val reply = try {
            engine.run(request).also { result ->
                if (layers > 0) {
                    val metrics = JSONObject(result.getString("stats").orEmpty())
                    check((result.getByteArray("answer")?.size ?: 0) > 0 &&
                        metrics.getString("backend").startsWith("Vulkan") &&
                        metrics.getString("stop_reason") != "error") { "Ошибка ответа Vulkan" }
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (testLayers != null || (layers == 0 && !flash)) throw e
            status.value = "Перезапускаю на CPU…"
            profile.set("gpu", 0)
            profile.set("flash", false)
            completion = "Ускорение отключено после ошибки. Ответ получен на CPU."
            request.putInt("layers", 0)
            request.putBoolean("flash", false)
            engine.run(request)
        }
        stats = reply.getString("stats").orEmpty()
        return String(requireNotNull(reply.getByteArray("answer")), Charsets.UTF_8).trimEnd('\uFFFD')
    }

    private fun remote(system: String, context: List<Turn>, question: String): String {
        val messages = JSONArray()
        fun add(role: String, text: String) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        add("system", system)
        context.forEach {
            add("user", it.question)
            add("assistant", it.answer)
        }
        val photo = image
        if(photo == null) add("user", question) else {
            val content = JSONArray().put(JSONObject().put("type","text").put("text",question))
                .put(JSONObject().put("type","image_url").put("image_url",JSONObject().put("url","data:image/jpeg;base64,$photo")))
            messages.put(JSONObject().put("role","user").put("content",content))
        }
        val body = JSONObject().put("model", setting("model")).put("messages", messages)
        val http = open(URL(setting("url") + "/chat/completions"))
        try {
            http.instanceFollowRedirects = false
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            if (setting("key").isNotBlank()) http.setRequestProperty("Authorization", "Bearer " + setting("key"))
            http.outputStream.use { it.write(body.toString().toByteArray()) }
            check(http.responseCode in 200..299) { "API вернул HTTP ${http.responseCode}" }
            val json = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
            return json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        } finally {
            http.disconnect()
            connection = null
        }
    }
}
