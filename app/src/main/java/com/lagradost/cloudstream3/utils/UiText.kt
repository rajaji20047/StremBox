package com.lagradost.cloudstream3.utils

import androidx.annotation.StringRes

/** Text holder ABI used by sync provider library pages. */
sealed class UiText {
    companion object {
        @JvmField
        val `$stable`: Int = 0
    }

    data class DynamicString(val text: String) : UiText()

    class StringResource(
        @StringRes val res: Int,
        val args: List<Any> = emptyList(),
    ) : UiText()
}

fun txt(text: String): UiText = UiText.DynamicString(text)

fun txt(@StringRes res: Int, vararg args: Any): UiText =
    UiText.StringResource(res, args.toList())
