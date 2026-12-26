package com.shittim.arona

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.Locale

internal data class Mode(val layers: Int, val resident: Boolean = false) {
    val label get() = if (layers == 0) "CPU" else "GPU " + (if (layers == 99) "все" else layers.toString()) + if (resident) " + KV" else ""
    val id get() = "$layers-" + if (resident) "kv" else "split"
}

internal class VulkanLab(
    private val app: Application, private val profile: Profile,
    private val display: (String) -> Unit, private val release: () -> Unit,
    private val run: suspend (Mode, String, Int, Boolean) -> Pair<String, String>
) {
    private val power = app.getSystemService(PowerManager::class.java)
    private fun clock() = SystemClock.elapsedRealtime()
    private fun fmt(value: Double) = String.format(Locale.US,"%.2f",value)
    private fun log(text: String) = Log.i("AronaLab",text)
    private val prompts = listOf(
        "Сколько будет два плюс два? Ответь цифрой.",
        "Составь подробный план прогулки весной из пяти пунктов. Начни с 1.",
        "Прочитай заметки о поездке. " + (1..10).joinToString(" ") { "День $it. Утром мы шли вдоль реки, а вечером читали книги в парке." } +
            " Перечисли три занятия из заметок и объясни, чем каждое интересно."
    )
    private val prefixes = mutableMapOf<Int,String>()
    private var peak = 0
    private fun temperature(): Int {
        val battery = app.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val t = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,0) ?: 0
        peak = maxOf(peak,t)
        if (t >= 420 || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
            throw CancellationException("Тест остановлен из-за нагрева")
        if ((battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,100) ?: 100) < 15)
            throw CancellationException("Тест остановлен из-за низкого заряда")
        return t
    }
    private data class Sample(val n: Int, val ms: Long, val prompt: Long) {
        val rate get() = 1000.0 * n / ms.coerceAtLeast(1)
    }
    private suspend fun sample(mode: Mode, i: Int, limit: Int, reuse: Boolean = false): Sample = coroutineScope {
        temperature()
        val guard = launch {
            while (isActive) {
                delay(3000)
                try { temperature() } catch (e: CancellationException) {
                    this@coroutineScope.cancel(e)
                }
            }
        }
        try {
            val (answer,raw) = withTimeoutOrNull(180000) { run(mode,prompts[i],limit,reuse) }
                ?: error("Время ожидания истекло")
            val stats = JSONObject(raw)
            val backend = stats.getString("backend")
            val n = stats.getInt("tokens")
            val pre = stats.getLong("prompt_ms")
            val result = Sample(n,stats.getLong("total_ms") - pre,pre)
            val text = answer.trim().lowercase()
            val prefix = text.take(16)
            if (mode.layers == 0) prefixes[i] = prefix
            if(mode.layers == 0) profile.set("labPrefix$i",prefix.hashCode())
            val match = prefix == prefixes[i] || (prefixes[i] == null && prefix.hashCode() == profile.number("labPrefix$i"))
            val valid = when(i) {
                0 -> text.length < 60 && Regex("""\b(4|четыре)\b""").containsMatchIn(text)
                1 -> n >= 16 && (match || listOf("прогул", "парк", "весн", "утр", "маршрут").any { it in text })
                else -> n >= 16 && (match || listOf("рек", "книг", "парк", "чтен", "чита").any { it in text })
            }
            val device = if(mode.layers==0) backend.startsWith("CPU") else backend.startsWith("Vulkan ") &&
                (backend.substringAfter(" ").toIntOrNull() ?: 0) > 0
            log("sample mode=${mode.id} actual=$backend q=$i n=$n pre=$pre ms=${result.ms} ok=$valid match=$match hit=${stats.optInt("reused")} t=${temperature()}")
            check(device && valid && n>0 && result.ms>0 && text.isNotEmpty() && '\uFFFD' !in text &&
                stats.getString("stop_reason") in listOf("eog","max_tokens","end_of_turn","eos","user_turn")) {
                "Ответ не прошёл проверку"
            }
            result
        } finally { guard.cancel() }
    }

    private fun remember(mode: Mode) {
        profile.prefs.edit().putString("gpu",mode.layers.toString())
            .putString("resident",mode.resident.toString()).putString("flash","false").apply()
    }

    suspend fun compare(): String {
        log("compare start")
        val results = linkedMapOf<Mode, Double>()
        val report = mutableListOf<String>()
        val cpu = Mode(0)
        val modes = listOf(cpu, Mode(99,true), Mode(26,true), Mode(4,true), Mode(4),cpu)
        profile.set("labGpu",0)
        for ((index,m) in modes.withIndex()) {
            try {
                val rows = mutableListOf<Sample>()
                for (i in prompts.indices) {
                    display("Сравнение ${index+1}/${modes.size} · ${m.label} · ${i+1}/3")
                    val r = sample(m,i,64)
                    if(i>0) rows.add(r)
                }
                val rate = rows.sumOf { it.n } * 1000.0 / rows.sumOf { it.ms }
                val previous = results[m]
                results[m] = if(previous==null) rate else (previous+rate)/2
                log("score mode=${m.id} rate=${fmt(rate)} pre=${rows.sumOf { it.prompt }}")
                report.add("${m.label} · ${fmt(rate)} ток/с")
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if(e is CancellationException) throw e
                log("rejected mode=${m.id} reason=${e.javaClass.simpleName}")
                report.add("${m.label} · не прошёл")
                release()
                delay(700)
            }
            profile.set("gpuReport",report.joinToString("\n"))
        }
        val best = results.maxByOrNull { it.value } ?: error("Ни один режим не прошёл проверку")
        val gpu = results.filterKeys { it.layers>0 }.maxByOrNull { it.value }?.key
        if(gpu!=null) {
            profile.set("labGpu",gpu.layers)
            profile.set("labResident",gpu.resident)
        }
        remember(best.key)
        log("compare done best=${best.key.id} gpu=${gpu?.id} peak=$peak")
        return "Выбран ${best.key.label} · ${fmt(best.value)} ток/с"
    }

    suspend fun endurance(full: Boolean): String {
        val layers = if(full) 99 else profile.number("labGpu")
        check(layers>0) { "Сначала запусти сравнение Vulkan" }
        val mode = Mode(layers,full || profile.flag("labResident"))
        val start = clock()
        var count = 0
        var tokens = 0
        var decode = 0L
        var windowStart = start
        var prevN = 0
        var prevMs = 0L
        var paused = 0L
        var promptMs = 0L
        val deadline = start + 30*60000L
        var phase = "Идёт тест"
        var next = 0L
        fun save(): String {
            val seconds = (clock()-start)/1000
            val rate = fmt(1000.0*tokens/decode.coerceAtLeast(1))
            val report = "$phase · ${mode.label}\n$seconds с · $count ответов · $tokens токенов\n$rate ток/с · пик батареи ${peak/10.0} °C\nПаузы ${paused/1000} с · вход ${promptMs/1000} с · генерация ${decode/1000} с"
            profile.set("stressReport",report)
            log("stress mode=${mode.id} sec=$seconds count=$count tokens=$tokens rate=$rate peak=$peak wait=${paused/1000} pre=${promptMs/1000} gen=${decode/1000} phase=$phase")
            return report
        }
        save()
        try {
            while(clock() < deadline) {
                // Temperature broadcasts can lag by a minute. Reduce the duty cycle
                // early and use hysteresis to avoid repeated threshold crossings.
                val t = temperature()
                val cooling = t >= 396 || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
                val pause = when {
                    cooling -> 5000L
                    t >= 390 -> 12000L
                    t >= 383 -> 6500L
                    t >= 377 -> 3000L
                    else -> 0L
                }
                if (pause > 0) {
                    val since = clock()
                    try {
                        do {
                            display("Vulkan · пауза · ${temperature()/10.0} °C · ${(clock()-start)/60000}/30 мин · $count ответов")
                            delay(minOf(pause,(deadline-clock()).coerceAtLeast(0)))
                        } while (cooling && clock() < deadline && (temperature() > 385 ||
                            power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE))
                    } finally {
                        paused += clock()-since
                    }
                    if (clock() >= deadline) break
                    temperature()
                    if (temperature() >= 396 || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) continue
                }
                val i = when(count%8) { 0 -> 0; 3,7 -> 2; else -> 1 }
                display("Vulkan · ${mode.label} · ${(clock()-start)/60000}/30 мин · $count ответов")
                val r = sample(mode,i,128, count%2==1)
                count++
                tokens+=r.n
                decode+=r.ms
                promptMs+=r.prompt
                if (clock()-windowStart >= 300000L || clock()-start >= 1800000L) {
                    val rate = fmt(1000.0*(tokens-prevN)/(decode-prevMs).coerceAtLeast(1))
                    log("window sec=${(clock()-start)/1000} n=${tokens-prevN} rate=$rate temp=${temperature()}")
                    prevN = tokens
                    prevMs = decode
                    windowStart = clock()
                }
                if(clock()-start>=next) {
                    next=clock()-start+30000
                    save()
                }
            }
            check(count >= 8) { "Недостаточно запросов для проверки" }
            phase = "Пройдено"
        } catch(e: Exception) {
            phase = if(e is CancellationException) "Прервано" else "Ошибка"
            if(e !is CancellationException && profile.number("gpu")==mode.layers) remember(Mode(0))
            throw e
        } finally { save() }
        return "Vulkan · $count ответов за 30 минут. Отчёт в настройках"
    }
}
