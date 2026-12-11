package com.galiais.agent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

/** All transitions run on the Android UI thread. Weak tombstones let onRelease
 * follow renderer death without touching or recycling a destroyed instance. */
internal class WebViewRegistry<T : Any> {
    private val visible = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
    private val destroyed = Collections.newSetFromMap(java.util.WeakHashMap<T, Boolean>())

    fun isDestroyed(view: T) = view in destroyed
    fun show(view: T) = !isDestroyed(view) && visible.add(view)
    fun hide(view: T) = visible.remove(view) && visible.isEmpty()
    fun rendererGone(view: T, destroy: (T) -> Unit, notify: (T) -> Unit): Boolean {
        if (retire(view)) {
            destroy(view)
            notify(view)
        }
        return true
    }

    fun retire(view: T): Boolean {
        visible.remove(view)
        return destroyed.add(view)
    }
}

internal open class ArtifactWebViewClient(
    private val onGone: (WebView) -> Unit = {},
) : WebViewClient() {
    final override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
        ArtifactWebViewPool.rendererGone(view, onGone)
}

internal class PreviewRecovery {
    private var crashes = 0
    var failed by mutableStateOf(false)
        private set
    val sourceOnly get() = crashes >= 2

    fun crashed() {
        crashes++
        failed = true
    }
    fun retry() {
        if (!sourceOnly) failed = false
    }
}

@Composable
internal fun PreviewRecoveryCard(recovery: PreviewRecovery) {
    Column {
        Text(if (recovery.sourceOnly) "预览进程连续退出，已切换到源码。" else "预览进程已退出。")
        if (!recovery.sourceOnly) CompactActionButton("重新加载", onClick = recovery::retry)
    }
}

/**
 * 聊天内联产物 WebView 轻复用池（对标 ChatGPT `CodeBlockPreviewScope`）：
 * - 使用 `MutableContextWrapper(applicationContext)` 承载池化实例，绝不持有已销毁 Activity 引起内存泄漏；
 * - 最多缓存 2 个预热 WebView，滚出屏幕回收清空而非反复销毁重建 Chromium 进程；
 * - 应用内存紧张时可调用 [clear] 立即释放全部池化实例。
 */
internal object ArtifactWebViewPool {
    private const val MAX_POOLED = 2
    private val pool = ArrayDeque<PooledArtifactWebView>(MAX_POOLED)
    private val registry = WebViewRegistry<WebView>()

    fun onWebViewVisible(view: WebView) {
        if (registry.show(view)) {
            view.resumeTimers()
            view.onResume()
        }
    }

    fun onWebViewHidden(view: WebView) {
        if (registry.isDestroyed(view)) return
        val lastVisible = registry.hide(view)
        view.onPause()
        if (lastVisible) view.pauseTimers()
    }

    fun rendererGone(view: WebView, onGone: (WebView) -> Unit): Boolean =
        registry.rendererGone(view, ::detachAndDestroy, onGone)

    fun destroy(view: WebView, vararg bridges: String) {
        if (registry.isDestroyed(view)) return
        onWebViewHidden(view)
        registry.retire(view)
        bridges.forEach { view.removeJavascriptInterface(it) }
        view.stopLoading()
        detachAndDestroy(view)
    }

    private fun detachAndDestroy(view: WebView) {
        if (view is PooledArtifactWebView) pool.remove(view)
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    class PooledArtifactWebView(
        private val wrapper: MutableContextWrapper,
    ) : WebView(wrapper) {
        var interactiveScrollLock: Boolean = false

        fun rebindContext(context: Context) {
            wrapper.baseContext = context
        }

        override fun onTouchEvent(event: MotionEvent?): Boolean {
            when (event?.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (interactiveScrollLock || canScrollHorizontally(-1) || canScrollHorizontally(1)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.onTouchEvent(event)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun acquire(context: Context, interactiveScrollLock: Boolean): PooledArtifactWebView {
        val reused = synchronized(pool) { if (pool.isNotEmpty()) pool.removeFirst() else null }
        val view = if (reused != null) {
            reused.rebindContext(context)
            runCatching { reused.onResume() }
            reused
        } else {
            val wrapper = MutableContextWrapper(context)
            PooledArtifactWebView(wrapper).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = true
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
            }
        }
        view.interactiveScrollLock = interactiveScrollLock
        view.tag = null
        return view
    }

    fun recycle(view: PooledArtifactWebView) {
        if (registry.isDestroyed(view) || view in pool) return
        val appCtx = view.context.applicationContext
        onWebViewHidden(view)
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.removeJavascriptInterface("SolbraidInlineBridge") }
        runCatching { view.stopLoading() }
        view.webViewClient = ArtifactWebViewClient()
        runCatching { view.loadUrl("about:blank") }
        runCatching { view.clearHistory() }
        view.interactiveScrollLock = false
        view.tag = null
        view.rebindContext(appCtx)

        val accepted = synchronized(pool) {
            if (pool.size < MAX_POOLED) {
                pool.addLast(view)
                true
            } else {
                false
            }
        }
        if (!accepted) {
            destroy(view)
        }
    }

    fun clear() {
        val items = synchronized(pool) {
            val copy = pool.toList()
            pool.clear()
            copy
        }
        items.forEach { destroy(it) }
    }
}
