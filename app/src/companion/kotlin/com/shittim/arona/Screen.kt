package com.shittim.arona

import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket

class Screen(private val host: MainActivity, private val profile: Profile) {
    private var server: ServerSocket? = null
    private var job: Job? = null
    private var dialog: AlertDialog? = null

    fun close() {
        job?.cancel()
        server?.close()
        dialog?.dismiss()
        dialog=null
    }

    fun show() {
        val token=profile.value("pcToken")
        val address=Uri.parse(profile.value("pc")).host
        if(token.length<12 || address.isNullOrBlank()) {
            host.toast("Введи адрес ПК и общий токен от 12 символов в подключениях")
            return
        }
        val view=ImageView(host).apply { adjustViewBounds=true }
        dialog=AlertDialog.Builder(host).setTitle("Экран ПК · :5050")
            .setMessage("Ожидаю JPEG от $address на /screen_frame. Приём активен только в этом окне.")
            .setView(view).setNegativeButton("Остановить",null).setOnDismissListener { close() }.show()
        job=host.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    ServerSocket(5050).use { listener ->
                        server=listener
                        while(isActive) {
                            val bytes=runCatching {
                                listener.accept().use { socket ->
                                    require(socket.inetAddress.hostAddress==address)
                                    readFrame(socket,token)
                                }
                            }.getOrNull() ?: continue
                            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                            if(bounds.outWidth !in 1..2560 || bounds.outHeight !in 1..2560) continue
                            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: continue
                            withContext(Dispatchers.Main) {
                                dialog?.setMessage("Кадр с ПК · ${java.time.LocalTime.now().withNano(0)}")
                                view.setImageBitmap(bitmap)
                            }
                        }
                    }
                }
            } catch(e: Exception) {
                if(isActive) host.toast("Экран ПК: ${e.message}")
            }
        }
    }

    private fun readFrame(socket: Socket, token: String): ByteArray {
        socket.soTimeout=5000
        val input=DataInputStream(socket.getInputStream().buffered())
        fun line(): String = buildString {
            while(length<2048) {
                val ch=input.readUnsignedByte()
                if(ch==10) return@buildString
                if(ch!=13) append(ch.toChar())
            }
            error("header")
        }
        require(line().startsWith("POST /screen_frame HTTP/1."))
        val headers=mutableMapOf<String,String>()
        for(i in 0..32) {
            val header=line()
            if(header.isEmpty()) break
            headers[header.substringBefore(':').lowercase()]=header.substringAfter(':').trim()
        }
        require(headers["x-arona-token"]==token && headers["content-type"]=="image/jpeg")
        val size=headers["content-length"]?.toIntOrNull() ?: error("size")
        require(size in 3..2500000)
        val data=ByteArray(size)
        input.readFully(data)
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
        return data
    }
}
