package com.wangfind.android

import android.content.ClipData
import android.content.Intent
import com.wangfind.android.model.MAX_ATTACHMENTS
import com.wangfind.android.storage.AttachmentTypes

/** Keep caller-supplied Intent fields out of the returned URI grants. */
internal data class AttachmentRequest(val multiple: Boolean, val types: List<String>) {
    companion object {
        fun from(input: Intent): AttachmentRequest? {
            if (input.action != Intent.ACTION_GET_CONTENT) return null
            return try {
                val extras = input.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
                if (extras == null && input.hasExtra(Intent.EXTRA_MIME_TYPES)) return null
                val types = AttachmentTypes.requested(input.type, extras) ?: return null
                AttachmentRequest(input.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false), types)
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

/** A selection goes back to the caller. Only an explicit share creates a SEND intent. */
internal fun Event.Transfer.readIntent(authority: String): Intent {
    require(uris.size in 1..MAX_ATTACHMENTS && uris.distinct().size == uris.size)
    require(uris.all {
        it.scheme == "content" && it.authority == authority && it.query == null && it.fragment == null &&
            it.pathSegments.size == 2 && it.pathSegments.first() == "document"
    })
    val first = uris.first()
    val single = uris.size == 1
    val result = Intent().apply {
        clipData = ClipData("望寻", clipTypes.distinct().toTypedArray(), ClipData.Item(first)).also { clip ->
            for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        type = mime
    }
    when (kind) {
        Event.Kind.PICK -> if (single) result.setDataAndType(first, mime)
        Event.Kind.OPEN -> {
            require(single)
            result.action = Intent.ACTION_VIEW
            result.setDataAndType(first, mime)
        }
        Event.Kind.SHARE -> {
            if (single) {
                result.action = Intent.ACTION_SEND
                result.putExtra(Intent.EXTRA_STREAM, first)
            } else {
                result.action = Intent.ACTION_SEND_MULTIPLE
                result.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
    }
    return result
}
