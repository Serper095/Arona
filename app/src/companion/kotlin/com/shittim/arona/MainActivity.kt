package com.shittim.arona

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.*
import android.app.WallpaperManager
import android.os.*
import android.view.*
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import android.media.MediaPlayer
import kotlinx.coroutines.*
import java.io.File
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private val profile by lazy { chat.profile }
    private val screen by lazy { Screen(this,profile) }
    private val importer=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !chat.busy) AlertDialog.Builder(this).setTitle("Восстановить капсулу?")
            .setMessage("Текущая история и профиль будут заменены. Дневник дополнится отсутствующими днями. Подключения и макросы сохранятся.")
            .setPositiveButton("Восстановить") { _,_ ->
                lifecycleScope.launch {
                    runCatching { withContext(Dispatchers.IO) { profile.recover(uri) } }
                        .onSuccess {
                            chat.turns.clear()
                            val history=org.json.JSONArray(profile.value("history","[]"))
                            for(i in 0 until history.length()) {
                                val row=history.getJSONArray(i)
                                chat.turns.add(Turn(row.getString(0),row.getString(1)))
                            }
                            chat.lastSpoken=chat.turns.lastOrNull()?.answer.orEmpty()
                            lastCount=chat.turns.size
                            render()
                            toast("Капсула восстановлена")
                        }.onFailure { toast("Ошибка восстановления архива") }
                }
            }.setNegativeButton("Отмена",null).show()
    }
    private val controls by lazy { Controls(this,profile) }
    private val voiceEngine by lazy { Voice(applicationContext) }
    private lateinit var avatar: Avatar
    private var dock = false
    private var recording: Job? = null
    private var speechJob: Job? = null
    private val ui by lazy { SettingsUi(this) }
    private val chat by lazy { ViewModelProvider(this)[Chat::class.java] }
    private val accent = Color.parseColor("#8CE8F7")
    private val muted = Color.parseColor("#B0C2DC")
    private val ink = Color.parseColor("#10233C")
    private val surface = Color.parseColor("#192941")
    private lateinit var input: EditText
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var send: Button
    private lateinit var info: TextView
    private lateinit var mode: TextView
    private var tts: TextToSpeech? = null
    private var speechReady = false
    private var lastCount = 0

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) chat.install(it)
    }
    private val speech = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        it.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { words ->
            input.setText(words)
            input.setSelection(words.length.coerceAtMost(input.length()))
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun box(horizontal: Boolean = false) = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.START
    }
    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(20).toFloat()
    }
    private fun label(value: String, size: Int = 16, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        textSize = 15f
        setTextColor(if (primary) ink else accent)
        background = rounded(if (primary) accent else surface)
        setPadding(dp(13), dp(9), dp(13), dp(9))
        setOnClickListener { action() }
    }
    private fun field(value: String, hintText: String, limit: Int = 2000) = EditText(this).apply {
        hint = hintText
        filters = arrayOf(InputFilter.LengthFilter(limit))
        setText(value)
        textSize = 16f
        setHintTextColor(muted)
        setTextColor(Color.WHITE)
        background = rounded(surface)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        maxLines = 5
    }
    private fun LinearLayout.gap(height: Int = 12) = addView(Space(context), dp(height), dp(height))
    private fun message(text: String, mine: Boolean = false) {
        val bubble = label(text, 16, if (mine) ink else Color.WHITE).apply {
            background = rounded(if (mine) accent else surface)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        messages.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            marginStart = if (mine) dp(36) else 0
            marginEnd = if (mine) 0 else dp(36)
            bottomMargin = dp(12)
        })
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (chat.incognito) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val root = box()
        setContentView(root)
        val header = box(true)
        header.addView(ImageView(this).apply { setImageResource(R.drawable.arona) }, dp(48), dp(48))
        header.gap()
        mode = label("", 13, muted)
        header.addView(box().apply {
            addView(label("Арона", 23).apply { setTypeface(typeface, Typeface.BOLD) })
            addView(mode)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(button("Настройки") { menu() })
        root.addView(header, -1, -2)
        root.gap()
        avatar=Avatar(this)
        root.addView(avatar,-1,dp(156))
        root.gap(6)
        messages = box()
        scroll = ScrollView(this).apply { addView(messages, -1, -2) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        info = label("", 14, muted)
        info.setPadding(0, dp(8), 0, dp(8))
        root.addView(info)
        input = field(chat.draft, "Сообщение…")
        input.isSaveEnabled = false
        input.imeOptions = input.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        input.doAfterTextChanged { chat.draft = it.toString() }
        send = button("Отправить", true) {
            when {
                chat.busy -> chat.stop()
                !chat.incognito && chat.image==null && controls.handle(input.text.toString()) -> input.setText("")
                !chat.cloud() && !chat.ready() -> settings()
                else -> chat.send(input.text.toString())
            }
        }
        val composer = box(true)
        composer.addView(button("Микр.") { listen() })
        composer.gap(6)
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        composer.gap(6)
        composer.addView(send)
        root.addView(composer, -1, -2)
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                speechReady = (tts?.setLanguage(Locale("ru", "RU")) ?: -1) >= 0
            }
        }
        lastCount = chat.turns.size
        chat.lastSpoken = chat.turns.lastOrNull()?.answer.orEmpty()
        lifecycleScope.launch { chat.status.collect { render() } }
        avatar.setOnLongClickListener { toggleDock(); true }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(area.left + dp(16), area.top + dp(12), area.right + dp(16), area.bottom + dp(12))
            avatar.visibility=if(insets.isVisible(WindowInsetsCompat.Type.ime()) || (!dock && resources.configuration.screenHeightDp<480)) View.GONE else View.VISIBLE
            insets
        }
        profile.schedule()
        if(profile.flag("autoDock") && profile.charging) toggleDock()
        if(intent.action==Intent.ACTION_SEND) intent.getParcelableExtra(Intent.EXTRA_STREAM,Uri::class.java)?.let { attach(it) }
        if(intent.getBooleanExtra("incoming",false)) incoming()
        if(intent.action==Intent.ACTION_ASSIST) input.requestFocus()
    }

    private var beforeStress: Float? = null
    private fun render() {
        if (chat.longTest && beforeStress == null) {
            val p = window.attributes
            beforeStress = p.screenBrightness
            p.screenBrightness = 0.12f
            window.attributes = p
        } else if (!chat.longTest && beforeStress != null) {
            val p = window.attributes
            p.screenBrightness = beforeStress!!
            window.attributes = p
            beforeStress = null
        }
        info.keepScreenOn = chat.testing
        mode.text = when {
            chat.incognito -> "Временный чат · локально"
            chat.cloud() -> "Облако · " + chat.setting("model")
            chat.ready() -> if (profile.number("gpu")>0) "Vulkan · запрос ${profile.number("gpu")} сл." else "На устройстве · CPU"
            else -> "Модель не выбрана"
        }
        avatar.portrait.mood=profile.mood
        info.text = if(chat.status.value.isEmpty() && chat.image!=null) "Фото прикреплено · нажми, чтобы убрать" else chat.status.value
        info.setOnClickListener { if(!chat.busy && chat.image!=null) { chat.image=null; render() } }
        send.text = if (chat.busy) "Стоп" else "Отправить"
        input.isEnabled = !chat.busy
        if (input.text.toString() != chat.draft) {
            input.setText(chat.draft)
            input.setSelection(input.length())
        }
        if (chat.busy && chat.pending.isEmpty() && messages.childCount > 0) return
        messages.removeAllViews()
        if (chat.turns.isEmpty() && chat.pending.isEmpty()) {
            messages.gap(28)
            messages.addView(label("Привет, Сэнсэй!", 28, accent))
            messages.gap()
            if (!chat.ready() && !chat.cloud()) {
                messages.addView(label("Для первого разговора загрузи Gemma по Wi-Fi или выбери файл GGUF. Для облачного чата укажи API в настройках.", 16, muted))
                messages.gap(20)
                messages.addView(button("Загрузить Gemma · 1,71 ГБ", true) { download() }, -1, -2)
                messages.gap()
                messages.addView(button("Выбрать файл GGUF") { choose() }, -1, -2)
            } else messages.addView(label("Сундук Ситтима на связи. Как прошёл твой день?", 17, muted))
        }
        chat.turns.forEach { turn ->
            message(turn.question, true)
            message(turn.answer)
            if (!chat.incognito) {
                val bubble = messages.getChildAt(messages.childCount-1)
                bubble.setOnClickListener { answerActions(turn) }
            }
        }
        if (chat.pending.isNotEmpty()) message(chat.pending, true)
        val answer = chat.turns.lastOrNull()?.answer.orEmpty()
        if (!chat.incognito && chat.voice && answer.isNotEmpty() && (answer != chat.lastSpoken || lastCount < chat.turns.size)) {
            speak(answer)
        }
        lastCount = chat.turns.size
        chat.lastSpoken = answer
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private fun choose() {
        if (!chat.busy) picker.launch(arrayOf("*/*"))
    }
    private fun download() {
        if (chat.busy) return
        AlertDialog.Builder(this).setTitle("Gemma 2 · 2B")
            .setMessage("Скачать 1,71 ГБ с Hugging Face? Оставь приложение открытым до завершения. Успешная загрузка заменит текущую модель.")
            .setPositiveButton("Скачать") { _, _ -> chat.install(null) }
            .setNegativeButton("Отмена", null).show()
    }

    private fun settings() {
        if (chat.incognito) return toast("Сначала закрой временный чат")
        if (chat.busy) return toast("Сначала останови текущую задачу")
        val panel = box()
        panel.setPadding(dp(20), dp(12), dp(20), dp(12))
        lateinit var window: android.app.Dialog
        fun toggle(title: String, initial: Boolean) = ui.toggle(panel,title,initial)
        val voice = toggle("Читать ответы вслух", chat.voice)
        val memory = field(chat.setting("memory"), "Что мне помнить о тебе?", 500)
        panel.gap()
        panel.addView(memory, -1, -2)
        val cloud = toggle("Облачный чат", chat.cloud())
        val api = box()
        api.gap()
        api.addView(label("Сообщения, контекст и заметка уйдут выбранному провайдеру. Ключ хранится в данных приложения.", 13, muted))
        val url = field(chat.setting("url"), "https://…/v1")
        val model = field(chat.setting("model"), "Название модели API")
        val key = field(chat.setting("key"), "Ключ API").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        for (item in listOf(url, model, key)) {
            api.gap(6)
            api.addView(item, -1, -2)
        }
        panel.addView(api, -1, -2)
        val local = box()
        local.gap()
        local.addView(label(if (chat.ready()) "Локальная модель установлена" else "Для локального чата нужна Gemma 2", 14, muted))
        local.gap()
        local.addView(button("Загрузить Gemma · 1,71 ГБ") { window.dismiss(); download() }, -1, -2)
        local.gap()
        local.addView(button("Выбрать GGUF вместо текущей") { window.dismiss(); choose() }, -1, -2)
        panel.addView(local, -1, -2)
        fun update() {
            api.visibility = if (cloud.isChecked) View.VISIBLE else View.GONE
            local.visibility = if (cloud.isChecked) View.GONE else View.VISIBLE
        }
        cloud.setOnCheckedChangeListener { _, _ -> update() }
        update()
        panel.gap()
        panel.addView(button("Очистить историю") {
            AlertDialog.Builder(this).setMessage("Удалить историю чата? Дневник и факты сохранятся.")
                .setPositiveButton("Удалить") { _, _ ->
                    chat.turns.clear()
                    chat.saveHistory()
                    tts?.stop()
                    window.dismiss()
                    render()
                }.setNegativeButton("Отмена", null).show()
        }, -1, -2)
        window = ui.page("Чат, модель и API",panel) {
            val base = url.text.toString().trim()
            if (cloud.isChecked && (!base.startsWith("https://") || model.text.isBlank())) {
                toast("Укажи адрес HTTPS и название модели")
                return@page false
            }
            chat.voice = voice.isChecked
            if (!chat.voice) tts?.stop()
            chat.configure(cloud.isChecked, base, model.text.toString().trim(), key.text.toString().trim(), memory.text.toString())
            render()
            true
        }
        window.show()
    }



    private val permissions=registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if(allowed) listen() else toast("Нет доступа к микрофону")
    }
    private val notices=registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if(!granted) toast("Уведомления отключены")
    }
    private val photoPicker=registerForActivityResult(ActivityResultContracts.GetContent()) { it?.let { uri -> attach(uri) } }
    private val camera=registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { it?.let { bitmap -> attachBitmap(bitmap) } }
    private val export=registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if(uri!=null) lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) {
                profile.archive(checkNotNull(contentResolver.openOutputStream(uri)))
            } }.onSuccess { toast("Капсула сохранена") }.onFailure { toast("Ошибка записи") }
        }
    }

    private fun attach(uri: Uri) {
        if(uri.scheme!="content") return
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver,uri)) { decoder, meta, _ ->
                        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize(maxOf(1,maxOf(meta.size.width,meta.size.height)/960))
                    }
                }
            }.onSuccess { attachBitmap(it) }.onFailure { toast("Не удалось открыть изображение") }
        }
    }
    private fun attachBitmap(bitmap: Bitmap) {
        if (chat.incognito) return toast("Фото недоступны во временном чате")
        if (!chat.cloud()) {
            showText("Зрение","Для анализа фото включи облачный чат с поддержкой изображений. Выбери фото повторно после настройки.")
            return
        }
        val preview=ImageView(this).apply { setImageBitmap(bitmap); adjustViewBounds=true; maxHeight=dp(300) }
        AlertDialog.Builder(this).setTitle("Прикрепить к следующему запросу?").setView(preview)
            .setMessage("При отправке фото получит ${chat.setting("url")}")
            .setPositiveButton("Прикрепить") { _, _ ->
                val out=java.io.ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG,85,out)
                chat.image=android.util.Base64.encodeToString(out.toByteArray(),android.util.Base64.NO_WRAP)
                render()
            }.setNegativeButton("Отмена",null).show()
    }

    private fun sketch() {
        val bitmap=Bitmap.createBitmap(1000,1000,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=ink; strokeCap=Paint.Cap.ROUND }
        val view=object: View(this) {
            var x0=0f
            var y0=0f
            override fun onDraw(c: Canvas) { c.drawBitmap(bitmap,null,Rect(0,0,width,height),null) }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                val x=e.x*1000/width
                val y=e.y*1000/height
                pen.strokeWidth=3f+6f*e.pressure
                if(e.action==MotionEvent.ACTION_DOWN) { x0=x; y0=y }
                canvas.drawLine(x0,y0,x,y,pen)
                x0=x
                y0=y
                invalidate()
                return true
            }
        }
        val frame=android.widget.FrameLayout(this)
        val size=(resources.displayMetrics.widthPixels*.8f).toInt().coerceAtMost(dp(360))
        frame.addView(view,android.widget.FrameLayout.LayoutParams(size,size,Gravity.CENTER))
        AlertDialog.Builder(this).setTitle("Блокнот S Pen").setView(frame)
            .setPositiveButton("Сохранить") { _,_ ->
                val values=ContentValues().apply {
                    put("display_name","Arona-${System.currentTimeMillis()}.png")
                    put("mime_type","image/png")
                    put("relative_path","Pictures/Arona")
                }
                runCatching {
                    val uri=checkNotNull(contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values))
                    checkNotNull(contentResolver.openOutputStream(uri)).use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                    toast("Сохранено в Pictures/Arona")
                    if(chat.cloud()) attachBitmap(bitmap)
                }.onFailure { toast("Ошибка сохранения") }
            }.setNegativeButton("Отмена",null).show()
    }

    private fun listen() {
        if(recording?.isActive==true) { voiceEngine.listening=false; return }
        if(chat.busy) return
        if(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            permissions.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceEngine.stop()
        tts?.stop()
        speechJob?.cancel()
        avatar.portrait.speaking=false
        recording=lifecycleScope.launch {
            info.text="Слушаю · нажми «Микр.» для завершения"
            try {
                val words=voiceEngine.listen()
                info.text=""
                input.setText(words)
                input.setSelection(input.length())
                if(dock && profile.flag("dialog") && words.isNotBlank() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    if(!chat.cloud() && chat.ready()) chat.send(words)
                }
            } catch(e: Exception) { info.text=e.message }
        }
    }

    private fun speak(text: String) {
        speechJob?.cancel()
        voiceEngine.stop()
        val high=profile.flag("teto")
        if(profile.flag("systemVoice")) {
            tts?.setPitch(if(high) 1.4f else 1.05f)
            if(speechReady) tts?.speak(text.take(3800),TextToSpeech.QUEUE_FLUSH,null,"reply")
            else toast("Системный голос недоступен")
            return
        }
        speechJob=lifecycleScope.launch {
            try {
                val file=withContext(Dispatchers.IO) { voiceEngine.generate(text,high) }
                voiceEngine.playback=MediaPlayer().apply {
                    setDataSource(file.path)
                    prepare()
                    if(high) playbackParams=playbackParams.setPitch(1.25f)
                    setOnCompletionListener {
                        avatar.portrait.speaking=false
                        voiceEngine.stop()
                        file.delete()
                        if(dock && profile.flag("dialog") && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) listen()
                    }
                    avatar.portrait.speaking=true
                    start()
                }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { toast("Piper: ${e.message}") }
        }
    }

    private fun incoming() {
        AlertDialog.Builder(this).setTitle("Амадеус · Арона")
            .setMessage("Сэнсэй, есть минутка поговорить?")
            .setPositiveButton("Ответить") { _,_ ->
                if(!dock) toggleDock()
                listen()
            }.setNegativeButton("Позже",null).show()
    }
    private fun toggleDock() {
        dock=!dock
        window.decorView.keepScreenOn=dock
        avatar.layoutParams=avatar.layoutParams.apply {
            height=if(dock) (resources.displayMetrics.heightPixels*.45).toInt() else dp(156)
        }
        avatar.visibility=View.VISIBLE
        avatar.portrait.scale=if(dock) .72f else 1f
        if(!dock) voiceEngine.listening=false
    }

    fun showText(title: String, body: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("Закрыть",null).show()
    }
    private fun answerActions(turn: Turn) {
        val bookmark = if (turn in chat.stars) "Убрать из избранного" else "В избранное"
        AlertDialog.Builder(this).setItems(arrayOf(bookmark, "Прочитать вслух", "Повторить вопрос")) { _, action ->
            when (action) {
                0 -> {
                    chat.star(turn)
                    toast(if (turn in chat.stars) "Сохранено в избранном" else "Убрано из избранного")
                }
                1 -> speak(turn.answer)
                2 -> if (!chat.busy) input.setText(turn.question)
            }
        }.show()
    }

    private fun favorites() {
        val panel = box()
        panel.setPadding(dp(18),dp(10),dp(18),dp(24))
        val filter = field("", "Поиск по вопросам и ответам")
        panel.addView(filter,-1,-2)
        val results = box()
        panel.addView(results,-1,-2)
        fun refresh() {
            results.removeAllViews()
            val query = filter.text.toString().trim()
            for (turn in chat.stars) {
                if (!turn.question.contains(query,true) && !turn.answer.contains(query,true)) continue
                results.gap(16)
                results.addView(label(turn.question,16,accent))
                results.gap(6)
                results.addView(label(turn.answer).apply { setTextIsSelectable(true) })
                results.gap()
                val actions=box(true)
                actions.addView(button("Озвучить") { speak(turn.answer) })
                actions.gap()
                actions.addView(button("Убрать") { chat.star(turn); refresh() })
                results.addView(actions)
            }
            if (results.childCount==0) {
                results.gap(20)
                results.addView(label(if (chat.stars.isEmpty()) "Коснись ответа в чате и выбери «В избранное»." else "Совпадений нет",16,muted))
            }
        }
        filter.doAfterTextChanged { refresh() }
        refresh()
        ui.page("Избранное",panel).show()
    }

    private fun temporaryChat() {
        if (chat.busy) return toast("Сначала заверши генерацию")
        if (!chat.ready()) return toast("Выбери локальную модель GGUF")
        val leaving = chat.incognito
        AlertDialog.Builder(this)
            .setTitle(if (leaving) "Закрыть временный чат?" else "Временный чат")
            .setMessage(if (leaving) "Временные сообщения будут удалены." else
                "Только локальная модель. Переписка не попадает в историю, дневник и память. Для выхода открой этот пункт повторно.")
            .setPositiveButton(if(leaving) "Закрыть" else "Начать") { _,_ ->
                voiceEngine.stop()
                speechJob?.cancel()
                recording?.cancel()
                tts?.stop()
                avatar.portrait.speaking=false
                chat.switchSession()
                if (chat.incognito) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                lastCount=chat.turns.size
                chat.lastSpoken=chat.turns.lastOrNull()?.answer.orEmpty()
                render()
            }.setNegativeButton("Отмена",null).show()
    }

    private fun menu() {
        val sections=linkedMapOf<String,()->Unit>(
            "Чат, модель и API" to { settings() },
            "Генерация" to { editGroup(0) },
            "Автотест Vulkan" to {
                if (chat.busy) toast("Идёт генерация") else AlertDialog.Builder(this)
                    .setTitle("Проверка Vulkan")
                    .setMessage("Сравнение выберет самый быстрый режим CPU или GPU без Flash Attention. Длинный тест проверяет лучший GPU за 30 минут. Экран останется включённым. При нагреве тест остановится. Отчёт в настройках генерации.")
                    .setPositiveButton("Запустить") { _,_ -> chat.tuneVulkan() }
                    .setNeutralButton("30 минут") { _,_ ->
                        AlertDialog.Builder(this).setTitle("Нагрузка Vulkan")
                            .setMessage("30 минут с паузами для охлаждения. При 39,6 °C тест ждёт остывания, при 42 °C останавливается. Яркость окна временно снизится. Не закрывай приложение. Для остановки нажми «Стоп».")
                            .setPositiveButton("Лучший GPU") { _,_ -> chat.tuneVulkan(stress=true) }
                            .setNeutralButton("Все слои") { _,_ -> chat.tuneVulkan(stress=true, full=true) }
                            .setNegativeButton("Отмена",null).show()
                    }
                    .setNegativeButton("Отмена",null).show()
            },
            "Проверить генерацию" to { if(chat.busy) toast("Идёт генерация") else chat.testModel() },
            "Голос и фоновый режим" to { editGroup(1) },
            "Память и характер" to { editGroup(2) },
            "Избранное" to { if(!chat.incognito) favorites() else toast("Вернись в основной чат") },
            "Временный чат" to { temporaryChat() },
            "Дневник" to { diary() },
            "Капсула памяти · ZIP" to { export.launch("arona_soul_${profile.date}.zip") },
            "Блокнот S Pen" to { sketch() },
            "Фото из галереи" to { photoPicker.launch("image/*") },
            "Камера" to { camera.launch(null) },
            "Команды и макросы" to { editGroup(3) },
            "Управление" to { controls.devices() },
            "Восстановить из ZIP" to { if(!chat.busy && !chat.incognito) importer.launch(arrayOf("application/zip","application/x-zip-compressed")) },
            "Экран ПК" to { screen.show() },
            "Подключения" to { editGroup(4) },
            "Док-режим · вкл / выкл" to { toggleDock() },
            "Амадеус · тест вызова" to { incoming() },
            "Живые обои" to {
                startActivity(Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                    .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,ComponentName(this,AronaWallpaper::class.java)))
            },
            "Цифровой помощник" to { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) },
            "Батарея и разрешения" to { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName"))) },
            "Диагностика" to {
                val stats=chat.stats
                showText("Сундук Ситтима","$stats\n${profile.stats()}\n${profile.value("readings")}\nРежим: ${profile.mood}")
            }
        )
        ui.menu(sections, {
            when {
                chat.incognito -> "Временный чат"
                chat.cloud() -> "Облачный чат"
                !chat.ready() -> "Выбери модель"
                profile.number("gpu")>0 -> "Vulkan · ${profile.number("gpu")} сл."
                else -> "Локально · CPU"
            }
        }, {
            if (chat.incognito) "Хранится только в памяти" else if (chat.cloud()) chat.setting("model").take(22)
            else "Контекст ${profile.number("ctx",4096)} · v3.3"
        })
    }

    private fun diary() {
        val days=filesDir.listFiles().orEmpty().filter { it.name.startsWith("diary_") }.sortedByDescending { it.name }
        if(days.isEmpty()) return toast("Пока нет записей")
        AlertDialog.Builder(this).setTitle("Дневник").setItems(days.map { it.nameWithoutExtension.removePrefix("diary_") }.toTypedArray()) { _,i ->
            val text=days[i].readText().takeLast(16000)
            AlertDialog.Builder(this).setMessage(text).setPositiveButton("Прочитать") { _,_ -> speak(text) }
                .setNegativeButton("Закрыть",null).show()
        }.show()
    }

    private fun editGroup(group: Int) {
        if(chat.busy) return toast("Дождись завершения задачи")
        val panel=box()
        panel.setPadding(dp(20),dp(10),dp(20),dp(10))
        val values=mutableMapOf<String,EditText>()
        val ranges=mutableMapOf<String,IntRange>()
        val flags=mutableMapOf<String,androidx.appcompat.widget.SwitchCompat>()
        val sliders=mutableMapOf<String,SeekBar>()
        fun hint(text: String) {
            panel.gap()
            panel.addView(label(text,14,muted))
        }
        fun entry(key: String, name: String, default: String="", range: IntRange?=null) {
            hint(name)
            val item=field(profile.value(key,default),name,if(key=="facts") 30000 else 2000)
            if(range!=null) {
                ranges[key]=range
                item.inputType=InputType.TYPE_CLASS_NUMBER
            }
            if(key in listOf("home","pcToken")) item.inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            values[key]=item
            panel.addView(item,-1,-2)
        }
        fun flag(key: String, name: String) {
            flags[key]=ui.toggle(panel,name,profile.flag(key))
        }
        when(group) {
            0 -> {
                hint("Движок")
                sliders["gpu"]=ui.slider(panel,"Ускорение",0..99,profile.number("gpu")) {
                    if(it==0) "CPU" else "GPU · $it сл."
                }
                hint("При сбое Vulkan запрос повторится на CPU. Flash Attention доступен в режиме CPU.")
                flag("resident","Кэш внимания на GPU")
                if(profile.value("stressReport").isNotEmpty()) hint("Длинный тест\n"+profile.value("stressReport"))
                if(profile.value("gpuReport").isNotEmpty()) hint("Скорость без обработки запроса\n"+profile.value("gpuReport"))
                entry("ctx","Контекст в токенах · 2048–8192","4096",2048..8192)
                flag("flash","Flash Attention и кэш Q8")
                flag("qwen","Шаблон Qwen / ChatML")
                flag("hybrid","Локальная модель при сбое облака")
                hint("Стиль ответа")
                sliders["temp"]=ui.slider(panel,"Температура",1..200,profile.number("temp",100)) {
                    "%.2f".format(it/100f)
                }
                sliders["topK"]=ui.slider(panel,"Top K",1..200,profile.number("topK",64)) { it.toString() }
                sliders["topP"]=ui.slider(panel,"Top P",1..100,profile.number("topP",95)) { "$it %" }
            }
            1 -> {
                hint("Включи чтение ответов в настройках чата. Встроены Piper Ирина и Whisper Tiny.")
                flag("systemVoice","Системный синтезатор вместо Piper")
                flag("teto","Тэто · повышенный тон")
                flag("quiet","Отключить звуки касаний")
                flag("dialog","Док · голосовой диалог с локальной моделью после ответа Piper")
                flag("autoDock","Док при запуске на зарядке")
                flag("background","Амадеус, фоновый дневник и резервная копия")
                panel.gap(18)
                panel.addView(button("Проверить голос") { speak("Привет, Сэнсэй! Я Арона.") })
            }
            2 -> {
                hint(profile.stats()+"\nСейчас: "+profile.mood)
                flag("private","Приостановить запись дневника и фактов")
                entry("facts","Факты · одна строка на воспоминание")
                panel.gap(18)
                panel.addView(button("Похвалить") { profile.reward(3); toast("Арона рада") })
                panel.gap()
                panel.addView(button("Поругать") { profile.reward(-3); toast("Арона запомнила") })
            }
            3 -> {
                hint("Напиши в чат «таймер 5», «будильник 07:30», «позвони Анне», «включи джаз», «найди …», «голос Тэто» или «голос Ароны». Внешние действия запускаются только из введённых команд.")
                hint("Макросы по строкам. Например, вечер=пауза,тёплый,отдых. Доступны названия кнопок из раздела «Управление».")
                entry("macros","Команды")
                entry("отдых","Плейлист для отдыха")
                entry("фокус","Плейлист для работы")
            }
            4 -> {
                hint("Укажи адреса своих устройств. Для HTTP доступны только частные IPv4. Используй доверенную сеть.")
                entry("esp","ESP32 · http://192.168.x.x")
                entry("pc","PC Agent · http://192.168.x.x:5051")
                entry("pcToken","X-Arona-Token")
                entry("home","Home Assistant · полный URL вебхука")
                flag("sensors","Проверять /status в фоновом режиме")
                hint("Для опроса включи фоновый режим. Ожидается JSON с temperature, humidity, co2, door, presence, deauth, steps, pulse, sleep.")
            }
        }
        val titles=listOf("Генерация","Голос и фон","Память и характер","Команды и макросы","Подключения")
        ui.page(titles[group],panel) {
            for((k,r) in ranges) if(values.getValue(k).text.toString().toIntOrNull() !in r) {
                values.getValue(k).error="Диапазон $r"
                values.getValue(k).requestFocus()
                return@page false
            }
            values.forEach { (key,item) -> profile.set(key,item.text.toString().trim()) }
            sliders.forEach { (key,item) -> profile.set(key,item.progress) }
            flags.forEach { (key,item) -> profile.set(key,item.isChecked) }
            if(group==1) {
                if(profile.flag("background")) notices.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                profile.schedule()
            }
            render()
            true
        }.show()
    }
    override fun onStop() {
        screen.close()
        recording?.cancel()
        voiceEngine.listening=false
        super.onStop()
    }

    override fun onDestroy() {
        voiceEngine.stop()
        Thread { voiceEngine.release() }.start()
        tts?.shutdown()
        super.onDestroy()
    }
}
