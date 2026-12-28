package com.wangfind.android.ui

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession

/**
 * A filename, an extension or a path is a literal filter. In a plain prose field
 * LatinIME can mark an already typed token as composing again at the cursor,
 * so the next commit replaces it. Keep the normal text class and the original
 * connection for explicit Chinese composition, selection and cursor movement.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal object SearchKeyboard : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(
        request: PlatformTextInputMethodRequest,
        nextHandler: PlatformTextInputSession,
    ): Nothing = nextHandler.startInputMethod { info ->
        request.createInputConnection(info).also {
            val type = info.inputType
            if ((type and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT) {
                val remove = InputType.TYPE_MASK_VARIATION or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                info.inputType = (type and remove.inv()) or InputType.TYPE_TEXT_VARIATION_FILTER
                info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
        }
    }
}
