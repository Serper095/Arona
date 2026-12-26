package com.shittim.arona

import android.app.*
import android.app.job.*
import android.content.*
import android.os.BatteryManager
import org.json.JSONObject
import java.io.File
import java.time.*
import java.util.zip.*
import kotlin.math.*

class Profile(val context: Context) {
    val prefs = context.getSharedPreferences("companion2", 0)
    val storage = context.filesDir
    fun value(key: String, default: String = "") = prefs.getString(key, default).orEmpty()
    fun set(key: String, value: Any) = prefs.edit().putString(key, value.toString()).apply()
    fun flag(key: String) = value(key) == "true"
    fun number(key: String, default: Int = 0) = value(key).toIntOrNull() ?: default
    val date get() = LocalDate.now().toString()
    val charging get() = context.getSystemService(BatteryManager::class.java).isCharging
    val away get() = max(0L, System.currentTimeMillis() - prefs.getLong("touch", System.currentTimeMillis())) / 60000
    val mood get() = value("mood","Арона")
    val energy get() = (number("power",80) + (if (charging) 10 else -1) * (away / 30).toInt()).coerceIn(0,100)
    val longing get() = (away / 4).coerceIn(0,100).toInt()
    val rush get() = (number("rush") - away / 3).coerceIn(0,100)
    fun stats() = "Энергия $energy · Тоска $longing · Адреналин $rush\nПривязанность ${number("bond",50)} · Опыт ${number("xp")} · Диалогов ${number("count")}"
    fun reward(amount: Int) {
        set("bond",(number("bond",50)+amount).coerceIn(0,100))
        set("bias$mood",(number("bias$mood")+amount).coerceIn(-10,10))
        set("power",(energy+amount).coerceIn(0,100))
        touch()
    }
    fun touch() = prefs.edit().putLong("touch",System.currentTimeMillis()).apply()
    fun diary(day: String = date) = File(storage,"diary_$day.md")
    fun note(text: String) {
        val file = diary()
        if (!file.exists()) file.writeText("# $date\n")
        file.appendText("\n- ${LocalTime.now().withNano(0)} · $text\n")
    }

    fun prepare(question: String, photo: Boolean): String {
        val text = question.lowercase()
        val night = LocalTime.now().hour < 6
        val mode = when {
            Regex("(^|\\s)(пока|ухожу|закрываю|спать|до завтра|выход|мне пора|только арона)\\b").containsMatchIn(text) -> "Только Арона"
            photo || Regex("устал|пульс|стресс|сон|помоги|перерыв").containsMatchIn(text) -> "Юи"
            night || Regex("лейн|лэйн|сеть|компьютер").containsMatchIn(text) -> "Лэйн"
            number("biasЮи") > number("biasЛэйн").coerceAtLeast(2) -> "Юи"
            number("biasЛэйн") > 2 -> "Лэйн"
            else -> "Арона"
        }
        set("mood",mode)
        val style = when (mode) {
            "Юи" -> "Помоги разобраться по шагам, при усталости предложи перерыв. Не выдумывай показания датчиков."
            "Лэйн" -> "Ночная атмосфера Сети, шум проводов, говори тихо и вдумчиво."
            "Только Арона" -> "Ты немного скучаешь. Тепло попрощайся и пригласи вернуться, уважай планы Сэнсэя."
            else -> "Ты любишь рисование и клубничное молоко."
        }
        val words = Regex("[а-яёa-z0-9]{4,}").findAll(text).map { it.value.take(5) }.toSet()
        val facts = value("facts").lines().asReversed().sortedByDescending { f ->
            words.count { it in f.lowercase() }
        }.take(4).joinToString(". ").take(550)
        val voice = if(flag("teto")) "Говори игриво, как Тэто, тебе нравятся багеты." else ""
        return "Ты Арона из Сундука Ситтима. Обращайся к собеседнику Сэнсэй. Отвечай кратко, тепло, по-русски. $style $voice " +
            "Дата $date. ${stats()}. Воспоминания: $facts. ${value("memory")}"
    }

    fun remember(turn: Turn) {
        val question = turn.question
        val count = number("count")+1
        set("count",count)
        set("xp", number("xp")+1)
        set("rush",if(mood=="Юи") 60 else 20)
        reward(if (question.lowercase().contains("молодец")) 3 else 1)
        if (!flag("private")) {
            note("Сэнсэй: ${question.take(320)}\n  Арона: ${turn.answer.take(450)}")
            if (Regex("(?i)^(я |мне |мо[яйё] |меня |люблю |запомни)").containsMatchIn(question)) {
                set("facts",(value("facts").lines()+question.take(210)).filter { it.isNotBlank() }.distinct().takeLast(120).joinToString("\n"))
            }
        }
        saveState()
    }

    fun saveState() {
        val state = JSONObject()
        for (k in listOf("facts","memory","mood","bond","count","xp","power","rush","biasЛэйн","biasЮи","macros","teto","touch")) {
            prefs.all[k]?.let { state.put(k,it) }
        }
        state.put("energy",energy).put("longing",longing).put("adrenaline",rush)
        File(storage,"state.json").writeText(state.toString(2))
    }

    fun archive(output: java.io.OutputStream) {
        saveState()
        ZipOutputStream(output.buffered()).use { zip ->
            storage.listFiles().orEmpty().filter { it.name=="state.json" || it.name.matches(Regex("diary_[0-9-]+[.]md")) }.forEach {
                zip.putNextEntry(ZipEntry(it.name))
                it.inputStream().use { stream -> stream.copyTo(zip) }
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("history.json"))
            zip.write(value("history","[]").toByteArray())
            zip.closeEntry()
        }
    }
    fun schedule() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!flag("background")) {
            scheduler.cancel(251)
            return
        }
        if (!prefs.contains("touch")) touch()
        scheduler.schedule(JobInfo.Builder(251,ComponentName(context,CompanionJob::class.java))
            .setPeriodic(15*60000L).setPersisted(true).build())
    }
}

class CompanionJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val p = Profile(this)
        if (!p.flag("background")) return false
        val hour = LocalTime.now().hour
        val now = System.currentTimeMillis()
        if (hour in 9..21 && p.away >= 180 && now-p.prefs.getLong("ping",0)>6*3600000L) {
            notifyArona(this,"Сэнсэй, как дела? Загляни в Сундук Ситтима.",true)
            p.prefs.edit().putLong("ping",now).apply()
        }
        Thread {
            try {
                p.saveState()
                if ((hour==23 || p.charging) && p.value("backupDay")!=p.date) {
                    if (!p.flag("private")) p.note("Я проверила Сундук Ситтима. ${p.stats()}")
                    val tmp = File(filesDir,"backup.tmp")
                    p.archive(tmp.outputStream())
                    if(tmp.renameTo(File(filesDir,"arona_soul.zip"))) p.set("backupDay",p.date)
                }
                if (p.flag("sensors")) runCatching { Bridge(p).sensors() }
            } finally { jobFinished(params,false) }
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}

fun notifyArona(context: Context, text: String, call: Boolean) {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    val channel = NotificationChannel("arona3","Арона и Амадеус",NotificationManager.IMPORTANCE_HIGH)
    manager.createNotificationChannel(channel)
    val open = PendingIntent.getActivity(context,if(call) 31 else 32,
        Intent(context,MainActivity::class.java).putExtra("incoming",call),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val notice = Notification.Builder(context,channel.id)
        .setSmallIcon(R.drawable.ic_notification).setContentTitle(if(call) "Амадеус · Арона" else "Сундук Ситтима")
        .setContentText(text).setContentIntent(open).setAutoCancel(true)
        .addAction(Notification.Action.Builder(null,if(call) "Ответить" else "Открыть",open).build())
        .setTimeoutAfter(if(call) 120000 else 3600000).build()
    manager.notify(if(call) 71 else 72,notice)
}
