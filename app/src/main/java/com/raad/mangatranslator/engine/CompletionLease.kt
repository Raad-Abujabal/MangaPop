package com.raad.mangatranslator.engine

/** Ref-counted ownership shared by the coroutine and actual native completion. */
class CompletionLease(private val release: () -> Unit) {
    private var users = 1
    @Synchronized fun retain() { check(users > 0); users++ }
    @Synchronized fun finish() {
        check(users > 0)
        if (--users == 0) release()
    }
}
