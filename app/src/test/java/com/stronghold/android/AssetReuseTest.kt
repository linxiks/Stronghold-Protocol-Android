package com.stronghold.android

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssetReuseTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reuseAcrossUrlChangesButRejectTruncatedFiles() {
        val asset = AssetFile("test.png", listOf("https://example.com/new"), AssetKind.PNG, null, false)
        val entry = LedgerEntry("https://example.com/old", null, 3)
        assertEquals(0L, asset.availableBytes(temp.root, entry, null))
        val file = temp.newFile(asset.rel)
        file.writeText("abc")
        assertEquals(3L, asset.availableBytes(temp.root, entry, null))
        assertEquals(0L, asset.availableBytes(temp.root, null, null))
        file.writeText("ab")
        assertEquals(0L, asset.availableBytes(temp.root, entry, null))
    }

    @Test fun replaceChangedInlineContentEvenWhenSizeMatches() {
        val asset = AssetFile("test.css", listOf("data:text/css,new"), AssetKind.OTHER, null, false)
        temp.newFile(asset.rel).writeText("old")
        val entry = LedgerEntry("data:text/css,old", null, 3)
        assertEquals(0L, asset.availableBytes(temp.root, entry, null))
        assertEquals(3L, asset.availableBytes(temp.root, entry.copy(url = asset.urls.first()), null))
    }
}
