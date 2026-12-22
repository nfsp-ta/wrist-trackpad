package io.github.nfsp_ta.wristtrackpad

import org.junit.Assert.*
import org.junit.Test

class GesturesTest {
    private val log = mutableListOf<String>()
    private var moved = 0f
    private var now = 0L
    private var due = 0L
    private var task: (() -> Unit)? = null
    private val g = Gestures(object : Gestures.Output {
        override fun move(dx: Float, dy: Float) { moved += dx }
        override fun click() { log += "click" }
        override fun rightClick() { log += "right" }
        override fun hold(down: Boolean) { log += if (down) "press" else "release" }
        override fun interceptTap(x: Float, y: Float) = (y < 20).also { if (it) log += "menu" }
        override fun tapFeedback() = Unit
    }, object : OneShot {
        override fun set(ms: Long, block: () -> Unit) { due = now + ms; task = block }
        override fun cancel() { task = null }
    })

    private fun pass(ms: Long) {
        now += ms
        task?.let { if (due <= now) { task = null; it() } }
    }
    private fun down(x: Float = 50f, y: Float = 50f) = g.down(x, y, now)
    private fun up() = g.up(now)
    private fun tap(x: Float = 50f, y: Float = 50f) { down(x, y); pass(60); up() }
    private fun swipe(dpPerMs: Float = 0.5f): Float {
        moved = 0f
        down(0f, 50f)
        var d = 0f
        while (d < 100) { pass(10); d += 10 * dpPerMs; g.move(d, 50f, now) }
        up()
        return moved
    }
    private fun expect(vararg events: String) { pass(1000); assertEquals(events.toList(), log) }

    @Test fun tapWithWobbleClicksWithoutMoving() {
        down(); pass(40); g.move(52f, 51f, now); pass(40); up()
        expect("click"); assertEquals(0f, moved)
    }
    @Test fun swipeOnlyMoves() { assertTrue(swipe() > 0); expect() }
    @Test fun fastSwipesGoFurther() = assertTrue(swipe(1.5f) > 3 * swipe(0.05f))
    @Test fun doubleAndTripleTap() {
        tap(); pass(80); tap(); assertEquals(listOf("click", "click"), log)
        pass(80); tap(); expect("click", "click", "click")
    }
    @Test fun doubleTapTimeIsAdjustable() {
        g.doubleTapMs = 60
        tap(); pass(59); assertTrue(log.isEmpty()); pass(1); assertEquals(listOf("click"), log)
        g.doubleTapMs = 500
        tap(); pass(450); down(); pass(300); assertEquals(listOf("click", "press"), log)
    }
    @Test fun separateTaps() { tap(); pass(500); tap(); expect("click", "click") }
    @Test fun quickTapsFarApartAreTwoClicks() { tap(20f); pass(80); tap(150f); expect("click", "click") }
    @Test fun longPressIsRightClickOnly() { down(); pass(500); up(); expect("right") }
    @Test fun twoFingerTapIsRightClickOnly() {
        down(); pass(20); g.secondFingerDown(); g.move(55f, 55f, now); pass(100); up(); expect("right")
    }
    @Test fun slowTwoFingerRestDoesNothing() { down(); g.secondFingerDown(); pass(900); up(); expect() }
    @Test fun secondFingerWhileMovingDoesNotClick() {
        down(); pass(10); g.move(70f, 50f, now); g.secondFingerDown(); pass(20); up(); expect()
    }
    @Test fun tapThenDragIsOnePress() {
        tap(0f); pass(80); assertTrue(swipe() > 0)
        assertEquals(listOf("press"), log)
        expect("press", "release")
    }
    @Test fun dragSurvivesRepositioningTheFinger() {
        tap(0f); pass(80); swipe(); pass(200); swipe(); pass(200); swipe()
        assertEquals(listOf("press"), log)
        expect("press", "release")
    }
    @Test fun repositionedFingerCanRestWithoutRightClick() {
        tap(0f); pass(80); swipe(); pass(100); down(); pass(900); up(); expect("press", "release")
    }
    @Test fun tapEndsDragAtOnce() {
        tap(0f); pass(80); swipe(); pass(100); tap()
        assertEquals(listOf("press", "release"), log); expect("press", "release")
    }
    @Test fun tapThenHoldStillPresses() {
        tap(); pass(80); down(); pass(300); assertEquals(listOf("press"), log); up(); expect("press", "release")
    }
    @Test fun cancelReleasesDrag() { tap(); pass(80); down(); pass(300); g.cancel(); expect("press", "release") }
    @Test fun menuTapIsImmediateAndDoesNotClick() { tap(50f, 5f); expect("menu") }
}
