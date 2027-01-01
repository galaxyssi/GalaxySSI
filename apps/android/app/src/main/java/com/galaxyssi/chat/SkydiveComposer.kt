package com.galaxyssi.chat

/** Local-only identity. Neither editor text nor destination identifiers enter the tool response. */
internal class SkydiveComposer {
    data class Binding(val destination: Any, val edit: Long, val attachments: List<*>)

    private var edit = 0L
    private var submitted: Binding? = null
    private var clicking: Binding? = null

    fun edited() { edit++ }

    fun bind(destination: Any?, hasText: Boolean, attachments: List<*> = emptyList<Any>()): Binding? {
        if (destination == null || !hasText && attachments.isEmpty()) return null
        return Binding(destination, edit, attachments.toList()).takeUnless { it == submitted }
    }

    // Only the normal button listener can acknowledge a locally accepted turn.
    fun accepted() { clicking?.let { submitted = it } }

    fun click(expected: Binding, current: Binding?, perform: () -> Boolean): Boolean? {
        if (expected != current || edit != expected.edit || submitted == expected || clicking != null) return null
        clicking = expected
        return try {
            perform() && submitted == expected
        } finally {
            clicking = null
        }
    }
}
