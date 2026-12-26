package com.shittim.arona

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.*
import android.view.*
import android.widget.*
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.PathParser
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class SettingsUi(private val activity: MainActivity) {
    private val cyan = 0xff8be7fa.toInt()
    private val muted = 0xffafc0db.toInt()
    private val panel = 0xff162640.toInt()
    private val violet = 0xffc7b3ff.toInt()
    private val green = 0xff91e4c4.toInt()
    private val rose = 0xffffb1c8.toInt()
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun shape(color: Int, radius: Int = 20) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun text(value: String, size: Int, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(activity).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private fun stack(horizontal: Boolean = false) = LinearLayout(activity).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun weight() = LinearLayout.LayoutParams(0,-2,1f)
    private fun LinearLayout.space(n: Int = 10) = addView(Space(activity),dp(n),dp(n))
    private fun ripple() = RippleDrawable(ColorStateList.valueOf(0x298be7fa),null,shape(Color.WHITE,14))

    private fun glyph(path: String, tint: Int): View = object : View(activity) {
        val lines = requireNotNull(PathParser.createPathFromPathData(path))
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=tint
            strokeWidth=1.8f
            style=Paint.Style.STROKE
            strokeCap=Paint.Cap.ROUND
            strokeJoin=Paint.Join.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            canvas.scale(width / 24f,height / 24f)
            canvas.drawPath(lines,pen)
        }
    }

    fun page(title: String, body: LinearLayout, save: (() -> Boolean)? = null): Dialog {
        val dialog=Dialog(activity,android.R.style.Theme_Material_NoActionBar)
        val root=stack()
        root.setBackgroundColor(0xff0b1528.toInt())
        val top=stack(true)
        top.setPadding(dp(12),dp(10),dp(16),dp(10))
        val back=FrameLayout(activity).apply {
            background=shape(panel)
            foreground=ripple()
            contentDescription="Назад"
            addView(glyph("M14 5L7 12L14 19M7 12H21",cyan),FrameLayout.LayoutParams(dp(23),dp(23),Gravity.CENTER))
            setOnClickListener { dialog.dismiss() }
        }
        top.addView(back,dp(44),dp(44))
        top.space(14)
        top.addView(text(title,23,Color.WHITE,true),weight())
        root.addView(top,-1,-2)
        val scroll=ScrollView(activity).apply {
            isVerticalScrollBarEnabled=false
            addView(body,-1,-2)
        }
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        if (save!=null) {
            val footer=stack()
            footer.setPadding(dp(20),dp(10),dp(20),dp(14))
            val commit=text("Сохранить",17,0xff0d2437.toInt(),true).apply {
                background=shape(cyan,18)
                gravity=Gravity.CENTER
                foreground=ripple()
                setOnClickListener { if(save()) dialog.dismiss() }
            }
            footer.addView(commit,-1,dp(54))
            root.addView(footer,-1,-2)
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(-1,-1)
            setDecorFitsSystemWindows(false)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val area=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(area.left,area.top,area.right,area.bottom)
            insets
        }
        return dialog
    }

    fun toggle(parent: LinearLayout, name: String, value: Boolean): SwitchCompat {
        val item=SwitchCompat(activity).apply {
            text=name
            isChecked=value
            textSize=16f
            setTextColor(Color.WHITE)
            minHeight=dp(62)
            background=shape(panel,16)
            foreground=ripple()
            setPadding(dp(16),dp(12),dp(16),dp(12))
            switchPadding=dp(12)
            val states=arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf())
            thumbTintList=ColorStateList(states,intArrayOf(cyan,muted))
            trackTintList=ColorStateList(states,intArrayOf(0xff287994.toInt(),0xff405370.toInt()))
        }
        parent.space()
        parent.addView(item,-1,-2)
        return item
    }

    fun slider(parent: LinearLayout, title: String, range: IntRange, initial: Int,
               format: (Int) -> String): SeekBar {
        val card=stack()
        card.background=shape(panel,18)
        card.setPadding(dp(16),dp(14),dp(16),dp(5))
        val line=stack(true)
        val number=text(format(initial),16,cyan,true)
        line.addView(text(title,16),weight())
        line.addView(number)
        card.addView(line,-1,-2)
        val bar=SeekBar(activity).apply {
            min=range.first
            max=range.last
            progress=initial
            contentDescription=title
            progressTintList=ColorStateList.valueOf(cyan)
            thumbTintList=ColorStateList.valueOf(cyan)
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) { number.text=format(value) }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
        }
        card.addView(bar,-1,dp(46))
        parent.space()
        parent.addView(card,-1,-2)
        return bar
    }

    fun menu(actions: Map<String,()->Unit>, status: () -> String, summary: () -> String) {
        val body=stack()
        val dialog=page("Настройки",body)
        body.setPadding(dp(17),dp(8),dp(17),dp(32))
        val hero=FrameLayout(activity).apply {
            background=GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xff28547a.toInt(),0xff26395d.toInt(),0xff454171.toInt())).apply {
                cornerRadius=dp(25).toFloat()
            }
            clipToOutline=true
        }
        val picture=ImageView(activity).apply {
            setImageResource(R.drawable.arona)
            scaleType=ImageView.ScaleType.FIT_START
        }
        hero.addView(picture,FrameLayout.LayoutParams(dp(174),dp(244),Gravity.END).apply { rightMargin=-dp(19); topMargin=dp(3) })
        val summaryBox=stack()
        summaryBox.setPadding(dp(19),dp(21),dp(109),dp(20))
        summaryBox.addView(text("Арона",26,Color.WHITE,true))
        summaryBox.space(5)
        val modelStatus=text(status(),15,cyan,true)
        summaryBox.addView(modelStatus)
        summaryBox.space(5)
        val modelSummary=text(summary(),13,0xffdfebfc.toInt())
        summaryBox.addView(modelSummary)
        body.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if(focused) {
                modelStatus.text=status()
                modelSummary.text=summary()
            }
        }
        hero.addView(summaryBox,FrameLayout.LayoutParams(-1,-2))
        body.addView(hero,-1,-2)
        hero.layoutParams.height=dp(142)

        val chat="M4 4H20V17H10L4 21ZM8 9H16M8 13H13"
        val tune="M3 6H7M11 6H21M3 12H14M18 12H21M3 18H6M10 18H21M7 4H11V8H7ZM14 10H18V14H14ZM6 16H10V20H6Z"
        val wave="M3 10V14M7 6V18M12 3V21M17 7V17M21 10V14"
        val heart="M12 21L4 13C-3 5 7 0 12 7C17 0 27 5 20 13Z"
        val book="M5 3H20V21H5ZM9 3V21M12 8H17M12 12H16"
        val spark="M12 2L15 9L22 12L15 15L12 22L9 15L2 12L9 9Z"
        val image="M3 4H21V20H3ZM3 17L9 11L13 15L16 12L21 17M15 8H16"
        val monitor="M3 4H21V17H3ZM12 17V21M8 21H16"
        val link="M10 14L14 10M8 10L5 13C0 18 6 24 11 19L14 16M10 8L13 5C18 0 24 6 19 11L16 14"
        val down="M12 3V16M7 11L12 16L17 11M4 16V21H20V16"
        val up="M12 16V3M7 8L12 3L17 8M4 16V21H20V16"
        val test="M6 3L21 12L6 21Z"
        val pen="M3 21L4 16L17 3L21 7L8 20ZM14 6L18 10"
        val camera="M3 7H7L9 4H15L17 7H21V20H3ZM16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13"
        var group=stack()
        var color=cyan
        fun section(name:String, tint:Int) {
            color=tint
            body.space(22)
            body.addView(text(name,15,tint,true))
            body.space()
            group=stack()
            group.background=shape(panel,21)
            body.addView(group,-1,-2)
        }
        fun item(key:String, icon:String, title:String=key) {
            val action=actions.getValue(key)
            if(group.childCount>0) group.addView(View(activity).apply { setBackgroundColor(0x17ffffff) },
                LinearLayout.LayoutParams(-1,1).apply { marginStart=dp(64); marginEnd=dp(18) })
            val row=stack(true)
            row.setPadding(dp(14),dp(12),dp(16),dp(12))
            row.foreground=ripple()
            val badge=FrameLayout(activity).apply {
                background=shape((color and 0xffffff) or 0x1a000000,12)
                addView(glyph(icon,color),FrameLayout.LayoutParams(dp(21),dp(21),Gravity.CENTER))
            }
            row.addView(badge,dp(37),dp(37))
            row.space(13)
            row.addView(text(title,16),weight())
            row.space(7)
            row.addView(glyph("M9 5L16 12L9 19",muted),dp(18),dp(18))
            row.setOnClickListener {
                if(key !in setOf("Чат, модель и API","Генерация","Голос и фоновый режим","Память и характер","Команды и макросы","Подключения")) dialog.dismiss()
                runCatching { action() }.onFailure { activity.toast(it.message ?: "Недоступно") }
            }
            group.addView(row,-1,-2)
        }
        section("Собеседник",cyan)
        item("Чат, модель и API",chat)
        item("Генерация",tune,"Генерация и ускорение")
        item("Голос и фоновый режим",wave)
        item("Память и характер",heart)
        item("Проверить генерацию",test)
        item("Автотест Vulkan",tune)
        section("Личное",violet)
        item("Избранное",heart)
        item("Временный чат",chat,if(status()=="Временный чат") "Завершить временный чат" else "Временный чат")
        item("Дневник",book)
        item("Капсула памяти · ZIP",down,"Сохранить капсулу памяти")
        item("Восстановить из ZIP",up)
        item("Блокнот S Pen",pen)
        item("Фото из галереи",image)
        item("Камера",camera)
        section("Устройства",green)
        item("Команды и макросы",spark)
        item("Управление",tune)
        item("Экран ПК",monitor)
        item("Подключения",link)
        item("Док-режим · вкл / выкл",monitor,"Переключить док-режим")
        section("Система",rose)
        item("Амадеус · тест вызова",wave)
        item("Живые обои",image)
        item("Цифровой помощник",spark)
        item("Батарея и разрешения",tune)
        item("Диагностика",book)
        dialog.show()
    }
}
