package com.shittim.arona

import android.app.SearchManager
import android.content.*
import android.media.AudioManager
import android.net.Uri
import android.provider.*
import android.view.KeyEvent
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

class Controls(private val host: MainActivity, private val p: Profile) {
    private val player = mapOf("играй" to KeyEvent.KEYCODE_MEDIA_PLAY, "пауза" to KeyEvent.KEYCODE_MEDIA_PAUSE,
        "дальше" to KeyEvent.KEYCODE_MEDIA_NEXT,"назад" to KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    private val hardware = listOf("телевизор","кондиционер","синий","красный","тёплый","пк","сверни игру","дом","датчики")
    private fun open(intent: Intent) {
        runCatching { host.startActivity(intent) }.onFailure { host.toast("Приложение для действия не найдено") }
    }
    private fun media(code: Int) {
        val audio=host.getSystemService(AudioManager::class.java)
        for(action in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(action,code))
    }
    private fun play(song: String) {
        open(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY,song))
    }
    private fun runActions(actions: List<String>) {
        val supported=hardware+player.keys+listOf("отдых","фокус")
        if(actions.isEmpty() || actions.size>8 || !supported.containsAll(actions)) {
            host.toast("Проверь названия действий. Максимум 8.")
            return
        }
        host.lifecycleScope.launch {
            val result=mutableListOf<String>()
            for(command in actions) {
                try {
                    when(command) {
                        in hardware -> {
                            val response=withContext(Dispatchers.IO) { Bridge(p).run(command) }
                            result.add("$command · ${response.take(220)}")
                        }
                        "отдых","фокус" -> {
                            val relax = command=="отдых"
                            host.window.attributes=host.window.attributes.apply { screenBrightness=if(relax) .25f else -1f }
                            if(relax) media(KeyEvent.KEYCODE_MEDIA_PAUSE)
                            val song=p.value(command)
                            if(song.isNotBlank()) play(song)
                        }
                        else -> media(player.getValue(command))
                    }
                } catch(e: Exception) {
                    result.add("$command · ${e.message}")
                    break
                }
            }
            if(result.isNotEmpty() && !host.isFinishing) host.showText("Устройства",result.joinToString("\n"))
        }
    }

    fun handle(input: String): Boolean {
        val text=input.trim().lowercase().removeSuffix(".").removePrefix("арона, ")
        val macro=p.value("macros").lines().firstOrNull {
            '=' in it && it.substringBefore('=').trim().equals(text,true)
        }
        val timer=Regex("""(?:поставь )?таймер(?: на)? (\d{1,4})(?: мин.*)?""").matchEntire(text)
        val alarm=Regex("""(?:поставь )?будильник(?: на)? (\d{1,2}):(\d{2})""").matchEntire(text)
        when {
            macro!=null -> runActions(macro.substringAfter('=').lowercase().split(',').map { it.trim() })
            text in player || text in hardware || text in listOf("отдых","фокус") -> runActions(listOf(text))
            text.startsWith("включи ") -> play(text.substringAfter("включи "))
            text.startsWith("найди ") -> open(Intent(Intent.ACTION_VIEW,Uri.parse("https://duckduckgo.com/?kp=1&q="+Uri.encode(text.substringAfter("найди ")))))
            text.startsWith("позвони ") -> {
                val query=text.substringAfter("позвони ")
                if(query.matches(Regex("""[+0-9 ()-]+"""))) open(Intent(Intent.ACTION_DIAL,Uri.fromParts("tel",query,null)))
                else open(Intent(Intent.ACTION_SEARCH).setType(ContactsContract.Contacts.CONTENT_TYPE).putExtra(SearchManager.QUERY,query))
            }
            timer!=null -> open(Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH,timer.groupValues[1].toInt().coerceIn(1,1440)*60)
                .putExtra(AlarmClock.EXTRA_MESSAGE,"Арона"))
            alarm!=null -> {
                val h=alarm.groupValues[1].toInt()
                val m=alarm.groupValues[2].toInt()
                if(h<24 && m<60) open(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR,h)
                    .putExtra(AlarmClock.EXTRA_MINUTES,m)) else host.toast("Проверь время")
            }
            text in listOf("голос тэто","голос ароны") -> {
                p.set("teto",text.endsWith("тэто"))
                host.toast("Выбран $text")
            }
            text.startsWith("запомни команду ") && '=' in text -> {
                val line=text.removePrefix("запомни команду ")
                p.set("macros",line+"\n"+p.value("macros"))
                host.toast("Макрос сохранён")
            }
            else -> return false
        }
        return true
    }
    fun devices() {
        val list=(hardware+player.keys+listOf("отдых","фокус")).toTypedArray()
        AlertDialog.Builder(host).setTitle("Управление").setItems(list) { _, i -> handle(list[i]) }.show()
    }
}
