package com.shittim.arona

import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.json.*

fun Profile.recover(uri: Uri) {
    val items=mutableMapOf<String,String>()
    var total=0
    val stream=checkNotNull(context.contentResolver.openInputStream(uri))
    ZipInputStream(stream.buffered()).use { zip ->
        while(true) {
            val entry=zip.nextEntry ?: break
            require(items.size < 5000 && entry.name.matches(Regex("""state\.json|history\.json|diary_\d{4}-\d{2}-\d{2}\.md""")))
            val bytes=ByteArrayOutputStream()
            val block=ByteArray(8192)
            while(true) {
                val n=zip.read(block)
                if(n<0) break
                total+=n
                require(total<=16000000)
                bytes.write(block,0,n)
            }
            items[entry.name]=bytes.toString("UTF-8")
        }
    }
    val state=JSONObject(items.getValue("state.json"))
    val history=JSONArray(items.getValue("history.json"))
    require(history.length()<=100)
    for(i in 0 until history.length()) {
        val pair=history.getJSONArray(i)
        require(pair.length()==2 && pair.get(0) is String && pair.get(1) is String)
    }
    val previous=File(storage,"before_restore.zip")
    archive(previous.outputStream())
    val editor=prefs.edit()
    for(key in listOf("facts","memory","mood","bond","count","xp","power","rush","biasЛэйн","biasЮи","teto")) {
        if(state.has(key)) editor.putString(key,state.getString(key)) else editor.remove(key)
    }
    for((name,body) in items) {
        if(name.startsWith("diary_") && !File(storage,name).exists()) {
            val tmp=File(storage,"restore.part")
            tmp.writeText(body)
            check(tmp.renameTo(File(storage,name)))
        }
    }
    check(editor.putString("history",history.toString()).commit())
}
