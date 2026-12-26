package com.shittim.arona

import android.net.Uri
import java.net.*
import org.json.JSONObject

class Bridge(private val profile: Profile) {
    private fun request(url: String, payload: JSONObject? = null, pc: Boolean = false): String {
        val uri = URL(url)
        val local = uri.host.matches(Regex("""(192\.168|10\.\d{1,3}|172\.(1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}"""))
        require((uri.protocol=="https" || (uri.protocol=="http" && local)) && uri.userInfo==null) {
            "Укажи HTTPS или локальный адрес 192.168.x.x"
        }
        val http = uri.openConnection() as HttpURLConnection
        try {
            http.connectTimeout=5000
            http.readTimeout=8000
            http.instanceFollowRedirects=false
            if(pc) {
                val token = profile.value("pcToken")
                require(token.isNotBlank()) { "Введи токен PC Agent" }
                http.setRequestProperty("X-Arona-Token", token)
            }
            if(payload!=null) {
                http.requestMethod="POST"
                http.doOutput=true
                http.setRequestProperty("Content-Type","application/json")
                http.outputStream.use { it.write(payload.toString().toByteArray()) }
            }
            check(http.responseCode in 200..299) { "HTTP ${http.responseCode}" }
            return http.inputStream.bufferedReader().use { it.readText().take(5000) }
        } finally { http.disconnect() }
    }

    private val esp get() = profile.value("esp").trimEnd('/')
    fun sensors(): String {
        val data=JSONObject(request("$esp/status"))
        val report=listOf("temperature","humidity","co2","presence","door","deauth","steps","pulse","sleep")
            .filter { data.has(it) }.joinToString(" · ") { "$it: ${data.opt(it)}" }
        val event = when {
            data.optBoolean("deauth") -> "Контроллер сообщил о разрывах связи Wi-Fi"
            data.optBoolean("door") -> "Сработал датчик двери"
            data.optInt("co2")>1200 -> "Сэнсэй, может, проветрим комнату?"
            data.optBoolean("presence") -> "Добро пожаловать, Сэнсэй!"
            else -> ""
        }
        if(event.isNotEmpty() && event!=profile.value("event")) {
            notifyArona(profile.context,event,false)
            if(!profile.flag("private")) profile.note(event)
            if(data.optBoolean("deauth")) profile.set("rush",100)
        }
        profile.set("event",event)
        profile.set("readings",report)
        return report.ifBlank { "Нет показаний" }
    }
    fun run(command: String): String {
        return when(command) {
            "датчики" -> sensors()
            "дом" -> request(profile.value("home"),JSONObject().put("mood",profile.mood))
            "пк","сверни игру" -> request(profile.value("pc").trimEnd('/')+"/action",
                JSONObject().put("cmd", if(command=="пк") "ping" else "pc_minimize_game"),true)
            "телевизор" -> request("$esp/cmd?cmd=ir&ir=tv_power")
            "кондиционер" -> request("$esp/cmd?cmd=ir&ir=ac_power")
            "синий","красный","тёплый" -> {
                val color=when(command) { "синий" -> "blue"; "красный" -> "red"; else -> "warm" }
                request("$esp/cmd?cmd=led&led=$color")
            }
            else -> error("Неизвестная команда")
        }.ifBlank { "Готово" }
    }
}
