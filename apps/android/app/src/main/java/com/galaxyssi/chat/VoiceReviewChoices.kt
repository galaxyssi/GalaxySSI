package com.galaxyssi.chat

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView

/** A title's distinguishing account, version or order number often comes last. */
internal class VoiceReviewChoices(context: Context, items: List<String>) :
    ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, items) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
        (super.getView(position, convertView, parent) as TextView).apply {
            layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            setSingleLine(false)
            ellipsize = null
            setPaddingRelative(paddingStart, lineHeight / 2, paddingEnd, lineHeight / 2)
        }
}
