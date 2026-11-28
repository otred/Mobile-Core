package app.vitranslator.phone.core

import android.content.Context

object Cores {
    fun create(ctx: Context, recognizer: Recognizer): Core = StubCore(ctx, recognizer)
}
