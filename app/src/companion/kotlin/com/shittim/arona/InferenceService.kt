package com.shittim.arona

import android.app.Service
import android.app.Application
import android.content.*
import android.os.*
import android.system.Os
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val RUN = 1
private const val ABORT = 2

// Each backend has its own process. Vulkan's driver may abort on a worker
// thread, which cannot be caught at the JNI boundary.
class VulkanService : InferenceService()

open class InferenceService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val active = AtomicInteger()
    private val gpu get() = this is VulkanService

    override fun onCreate() {
        super.onCreate()
        if (!gpu) {
            Os.setenv("GGML_VK_VISIBLE_DEVICES", "", true)
        } else {
            // Keep the mobile driver on simple compute pipelines.
            for (feature in listOf("F16", "COOPMAT", "COOPMAT2", "INTEGER_DOT_PRODUCT", "MULTI_ADD")) {
                Os.setenv("GGML_VK_DISABLE_$feature", "1", true)
            }
        }
    }

    private val commands by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            val id = message.arg1
            if (message.what == ABORT) {
                if (active.compareAndSet(id, 0)) LlamaEngine.nativeAbortGeneration()
            } else {
                val reply = message.replyTo
                val args = message.data
                active.set(id)
                worker.execute {
                    val result = try {
                        compute(id, args)
                    } catch (e: Throwable) {
                        // A lost Vulkan device stays invalid in the process-wide ggml singleton.
                        // Disconnect just the isolated GPU worker. The UI can bind a fresh one.
                        if (gpu && e.message?.contains("DeviceLost", true) == true &&
                            Application.getProcessName().endsWith(":gpu")) {
                            kotlin.system.exitProcess(0)
                        }
                        Bundle().apply { putString("error", e.message ?: "Ошибка движка") }
                    }
                    active.compareAndSet(id, 0)
                    runCatching { reply.send(Message.obtain().apply { data = result; arg1 = id }) }
                }
            }
            true
        })
    }

    override fun onBind(intent: Intent): IBinder = commands.binder

    private fun compute(id: Int, args: Bundle): Bundle {
        val validate = args.getBoolean("validate")
        val model = File(filesDir, if (validate) "import.part" else "companion.gguf")
        val size = args.getInt("size", 2048)
        val layers = if (gpu) args.getInt("layers") else 0
        val flash = args.getBoolean("flash")
        val resident = gpu && args.getBoolean("resident")
        val key = "${model.name}/${model.lastModified()}/$size/$layers/$flash/$resident"
        if (!LlamaEngine.nativeIsLoaded() || LlamaEngine.loadedConfig != key) {
            check(LlamaEngine.nativeLoad(model.path, size, layers, flash, resident)) {
                "Движок не смог открыть GGUF. Проверь модель и свободную память."
            }
            LlamaEngine.loadedConfig = key
        }
        if (validate) {
            LlamaEngine.nativeUnload()
            return Bundle()
        }
        check(active.get() == id) { "Остановлено" }
        val bytes = LlamaEngine.nativeGenerate(
            requireNotNull(args.getByteArray("prompt")), args.getInt("limit", 384),
            args.getFloat("temp", 1f), args.getInt("topK", 64), args.getFloat("topP", .95f), args.getBoolean("reuse")
        )
        return Bundle().apply {
            putByteArray("answer", bytes)
            putString("stats", String(LlamaEngine.nativeDebugStats()))
        }
    }

    override fun onDestroy() {
        worker.execute { LlamaEngine.nativeUnload() }
        worker.shutdown()
        super.onDestroy()
    }
}

class InferenceClient(private val context: Context) {
    private var connection: ServiceConnection? = null
    private var endpoint: Messenger? = null
    private var usingGpu = false
    private var serial = 0
    private var pending: CompletableDeferred<Bundle>? = null
    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.arg1 == serial) {
            val result = msg.data
            val error = result.getString("error")
            if (error == null) pending?.complete(result)
            else pending?.completeExceptionally(IllegalStateException(error))
        }
        true
    })

    private fun send(args: Bundle) {
        try {
            checkNotNull(endpoint).send(Message.obtain().apply {
                what = RUN
                arg1 = serial
                replyTo = replies
                data = args
            })
        } catch (_: RemoteException) {
            disconnected()
        }
    }

    private fun disconnected() {
        close()
        pending?.completeExceptionally(IllegalStateException("Движок остановился. Уменьши контекст или выбери меньшую модель."))
    }

    private fun bind(gpu: Boolean, args: Bundle) {
        close()
        usingGpu = gpu
        val service = if (gpu) VulkanService::class.java else InferenceService::class.java
        val link = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                endpoint = Messenger(binder)
                if (pending != null) send(args)
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (connection === this) disconnected()
            }
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        check(context.bindService(Intent(context, service), link, Context.BIND_AUTO_CREATE)) {
            "Не удалось запустить движок"
        }
        connection = link
    }

    suspend fun run(args: Bundle): Bundle = withContext(Dispatchers.Main.immediate) {
        check(pending == null)
        val result = CompletableDeferred<Bundle>()
        pending = result
        serial++
        val gpu = args.getInt("layers") > 0
        try {
            if (endpoint == null || usingGpu != gpu) bind(gpu, args) else send(args)
            result.await()
        } finally {
            if (!result.isCompleted) {
                runCatching { endpoint?.send(Message.obtain().apply { what = ABORT; arg1 = serial }) }
                if (endpoint == null) close()
            }
            pending = null
        }
    }

    fun close() {
        connection?.let { context.unbindService(it) }
        connection = null
        endpoint = null
    }
}
