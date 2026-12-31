package io.github.meiyongai.toki.hook

import android.app.Activity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/** 双击视频区域打开评论区：包装 Window.Callback 拦截第二次按下，点击已登记评论控件，不回退点赞。 */
object DoubleTapCommentHook {
    private const val FEATURE = "DoubleTapCommentHook"
    private const val DOUBLE_TAP_MS = 200L
    private const val DOUBLE_TAP_SLOP_PX = 120f
    @Volatile private var enabled = false
    @Volatile private var activityRef: WeakReference<Activity>? = null
    private val commentViews = Collections.synchronizedList(mutableListOf<WeakReference<View>>())
    private val commentView: WeakReference<View>? get() = pickCommentView()
    private val wrapped = Collections.newSetFromMap(WeakHashMap<Window, Boolean>())
    private var lastDownTime = 0L
    private var lastDownX = 0f
    private var lastDownY = 0f
    private var swallowUp = false

    /** 登记当前视频页评论控件。@param view 评论控件。@return Unit。Callers: LayoutCleanupHook.bind。 */
    fun registerCommentView(view: View) {
        synchronized(commentViews) {
            commentViews.removeAll { it.get() == null || it.get() === view }
            commentViews.add(WeakReference(view))
            while (commentViews.size > 8) commentViews.removeAt(0)
        }
    }
    /** 从登记控件里按所在 cell 可见比例选当前评论按钮（HushFeed onScreen 路线）。 */
    private fun pickCommentView(): WeakReference<View>? {
        val rect = android.graphics.Rect()
        fun cellOf(v: View): View {
            var cur: View = v
            while (true) {
                val p = cur.parent as? View ?: return cur
                if (p.javaClass.name == "com.ss.android.ugc.aweme.common.widget.VerticalViewPager") return cur
                cur = p
            }
        }
        synchronized(commentViews) {
            var best: WeakReference<View>? = null; var bestShare = 0f
            for (ref in commentViews) {
                val v = ref.get() ?: continue
                if (!v.isAttachedToWindow) continue
                val cell = cellOf(v)
                if (cell.height <= 0 || !cell.getGlobalVisibleRect(rect)) continue
                val share = rect.height().toFloat() / cell.height
                if (share > bestShare) { bestShare = share; best = ref }
            }
            return best
        }
    }
    /** 判断并处理双击。@param activity 当前 Activity。@param event 触摸事件。@return true 表示已消费。Callers: CallbackWrapper。 */
    private fun handle(activity: Activity, event: MotionEvent): Boolean {
        if (!enabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = event.eventTime
                val isDouble = now - lastDownTime in 1..DOUBLE_TAP_MS &&
                    abs(event.x - lastDownX) < DOUBLE_TAP_SLOP_PX &&
                    abs(event.y - lastDownY) < DOUBLE_TAP_SLOP_PX
                lastDownTime = now; lastDownX = event.x; lastDownY = event.y
                val width = activity.window.decorView.width
                if (isDouble && width > 0 && event.x < width * 0.75f) {
                    val target = commentView?.get()
                    HookRuntime.event(FEATURE, "双击检测 comment=${target != null} attached=${target?.isAttachedToWindow}")
                    if (target != null && target.isAttachedToWindow) {
                        swallowUp = true
                        lastDownTime = 0L
                        target.post {
                            val clicked = clickDeep(target)
                            HookRuntime.event(FEATURE, "评论点击结果 clicked=$clicked view=${target.javaClass.name}")
                        }
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swallowUp) { swallowUp = false; return true }
            }
        }
        return false
    }

    /** 对登记根控件合成触摸点击（宿主可能用 OnTouchListener 而非 OnClickListener）。@param view 根控件。@return 是否消费。Callers: handle。 */
    private fun clickDeep(view: View): Boolean {
        val cx = view.width / 2f; val cy = view.height / 2f
        val now = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0)
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, cx, cy, 0)
        val handledDown = view.dispatchTouchEvent(down)
        val handledUp = view.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
        HookRuntime.event(FEATURE, "合成触摸 down=$handledDown up=$handledUp ${view.width}x${view.height}")
        return handledDown || handledUp
    }


    /** 双击时现查控件树，按所在视频 cell 的可见比例选当前评论按钮（HushFeed 路线）。 */
    fun findCommentView(root: View): View? {
        var best: View? = null; var bestShare = 0f
        val rect = android.graphics.Rect()
        fun cellOf(v: View): View {
            var cur: View = v
            while (true) {
                val p = cur.parent as? View ?: return cur
                if (p.javaClass.name == "com.ss.android.ugc.aweme.common.widget.VerticalViewPager") return cur
                cur = p
            }
        }
        fun walk(v: View) {
            val d = v.contentDescription?.toString()
            if (d != null && (d.contains("评论") || d.contains("comment", true)) && v.isShown) {
                val cell = cellOf(v)
                if (cell.getGlobalVisibleRect(rect) && cell.height > 0) {
                    val share = rect.height().toFloat() / cell.height
                    if (share > bestShare) { bestShare = share; best = v }
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return best
    }

    private class CallbackWrapper(
        private val activity: Activity,
        private val delegate: Window.Callback
    ) : Window.Callback by delegate {
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private var pendingDown: MotionEvent? = null
        private var pendingUp: MotionEvent? = null
        private var awaitingSecond = false
        private var swallowNextUp = false
        private val replay = Runnable {
            val d = pendingDown; val u = pendingUp
            pendingDown = null; pendingUp = null; awaitingSecond = false
            if (d != null) { delegate.dispatchTouchEvent(d); d.recycle() }
            if (u != null) { delegate.dispatchTouchEvent(u); u.recycle() }
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            return delegate.dispatchTouchEvent(event) // v16宿主层
            @Suppress("UNREACHABLE_CODE") if (!enabled) return delegate.dispatchTouchEvent(event)
            val width = activity.window.decorView.width
            val inArea = width > 0 && event.x < width * 0.75f
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (awaitingSecond && inArea) {
                        handler.removeCallbacks(replay)
                        pendingDown?.recycle(); pendingUp?.recycle()
                        pendingDown = null; pendingUp = null; awaitingSecond = false
                        swallowNextUp = true
                        val target = findCommentView(activity.window.decorView) ?: commentView?.get()
                        if (target != null && target.isAttachedToWindow) {
                            target.post { clickDeep(target) }
                        }
                        return true
                    }
                    if (inArea && commentView?.get()?.isAttachedToWindow == true) {
                        pendingDown = MotionEvent.obtain(event); return true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val d = pendingDown
                    if (d != null && !awaitingSecond) {
                        if (abs(event.x - d.x) > DOUBLE_TAP_SLOP_PX || abs(event.y - d.y) > DOUBLE_TAP_SLOP_PX) {
                            pendingDown = null
                            delegate.dispatchTouchEvent(d); d.recycle()
                            return delegate.dispatchTouchEvent(event)
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (swallowNextUp) { swallowNextUp = false; return true }
                    if (pendingDown != null && !awaitingSecond) {
                        pendingUp = MotionEvent.obtain(event)
                        awaitingSecond = true
                        handler.postDelayed(replay, DOUBLE_TAP_MS)
                        return true
                    }
                }
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    /** 安装 onPostResume 包装。@param module 模块实例。@param loader 宿主类加载器。@return Unit。Callers: TokiModule.installHost。 */
    fun init(module: XposedModule, loader: ClassLoader) {
        HookRuntime.subscribe(FEATURE) { snapshot ->
            enabled = snapshot?.boolean("double_tap_comment_enabled") == true
            HookRuntime.event(FEATURE, "配置 enabled=$enabled")
            if (snapshot != null) HookRuntime.appliedConfiguration(FEATURE, snapshot)
        }
        // 自行登记评论控件，不依赖 LayoutCleanupHook 是否启用。
        try {
            val commentAssem = loader.loadClass("com.ss.android.ugc.aweme.feed.assem.videocomment.VideoCommentAssem")
            val created = commentAssem.getMethod("onViewCreated", View::class.java)
            module.trackHook(FEATURE, created, requiresConfiguration = false).intercept { chain ->
                val result = chain.proceed()
                registerCommentView(chain.args[0] as View)
                result
            }
        } catch (e: Throwable) {
            HookRuntime.event(FEATURE, "评论控件钩子安装失败: ${e.message}")
        }

        // 诊断：宿主 BaseListFragmentPanel 方法表（v10 宿主层方案）。
        try {
            val panel = loader.loadClass("com.ss.android.ugc.aweme.feed.panel.BaseListFragmentPanel")
            panel.declaredMethods.forEach { m ->
                val ps = m.parameterTypes.joinToString(",") { it.simpleName }
                if (ps.contains("MotionEvent") || ps.contains("Aweme") || m.name.contains("ouble") || m.name.contains("igg") || m.name.contains("ideoEvent") || m.name.contains("urrentAweme"))
                    HookRuntime.event(FEATURE, "panel方法 ${m.name}($ps):${m.returnType.simpleName}")
            }
            HookRuntime.event(FEATURE, "panel诊断完成 共${panel.declaredMethods.size}方法")
        } catch (e: Throwable) {
            HookRuntime.event(FEATURE, "panel诊断失败: ${e.message}")
        }

        // v11 宿主层：钩 handleDoubleClick，吞掉点赞并打开评论。
        try {
            val panel = loader.loadClass("com.ss.android.ugc.aweme.feed.panel.BaseListFragmentPanel")
            val hdc = panel.getDeclaredMethod("handleDoubleClick", MotionEvent::class.java)
            module.trackHook(FEATURE, hdc, requiresConfiguration = false).intercept { chain ->
                if (!enabled) return@intercept chain.proceed()
                val target = commentView?.get()
                HookRuntime.event(FEATURE, "宿主双击 comment=${target != null} attached=${target?.isAttachedToWindow}")
                if (target != null && target.isAttachedToWindow) {
                    target.post { clickDeep(target) }
                    null
                } else chain.proceed()
            }
            HookRuntime.event(FEATURE, "handleDoubleClick 钩子已装")
        } catch (e: Throwable) {
            HookRuntime.event(FEATURE, "handleDoubleClick 钩子失败: ${e.message}")
        }

        try {
            val iface = loader.loadClass("com.ss.android.ugc.aweme.feed.panel.IBaseListFragmentPanel")
            iface.declaredMethods.forEach { m ->
                HookRuntime.event(FEATURE, "iface方法 ${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})")
            }
        } catch (e: Throwable) { HookRuntime.event(FEATURE, "iface诊断失败: ${e.message}") }

        // v16: HushFeed 路线，钩三处 handleDoubleClick（含现代 DiggPanelComponent）。
        listOf(
            "com.ss.android.ugc.feed.platform.panel.digg.DiggPanelComponent",
            "com.ss.android.ugc.aweme.feed.landscape.LandscapeFragmentPanel"
        ).forEach { name ->
            try {
                val cls = loader.loadClass(name)
                val m = cls.getDeclaredMethod("handleDoubleClick", MotionEvent::class.java)
                module.trackHook(FEATURE, m, requiresConfiguration = false).intercept { chain ->
                    if (!enabled) return@intercept chain.proceed()
                    val root = activityRef?.get()?.window?.decorView
                    val target = commentView?.get() ?: root?.let { findCommentView(it) }
                    HookRuntime.event(FEATURE, "宿主双击 $name comment=${target != null} desc=${target?.contentDescription}")
                    if (target != null && target.isAttachedToWindow) { target.post { clickDeep(target) }; null }
                    else chain.proceed()
                }
                HookRuntime.event(FEATURE, "handleDoubleClick 钩子已装 $name")
            } catch (e: Throwable) { HookRuntime.event(FEATURE, "handleDoubleClick 钩子失败 $name: ${e.message}") }
        }
        val resume = Activity::class.java.getDeclaredMethod("onPostResume").apply { isAccessible = true }
        module.trackHook(FEATURE, resume, requiresConfiguration = false).intercept { chain ->
            val result = chain.proceed()
            val activity = chain.thisObject as Activity
            val window = activity.window
            synchronized(wrapped) {
                if (window !in wrapped) {
                    val original = window.callback
                    if (original != null && original !is CallbackWrapper) {
                        activityRef = WeakReference(activity)
                        window.callback = CallbackWrapper(activity, original)
                        wrapped.add(window)
                        HookRuntime.event(FEATURE, "已包装窗口回调 ${activity.javaClass.name}")
                    }
                }
            }
            result
        }
    }
}
