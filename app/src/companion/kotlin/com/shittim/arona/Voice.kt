package com.shittim.arona

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.abs

class Voice(private val context: Context) {
    @Volatile var listening = false
    var playback: MediaPlayer? = null
    private var synth: OfflineTts? = null

    @Synchronized fun generate(text: String, high: Boolean): File {
        val dir=File(context.filesDir,"piper-v1")
        if(!dir.isDirectory) {
            val tmp=File(context.filesDir,"piper-staging")
            ZipInputStream(context.assets.open("piper.zip").buffered()).use { zip ->
                while(true) {
                    val entry=zip.nextEntry ?: break
                    val dest=File(tmp,entry.name)
                    require(dest.canonicalPath.startsWith(tmp.canonicalPath+"/"))
                    if(entry.isDirectory) dest.mkdirs() else {
                        dest.parentFile?.mkdirs()
                        dest.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
            check(tmp.renameTo(dir))
        }
        val model = OfflineTtsVitsModelConfig(model="$dir/ru_RU-irina-medium.onnx",
            tokens="$dir/tokens.txt",dataDir="$dir/espeak-ng-data")
        val tts=synth ?: OfflineTts(null,OfflineTtsConfig(model=OfflineTtsModelConfig(vits=model,numThreads=3))).also { synth=it }
        val audio=tts.generate(text.take(1400),0,if(high) 1.14f else 1f)
        val result=File.createTempFile("arona",".wav",context.cacheDir)
        check(audio.save(result.path))
        return result
    }

    @SuppressLint("MissingPermission")
    suspend fun listen(): String = withContext(Dispatchers.IO) {
        val rate=16000
        val samples=FloatArray(rate*18)
        val buffer=ShortArray(1600)
        val record=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,rate,AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,maxOf(16000,AudioRecord.getMinBufferSize(rate,16,2)))
        var total=0
        var lastSound=0
        try {
            record.startRecording()
            listening=true
            while(listening && total+buffer.size<=samples.size) {
                ensureActive()
                val count=record.read(buffer,0,buffer.size)
                check(count>0) { "Микрофон недоступен" }
                var peak=0
                for(i in 0 until count) {
                    peak=maxOf(peak,abs(buffer[i].toInt()))
                    samples[total++]=buffer[i]/32768f
                }
                if(peak>1100) lastSound=total
                if(total-lastSound > (if(lastSound==0) rate*6 else 21600)) break
            }
        } finally {
            listening=false
            record.release()
        }
        check(lastSound>0) { "Не слышу речи" }
        val whisper=OfflineWhisperModelConfig(encoder="speech/tiny-encoder.int8.onnx",
            decoder="speech/tiny-decoder.int8.onnx",language="ru",task="transcribe")
        val config=OfflineRecognizerConfig(modelConfig=OfflineModelConfig(
            whisper=whisper,tokens="speech/tiny-tokens.txt",numThreads=3))
        val recognizer=OfflineRecognizer(context.assets,config)
        try {
            val stream=recognizer.createStream()
            try {
                stream.acceptWaveform(samples.copyOf(total),rate)
                recognizer.decode(stream)
                recognizer.getResult(stream).text.trim()
            } finally { stream.release() }
        } finally { recognizer.release() }
    }

    fun stop() {
        listening=false
        playback?.release()
        playback=null
    }
    @Synchronized fun release() {
        synth?.release()
        synth=null
    }
}
