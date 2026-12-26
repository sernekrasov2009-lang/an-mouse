package com.anmouse

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Fullscreen touchpad surface with custom pointer handling and Canvas effects.
 *
 * Gestures:
 *  - one finger drag: relative cursor movement with speed-based acceleration
 *  - one finger tap: left click
 *  - double tap: the second tap presses and holds the left button while the
 *    finger stays down; moving drags the object and lifting the finger releases
 *    the button
 *  - two finger drag: wheel scrolling (fingers move together)
 *  - pinch in / out: Ctrl + wheel zoom (fingers move towards or apart)
 *  - two finger tap: right click
 *
 * When [interactive] is false the view is used as a live effects preview on the
 * settings screen and never sends HID reports.
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val interactive: Boolean = true
) : View(context, attrs) {

    private var settings = MouseSettings()
    private val density = resources.displayMetrics.density
    private val haptics = Haptics(context)
    // Deliberately tighter than the system touch slop: any real movement cancels
    // the pending click, so resting/swiping fingers never produce extra clicks.
    private val tapSlop = dp(4.5f)
    // The second tap of a double tap may land slightly away from the first one.
    private val doubleTapSlop = dp(24f)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private data class TrailPoint(val x: Float, val y: Float, val time: Long, val pointerId: Int)
    private data class Ripple(val x: Float, val y: Float, val startTime: Long, val scale: Float)

    private val trailPoints = ArrayList<TrailPoint>()
    private val ripples = ArrayList<Ripple>()

    /** Current positions of all fingers that are down, ordered by pointer id. */
    private val activePointers = LinkedHashMap<Int, PointF>()

    /** Positions of each finger at the moment the second finger touched down. */
    private val twoFingerAnchor = HashMap<Int, PointF>()

    private var mode = MODE_IDLE
    private var primaryId = -1
    private var maxPointers = 0
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastMoveTime = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var totalMovePx = 0f
    private var smoothedSpeed = 0f

    private var scrollStartX = 0f
    private var scrollStartY = 0f
    private var scrollLastY = 0f
    private var scrollAccumDp = 0f
    private var scrollStartSpan = 0f
    private var multiMovePx = 0f
    private var multiTravelPx = 0f

    private var zoomLastSpan = 0f
    private var zoomAccumLog = 0f
    private var zoomModifierHeld = false
    private var zoomArmedAt = 0L

    private var accumDx = 0f
    private var accumDy = 0f
    private var pendingDx = 0
    private var pendingDy = 0
    private var flushScheduled = false

    // Double tap + hold: the second tap keeps LMB pressed while the finger is
    // down; moving drags, lifting the finger releases the button.
    private var dragging = false
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastConnected = true

    private val flushRunnable = Runnable { flushPending() }

    fun applySettings(newSettings: MouseSettings) {
        settings = newSettings
        haptics.enabled = newSettings.haptic
        if (!newSettings.trailEnabled) trailPoints.clear()
        if (!newSettings.rippleEnabled) ripples.clear()
        invalidate()
    }

    private fun dp(value: Float): Float = value * density

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event, now)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown(event, now)
            MotionEvent.ACTION_MOVE -> handleMove(event, now)
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_UP -> {
                handleUp(event, now)
                performClick()
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseZoomModifier()
                flushPending()
                releaseDrag(playHaptic = false)
                resetGesture()
            }
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun handleDown(event: MotionEvent, now: Long) {
        resetGesture()
        releaseZoomModifier()
        if (dragging) releaseDrag(playHaptic = false)
        val id = event.getPointerId(0)
        val x = event.x
        val y = event.y
        activePointers[id] = PointF(x, y)
        primaryId = id
        downX = x
        downY = y
        downTime = now
        lastMoveTime = now
        lastX = x
        lastY = y
        totalMovePx = 0f
        smoothedSpeed = 0f
        multiMovePx = 0f
        multiTravelPx = 0f
        scrollAccumDp = 0f
        maxPointers = 1

        val isDoubleTap = lastTapUpTime > 0L &&
            now - lastTapUpTime <= DOUBLE_TAP_TIMEOUT_MS &&
            hypot(x - lastTapX, y - lastTapY) <= doubleTapSlop
        lastTapUpTime = 0L
        if (isDoubleTap) {
            // Second tap of a double tap: finish the first click if its hold
            // timer is still pending, then press and hold LMB while the finger
            // is down. Movement drags; lifting the finger releases the button.
            if (interactive) HidController.cancelPendingClick()
            val held = if (interactive) HidController.holdButton(LEFT_BUTTON, true) else true
            if (held) {
                dragging = true
                mode = MODE_DRAG
                haptics.dragStart()
            } else {
                mode = MODE_TAP
            }
        } else {
            mode = MODE_TAP
        }

        addRipple(x, y, now)
        addTrailPoint(x, y, id, now)
        haptics.touchDown()
    }

    private fun handlePointerDown(event: MotionEvent, now: Long) {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)
        activePointers[id] = PointF(x, y)
        maxPointers = max(maxPointers, activePointers.size)

        // A second finger ends an active double-tap drag (releasing LMB) and
        // starts a normal two-finger gesture (scroll, pinch zoom or right click).
        if (dragging) {
            releaseDrag(playHaptic = true)
        }

        addRipple(x, y, now)
        addTrailPoint(x, y, id, now)
        haptics.touchDown()

        if (activePointers.size == 2) {
            // Two fingers are down: this can only become scroll, zoom or a right click.
            mode = MODE_SCROLL_PENDING
            val centroid = centroidFromActive(2)
            scrollStartX = centroid.x
            scrollStartY = centroid.y
            scrollLastY = centroid.y
            scrollAccumDp = 0f
            scrollStartSpan = spanFromActive()
            zoomLastSpan = scrollStartSpan
            zoomAccumLog = 0f
            releaseZoomModifier()
            multiMovePx = 0f
            multiTravelPx = 0f
            twoFingerAnchor.clear()
            for ((pointerId, point) in activePointers) {
                twoFingerAnchor[pointerId] = PointF(point.x, point.y)
            }
        }
    }

    private fun handleMove(event: MotionEvent, now: Long) {
        if (activePointers.isEmpty()) return

        if (activePointers.size >= 2) {
            val centroid = centroidFromEvent(event, 2)
            val totalX = centroid.x - scrollStartX
            val totalY = centroid.y - scrollStartY
            val centroidMove = hypot(totalX, totalY)
            multiMovePx = max(multiMovePx, centroidMove)
            val span = spanFromEvent(event)
            val spanChange = abs(span - scrollStartSpan)

            when (mode) {
                MODE_SCROLL_PENDING, MODE_TAP, MODE_MOVE -> {
                    if (centroidMove > tapSlop || spanChange > tapSlop) {
                        if (scrollStartSpan > 0f && spanChange >= centroidMove) {
                            // Fingers move towards/apart from each other: pinch zoom.
                            mode = MODE_ZOOM
                            zoomLastSpan = span
                            zoomAccumLog = 0f
                            startZoomModifier(now)
                        } else {
                            // Fingers move together: wheel scrolling.
                            mode = MODE_SCROLL
                            scrollAccumDp = totalY / density
                        }
                    }
                }

                MODE_SCROLL -> {
                    scrollAccumDp += (centroid.y - scrollLastY) / density
                    emitScrollNotches()
                }

                MODE_ZOOM -> {
                    if (zoomLastSpan > 0f && span > 0f) {
                        zoomAccumLog += ln(span / zoomLastSpan)
                    }
                    zoomLastSpan = span
                    emitZoomNotches(now)
                }
            }
            scrollLastY = centroid.y

            for ((id, old) in activePointers) {
                val index = event.findPointerIndex(id)
                if (index < 0) continue
                val x = event.getX(index)
                val y = event.getY(index)
                if (hypot(x - old.x, y - old.y) > dp(0.7f)) {
                    addTrailPoint(x, y, id, now)
                }
                // Largest displacement of any single finger from where it
                // touched down: fingers moving in opposite directions (centroid
                // barely moves) must not turn into a two-finger right click.
                val anchor = twoFingerAnchor[id]
                if (anchor != null) {
                    val displacement = hypot(x - anchor.x, y - anchor.y)
                    if (displacement > multiTravelPx) multiTravelPx = displacement
                }
            }
        } else {
            val id = activePointers.keys.firstOrNull() ?: return
            val old = activePointers[id] ?: return
            val index = event.findPointerIndex(id)
            if (index < 0) return
            val x = event.getX(index)
            val y = event.getY(index)

            if (id == primaryId) {
                if (mode == MODE_TAP || mode == MODE_DRAG) {
                    totalMovePx += hypot(x - old.x, y - old.y)
                    if (totalMovePx > tapSlop) {
                        mode = MODE_MOVE
                    }
                }
                if (mode == MODE_MOVE) {
                    applyMovement((x - old.x) / density, (y - old.y) / density, now)
                    addTrailPoint(x, y, id, now)
                } else if (mode == MODE_SCROLL_PENDING) {
                    // The second finger was lifted first; moving the remaining
                    // finger cancels the pending right click.
                    val anchor = twoFingerAnchor[id]
                    if (anchor != null) {
                        val displacement = hypot(x - anchor.x, y - anchor.y)
                        if (displacement > multiTravelPx) multiTravelPx = displacement
                    }
                }
            }
            // After a multi-touch gesture leaves one finger down, ignore it until
            // every finger is lifted, so a scroll never turns into cursor movement.
        }

        for (index in 0 until event.pointerCount) {
            val id = event.getPointerId(index)
            val point = activePointers[id] ?: continue
            point.set(event.getX(index), event.getY(index))
        }
        activePointers[primaryId]?.let {
            lastX = it.x
            lastY = it.y
        }
    }

    private fun handlePointerUp(event: MotionEvent) {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        activePointers.remove(id)

        if (activePointers.size < 2 && mode == MODE_ZOOM) {
            // Pinch ended (or only one finger remains): always release Ctrl.
            releaseZoomModifier()
        }

        // If a third finger was lifted while scrolling, re-anchor the centroid so
        // the remaining pair continues smoothly without a jump.
        if (activePointers.size >= 2 && (mode == MODE_SCROLL || mode == MODE_SCROLL_PENDING)) {
            val centroid = centroidFromActive(2)
            scrollStartX = centroid.x
            scrollStartY = centroid.y
            scrollLastY = centroid.y
            scrollAccumDp = 0f
            twoFingerAnchor.clear()
            for ((pointerId, point) in activePointers) {
                twoFingerAnchor[pointerId] = PointF(point.x, point.y)
            }
            multiTravelPx = 0f
        } else if (activePointers.size >= 2 && mode == MODE_ZOOM) {
            // A third finger was lifted during a pinch: re-anchor the span of the
            // remaining pair without emitting a jump notch.
            zoomLastSpan = spanFromActive()
            zoomAccumLog = 0f
        }
    }

    private fun handleUp(event: MotionEvent, now: Long) {
        val x = event.x
        val y = event.y
        val elapsed = now - downTime

        if (mode == MODE_TAP && maxPointers == 1) {
            totalMovePx += hypot(x - lastX, y - lastY)
            val displacement = hypot(x - downX, y - downY)
            if (elapsed <= TAP_TIMEOUT_MS && totalMovePx <= tapSlop && displacement <= tapSlop) {
                triggerClick(LEFT_BUTTON)
                lastTapUpTime = now
                lastTapX = x
                lastTapY = y
            }
        } else if (mode == MODE_SCROLL_PENDING && maxPointers == 2) {
            if (elapsed <= TWO_FINGER_TAP_TIMEOUT_MS && multiMovePx <= tapSlop &&
                multiTravelPx <= tapSlop && totalMovePx <= tapSlop
            ) {
                triggerClick(RIGHT_BUTTON)
            }
        }

        releaseZoomModifier()
        flushPending()
        if (dragging) releaseDrag(playHaptic = true)
        resetGesture()
    }

    private fun triggerClick(button: Int) {
        if (interactive) {
            flushPending()
            HidController.click(button)
        }
        if (button == LEFT_BUTTON) haptics.leftClick() else haptics.rightClick()
    }

    /** Releases LMB held by a double-tap drag. */
    private fun releaseDrag(playHaptic: Boolean) {
        if (!dragging) return
        dragging = false
        if (interactive) {
            flushPending()
            HidController.holdButton(LEFT_BUTTON, false)
        }
        if (playHaptic) haptics.dragRelease()
        invalidate()
    }

    private fun startZoomModifier(now: Long) {
        // Small settle delay: Ctrl goes down before the first wheel notch, so
        // the host's keyboard and mouse stacks cannot reorder the two reports.
        zoomArmedAt = now + ZOOM_MODIFIER_SETTLE_MS
        zoomModifierHeld = if (interactive) HidController.setZoomModifier(true) else false
    }

    private fun releaseZoomModifier() {
        if (zoomModifierHeld) {
            zoomModifierHeld = false
            if (interactive) HidController.setZoomModifier(false)
        }
        zoomAccumLog = 0f
    }

    private fun emitZoomNotches(now: Long) {
        if (!interactive || !zoomModifierHeld || now < zoomArmedAt) return
        var emitted = false
        var guard = 0
        // Positive log-delta = fingers spread apart = zoom in (+wheel up).
        while (abs(zoomAccumLog) >= ZOOM_STEP_LOG && guard < 4) {
            val direction = if (zoomAccumLog > 0f) 1 else -1
            zoomAccumLog -= direction * ZOOM_STEP_LOG
            HidController.zoomBy(direction)
            emitted = true
            guard += 1
        }
        if (emitted) {
            haptics.scrollTick()
        }
    }

    /**
     * Releases any held mouse button / Ctrl modifier and clears gesture state.
     * Called on pause, destroy and connection loss so nothing stays stuck on the PC.
     */
    fun clearDragState() {
        val hadDrag = dragging
        val hadZoom = zoomModifierHeld
        if (dragging) {
            dragging = false
            if (interactive) {
                flushPending()
                HidController.holdButton(LEFT_BUTTON, false)
            }
        }
        zoomModifierHeld = false
        if (hadZoom && interactive) {
            HidController.setZoomModifier(false)
        }
        zoomAccumLog = 0f
        lastTapUpTime = 0L
        resetGesture()
        if (hadDrag || hadZoom) {
            invalidate()
        }
    }

    /** Called from the screen so a lost connection never leaves buttons or Ctrl held. */
    fun setConnected(connected: Boolean) {
        if (!connected && lastConnected) {
            clearDragState()
        }
        lastConnected = connected
    }

    private fun applyMovement(dxDp: Float, dyDp: Float, now: Long) {
        if (!interactive) return

        val distance = hypot(dxDp, dyDp)
        if (distance <= 0f) return

        val dtMs = (now - lastMoveTime).coerceIn(6L, 90L)
        val instantSpeed = distance / (dtMs / 1000f)
        smoothedSpeed = if (smoothedSpeed <= 0f || now - lastMoveTime > 90L) {
            instantSpeed
        } else {
            smoothedSpeed * 0.55f + instantSpeed * 0.45f
        }
        lastMoveTime = now

        // 0 dp/s -> 1.0x, 2000+ dp/s -> up to 1 + dynamics * 2.4x.
        val boost = (smoothedSpeed / 2000f).coerceIn(0f, 1f)
        val factor = 1f + settings.dynamics * 2.4f * boost.pow(1.6f)

        accumDx += dxDp * settings.sensitivity * factor
        accumDy += dyDp * settings.sensitivity * factor

        val wholeX = accumDx.toInt()
        val wholeY = accumDy.toInt()
        accumDx -= wholeX
        accumDy -= wholeY
        pendingDx += wholeX
        pendingDy += wholeY
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (!interactive || flushScheduled) return
        flushScheduled = true
        postOnAnimation(flushRunnable)
    }

    private fun flushPending() {
        removeCallbacks(flushRunnable)
        flushScheduled = false
        if (pendingDx != 0 || pendingDy != 0) {
            if (interactive) {
                HidController.moveBy(pendingDx, pendingDy)
            }
            pendingDx = 0
            pendingDy = 0
        }
    }

    private fun emitScrollNotches() {
        var emitted = false
        while (abs(scrollAccumDp) >= SCROLL_NOTCH_DP) {
            val direction = if (scrollAccumDp > 0f) 1 else -1
            scrollAccumDp -= direction * SCROLL_NOTCH_DP
            val wheel = if (settings.invertScroll) -direction else direction
            if (interactive) {
                HidController.scrollBy(wheel)
            }
            emitted = true
        }
        if (emitted) {
            haptics.scrollTick()
        }
    }

    private fun resetGesture() {
        activePointers.clear()
        twoFingerAnchor.clear()
        mode = MODE_IDLE
        primaryId = -1
        maxPointers = 0
        totalMovePx = 0f
        multiMovePx = 0f
        multiTravelPx = 0f
        scrollAccumDp = 0f
        scrollStartSpan = 0f
        zoomLastSpan = 0f
        zoomAccumLog = 0f
        accumDx = 0f
        accumDy = 0f
        smoothedSpeed = 0f
    }

    private fun centroidFromActive(limit: Int): PointF {
        var sx = 0f
        var sy = 0f
        var count = 0
        for (point in activePointers.values) {
            sx += point.x
            sy += point.y
            count += 1
            if (count >= limit) break
        }
        return if (count == 0) PointF(0f, 0f) else PointF(sx / count, sy / count)
    }

    private fun centroidFromEvent(event: MotionEvent, limit: Int): PointF {
        var sx = 0f
        var sy = 0f
        var count = 0
        for (id in activePointers.keys) {
            val index = event.findPointerIndex(id)
            if (index < 0) continue
            sx += event.getX(index)
            sy += event.getY(index)
            count += 1
            if (count >= limit) break
        }
        return if (count == 0) PointF(0f, 0f) else PointF(sx / count, sy / count)
    }

    /** Distance between the first two active fingers (pinch span). */
    private fun spanFromActive(): Float {
        var first: PointF? = null
        for (point in activePointers.values) {
            val anchor = first
            if (anchor == null) {
                first = point
            } else {
                return hypot(point.x - anchor.x, point.y - anchor.y)
            }
        }
        return 0f
    }

    private fun spanFromEvent(event: MotionEvent): Float {
        var firstX = 0f
        var firstY = 0f
        var haveFirst = false
        for (id in activePointers.keys) {
            val index = event.findPointerIndex(id)
            if (index < 0) continue
            val x = event.getX(index)
            val y = event.getY(index)
            if (!haveFirst) {
                firstX = x
                firstY = y
                haveFirst = true
            } else {
                return hypot(x - firstX, y - firstY)
            }
        }
        return 0f
    }

    private fun addTrailPoint(x: Float, y: Float, pointerId: Int, now: Long) {
        if (!settings.trailEnabled) return
        trailPoints.add(TrailPoint(x, y, now, pointerId))
        if (trailPoints.size > 900) {
            trailPoints.subList(0, 200).clear()
        }
    }

    private fun addRipple(x: Float, y: Float, now: Long) {
        if (!settings.rippleEnabled) return
        ripples.add(Ripple(x, y, now, settings.rippleScale))
        if (ripples.size > 16) {
            ripples.subList(0, 4).clear()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(settings.backgroundColor)

        val now = SystemClock.uptimeMillis()
        val effectColor = settings.resolvedEffectColor()

        if (settings.trailEnabled) {
            drawTrail(canvas, now, effectColor)
        }
        if (settings.rippleEnabled) {
            drawRipples(canvas, now, effectColor)
        }
        if (needsAnimation(now)) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTrail(canvas: Canvas, now: Long, effectColor: Int) {
        val lifeMs = (settings.trailLength * 1000f).toLong().coerceIn(80L, 1200L)
        trailPoints.removeAll { now - it.time > lifeMs + 120L }

        for (index in 1 until trailPoints.size) {
            val previous = trailPoints[index - 1]
            val current = trailPoints[index]
            if (previous.pointerId != current.pointerId) continue
            val age = now - current.time
            if (age < 0L || age >= lifeMs) continue

            val fade = 1f - age.toFloat() / lifeMs.toFloat()
            val x0 = previous.x
            val y0 = previous.y
            val x1 = current.x
            val y1 = current.y

            // Three passes give a soft comet-like glow with a bright core.
            strokePaint.color = withAlpha(effectColor, 0.085f * fade)
            strokePaint.strokeWidth = dp(22f) * (0.30f + 0.70f * fade)
            canvas.drawLine(x0, y0, x1, y1, strokePaint)

            strokePaint.color = withAlpha(effectColor, 0.22f * fade)
            strokePaint.strokeWidth = dp(11f) * (0.25f + 0.75f * fade)
            canvas.drawLine(x0, y0, x1, y1, strokePaint)

            strokePaint.color = withAlpha(effectColor, 0.88f * fade)
            strokePaint.strokeWidth = dp(4.4f) * (0.20f + 0.80f * fade)
            canvas.drawLine(x0, y0, x1, y1, strokePaint)
        }

        // Live glow under fingers that are currently touching the surface.
        for (point in activePointers.values) {
            fillPaint.color = withAlpha(effectColor, 0.13f)
            canvas.drawCircle(point.x, point.y, dp(17f), fillPaint)
            fillPaint.color = withAlpha(effectColor, 0.26f)
            canvas.drawCircle(point.x, point.y, dp(9.5f), fillPaint)
            fillPaint.color = withAlpha(effectColor, 0.92f)
            canvas.drawCircle(point.x, point.y, dp(3.7f), fillPaint)
        }
    }

    private fun drawRipples(canvas: Canvas, now: Long, effectColor: Int) {
        ripples.removeAll { now - it.startTime >= RIPPLE_DURATION_MS }

        for (ripple in ripples) {
            val elapsed = now - ripple.startTime
            if (elapsed < 0L) continue
            val t = elapsed.toFloat() / RIPPLE_DURATION_MS.toFloat()
            if (t >= 1f) continue
            val scale = ripple.scale

            // Main expanding ring, like a drop hitting still water.
            val eased = 1f - (1f - t).pow(3f)
            val outerRadius = dp(7f + 44f * eased) * scale
            strokePaint.color = withAlpha(effectColor, 0.88f * (1f - t).pow(1.5f))
            strokePaint.strokeWidth = dp(2.6f * (1f - 0.55f * t)) * max(scale * 0.85f, 0.7f)
            canvas.drawCircle(ripple.x, ripple.y, outerRadius, strokePaint)

            // A second, delayed ring adds depth without making the effect busy.
            val delayedElapsed = elapsed - 75L
            if (delayedElapsed > 0L) {
                val t2 = delayedElapsed.toFloat() / RIPPLE_DURATION_MS.toFloat()
                if (t2 < 1f) {
                    val eased2 = 1f - (1f - t2).pow(3f)
                    val innerRadius = dp(4f + 37f * eased2) * scale
                    strokePaint.color = withAlpha(effectColor, 0.42f * (1f - t2).pow(1.7f))
                    strokePaint.strokeWidth = dp(1.5f * (1f - 0.5f * t2)) * max(scale * 0.85f, 0.7f)
                    canvas.drawCircle(ripple.x, ripple.y, innerRadius, strokePaint)
                }
            }

            // The falling drop itself: a small dot that quickly melts into the ring.
            val dropT = (t / 0.55f).coerceIn(0f, 1f)
            val dropAlpha = (1f - dropT).pow(1.2f) * 0.92f
            if (dropAlpha > 0.01f) {
                val dropGrow = 1f - (1f - dropT).pow(2f)
                fillPaint.color = withAlpha(effectColor, dropAlpha)
                canvas.drawCircle(ripple.x, ripple.y, dp(4.2f + 3.4f * dropGrow) * scale, fillPaint)
            }
        }
    }

    private fun needsAnimation(now: Long): Boolean {
        if (settings.trailEnabled) {
            if (activePointers.isNotEmpty()) return true
            val lifeMs = (settings.trailLength * 1000f).toLong().coerceIn(80L, 1200L)
            if (trailPoints.any { now - it.time < lifeMs }) return true
        }
        if (settings.rippleEnabled && ripples.any { now - it.startTime < RIPPLE_DURATION_MS }) return true
        return false
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    override fun onDetachedFromWindow() {
        clearDragState()
        removeCallbacks(flushRunnable)
        flushScheduled = false
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MODE_IDLE = 0
        private const val MODE_TAP = 1
        private const val MODE_MOVE = 2
        private const val MODE_SCROLL_PENDING = 3
        private const val MODE_SCROLL = 4
        private const val MODE_DRAG = 5
        private const val MODE_ZOOM = 6

        private const val TAP_TIMEOUT_MS = 300L
        private const val TWO_FINGER_TAP_TIMEOUT_MS = 380L
        private const val DOUBLE_TAP_TIMEOUT_MS = 320L

        /** ln(1.10): one Ctrl+wheel zoom notch per ~10% pinch span change. */
        private const val ZOOM_STEP_LOG = 0.0953102f
        private const val ZOOM_MODIFIER_SETTLE_MS = 35L
        private const val RIPPLE_DURATION_MS = 580L
        private const val SCROLL_NOTCH_DP = 20f

        private const val LEFT_BUTTON = 1
        private const val RIGHT_BUTTON = 2
    }
}
