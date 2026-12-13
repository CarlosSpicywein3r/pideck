package com.pideck.vnc

/**
 * The remote screen as ARGB pixels. Decoders write into it from the network thread; the UI copies
 * the dirty region out. All access goes through `synchronized(this)`.
 */
class Framebuffer(width: Int, height: Int) {
    var width = width; private set
    var height = height; private set
    var pixels = IntArray(width * height); private set

    // Dirty rectangle (union of updates since the UI last looked). Empty when dirtyX0 >= dirtyX1.
    private var dx0 = 0; private var dy0 = 0; private var dx1 = 0; private var dy1 = 0
    /** Bumped on resize so the UI knows to reallocate. */
    var generation = 0; private set

    @Synchronized fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        width = w; height = h; pixels = IntArray(w * h); generation++
        markDirty(0, 0, w, h)
    }

    @Synchronized fun markDirty(x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (dx0 >= dx1) { dx0 = x; dy0 = y; dx1 = x + w; dy1 = y + h }
        else { dx0 = minOf(dx0, x); dy0 = minOf(dy0, y); dx1 = maxOf(dx1, x + w); dy1 = maxOf(dy1, y + h) }
    }

    /** Returns and clears the dirty rect as [x, y, w, h], or null if nothing changed. */
    @Synchronized fun takeDirty(): IntArray? {
        if (dx0 >= dx1) return null
        val r = intArrayOf(dx0, dy0, minOf(dx1, width) - dx0, minOf(dy1, height) - dy0)
        dx0 = 0; dx1 = 0
        return r
    }

    @Synchronized fun fill(x: Int, y: Int, w: Int, h: Int, argb: Int) {
        for (row in y until y + h) java.util.Arrays.fill(pixels, row * width + x, row * width + x + w, argb)
        markDirty(x, y, w, h)
    }

    /** Copies a w*h block from [src] (row stride w) to (x, y). */
    @Synchronized fun put(x: Int, y: Int, w: Int, h: Int, src: IntArray, srcOffset: Int = 0, srcStride: Int = w) {
        for (row in 0 until h) System.arraycopy(src, srcOffset + row * srcStride, pixels, (y + row) * width + x, w)
        markDirty(x, y, w, h)
    }

    @Synchronized fun copyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int) {
        val tmp = IntArray(w * h)
        for (row in 0 until h) System.arraycopy(pixels, (srcY + row) * width + srcX, tmp, row * w, w)
        put(x, y, w, h, tmp)
    }

    @Synchronized fun snapshot(): IntArray = pixels.copyOf()
}
