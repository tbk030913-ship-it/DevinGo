package com.devingo.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSize_BTest {

    @Test
    fun `oversize final frame is rejected before send and keeps the draft payload`() =
        sessionStoreHarnessTest {
            val image = ImageAttachment(ByteArray(2_850_000) { 7 }, "image/jpeg")
            val text = "汉".repeat(70_000).take(60_000) // composer cap is 64k chars

            assertFalse(store.send(text, listOf(image)))
            assertEquals(0, client.promptCount)
            assertFalse(store.messages.value.any { it.kind == Kind.User })
            assertTrue(
                store.messages.value.any {
                    it.kind == Kind.Error &&
                        it.text.startsWith("附件太大（") &&
                        it.text.endsWith("请减少图片或缩短文字")
                },
            )
        }

    @Test
    fun `attachment picker cap counts base64 inflation`() = sessionStoreHarnessTest {
        // Raw bytes are below the old 3 MB cap, but inflate past the picker
        // reserve once Base64-encoded and must be refused up front.
        val image = ImageAttachment(ByteArray(2_900_000) { 1 }, "image/jpeg")
        store.setDraftAttachments(listOf(image))

        assertTrue(store.draftAttachments.value.isEmpty())
        assertTrue(
            store.messages.value.any {
                it.kind == Kind.Error && it.text == "图片合计超过发送上限，超出的未添加"
            },
        )
    }
}
